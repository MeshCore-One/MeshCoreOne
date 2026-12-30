import Foundation
internal import MC1FFIBindings

public extension ConnectionManager {
  struct RadioCleanup: Identifiable, Sendable {
    public enum State: Sendable {
      case running
      case failed
      case completed
    }

    public let target: PendingRadioEraseDTO
    public var state: State
    public var id: UUID {
      target.radioID
    }
  }

  func factoryResetAndEraseRadio(_ context: ConnectionRemovalContext) async throws -> ConnectionRemovalResult {
    guard ownsRemovalSource(context),
          let device = connectedDevice,
          services?.settingsService != nil,
          context.identity.matches(ConnectionDeviceIdentity(device)) else {
      return .superseded
    }
    return try await startRadioErase(device, context: context, isFactoryReset: true)
  }

  func retryRadioErase(_ target: PendingRadioEraseDTO) {
    guard radioEraseTasks[target.radioID] == nil,
          radioEraseTargets[target.radioID] == nil else { return }
    Task { @MainActor [weak self] in
      await self?.resumePendingRadioErases(pairingReady: true)
    }
  }
}

extension ConnectionManager {
  private enum RadioEraseSettlementSignal: Sendable {
    case settled
    case deferred
  }

  @discardableResult
  func startRadioErase(
    _ device: DeviceDTO,
    context: ConnectionRemovalContext? = nil,
    isFactoryReset: Bool = false
  ) async throws -> ConnectionRemovalResult {
    let matchingLink = installedLink?.device.radioID == device.radioID ? installedLink : nil
    let bluetoothPeripheralID = device.bluetoothPeripheralID ?? matchingLink?.target.deviceID
    let context = context ?? ConnectionRemovalContext(
      radioID: device.radioID,
      bluetoothPeripheralID: bluetoothPeripheralID,
      device: device,
      requestID: currentOwnerID,
      generation: installedLink?.generation
    )
    guard ownsRemovalSource(context) else { return .superseded }
    guard let host = rustHost, let bridge = engineBridge else {
      throw ConnectionError.notConnected
    }
    if let running = radioEraseTasks[device.radioID] {
      return try await running.value
    }

    let eraseTarget = ActiveRadioEraseTarget(
      radioID: device.radioID,
      bluetoothPeripheralID: bluetoothPeripheralID,
      wifiMethod: device.wifiConnectionMethod ?? matchingLink?.target.method,
      generation: context.generation ?? matchingLink?.generation
    )

    let task = beginRadioEraseTask(target: eraseTarget) { [self] in
      guard ownsRemovalSource(context) else { return .superseded }
      pairingRemovalOutcomes[device.radioID] = nil
      pairingRemovalErrors[device.radioID] = nil

      let settledUpdates = bridge.pairingRemovalSettledUpdates()
      let pushUpdates = host.pushEvents()

      do {
        try await host.dispatch(
          .beginRadioErase(
            radioId: RadioId(device.radioID),
            isFactoryReset: isFactoryReset
          )
        )
      } catch {
        throw RustErrorBridge.mapSettingsError(error)
      }

      let pendingRows = try await persistenceStore.fetchPendingRadioErases()
      if let pendingTarget = pendingRows.first(where: { $0.radioID == device.radioID }) {
        radioCleanup[device.radioID] = .init(target: pendingTarget, state: .running)
      }

      let targetRadioID = device.radioID
      _ = try await withThrowingTaskGroup(of: RadioEraseSettlementSignal.self) { group in
        group.addTask {
          for await settledRadioID in settledUpdates where settledRadioID == targetRadioID {
            return .settled
          }
          try Task.checkCancellation()
          return .deferred
        }
        group.addTask {
          for await event in pushUpdates {
            if case let .radioEraseDeferred(eventRadioID) = event,
               eventRadioID.uuid == targetRadioID {
              return .deferred
            }
          }
          try Task.checkCancellation()
          return .deferred
        }
        let first = try await group.next() ?? .deferred
        group.cancelAll()
        return first
      }

      let disposition = pairingRemovalOutcomes[device.radioID] ?? .failed
      let resolvedPeripheralID = radioCleanup[device.radioID]?.target.bluetoothPeripheralID
        ?? bluetoothPeripheralID

      return try await finalizeRadioEraseDisposition(
        disposition: disposition,
        radioID: device.radioID,
        bluetoothPeripheralID: resolvedPeripheralID,
        isFactoryReset: isFactoryReset,
        context: context
      )
    }
    return try await task.value
  }

  private struct ResumedRadioEraseEntry {
    let target: PendingRadioEraseDTO
    let eraseTarget: ActiveRadioEraseTarget
    let context: ConnectionRemovalContext
  }

