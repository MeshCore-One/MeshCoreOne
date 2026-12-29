import Foundation
internal import MC1FFIBindings

extension ConnectionManager {
  struct EarlyGenerationSignals {
    var radioID: UUID?
    var didObserveReady = false
    var didObserveDisconnected = false
    var didObserveSyncExhausted = false
    var lastSyncSummary: (radioID: UUID, summary: SyncResult)?
  }

  @MainActor
  final class GenerationSignalWaiter {
    private var hasUnreadSignal = false
    private var waiter: (id: UUID, continuation: CheckedContinuation<Void, Never>)?

    func signal() {
      hasUnreadSignal = true
      if let active = waiter {
        waiter = nil
        active.continuation.resume()
      }
    }

    func wait() async throws {
      try Task.checkCancellation()
      if hasUnreadSignal {
        hasUnreadSignal = false
        return
      }
      let id = UUID()
      await withTaskCancellationHandler {
        await withCheckedContinuation { continuation in
          if Task.isCancelled || self.hasUnreadSignal {
            self.hasUnreadSignal = false
            continuation.resume()
            return
          }
          self.waiter = (id, continuation)
        }
      } onCancel: {
        Task { @MainActor [weak self] in
          self?.resumeWaiter(matching: id)
        }
      }
      hasUnreadSignal = false
      try Task.checkCancellation()
    }

    private func resumeWaiter(matching id: UUID) {
      guard let active = waiter, active.id == id else { return }
      waiter = nil
      active.continuation.resume()
    }
  }

  @MainActor
  final class PendingEstablishment {
    enum HandshakeOutcome {
      case resolved(UUID)
      case disconnected
      case streamEnded
      case awaiting
    }

    enum PostPublishOutcome {
      case disconnected
      case streamEnded
      case settled(didObserveReady: Bool, didObserveSyncExhausted: Bool)
      case awaiting
    }

    let rustGeneration: UInt64
    var resolvedRadioID: UUID?
    var didObserveReady = false
    var didObserveDisconnected = false
    var didObserveSyncExhausted = false
    var syncDeferredInBackground = false
    var lastSyncSummary: (radioID: UUID, summary: SyncResult)?
    var didStreamEnd = false
    private let signalWaiter = GenerationSignalWaiter()

    var handshakeOutcome: HandshakeOutcome {
      if let resolvedRadioID { return .resolved(resolvedRadioID) }
      if didObserveDisconnected { return .disconnected }
      if didStreamEnd { return .streamEnded }
      return .awaiting
    }

    var postPublishOutcome: PostPublishOutcome {
      if didObserveDisconnected { return .disconnected }
      if didObserveReady || didObserveSyncExhausted || syncDeferredInBackground {
        return .settled(
          didObserveReady: didObserveReady,
          didObserveSyncExhausted: didObserveSyncExhausted
        )
      }
      if didStreamEnd { return .streamEnded }
      return .awaiting
    }

    init(rustGeneration: UInt64) {
      self.rustGeneration = rustGeneration
    }

    func signal() {
      signalWaiter.signal()
    }

    func noteStreamEnded() {
      didStreamEnd = true
      signal()
    }

    func waitForSignal() async throws {
      try await signalWaiter.wait()
    }
  }

  @MainActor
  final class PendingIdentityImport {
    let rustGeneration: UInt64
    var committedIdentity: (deviceID: UUID, radioID: UUID, publicKey: Data)?
    var failureError: (any Error)?
    var didSettle = false
    private let signalWaiter = GenerationSignalWaiter()

    init(rustGeneration: UInt64) {
      self.rustGeneration = rustGeneration
    }

    func fail(_ error: any Error) {
      if failureError == nil {
        failureError = error
      }
      signal()
    }

    func markSettled() {
      didSettle = true
      signal()
    }

    func signal() {
      signalWaiter.signal()
    }

    func waitForSignal() async throws {
      try await signalWaiter.wait()
    }
  }

