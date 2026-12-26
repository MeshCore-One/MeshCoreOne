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
    guard radioEraseTasks[target.radioID] == nil else { return }
    let matchingLink = installedLink?.device.radioID == target.radioID ? installedLink : nil
    let eraseTarget = ActiveRadioEraseTarget(
      radioID: target.radioID,
      deviceID: target.deviceID,
      pairingID: target.pairingID,
      wifiMethod: matchingLink?.device.wifiConnectionMethod ?? matchingLink?.target.method,
      generation: matchingLink?.generation
    )
    beginRadioEraseTask(target: eraseTarget) { [self] in
      guard let host = rustHost else { return .superseded }
      let pending = try await persistenceStore.fetchPendingRadioErases()
      guard let currentTarget = pending.first(where: { $0.radioID == target.radioID }) else {
        return .superseded
      }
      var resolvedWiFiMethod = eraseTarget.wifiMethod
      if resolvedWiFiMethod == nil,
         let storedDevice = try? await persistenceStore.fetchDevice(radioID: currentTarget.radioID) {
        resolvedWiFiMethod = storedDevice.wifiConnectionMethod
      }
      let currentLink = installedLink?.device.radioID == currentTarget.radioID ? installedLink : nil
      let updatedTarget = ActiveRadioEraseTarget(
        radioID: currentTarget.radioID,
        deviceID: currentTarget.deviceID,
        pairingID: currentTarget.pairingID,
        wifiMethod: resolvedWiFiMethod ?? currentLink?.target.method,
        generation: eraseTarget.generation ?? currentLink?.generation
      )
      radioEraseTargets[currentTarget.radioID] = updatedTarget
      let context = ConnectionRemovalContext(
        deviceID: currentTarget.deviceID,
        identity: .init(
          deviceID: currentTarget.deviceID,
          radioID: currentTarget.radioID,
          wifiMethod: updatedTarget.wifiMethod
        ),
        requestID: desiredRequest?.id,
        generation: updatedTarget.generation
      )
      radioCleanup[currentTarget.radioID] = .init(target: currentTarget, state: .running)
      pairingRemovalOutcomes[currentTarget.radioID] = nil
      pairingRemovalErrors[currentTarget.radioID] = nil

      let disposition = await performEnginePairingRemoval(
        radioID: currentTarget.radioID,
        pairingID: currentTarget.pairingID,
        isRetry: true
      )
      let ffiOutcome: PairingOutcome = switch disposition {
      case .removed: .removed
      case .cancelled: .cancelled
      case .failed: .failed
      }
      do {
        try await host.dispatch(
          .reportPairingRemoved(
            radioId: currentTarget.radioID.ffiBytes,
            outcome: ffiOutcome
          )
        )
      } catch {
        throw RustErrorBridge.mapSettingsError(error)
      }
      return try await finalizeRadioEraseDisposition(
        disposition: disposition,
        radioID: currentTarget.radioID,
        deviceID: currentTarget.deviceID,
        pairingID: currentTarget.pairingID,
        isFactoryReset: currentTarget.isFactoryReset == true,
        context: context
      )
    }
  }
}

extension ConnectionManager {
  private static let factoryResetRebootGraceMilliseconds = 500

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
    let context = context ?? ConnectionRemovalContext(
      deviceID: device.id,
      device: device,
      requestID: desiredRequest?.id,
      generation: installedLink?.generation
    )
    guard ownsRemovalSource(context) else { return .superseded }
    guard let host = rustHost, let bridge = engineBridge else {
      throw ConnectionError.notConnected
    }
    if let running = radioEraseTasks[device.radioID] {
      return try await running.value
    }

    let matchingLink = installedLink?.device.radioID == device.radioID ? installedLink : nil
    let eraseTarget = ActiveRadioEraseTarget(
      radioID: device.radioID,
      deviceID: device.id,
      pairingID: device.bluetoothPeripheralID ?? device.id,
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
            deviceId: device.id.ffiBytes,
            radioId: device.radioID.ffiBytes,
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
            if case let .radioEraseDeferred(rawRadioID) = event,
               UUID(ffiBytes: rawRadioID) == targetRadioID {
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
      let pairingID = radioCleanup[device.radioID]?.target.pairingID
        ?? device.bluetoothPeripheralID
        ?? device.id

      return try await finalizeRadioEraseDisposition(
        disposition: disposition,
        radioID: device.radioID,
        deviceID: device.id,
        pairingID: pairingID,
        isFactoryReset: isFactoryReset,
        context: context
      )
    }
    return try await task.value
  }

  func resumePendingRadioErases(pairingReady: Bool) async {
    guard let host = rustHost else { return }
    do {
      let pending = try await persistenceStore.fetchPendingRadioErases()
      guard !pending.isEmpty else { return }
      if pairingReady {
        for target in pending {
          retryRadioErase(target)
          _ = await radioEraseTasks[target.radioID]?.result
        }
      } else {
        for target in pending {
          radioCleanup[target.radioID] = .init(target: target, state: .failed)
        }
        try? await host.dispatch(.resumePendingRadioErases(pairingReady: false))
      }
    } catch {
      logger.error("Failed to read pending radio cleanup: \(RustErrorBridge.describeError(error))")
    }
  }

