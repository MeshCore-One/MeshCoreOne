import Foundation
internal import MC1FFIBindings

extension ConnectionManager {
  func enqueueMetadata<T: Sendable>(
    _ operation: @escaping @MainActor @Sendable (PersistenceStore) async throws -> T
  ) -> Task<T, Error> {
    let predecessor = metadataCommitTask
    let store = persistenceStore
    let work = Task {
      await predecessor?.value
      return try await operation(store)
    }
    metadataCommitTask = Task { _ = await work.result }
    return work
  }

  func openRustConnectionResource(
    _ request: ConnectionRequest,
    attempt: ConnectionAttempt,
    host: RustRuntimeHost,
    bridge: AppleRustEngineBridge,
    preservePhysicalBLE: Bool
  ) async throws -> (resource: ConnectionResource, pushEvents: AsyncStream<PushEvent>) {
    let binding = attempt.binding
    await pushRuntimePreferences(to: host, force: true)
    try requireAttemptOwnership(request, attempt)

    let utcOffsetSeconds = Int32(TimeZone.current.secondsFromGMT())
    switch attempt.target {
    case let .bluetooth(deviceID):
      if pairing.isSessionActive, !pairing.isDeviceConnectable(deviceID) {
        throw ConnectionError.deviceNotFound
      }
      guard shouldAllowConnection(force: request.forceReconnect) else {
        throw BLEError.connectionFailed("Connection blocked by circuit breaker (cooling down)")
      }
      let resource = ConnectionResource(
        binding: binding,
        rustGeneration: 0,
        bridge: bridge,
        wifi: nil,
        ble: transport
      )
      attempt.resource = resource
      publishPending(request, phase: .connecting)
      await wireTransportHandlers()
      try requireAttemptOwnership(request, attempt)
      let pushEvents = host.pushEvents()
      let rustGeneration: UInt64
      do {
        rustGeneration = try await bridge.attachBLE(
          transport: transport,
          deviceID: deviceID,
          sessionBinding: binding,
          preservePhysicalOnFailure: preservePhysicalBLE,
          installLifecycleHandler: false,
          utcOffsetSeconds: utcOffsetSeconds,
          forceFullSync: request.forceFullSync
        )
      } catch let connectError as AppleRustEngineBridge.ConnectError {
        if case .linkDropped(.autoReconnecting) = connectError {
          attempt.preservePhysicalOnDrop = true
        }
        throw Self.mapBridgeConnectError(connectError)
      }
      resource.rustGeneration = rustGeneration
      try requireAttemptOwnership(request, attempt)
      let origin = await transport.lifecycleOrigin
      try requireAttemptOwnership(request, attempt)
      request.physicalOrigin = origin
      publishPending(request, phase: .connected)
      return (resource, pushEvents)

    case let .wifi(hostName, port):
      let socket = makeWiFiTransport()
      let resource = ConnectionResource(
        binding: binding,
        rustGeneration: 0,
        bridge: bridge,
        wifi: socket,
        ble: nil
      )
      attempt.resource = resource
      publishPending(request, phase: .connecting)
      let pushEvents = host.pushEvents()
      let rustGeneration: UInt64
      do {
        rustGeneration = try await bridge.attachWiFi(
          transport: socket,
          transportID: UUID(),
          host: hostName,
          port: port,
          sessionBinding: binding,
          utcOffsetSeconds: utcOffsetSeconds,
          forceFullSync: request.forceFullSync,
          onSocketDisconnected: { [weak self, weak resource, weak socket] error, eventTime in
            binding.revoke()
            Task { @MainActor in
              guard let self, let resource, let socket,
                    self.installedLink?.resource === resource else { return }
              await self.handleWiFiDisconnection(error: error, remoteLossAt: eventTime, source: socket)
            }
          }
        )
      } catch let connectError as AppleRustEngineBridge.ConnectError {
        throw Self.mapBridgeConnectError(connectError)
      }
      resource.rustGeneration = rustGeneration
      try requireAttemptOwnership(request, attempt)
      publishPending(request, phase: .connected)
      return (resource, pushEvents)

    case .simulator, .disconnected:
      preconditionFailure("Simulator and disconnected targets do not open physical resources")
    }
  }