  private func prepareResumedRadioEraseEntries(
    _ targets: [PendingRadioEraseDTO]
  ) async -> [UUID: ResumedRadioEraseEntry] {
    var entries: [UUID: ResumedRadioEraseEntry] = [:]
    for target in targets {
      guard radioEraseTasks[target.radioID] == nil,
            radioEraseTargets[target.radioID] == nil else { continue }
      let currentLink = installedLink?.device.radioID == target.radioID ? installedLink : nil
      let storedWiFi = currentLink?.device.wifiConnectionMethod ?? currentLink?.target.method
      let resolvedWiFiMethod = if let storedWiFi {
        storedWiFi
      } else {
        await (try? persistenceStore.fetchDevice(radioID: target.radioID))?.wifiConnectionMethod
      }
      guard radioEraseTasks[target.radioID] == nil,
            radioEraseTargets[target.radioID] == nil else { continue }
      let liveLink = installedLink?.device.radioID == target.radioID ? installedLink : nil
      let eraseTarget = ActiveRadioEraseTarget(
        radioID: target.radioID,
        bluetoothPeripheralID: target.bluetoothPeripheralID,
        wifiMethod: resolvedWiFiMethod,
        generation: liveLink?.generation
      )
      let context = ConnectionRemovalContext(
        radioID: target.radioID,
        bluetoothPeripheralID: target.bluetoothPeripheralID,
        identity: .init(
          bluetoothPeripheralID: target.bluetoothPeripheralID,
          radioID: target.radioID,
          wifiMethod: resolvedWiFiMethod
        ),
        requestID: currentOwnerID,
        generation: eraseTarget.generation
      )
      radioEraseTargets[target.radioID] = eraseTarget
      radioCleanup[target.radioID] = .init(target: target, state: .running)
      pairingRemovalOutcomes[target.radioID] = nil
      pairingRemovalErrors[target.radioID] = nil
      entries[target.radioID] = ResumedRadioEraseEntry(target: target, eraseTarget: eraseTarget, context: context)
    }
    return entries
  }

  func resumePendingRadioErases(pairingReady: Bool) async {
    while let inFlight = resumeRadioEraseState {
      let shouldJoinAndReturn = inFlight.pairingReady || !pairingReady
      await inFlight.task.value
      if shouldJoinAndReturn { return }
    }
    let task = Task { @MainActor [self] in
      await performResumePendingRadioErases(pairingReady: pairingReady)
    }
    resumeRadioEraseState = (pairingReady: pairingReady, task: task)
    defer {
      if resumeRadioEraseState?.task == task {
        resumeRadioEraseState = nil
      }
    }
    await task.value
  }

  private func performResumePendingRadioErases(pairingReady: Bool) async {
    guard let host = rustHost else { return }
    do {
      let pending = try await persistenceStore.fetchPendingRadioErases()
      guard !pending.isEmpty else { return }
      guard pairingReady, let bridge = engineBridge else {
        pending.forEach { radioCleanup[$0.radioID] = .init(target: $0, state: .failed) }
        try? await host.dispatch(.resumePendingRadioErases(pairingReady: false))
        return
      }

      let idleTargets = pending.filter {
        radioEraseTasks[$0.radioID] == nil && radioEraseTargets[$0.radioID] == nil
      }
      guard !idleTargets.isEmpty else { return }

      var activeByRadioID = await prepareResumedRadioEraseEntries(idleTargets)
      guard !activeByRadioID.isEmpty else { return }
      defer {
        for radioID in activeByRadioID.keys {
          radioEraseTargets[radioID] = nil
          pairingRemovalOutcomes[radioID] = nil
          pairingRemovalErrors[radioID] = nil
          if radioCleanup[radioID]?.state == .running {
            radioCleanup[radioID]?.state = .failed
          }
        }
      }

      let settledUpdates = bridge.pairingRemovalSettledUpdates()
      try await host.dispatch(.resumePendingRadioErases(pairingReady: true))

      let remainingPendingIDs = try await Set(
        (persistenceStore.fetchPendingRadioErases()).map(\.radioID)
      )
      for radioID in Array(activeByRadioID.keys)
        where !remainingPendingIDs.contains(radioID) && pairingRemovalOutcomes[radioID] == nil {
        activeByRadioID.removeValue(forKey: radioID)
        radioEraseTargets[radioID] = nil
        pairingRemovalErrors[radioID] = nil
        if radioCleanup[radioID]?.state == .running {
          radioCleanup[radioID] = nil
        }
      }
      guard !activeByRadioID.isEmpty else { return }

      for await settledRadioID in settledUpdates {
        guard let entry = activeByRadioID.removeValue(forKey: settledRadioID) else { continue }
        let disposition = pairingRemovalOutcomes[settledRadioID] ?? .failed
        let result = try? await finalizeRadioEraseDisposition(
          disposition: disposition,
          radioID: entry.target.radioID,
          bluetoothPeripheralID: entry.target.bluetoothPeripheralID,
          isFactoryReset: entry.target.isFactoryReset == true,
          context: entry.context
        )
        radioEraseTargets[settledRadioID] = nil
        if case .removed = result {
        } else {
          await retireDeadLinkAfterNonRemovalErase(target: entry.eraseTarget)
        }
        if activeByRadioID.isEmpty { break }
      }
    } catch {
      logger.error("Failed to resume pending radio cleanup: \(RustErrorBridge.describeError(error))")
    }
  }

