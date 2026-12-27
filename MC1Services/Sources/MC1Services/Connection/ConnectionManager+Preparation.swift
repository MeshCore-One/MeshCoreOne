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
  ) async throws -> ConnectionResource {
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
      return resource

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
      return resource

    case .simulator, .disconnected:
      preconditionFailure("Simulator and disconnected targets do not open physical resources")
    }
  }

  func driveRustAttemptEstablishment(
    _ request: ConnectionRequest,
    attempt: ConnectionAttempt,
    resource: ConnectionResource,
    host: RustRuntimeHost,
    synthetic: Bool
  ) async throws -> ConnectionResult {
    let rustGeneration = resource.rustGeneration
    let pending = registerPendingEstablishment(for: rustGeneration)
    defer {
      if pendingEstablishment === pending {
        pendingEstablishment = nil
      }
    }

    while pending.resolvedRadioID == nil {
      if pending.didObserveDisconnected {
        throw errorForDisconnectedGeneration(
          rustGeneration,
          attempt: attempt,
          fallback: ConnectionError.initializationFailed("Failed to initialize radio session")
        )
      }
      if pending.didStreamEnd {
        try Task.checkCancellation()
        throw errorForDisconnectedGeneration(
          rustGeneration,
          attempt: attempt,
          fallback: ConnectionError.notConnected
        )
      }
      try await pending.waitForSignal()
      try requireAttemptOwnership(request, attempt)
    }

    guard let radioID = pending.resolvedRadioID,
          let device = try await persistenceStore.fetchDevice(radioID: radioID) else {
      throw ConnectionError.initializationFailed("Device record missing after handshake")
    }
    attempt.identity = ConnectionDeviceIdentity(device)
    try requireAttemptOwnership(request, attempt)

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
      synthetic: synthetic
    )
    if let summary = pending.lastSyncSummary, summary.radioID == device.radioID {
      link.pendingCleanRecipientData = summary.summary.contacts == .clean && summary.summary.channels == .clean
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

    while !pending.didObserveReady, !pending.syncDeferredInBackground, !pending.didObserveSyncExhausted {
      if pending.didObserveDisconnected {
        guard owns(request), installedLink === link else {
          return resultForRetiredLink(request)
        }
        throw errorForDisconnectedGeneration(
          rustGeneration,
          attempt: attempt,
          fallback: ConnectionError.notConnected
        )
      }
      if pending.didStreamEnd {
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
      try await pending.waitForSignal()
      guard owns(request), installedLink === link else {
        return resultForRetiredLink(request)
      }
    }

    if pending.didObserveDisconnected {
      guard owns(request), installedLink === link else {
        return resultForRetiredLink(request)
      }
      throw errorForDisconnectedGeneration(
        rustGeneration,
        attempt: attempt,
        fallback: ConnectionError.notConnected
      )
    }

    let didObserveReady = pending.didObserveReady
    let didObserveSyncExhausted = pending.didObserveSyncExhausted
    let hasCleanRecipientData = link.pendingCleanRecipientData
      ?? pending.lastSyncSummary.flatMap {
        $0.radioID == link.device.radioID ? ($0.summary.contacts == .clean && $0.summary.channels == .clean) : nil
      }
      ?? true
    if pendingEstablishment === pending {
      pendingEstablishment = nil
    }

    if didObserveSyncExhausted {
      onResyncFailed?(link.snapshot)
    }
    if didObserveReady {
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
    #if DEBUG
      let notificationService = testNotificationSystemOperations.map {
        NotificationService(notificationDefaults: .standard, systemOperations: $0)
      }
    #else
      let notificationService: NotificationService? = nil
    #endif
    let container = ServiceContainer(
      host: host,
      dataStore: persistenceStore,
      radioID: device.radioID,
      connectionGeneration: rustGeneration,
      notificationService: notificationService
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