  func driveRustAttemptEstablishment(
    _ request: ConnectionRequest,
    attempt: ConnectionAttempt,
    resource: ConnectionResource,
    host: RustRuntimeHost,
    pushEvents: AsyncStream<PushEvent>,
    synthetic: Bool
  ) async throws -> ConnectionResult {
    let rustGeneration = resource.rustGeneration
    var iterator = pushEvents.makeAsyncIterator()
    var resolvedRadioID: UUID?
    var didObserveReady = false
    var lastSyncResult: SyncResult?

    while resolvedRadioID == nil {
      guard let event = await iterator.next() else {
        try Task.checkCancellation()
        throw errorForDisconnectedGeneration(
          rustGeneration,
          attempt: attempt,
          fallback: ConnectionError.notConnected
        )
      }
      try requireAttemptOwnership(request, attempt)
      switch event {
      case let .connectionStateChanged(.syncing(generation, rawRadioID))
        where generation == rustGeneration:
        resolvedRadioID = UUID(ffiBytes: rawRadioID)

      case let .connectionStateChanged(.ready(generation, _, rawRadioID, _))
        where generation == rustGeneration:
        resolvedRadioID = UUID(ffiBytes: rawRadioID)
        didObserveReady = true

      case let .syncCompleted(rawRadioID, summary):
        lastSyncResult = summary
        if let syncRadioID = UUID(ffiBytes: rawRadioID) {
          recordChannelSyncOutcome(radioID: syncRadioID, status: summary.channels)
        }

      case let .connectionStateChanged(.disconnected(generation))
        where generation == nil || generation == rustGeneration:
        throw errorForDisconnectedGeneration(
          rustGeneration,
          attempt: attempt,
          fallback: ConnectionError.initializationFailed("Failed to initialize radio session")
        )

      default:
        continue
      }
    }

    guard let radioID = resolvedRadioID,
          let device = try await persistenceStore.fetchDevice(radioID: radioID) else {
      throw ConnectionError.initializationFailed("Device record missing after handshake")
    }
    attempt.identity = ConnectionDeviceIdentity(device)
    try requireAttemptOwnership(request, attempt)

    if !synthetic {
      if attempt.target.transportType == .bluetooth {
        guard let bluetoothID = attempt.target.deviceID else { throw CancellationError() }
        await recordBondVerification(deviceID: bluetoothID, binding: attempt.binding)
        try requireAttemptOwnership(request, attempt)
        await configureBLEPacing(model: device.manufacturerName, binding: attempt.binding)
      } else {
        detectAndStorePlatform(model: device.manufacturerName, transportType: .wifi)
      }
      try requireAttemptOwnership(request, attempt)
    }

    let container = try await buildServiceContainer(
      host: host,
      request: request,
      attempt: attempt,
      rustGeneration: rustGeneration,
      device: device
    )
    try requireAttemptOwnership(request, attempt)

    #if DEBUG
      try await testConnectionSelectionHandler?(request.id)
      try requireAttemptOwnership(request, attempt)
    #endif

    if membershipBatch?.radioID != device.radioID {
      membershipBatch = nil
    }

    let link = ConnectionLink(
      rustGeneration: rustGeneration,
      requestID: request.id,
      target: attempt.target,
      resource: resource,
      services: container,
      device: device,
      synthetic: synthetic,
      isAwaitingInitialPromotion: true
    )
    defer {
      link.isAwaitingInitialPromotion = false
    }

    persistConnection(deviceID: link.device.id, radioID: link.device.radioID, deviceName: link.device.nodeName)
    try publish(link, repeatRanges: [])
    attempt.publishedLink = link
    request.committedGeneration = link.generation
    request.forceFullSync = false
    connectionIntent = .wantsConnection()
    attempt.resource = nil
    attempt.preparedServices = nil

    await onConnectionReady?(link.snapshot)
    guard owns(request), installedLink === link else {
      return resultForRetiredLink(request)
    }

    var syncDeferredInBackground = false
    while !didObserveReady, !syncDeferredInBackground {
      guard let event = await iterator.next() else {
        try Task.checkCancellation()
        guard owns(request), installedLink === link else {
          return resultForRetiredLink(request)
        }
        throw errorForDisconnectedGeneration(
          rustGeneration,
          attempt: attempt,
          fallback: ConnectionError.notConnected
        )
      }
      guard owns(request), installedLink === link else {
        return resultForRetiredLink(request)
      }

      switch event {
      case let .syncCompleted(rawRadioID, summary)
        where UUID(ffiBytes: rawRadioID) == link.device.radioID:
        lastSyncResult = summary
        recordChannelSyncOutcome(radioID: link.device.radioID, status: summary.channels)
        if summary.contacts != .clean {
          syncDeferredInBackground = true
        }

      case let .connectionStateChanged(.ready(generation, _, _, _))
        where generation == rustGeneration:
        didObserveReady = true

      case let .syncExhausted(_, generation)
        where generation == rustGeneration:
        onResyncFailed?(link.snapshot)
        syncDeferredInBackground = true

      case let .connectionStateChanged(.disconnected(generation))
        where generation == nil || generation == rustGeneration:
        guard owns(request), installedLink === link else {
          return resultForRetiredLink(request)
        }
        throw errorForDisconnectedGeneration(
          rustGeneration,
          attempt: attempt,
          fallback: ConnectionError.notConnected
        )

      default:
        continue
      }
    }

    if didObserveReady {
      let hasCleanRecipientData = lastSyncResult.map {
        $0.contacts == .clean && $0.channels == .clean
      } ?? true
      await promoteLinkToReady(link, hasCleanRecipientData: hasCleanRecipientData)
    }

    #if DEBUG
      await testPostSetupResultHandler?(link.generation)
    #endif
    guard owns(link) else {
      return resultForRetiredLink(request)
    }
    recordConnectionSuccess()
    stopReconnectionWatchdog()
    return .operational(link.snapshot)
  }