  func performEnginePairingRemoval(
    radioID: UUID,
    bluetoothPeripheralID: UUID?
  ) async -> AppleRustEngineBridge.PairingRemovalDisposition {
    guard let pairingID = bluetoothPeripheralID else {
      pairingRemovalOutcomes[radioID] = .notFound
      pairingRemovalErrors[radioID] = nil
      return .notFound
    }
    let operationID = UUID()
    let activeTarget = radioEraseTargets[radioID]
    let ownsCurrentTarget = installedLink?.device.radioID == radioID
      || desiredRequest?.target.deviceID == pairingID
      || (activeTarget?.generation != nil && desiredRequest?.committedGeneration == activeTarget?.generation)
      || (activeTarget.map { target in
        if let link = installedLink, target.matches(link: link) { return true }
        if let request = desiredRequest, target.matches(request: request) { return true }
        return false
      } ?? false)
    let claimedRemoval = removalOperationID == nil && ownsCurrentTarget
    if claimedRemoval {
      removalOperationID = operationID
      removalDeviceID = pairingID
    }
    defer {
      if claimedRemoval, removalOperationID == operationID {
        removalOperationID = nil
        removalDeviceID = nil
      }
    }

    do {
      #if canImport(UIKit) && !targetEnvironment(simulator)
        if pairing.hasSystemPairingRegistry, !pairing.isSessionActive {
          try await pairing.activate()
          guard pairing.isSessionActive else { throw AccessorySetupKitError.sessionNotActive }
        }
      #endif
      let outcome = try await pairing.removeDevice(pairingID)
      let disposition: AppleRustEngineBridge.PairingRemovalDisposition = switch outcome {
      case .removed: .removed
      case .notFound: .notFound
      }
      pairingRemovalOutcomes[radioID] = disposition
      pairingRemovalErrors[radioID] = nil
      return disposition
    } catch DevicePairingError.cancelled {
      pairingRemovalOutcomes[radioID] = .cancelled
      pairingRemovalErrors[radioID] = DevicePairingError.cancelled
      return .cancelled
    } catch {
      pairingRemovalOutcomes[radioID] = .failed
      pairingRemovalErrors[radioID] = error
      return .failed
    }
  }

  private func finalizeRadioEraseDisposition(
    disposition: AppleRustEngineBridge.PairingRemovalDisposition,
    radioID: UUID,
    bluetoothPeripheralID: UUID?,
    isFactoryReset: Bool,
    context: ConnectionRemovalContext
  ) async throws -> ConnectionRemovalResult {
    defer {
      pairingRemovalOutcomes[radioID] = nil
      pairingRemovalErrors[radioID] = nil
    }

    switch disposition {
    case .removed, .notFound:
      let sourceIsCurrent = ownsRemovalSource(context)
      if sourceIsCurrent,
         let request = desiredRequest,
         !request.removedIdentities.contains(context.identity) {
        request.removedIdentities.append(context.identity)
      }
      let activeTarget = radioEraseTargets[radioID]
      let shouldDisconnect = sourceIsCurrent && (
        removalMatchesCurrent(context, policy: .wholeDevice(deleteData: true))
          || (bluetoothPeripheralID != nil && desiredRequest?.target.deviceID == bluetoothPeripheralID)
          || (activeTarget.map { target in
            (installedLink.map { target.matches(link: $0) } ?? false)
              || (desiredRequest.map { target.matches(request: $0) } ?? false)
          } ?? false)
      )
      let terminal = shouldDisconnect
        ? beginDisconnect(reason: isFactoryReset ? .factoryReset : .forgetDevice)
        : nil
      let notifyingRequestID = terminal?.receipt.requestID ?? context.requestID
      await terminal?.barrier.value
      await clearPersistedConnection(forRadioID: radioID, notifyingRequestID: notifyingRequestID)
      if let bluetoothPeripheralID {
        await clearPersistedConnection(for: bluetoothPeripheralID, notifyingRequestID: notifyingRequestID)
      }
      radioCleanup[radioID]?.state = .completed
      guard let terminal, isCurrent(terminal.receipt) else {
        return .superseded
      }
      await onConnectionLost?(terminal.receipt)
      return .removed(terminal.receipt)

    case .cancelled where !isFactoryReset:
      radioCleanup[radioID] = nil
      if let link = installedLink, link.device.radioID == radioID {
        await link.services.syncCoordinator.resetAfterCancelledErase()
      } else {
        rustHost?.resetSyncStageAfterCancelledErase(for: radioID)
      }
      guard ownsRemovalSource(context) else { return .superseded }
      throw DevicePairingError.cancelled

    case .cancelled, .failed:
      let recordedError = pairingRemovalErrors[radioID]
        ?? (disposition == .cancelled ? DevicePairingError.cancelled : ConnectionError.notConnected)
      let stillPending = await (try? persistenceStore.fetchPendingRadioErases())?
        .first(where: { $0.radioID == radioID })
      if let stillPending {
        radioCleanup[radioID] = .init(target: stillPending, state: .failed)
      } else {
        radioCleanup[radioID] = nil
      }
      guard ownsRemovalSource(context) else { return .superseded }
      throw recordedError
    }
  }

