import Foundation

public extension ConnectionManager {
  @discardableResult
  func connect(to deviceID: UUID, forceFullSync: Bool = false, forceReconnect: Bool = false) async throws -> ConnectionResult {
    try Task.checkCancellation()
    return try await requestConnection(
      targets: [.bluetooth(deviceID)], origin: .explicit, forceFullSync: forceFullSync, forceReconnect: forceReconnect
    )
  }

  @discardableResult
  func connectViaBluetooth(peripheralID: UUID, forceFullSync: Bool = false) async throws -> ConnectionResult {
    try await connect(to: peripheralID, forceFullSync: forceFullSync, forceReconnect: true)
  }

  @discardableResult
  func connectViaWiFi(host: String, port: UInt16, forceFullSync: Bool = false) async throws -> ConnectionResult {
    let normalized = host.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !normalized.isEmpty else { throw WiFiTransportError.invalidHost }
    return try await requestConnection(
      targets: [.wifi(host: normalized, port: port)], origin: .explicit,
      forceFullSync: forceFullSync, forceReconnect: true
    )
  }

  @discardableResult
  func simulatorConnect() async throws -> ConnectionResult {
    try await requestConnection(targets: [.simulator], origin: .simulator, forceFullSync: false, forceReconnect: false)
  }

  internal func reconnectLastUsedTransport(device: DeviceDTO?, lastDeviceID: UUID) async {
    let bluetooth = device?.bluetoothPeripheralID.map { ConnectionRequest.Target.bluetooth($0) }
    let wifi: ConnectionRequest.Target? = if case let .wifi(host, port, _) = device?.wifiConnectionMethod { .wifi(host: host, port: port) } else { nil }
    let targets: [ConnectionRequest.Target] = if case .wifi = device?.lastUsedConnectionMethod {
      [wifi, bluetooth].compactMap(\.self)
    } else {
      [bluetooth ?? .bluetooth(lastDeviceID), wifi].compactMap(\.self)
    }
    do {
      _ = try await requestConnection(targets: targets, origin: .launch, forceFullSync: false, forceReconnect: false)
    } catch let failure as ConnectionRequestFailure {
      guard isCurrent(failure) else { return }
      if case BLEError.authenticationFailed = failure.underlying {
        surfaceAuthenticationFailure(deviceID: bluetooth?.deviceID ?? lastDeviceID)
      }
      if targets.contains(where: { $0.transportType == .bluetooth }) { startReconnectionWatchdog() }
    } catch {
      logger.warning("Launch reconnect failed: \(RustErrorBridge.describeError(error))")
    }
  }

  @discardableResult
  func powerOffCurrentLink() async throws -> ConnectionLossReceipt {
    guard let link = installedLink else {
      throw SettingsServiceError.notConnected
    }
    let linkGeneration = link.generation
    let originalServices = link.services
    let previousIntent = connectionIntent
    connectionIntent = .userDisconnected
    stopReconnectionWatchdog()
    cancelWiFiReconnection()
    do {
      try await link.services.settingsService.powerOff()
    } catch {
      guard installedLink?.generation == linkGeneration, services === originalServices else {
        throw CancellationError()
      }
      if Self.isLinkDropPowerOffError(error) {
        return await disconnect(reason: .powerOff)
      }
      connectionIntent = previousIntent
      if connectionIntent.wantsConnection, connectionState == .disconnected {
        startReconnectionWatchdog()
      }
      throw error
    }
    guard installedLink?.generation == linkGeneration, services === originalServices else {
      throw CancellationError()
    }
    return await disconnect(reason: .powerOff)
  }

  private static func isLinkDropPowerOffError(_ error: any Error) -> Bool {
    switch error {
    case SettingsServiceError.notConnected,
         SettingsServiceError.sessionError(.notConnected):
      true
    default:
      false
    }
  }