  func buildServiceContainer(
    host: RustRuntimeHost,
    request: ConnectionRequest?,
    attempt: ConnectionAttempt?,
    rustGeneration: UInt64,
    device: DeviceDTO
  ) async throws -> ServiceContainer {
    let wifiState = radioWiFiState(for: device.radioID)
    wifiState.openAdmission()
    let cliCorrelationScope = (request ?? desiredRequest)?.radioCLICorrelationScope
    let container = ServiceContainer(
      host: host,
      dataStore: persistenceStore,
      radioID: device.radioID,
      connectionGeneration: rustGeneration,
      radioWiFiState: wifiState,
      radioCLICorrelationScope: cliCorrelationScope,
      notificationService: notificationServiceForTesting()
    )
    if let attempt {
      attempt.preparedServices = container
      if let request {
        try requireAttemptOwnership(request, attempt)
      }
    }
    await container.startEventMonitoring(radioID: device.radioID)
    if let request, let attempt {
      try requireAttemptOwnership(request, attempt)
    }
    return container
  }

  func recordChannelSyncOutcome(radioID: UUID, status: MC1FFIBindings.SyncPhaseStatus) {
    let now = Date()
    switch status {
    case .clean:
      lastAttemptedChannelSync = (radioID: radioID, attemptedAt: now)
      lastCleanChannelSync = (radioID: radioID, completedAt: now)
    case .failed:
      lastAttemptedChannelSync = (radioID: radioID, attemptedAt: now)
    case .skipped:
      break
    }
  }

  static func mapBridgeConnectError(_ error: AppleRustEngineBridge.ConnectError) -> any Error {
    switch error {
    case .bondLost, .linkDropped(.bondLost):
      BLEError.authenticationFailed
    case .peerRemoved, .linkDropped(.peerRemoved):
      ConnectionError.deviceNotFound
    case .linkDropped, .closed:
      ConnectionError.notConnected
    case let .runtimeFailed(detail):
      ConnectionError.initializationFailed(detail)
    }
  }

  private func errorForDisconnectedGeneration(
    _ generation: UInt64,
    attempt: ConnectionAttempt,
    fallback: any Error
  ) -> any Error {
    guard let reason = consumedDropReason(for: generation) else {
      return fallback
    }
    switch reason {
    case .bondLost:
      return BLEError.authenticationFailed
    case .peerRemoved:
      return ConnectionError.deviceNotFound
    case .autoReconnecting:
      attempt.preservePhysicalOnDrop = true
      return ConnectionError.notConnected
    case .connectionLost:
      return ConnectionError.notConnected
    }
  }
}