  func registerPendingEstablishment(for rustGeneration: UInt64) -> PendingEstablishment {
    let pending = PendingEstablishment(rustGeneration: rustGeneration)
    earlyGenerationSignals = earlyGenerationSignals.filter { $0.key >= rustGeneration }
    if let early = earlyGenerationSignals.removeValue(forKey: rustGeneration) {
      pending.resolvedRadioID = early.radioID
      pending.didObserveReady = early.didObserveReady
      pending.didObserveDisconnected = early.didObserveDisconnected
      pending.didObserveSyncExhausted = early.didObserveSyncExhausted
      if let summary = early.lastSyncSummary,
         early.radioID == nil || early.radioID == summary.radioID {
        pending.lastSyncSummary = summary
        if let radioID = early.radioID, summary.radioID == radioID, summary.summary.contacts != .clean {
          pending.syncDeferredInBackground = true
        }
      }
    }
    pendingEstablishment = pending
    return pending
  }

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
    guard !link.didCompleteSync else { return }
    link.didCompleteSync = true
    await onDeviceSynced?(link.snapshot, hasCleanRecipientData)
  }

  func startRuntimePushMonitor(for host: RustRuntimeHost) {
    runtimePushMonitorTask?.cancel()
    let pushEvents = host.pushEvents()
    runtimePushMonitorTask = Task { @MainActor [weak self] in
      defer {
        if let self, self.rustHost === host {
          self.pendingEstablishment?.noteStreamEnded()
          self.pendingIdentityImport?.fail(ConnectionError.notConnected)
        }
      }
      for await event in pushEvents {
        guard let self, !Task.isCancelled, self.rustHost === host else { return }
        await self.handleRuntimePushEvent(event, host: host)
      }
    }
  }

  private func handleRuntimePushEvent(_ event: PushEvent, host: RustRuntimeHost) async {
    switch event {
    case let .syncCompleted(rawRadioID, summary):
      handleSyncCompletedPush(rawRadioID: rawRadioID, summary: summary)

    case let .identityImportSucceeded(rawDeviceID, rawRadioID, rawPublicKey):
      await handleIdentityImportSucceededPush(
        host: host,
        rawDeviceID: rawDeviceID,
        rawRadioID: rawRadioID,
        rawPublicKey: rawPublicKey
      )

    case let .identityImportFailed(failure):
      let pendingImport = pendingIdentityImport
      if installedLink != nil {
        _ = await disconnect(reason: .identityImportFailed)
      }
      pendingImport?.fail(Self.mapIdentityReceiptFailure(failure))

    case let .connectionStateChanged(.syncing(generation, rawRadioID)):
      handleSyncingPush(generation: generation, rawRadioID: rawRadioID)

    case let .connectionStateChanged(.ready(generation, _, rawRadioID, _)):
      await handleReadyPush(generation: generation, rawRadioID: rawRadioID)

    case let .syncExhausted(_, generation):
      handleSyncExhaustedPush(generation: generation)

    case let .connectionStateChanged(.disconnected(generation)):
      await handleDisconnectedPush(generation: generation)

    case let .radioEraseDeferred(rawRadioID):
      guard let radioID = UUID(ffiBytes: rawRadioID),
            radioEraseTasks[radioID] == nil,
            radioEraseTargets[radioID] == nil else { return }
      let pending = await (try? persistenceStore.fetchPendingRadioErases())?
        .first(where: { $0.radioID == radioID })
      guard radioEraseTasks[radioID] == nil, radioEraseTargets[radioID] == nil else { return }
      if let pending {
        radioCleanup[radioID] = .init(target: pending, state: .failed)
      }

    default:
      break
    }
  }

  func handleSyncCompletedPush(rawRadioID: Data, summary: SyncResult) {
    guard let radioID = UUID(ffiBytes: rawRadioID) else { return }
    let isClean = summary.contacts == .clean && summary.channels == .clean
    if let link = installedLink, link.device.radioID == radioID {
      link.pendingCleanRecipientData = isClean
    }
    if let pending = pendingEstablishment {
      let expectedRadioID = installedLink?.device.radioID ?? pending.resolvedRadioID
      if expectedRadioID == nil || expectedRadioID == radioID {
        pending.lastSyncSummary = (radioID, summary)
        if expectedRadioID == radioID, summary.contacts != .clean {
          pending.syncDeferredInBackground = true
          pending.signal()
        }
      }
    } else if installedLink == nil,
              let latestGeneration = earlyGenerationSignals
                .filter({ !$0.value.didObserveDisconnected })
                .keys
                .max() {
      var signal = earlyGenerationSignals[latestGeneration, default: EarlyGenerationSignals()]
      if signal.radioID == nil || signal.radioID == radioID {
        signal.lastSyncSummary = (radioID, summary)
        earlyGenerationSignals[latestGeneration] = signal
      }
    }
    if let pendingImport = pendingIdentityImport,
       pendingImport.committedIdentity != nil,
       summary.contacts != .clean {
      pendingImport.markSettled()
    }
  }

  private func handleIdentityImportSucceededPush(
    host: RustRuntimeHost,
    rawDeviceID: Data,
    rawRadioID: Data,
    rawPublicKey: Data
  ) async {
    guard let newDeviceID = UUID(ffiBytes: rawDeviceID),
          let newRadioID = UUID(ffiBytes: rawRadioID) else {
      pendingIdentityImport?.fail(ConnectionError.notConnected)
      return
    }
    if let pendingImport = pendingIdentityImport,
       installedLink?.rustGeneration == pendingImport.rustGeneration {
      pendingImport.committedIdentity = (deviceID: newDeviceID, radioID: newRadioID, publicKey: rawPublicKey)
    }
    guard let current = installedLink else { return }
    await ensureInPlaceIdentitySwitchover(
      host: host,
      rustGeneration: current.rustGeneration,
      newDeviceID: newDeviceID,
      newRadioID: newRadioID,
      newPublicKey: rawPublicKey
    )
  }

  func handleSyncingPush(generation: UInt64, rawRadioID: Data) {
    let radioID = UUID(ffiBytes: rawRadioID)
    if let pending = pendingEstablishment, pending.rustGeneration == generation {
      if let radioID {
        pending.resolvedRadioID = radioID
        if let summary = pending.lastSyncSummary {
          if summary.radioID == radioID {
            if summary.summary.contacts != .clean {
              pending.syncDeferredInBackground = true
            }
          } else {
            pending.lastSyncSummary = nil
          }
        }
      }
      pending.signal()
      return
    }
    if let link = installedLink,
       link.rustGeneration == generation,
       radioID == link.device.radioID {
      transition(link, to: .syncing)
      return
    }
    if installedLink == nil {
      var signal = earlyGenerationSignals[generation, default: EarlyGenerationSignals()]
      signal.radioID = radioID
      if let summary = signal.lastSyncSummary, let radioID, summary.radioID != radioID {
        signal.lastSyncSummary = nil
      }
      earlyGenerationSignals[generation] = signal
    }
  }

  private func handleReadyPush(generation: UInt64, rawRadioID: Data) async {
    let radioID = UUID(ffiBytes: rawRadioID)
    if let pending = pendingEstablishment, pending.rustGeneration == generation {
      if let radioID {
        pending.resolvedRadioID = radioID
      }
      pending.didObserveReady = true
      pending.signal()
      return
    }
    if let link = installedLink,
       link.rustGeneration == generation,
       radioID == link.device.radioID {
      let hasClean = link.pendingCleanRecipientData ?? true
      await promoteLinkToReady(link, hasCleanRecipientData: hasClean)
      if let pendingImport = pendingIdentityImport,
         pendingImport.rustGeneration == generation,
         pendingImport.committedIdentity != nil {
        pendingImport.markSettled()
      }
      guard owns(link) else { return }
      consecutiveRebuildFailures = 0
      stopReconnectionWatchdog()
      return
    }
    if installedLink == nil {
      var signal = earlyGenerationSignals[generation, default: EarlyGenerationSignals()]
      signal.radioID = radioID ?? signal.radioID
      signal.didObserveReady = true
      earlyGenerationSignals[generation] = signal
    }
  }

  private func handleSyncExhaustedPush(generation: UInt64) {
    if let pending = pendingEstablishment, pending.rustGeneration == generation {
      pending.didObserveSyncExhausted = true
      pending.signal()
      return
    }
    if let pendingImport = pendingIdentityImport,
       pendingImport.rustGeneration == generation,
       pendingImport.committedIdentity != nil {
      pendingImport.markSettled()
    }
    if let link = installedLink, link.rustGeneration == generation {
      onResyncFailed?(link.snapshot)
      return
    }
    if installedLink == nil {
      earlyGenerationSignals[generation, default: EarlyGenerationSignals()].didObserveSyncExhausted = true
    }
  }

  func handleDisconnectedPush(generation: UInt64?) async {
    if let pendingImport = pendingIdentityImport,
       generation == nil || generation == pendingImport.rustGeneration {
      pendingImport.fail(ConnectionError.notConnected)
    }
    if let pending = pendingEstablishment,
       generation == nil || generation == pending.rustGeneration {
      pending.didObserveDisconnected = true
      pending.signal()
      return
    }
    if let generation, installedLink == nil {
      earlyGenerationSignals[generation, default: EarlyGenerationSignals()].didObserveDisconnected = true
      return
    }
    guard let generation,
          let link = installedLink,
          link.rustGeneration == generation,
          connectionTeardownCount == 0,
          !radioEraseBlocksReconnect,
          activeBLERecovery == nil,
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
      closePhysical: true
    )
    await barrier.value
    guard isCurrent(barrier.receipt) else { return }
    await onConnectionLost?(barrier.receipt)
    guard isCurrent(barrier.receipt), !radioEraseBlocksReconnect else { return }
    if link.target.transportType == .bluetooth, connectionIntent.wantsConnection {
      startReconnectionWatchdog()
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
      synthetic: current.synthetic
    )

    // Swap installedLink and connectedDevice in place so connectedDevice is never nil across switchover.
    publishInPlaceSwitchover(replacing: current, with: replacement)
    transition(replacement, to: .syncing)

    await current.services.tearDown()

    guard installedLink === replacement, owns(replacement) else { return }
    await onConnectionReady?(replacement.snapshot)
  }
}
