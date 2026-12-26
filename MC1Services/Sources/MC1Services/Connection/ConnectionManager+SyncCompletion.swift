import Foundation
internal import MC1FFIBindings

extension ConnectionManager {
  func owns(_ link: ConnectionLink) -> Bool {
    installedLink === link && desiredRequest?.id == link.requestID && connectionIntent.wantsConnection
  }

  func ownsRuntime(_ link: ConnectionLink) -> Bool {
    owns(link) && link.services.isAcceptingRuntimeWork
  }

  func promoteLinkToReady(_ link: ConnectionLink, hasCleanRecipientData: Bool) async {
    guard ownsRuntime(link) else { return }
    if let refreshed = try? await persistenceStore.fetchDevice(radioID: link.device.radioID) {
      guard ownsRuntime(link) else { return }
      setPublishedDevice(refreshed)
    }
    transition(link, to: .ready)
    surfacedAuthFailureDeviceID = nil
    if link.target.transportType == .wifi, wifiHeartbeatTask == nil {
      startWiFiHeartbeat()
    }
    guard !link.didCompleteSync else { return }
    await revalidateExpectedWiFiReboot(link)
    guard ownsRuntime(link) else { return }
    link.didCompleteSync = true
    await onDeviceSynced?(link.snapshot, hasCleanRecipientData)
  }

  func startRuntimePushMonitor(for host: RustRuntimeHost) {
    runtimePushMonitorTask?.cancel()
    let pushEvents = host.pushEvents()
    runtimePushMonitorTask = Task { @MainActor [weak self] in
      for await event in pushEvents {
        guard let self, !Task.isCancelled, self.rustHost === host else { return }
        await self.handleRuntimePushEvent(event, host: host)
      }
    }
  }

  private func handleRuntimePushEvent(_ event: PushEvent, host: RustRuntimeHost) async {
    switch event {
    case let .syncCompleted(rawRadioID, summary):
      guard let radioID = UUID(ffiBytes: rawRadioID) else { return }
      recordChannelSyncOutcome(radioID: radioID, status: summary.channels)
      if let link = installedLink, link.device.radioID == radioID {
        link.pendingCleanRecipientData = summary.contacts == .clean && summary.channels == .clean
      }

    case let .identityImportSucceeded(rawDeviceID, rawRadioID, rawPublicKey):
      guard let current = installedLink,
            let newDeviceID = UUID(ffiBytes: rawDeviceID),
            let newRadioID = UUID(ffiBytes: rawRadioID) else { return }
      await ensureInPlaceIdentitySwitchover(
        host: host,
        rustGeneration: current.rustGeneration,
        newDeviceID: newDeviceID,
        newRadioID: newRadioID,
        newPublicKey: rawPublicKey
      )

    case .identityImportFailed:
      guard installedLink != nil else { return }
      _ = await disconnect(reason: .identityImportFailed)

    case let .connectionStateChanged(.syncing(generation, rawRadioID)):
      guard let link = installedLink,
            link.rustGeneration == generation,
            UUID(ffiBytes: rawRadioID) == link.device.radioID,
            !link.isAwaitingInitialPromotion else { return }
      transition(link, to: .syncing)

    case let .connectionStateChanged(.ready(generation, _, rawRadioID, _)):
      guard let link = installedLink,
            link.rustGeneration == generation,
            UUID(ffiBytes: rawRadioID) == link.device.radioID,
            !link.isAwaitingInitialPromotion else { return }
      let hasClean = link.pendingCleanRecipientData ?? true
      await promoteLinkToReady(link, hasCleanRecipientData: hasClean)
      guard owns(link) else { return }
      recordConnectionSuccess()
      stopReconnectionWatchdog()

    case let .syncExhausted(_, generation):
      guard let link = installedLink,
            link.rustGeneration == generation,
            !link.isAwaitingInitialPromotion else { return }
      onResyncFailed?(link.snapshot)

    case let .connectionStateChanged(.disconnected(generation)):
      guard let generation,
            let link = installedLink,
            link.rustGeneration == generation,
            !link.isAwaitingInitialPromotion,
            connectionTeardownCount == 0,
            !radioEraseBlocksReconnect,
            reconnectionCoordinator.currentCycle == nil,
            !isHandlingWiFiDisconnection,
            linkDropReasons.withLock({ $0[generation] }) == nil else { return }
      if link.target.transportType == .bluetooth, await stateMachine.isAutoReconnecting {
        return
      }
      guard installedLink === link,
            connectionTeardownCount == 0,
            !radioEraseBlocksReconnect else { return }
      let barrier = beginOwnedRetirement(
        previousRequest: desiredRequest,
        phase: .disconnected,
        closePhysical: true,
        retainMembership: true
      )
      await barrier.value
      guard isCurrent(barrier.receipt) else { return }
      await onConnectionLost?(barrier.receipt)
      guard isCurrent(barrier.receipt), !radioEraseBlocksReconnect else { return }
      if link.target.transportType == .bluetooth, connectionIntent.wantsConnection {
        startReconnectionWatchdog()
      }

    case let .radioEraseDeferred(rawRadioID):
      guard let radioID = UUID(ffiBytes: rawRadioID),
            radioEraseTasks[radioID] == nil else { return }
      let pending = await (try? persistenceStore.fetchPendingRadioErases())?
        .first(where: { $0.radioID == radioID })
      guard radioEraseTasks[radioID] == nil else { return }
      if let pending {
        radioCleanup[radioID] = .init(target: pending, state: .failed)
      }

    default:
      break
    }
  }