  @discardableResult
  func disconnect(reason: DisconnectReason = .userInitiated) async -> ConnectionLossReceipt {
    let operation = beginDisconnect(reason: reason)
    let metadata = metadataCommitTask
    await operation.barrier.value
    await metadata?.value
    if isCurrent(operation.receipt) { await onConnectionLost?(operation.receipt) }
    return operation.receipt
  }

  internal func beginDisconnect(reason: DisconnectReason) -> (barrier: ConnectionRetirement, receipt: ConnectionLossReceipt) {
    let previous = desiredRequest
    switch reason {
    case .userInitiated, .statusMenuDisconnectTap, .forgetDevice, .deviceRemovedFromSettings, .factoryReset, .switchingDevice, .powerOff:
      connectionIntent = .userDisconnected
      surfacedAuthFailureDeviceID = nil
    case .identityImportFailed:
      connectionIntent = .none
      surfacedAuthFailureDeviceID = nil
    case .resyncFailed, .wifiAddressChange, .wifiReconnectPrep, .bluetoothConnectPrep, .pairingFailed:
      break
    }
    let target = connectionIntent.wantsConnection ? previous?.target ?? .disconnected : .disconnected
    let terminal = ConnectionRequest(
      targets: [target], origin: .explicit, forceFullSync: false, forceReconnect: false,
      continuing: connectionIntent.wantsConnection ? previous : nil
    )
    desiredRequest = terminal
    logLifecycle("disconnectAdmitted", context: lifecycleContext(request: terminal, attempt: nil, link: nil), reason: reason.rawValue)
    previous?.worker?.cancel()
    previous?.revokeAttempt()
    clearBLERecovery()
    cancelWiFiReconnection()
    stopReconnectionWatchdog()
    persistIntent()
    let barrier = beginOwnedRetirement(
      previousRequest: previous, phase: .disconnected, closePhysical: true, retainMembership: false, closeUnboundPhysical: true
    )
    return (barrier, barrier.receipt)
  }

  internal func establishSimulator(_ request: ConnectionRequest) async throws -> ConnectionResult {
    guard let host = rustHost, let bridge = engineBridge else {
      throw ConnectionError.notConnected
    }
    let attempt = ConnectionAttempt(target: .simulator)
    installAttempt(attempt, on: request, ownedByAdmissionWorker: true)
    do {
      if case .disconnected = host.connectionPhase {} else {
        await bridge.disconnectRequested(closePhysical: true)
      }
      await simulatorMode.connect()
      try requireAttemptOwnership(request, attempt)
      // Seed demo backup before attaching SimulatorMockTransport so commitStagedBackup runs while disconnected.
      try await simulatorMode.seedRuntime(host)
      try requireAttemptOwnership(request, attempt)
      await pushRuntimePreferences(to: host, force: true)
      try requireAttemptOwnership(request, attempt)

      let resource = ConnectionResource(
        rustGeneration: 0,
        bridge: bridge,
        wifi: nil,
        ble: nil
      )
      attempt.resource = resource
      publishPending(request, phase: .connecting)

      let physical = SimulatorMockTransport(respondsToCommands: true)
      let rustGeneration: UInt64
      do {
        rustGeneration = try await bridge.attachLink(
          physical,
          transportID: MockDataProvider.simulatorDeviceID,
          endpoint: .bluetooth(
            peripheralUUID: MockDataProvider.simulatorDeviceID,
            displayName: MockDataProvider.simulatorDevice.nodeName
          ),
          utcOffsetSeconds: Int32(TimeZone.current.secondsFromGMT()),
          forceFullSync: false
        )
      } catch let connectError as AppleRustEngineBridge.ConnectError {
        throw Self.mapBridgeConnectError(connectError)
      }
      resource.rustGeneration = rustGeneration
      try requireAttemptOwnership(request, attempt)
      publishPending(request, phase: .connected)
      return try await driveRustAttemptEstablishment(
        request,
        attempt: attempt,
        resource: resource,
        host: host,
        synthetic: true
      )
    } catch {
      await retireFailedAttempt(request, attempt: attempt, closePhysical: true)
      throw error
    }
  }
}