  func performEnginePairingRemoval(
    radioID: UUID,
    pairingID: UUID,
    isRetry: Bool = false
  ) async -> AppleRustEngineBridge.PairingRemovalDisposition {
    if !isRetry, installedLink?.device.radioID != radioID {
      let isFactoryReset: Bool = if let known = radioCleanup[radioID]?.target.isFactoryReset {
        known
      } else {
        await (try? persistenceStore.fetchPendingRadioErases())?
          .first(where: { $0.radioID == radioID })?.isFactoryReset == true
      }
      if isFactoryReset {
        try? await reconnectionClock.sleep(
          for: .milliseconds(Self.factoryResetRebootGraceMilliseconds)
        )
      }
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
      try await pairing.removeDevice(pairingID)
      await clearBondVerification(for: pairingID)
      pairingRemovalOutcomes[radioID] = .removed
      pairingRemovalErrors[radioID] = nil
      return .removed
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
    deviceID: UUID,
    pairingID: UUID,
    isFactoryReset: Bool,
    context: ConnectionRemovalContext
  ) async throws -> ConnectionRemovalResult {
    defer {
      pairingRemovalOutcomes[radioID] = nil
      pairingRemovalErrors[radioID] = nil
    }

    switch disposition {
    case .removed:
      if deferredBLERecovery?.requestID == context.requestID
        || deferredBLERecovery?.origin.deviceID == deviceID
        || deferredBLERecovery?.origin.deviceID == pairingID {
        deferredBLERecovery = nil
      }
      let sourceIsCurrent = ownsRemovalSource(context)
      if sourceIsCurrent,
         let request = desiredRequest,
         !request.removedIdentities.contains(context.identity) {
        request.removedIdentities.append(context.identity)
      }
      let activeTarget = radioEraseTargets[radioID]
      let shouldDisconnect = sourceIsCurrent && (
        removalMatchesCurrent(context, policy: .wholeDevice(deleteData: true))
          || desiredRequest?.target.deviceID == pairingID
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
      await clearPersistedConnection(for: deviceID, notifyingRequestID: notifyingRequestID)
      if pairingID != deviceID {
        await clearPersistedConnection(for: pairingID, notifyingRequestID: notifyingRequestID)
      }
      radioCleanup[radioID]?.state = .completed
      guard let terminal, isCurrent(terminal.receipt) else {
        return .superseded
      }
      await onConnectionLost?(terminal.receipt)
      return .removed(terminal.receipt)

    case .cancelled where !isFactoryReset:
      radioCleanup[radioID] = nil
      rustHost?.resetSyncStageAfterCancelledErase(for: radioID)
      if let link = installedLink, link.device.radioID == radioID {
        await link.services.syncCoordinator.resetAfterCancelledErase()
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

  private func takeMatchingDeferredBLERecovery(for target: ActiveRadioEraseTarget) -> DeferredBLERecovery? {
    guard let deferred = deferredBLERecovery else { return nil }
    if let link = installedLink, let generation = target.generation, link.generation != generation {
      return nil
    }
    let matchesTarget = deferred.origin.deviceID == target.deviceID
      || deferred.origin.deviceID == target.pairingID
      || (installedLink.map { target.matches(link: $0) && $0.requestID == deferred.requestID } ?? false)
    guard matchesTarget else { return nil }
    deferredBLERecovery = nil
    return deferred
  }

  private func retireDeadLinkAfterNonRemovalErase(target: ActiveRadioEraseTarget) async {
    let deferred = takeMatchingDeferredBLERecovery(for: target)
    guard let link = installedLink,
          target.generation == nil || link.generation == target.generation,
          target.matches(link: link),
          !link.resource.binding.isActive else { return }

    if link.target.transportType == .bluetooth,
       radioCleanup[target.radioID] == nil,
       let request = desiredRequest,
       request.id == link.requestID,
       owns(request),
       connectionIntent.wantsConnection,
       !(shouldDeferOpportunisticReconnect && request.origin != .pairing) {
      if let deferred,
         deferred.requestID == request.id,
         !powerOffSuppressesReconnect(for: deferred.origin.deviceID) {
        await enterBLERecovery(request, origin: deferred.origin)
        if let reconnectedOrigin = deferred.reconnectedOrigin {
          await handleBLELifecycleEvent(.reconnected(reconnectedOrigin))
        }
        return
      }
      if deferred == nil,
         linkDropReasons.withLock({ $0[link.rustGeneration] }) == .autoReconnecting {
        let liveOrigin = await transport.lifecycleOrigin
        let alreadyReconnected = await transport.isConnected
        guard installedLink === link,
              target.generation == nil || link.generation == target.generation,
              !link.resource.binding.isActive,
              owns(request),
              radioCleanup[target.radioID] == nil,
              connectionIntent.wantsConnection,
              !(shouldDeferOpportunisticReconnect && request.origin != .pairing) else { return }
        if let liveOrigin,
           liveOrigin.deviceID == link.target.deviceID,
           !powerOffSuppressesReconnect(for: liveOrigin.deviceID) {
          await enterBLERecovery(request, origin: liveOrigin)
          if alreadyReconnected {
            await handleBLELifecycleEvent(.reconnected(liveOrigin))
          }
          return
        }
      }
    }

    let request = desiredRequest?.id == link.requestID ? desiredRequest : nil
    let barrier = beginOwnedRetirement(
      previousRequest: request,
      phase: .disconnected,
      closePhysical: true,
      retainMembership: true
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