  func ensureInPlaceIdentitySwitchover(
    host: RustRuntimeHost,
    rustGeneration: UInt64,
    newDeviceID: UUID,
    newRadioID: UUID,
    newPublicKey: Data
  ) async {
    if let existing = inFlightSwitchover,
       existing.rustGeneration == rustGeneration,
       existing.newDeviceID == newDeviceID,
       existing.newRadioID == newRadioID,
       existing.newPublicKey == newPublicKey {
      await existing.task.value
      return
    }
    if let current = installedLink,
       current.rustGeneration == rustGeneration,
       current.device.id == newDeviceID,
       current.device.radioID == newRadioID,
       current.device.publicKey == newPublicKey {
      current.services.settingsService.radioWiFiState.openAdmission()
      if current.target.transportType == .wifi, wifiHeartbeatTask == nil, connectionState == .ready {
        startWiFiHeartbeat()
      }
      return
    }
    inFlightSwitchover?.task.cancel()
    let id = UUID()
    let task = Task { @MainActor [weak self] in
      defer {
        if self?.inFlightSwitchover?.id == id {
          self?.inFlightSwitchover = nil
        }
      }
      guard let self else { return }
      await self.performInPlaceIdentitySwitchover(
        host: host,
        rustGeneration: rustGeneration,
        newDeviceID: newDeviceID,
        newRadioID: newRadioID
      )
    }
    inFlightSwitchover = InFlightSwitchover(
      id: id,
      rustGeneration: rustGeneration,
      newDeviceID: newDeviceID,
      newRadioID: newRadioID,
      newPublicKey: newPublicKey,
      task: task
    )
    await task.value
  }

  private func performInPlaceIdentitySwitchover(
    host: RustRuntimeHost,
    rustGeneration: UInt64,
    newDeviceID: UUID,
    newRadioID: UUID
  ) async {
    guard let current = installedLink,
          current.rustGeneration == rustGeneration,
          owns(current) else { return }

    let resolvedDevice: DeviceDTO? = if let byRadio = try? await persistenceStore.fetchDevice(radioID: newRadioID) {
      byRadio
    } else {
      try? await persistenceStore.fetchDevice(id: newDeviceID)
    }
    guard let newDevice = resolvedDevice,
          installedLink === current,
          owns(current) else { return }

    stopWiFiHeartbeat()
    if newDevice.radioID != current.device.radioID {
      await transferRadioWiFiEvidence(from: current.device.radioID, to: newDevice.radioID)
      guard installedLink === current, owns(current) else { return }
      if membershipBatch?.radioID != newDevice.radioID {
        membershipBatch = nil
      }
    }

    let newServices: ServiceContainer
    do {
      newServices = try await buildServiceContainer(
        host: host,
        request: desiredRequest,
        attempt: nil,
        rustGeneration: rustGeneration,
        device: newDevice
      )
    } catch {
      logger.warning("Failed to build ServiceContainer for identity switchover: \(RustErrorBridge.describeError(error))")
      return
    }

    guard installedLink === current, owns(current) else {
      await newServices.tearDown()
      return
    }

    let replacement = ConnectionLink(
      rustGeneration: rustGeneration,
      requestID: current.requestID,
      target: current.target,
      resource: current.resource,
      services: newServices,
      device: newDevice,
      synthetic: current.synthetic,
      isAwaitingInitialPromotion: false
    )

    // Swap installedLink and connectedDevice in place so connectedDevice is never nil across switchover.
    publishInPlaceSwitchover(replacing: current, with: replacement)
    transition(replacement, to: .syncing)

    current.services.settingsService.radioWiFiState.noteLinkEnded(
      contextID: current.services.settingsService.radioWiFiContextID
    )
    await current.services.tearDown()

    guard installedLink === replacement, owns(replacement) else { return }
    await onConnectionReady?(replacement.snapshot)
  }
}