  @discardableResult
  private func beginRadioEraseTask(
    target: ActiveRadioEraseTarget,
    operation: @escaping @MainActor () async throws -> ConnectionRemovalResult
  ) -> Task<ConnectionRemovalResult, Error> {
    let radioID = target.radioID
    radioEraseTargets[radioID] = target
    let task = Task { [self] in
      defer {
        radioEraseTasks[radioID] = nil
        radioEraseTargets[radioID] = nil
        pairingRemovalOutcomes[radioID] = nil
        pairingRemovalErrors[radioID] = nil
        if radioCleanup[radioID]?.state == .running {
          radioCleanup[radioID]?.state = .failed
        }
      }
      do {
        let result = try await operation()
        if case .removed = result {
          return result
        }
        let effectiveTarget = radioEraseTargets[radioID] ?? target
        radioEraseTasks[radioID] = nil
        radioEraseTargets[radioID] = nil
        await retireDeadLinkAfterNonRemovalErase(target: effectiveTarget)
        return result
      } catch {
        let effectiveTarget = radioEraseTargets[radioID] ?? target
        if radioCleanup[radioID]?.state == .running {
          let stillPending = await (try? persistenceStore.fetchPendingRadioErases())?
            .first(where: { $0.radioID == radioID })
          if let stillPending {
            radioCleanup[radioID] = .init(target: stillPending, state: .failed)
          } else {
            radioCleanup[radioID] = nil
          }
        }
        radioEraseTasks[radioID] = nil
        radioEraseTargets[radioID] = nil
        await retireDeadLinkAfterNonRemovalErase(target: effectiveTarget)
        throw error
      }
    }
    radioEraseTasks[radioID] = task
    return task
  }

  private func retireDeadLinkAfterNonRemovalErase(target: ActiveRadioEraseTarget) async {
    guard let link = installedLink,
          target.generation == nil || link.generation == target.generation,
          target.matches(link: link),
          !link.resource.isActive else { return }

    if link.target.transportType == .bluetooth,
       radioCleanup[target.radioID] == nil,
       let request = desiredRequest,
       request.id == link.requestID,
       owns(request),
       connectionIntent.wantsConnection,
       !(shouldDeferOpportunisticReconnect && request.origin != .pairing),
       lastDisconnectedGeneration?.generation == link.rustGeneration,
       lastDisconnectedGeneration?.reason == .autoReconnecting {
      let liveOrigin = await transport.lifecycleOrigin
      let alreadyReconnected = await transport.isConnected
      guard installedLink === link,
            target.generation == nil || link.generation == target.generation,
            !link.resource.isActive,
            owns(request),
            radioCleanup[target.radioID] == nil,
            connectionIntent.wantsConnection,
            !(shouldDeferOpportunisticReconnect && request.origin != .pairing) else { return }
      if let liveOrigin, liveOrigin.deviceID == link.target.deviceID {
        await enterBLERecovery(request, origin: liveOrigin)
        if alreadyReconnected {
          await handleBLELifecycleEvent(.reconnected(liveOrigin))
        }
        return
      }
    }

    let request = desiredRequest?.id == link.requestID ? desiredRequest : nil
    let barrier = beginOwnedRetirement(
      previousRequest: request,
      phase: .disconnected,
      closePhysical: true
    )
    await barrier.value
    guard isCurrent(barrier.receipt) else { return }
    await onConnectionLost?(barrier.receipt)
    guard isCurrent(barrier.receipt), !radioEraseBlocksReconnect else { return }
    if link.target.transportType == .bluetooth,
       connectionIntent.wantsConnection,
       radioCleanup[target.radioID] == nil {
      startReconnectionWatchdog()
    }
  }
}
