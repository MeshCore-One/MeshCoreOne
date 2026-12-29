import Foundation

// MARK: - Pairing

public extension ConnectionManager {
  /// The request `pairNewDevice()` has already admitted. Nil during the picker,
  /// so cancelling discovery does not drop a radio that is already connected.
  var admittedPairingRequestID: UUID? {
    guard isPairingInProgress, let request = desiredRequest, request.origin == .pairing else { return nil }
    return request.id
  }

  /// Pairs through the platform picker, then joins the admitted connection request.
  @discardableResult
  func pairNewDevice() async throws -> ConnectionResult {
    guard !isPairingInProgress else { throw DevicePairingError.alreadyInProgress }
    let operationID = UUID()
    let observedRequestID = desiredRequest?.id
    pairingOperationID = operationID
    isPairingInProgress = true
    defer {
      if pairingOperationID == operationID { isPairingInProgress = false; pairingOperationID = nil }
    }
    await stopBLEScanning()
    try await pairing.activate()
    try Task.checkCancellation()
    guard desiredRequest?.id == observedRequestID else { return .superseded }
    let deviceID = try await pairing.discoverDevice()
    guard desiredRequest?.id == observedRequestID, pairingOperationID == operationID else { return .superseded }
    var handoffRequestID: UUID?
    do {
      try Task.checkCancellation()
      guard desiredRequest?.id == observedRequestID else { return .superseded }
      let result = try await requestConnection(
        targets: [.bluetooth(deviceID)], origin: .pairing, forceReconnect: true
      )
      switch result {
      case .operational, .superseded:
        return result
      case let .handoff(requestID):
        handoffRequestID = requestID
        return try await settleOwnedPairingHandoff(requestID: requestID, deviceID: deviceID)
      case .cancelled:
        if let request = desiredRequest, request.target == .bluetooth(deviceID), installedLink == nil {
          await cleanupPartialPairing(deviceID: deviceID, requestID: request.id)
        }
        return .cancelled
      }
    } catch let failure as ConnectionRequestFailure {
      guard isCurrent(failure) else { return .superseded }
      throw ConnectionRequestFailure(
        requestID: failure.requestID,
        underlying: PairingError.connectionFailed(deviceID: deviceID, underlying: failure.underlying)
      )
    } catch is CancellationError {
      await cleanupPartialPairing(deviceID: deviceID, requestID: handoffRequestID ?? observedRequestID)
      return .cancelled
    }
  }

  private func settleOwnedPairingHandoff(requestID: UUID, deviceID: UUID) async throws -> ConnectionResult {
    let states = subscribeToConnectionState()
    if let settled = try evaluateOwnedPairingHandoff(requestID: requestID) {
      return settled
    }
    for await _ in states {
      if let settled = try evaluateOwnedPairingHandoff(requestID: requestID) {
        return settled
      }
    }
    try Task.checkCancellation()
    if let settled = try evaluateOwnedPairingHandoff(requestID: requestID) {
      return settled
    }
    throw ConnectionRequestFailure(
      requestID: requestID,
      underlying: BLEError.connectionFailed("Bluetooth recovery did not complete for \(deviceID.uuidString.prefix(8))")
    )
  }

  private func evaluateOwnedPairingHandoff(requestID: UUID) throws -> ConnectionResult? {
    try Task.checkCancellation()
    guard desiredRequest?.id == requestID else { return .superseded }
    if connectionState.isOperational, let link = installedLink, link.requestID == requestID {
      return .operational(link.snapshot)
    }
    if connectionState == .disconnected {
      throw ConnectionRequestFailure(
        requestID: requestID,
        underlying: BLEError.connectionFailed("Bluetooth recovery did not complete")
      )
    }
    return nil
  }

  private func cleanupPartialPairing(deviceID: UUID, requestID: UUID?) async {
    let cleanup = Task { @MainActor in
      guard self.desiredRequest?.id == requestID, self.connectedDevice?.bluetoothPeripheralID != deviceID else { return }
      let admitted = self.desiredRequest?.target == .bluetooth(deviceID)
      guard !admitted || self.installedLink == nil else { return }
      let device = try? await self.persistenceStore.fetchDevice(bluetoothPeripheralID: deviceID)
      let context = ConnectionRemovalContext(
        radioID: device?.radioID,
        bluetoothPeripheralID: deviceID,
        device: device,
        requestID: requestID,
        generation: nil
      )
      _ = try? await self.removeDevice(
        context, policy: .bluetoothAssociation(pairingFailed: false), reason: .pairingFailed, systemPolicy: .required
      )
    }
    await cleanup.value
  }

  /// ASK accessories with no `Device` row. Activates the pairing session first.
  /// Omits saved radios, the live connection, and the in-flight attempt; a fetch throw skips that id.
  func systemAccessoriesMissingDeviceRecord() async throws -> [(id: UUID, name: String)] {
    guard pairing.hasSystemPairingRegistry else { return [] }
    try await pairing.activate()
    var protectedIDs = Set<UUID>()
    if let connectedID = connectedDevice?.bluetoothPeripheralID { protectedIDs.insert(connectedID) }
    if let attemptID = activeConnectionAttemptDeviceID { protectedIDs.insert(attemptID) }
    var result: [(id: UUID, name: String)] = []
    for info in pairing.registeredDeviceInfos() where !protectedIDs.contains(info.id) {
      let existing: DeviceDTO?
      do {
        existing = try await persistenceStore.fetchDevice(bluetoothPeripheralID: info.id)
      } catch {
        logger.warning(
          "Skipping association \(info.id.uuidString.prefix(8)); device lookup failed: \(RustErrorBridge.describeError(error))"
        )
        continue
      }
      if existing == nil { result.append(info) }
    }
    return result
  }

  /// Removes ASK accessories that still have no `Device` row, limited to `ids`.
  /// A declined iOS confirmation throws `DevicePairingError.cancelled` and aborts the loop.
  func removeSystemAccessoriesMissingDeviceRecord(_ ids: [UUID]) async throws {
    guard pairing.hasSystemPairingRegistry else { return }
    let allowed = try await Set(systemAccessoriesMissingDeviceRecord().map(\.id))
    for id in ids where allowed.contains(id) {
      let previousRemovalDeviceID = removalDeviceID
      removalDeviceID = id
      defer {
        if removalDeviceID == id {
          removalDeviceID = previousRemovalDeviceID
        }
      }
      _ = try await pairing.removeDevice(id)
    }
  }

  /// Removes the failed Bluetooth association while retaining its radio partition.
  @discardableResult
  func removeFailedPairing(deviceID: UUID) async throws -> ConnectionRemovalResult {
    let context = try await captureRemoval(bluetoothPeripheralID: deviceID)
    return try await removeDevice(
      context, policy: .bluetoothAssociation(pairingFailed: false),
      reason: .forgetDevice, systemPolicy: .required
    )
  }

  // MARK: - Forget Device

  @discardableResult
  func forgetDevice(_ context: ConnectionRemovalContext, deleteData: Bool) async throws -> ConnectionRemovalResult {
    if !deleteData {
      return try await removeDevice(
        context, policy: .wholeDevice(deleteData: false), reason: .forgetDevice, systemPolicy: .required
      )
    }
    guard ownsRemovalSource(context) else { return .superseded }
    let device = if let connectedDevice, context.identity.matches(ConnectionDeviceIdentity(connectedDevice)) {
      connectedDevice
    } else {
      try await resolveRemovalDevice(context.identity, store: persistenceStore)
    }
    guard let device, ownsRemovalSource(context) else { return .superseded }
    do {
      return try await startRadioErase(device, context: context)
    } catch DevicePairingError.cancelled {
      return .cancelled
    }
  }

  // MARK: - Node Management

  func unfavoritedNodeCount() async throws -> Int {
    guard let radioID = connectedDevice?.radioID, let services else {
      throw ConnectionError.notConnected
    }
    return try await services.contactService.unfavoritedNodeCount(radioID: radioID)
  }

  func removeUnfavoritedNodes() async throws -> RemoveUnfavoritedResult {
    guard let device = connectedDevice, let services else {
      throw ConnectionError.notConnected
    }
    let radioID = device.radioID
    return try await services.contactService.removeUnfavoritedNodes(
      radioID: radioID,
      selfPublicKey: device.publicKey,
      isStillConnected: { [weak self, weak services] in
        self?.services === services && self?.connectedDevice?.radioID == radioID
      }
    )
  }

  func removeStaleNodes(
    olderThanDays days: Int,
    shouldContinue: @escaping @MainActor @Sendable () -> Bool = { true }
  ) async throws -> RemoveUnfavoritedResult {
    guard let device = connectedDevice, let services else {
      throw ConnectionError.notConnected
    }
    let radioID = device.radioID
    return try await services.contactService.removeStaleNodes(
      radioID: radioID,
      selfPublicKey: device.publicKey,
      olderThanDays: days,
      shouldContinue: shouldContinue,
      isStillConnected: { [weak self, weak services] in
        self?.services === services && self?.connectedDevice?.radioID == radioID
      }
    )
  }

  // MARK: - Stale Pairings

  /// Clears all stale pairings from the system registry (AccessorySetupKit on iOS).
  /// Use when a device has been factory-reset but iOS still has the old pairing. No-op on macOS.
  func clearStalePairings() async {
    logger.info("Clearing stale pairings")
    await pairing.clearStaleRegistrations()
    logger.info("Stale pairings cleared")
  }

  // MARK: - Accessory Management

  /// Checks if a device is registered with the system pairing registry.
  /// - Parameter deviceID: The Bluetooth UUID of the device
  /// - Returns: `true` if the device is available for connection (always `true` on macOS).
  func hasAccessory(for deviceID: UUID) -> Bool {
    pairing.isDeviceConnectable(deviceID)
  }

  /// Fetches all previously paired devices from storage.
  /// Available even when disconnected, for device selection UI.
  func fetchSavedDevices() async throws -> [DeviceDTO] {
    logger.info("fetchSavedDevices called, connectionState: \(String(describing: connectionState))")
    let dataStore = persistenceStore
    let devices = try await dataStore.fetchDevices()
    logger.info("fetchSavedDevices returning \(devices.count) devices")
    return devices
  }

  /// Removes the confirmed subject while preserving its radio partition as a Ghost.
  func deleteDevice(radioID: UUID) async throws {
    let context = try await captureRemoval(radioID: radioID)
    let result = try await removeDevice(
      context, policy: .wholeDevice(deleteData: false), reason: .forgetDevice, systemPolicy: .required
    )
    if case .cancelled = result { throw DevicePairingError.cancelled }
  }

  /// Returns devices registered with the system pairing registry (AccessorySetupKit on iOS).
  /// Use as fallback when SwiftData has no device records. Empty on macOS.
  var pairedAccessoryInfos: [(id: UUID, name: String)] {
    pairing.registeredDeviceInfos()
  }

  /// Renames the currently connected device via the system rename UI (AccessorySetupKit on iOS).
  /// No-op on macOS, where there is no system rename surface.
  /// - Throws: `ConnectionError.notConnected` if no device is connected
  func renameCurrentDevice() async throws {
    guard let peripheralID = connectedDevice?.bluetoothPeripheralID else {
      throw ConnectionError.notConnected
    }

    guard pairing.isDeviceConnectable(peripheralID) else {
      throw ConnectionError.deviceNotFound
    }

    try await pairing.renameDevice(peripheralID)
  }
}

// MARK: - DevicePairingDelegate

extension ConnectionManager: DevicePairingDelegate {
  public func devicePairing(_ service: any DevicePairingService, didRemoveDeviceWithID bluetoothID: UUID) {
    guard !isRemovingPairing(bluetoothID) else { return }
    handleRegistryRemoval(bluetoothID, pairingFailed: false)
  }

  public func devicePairing(_ service: any DevicePairingService, didFailPairingForDeviceWithID bluetoothID: UUID) {
    guard !isRemovingPairing(bluetoothID) else { return }
    handleRegistryRemoval(bluetoothID, pairingFailed: true)
  }

  private func isRemovingPairing(_ bluetoothID: UUID) -> Bool {
    removalDeviceID == bluetoothID || radioCleanup.values.contains {
      $0.target.bluetoothPeripheralID == bluetoothID
        && (radioEraseTasks[$0.target.radioID] != nil || radioEraseTargets[$0.target.radioID] != nil)
    }
  }

  private func handleRegistryRemoval(_ id: UUID, pairingFailed: Bool) {
    guard !isPairingFlowActive || pairingFailed else { return }
    let identity: ConnectionDeviceIdentity = if let device = connectedDevice, device.bluetoothPeripheralID == id {
      ConnectionDeviceIdentity(device)
    } else if let attempt = desiredRequest?.attempt, attempt.identity.bluetoothPeripheralID == id {
      attempt.identity
    } else {
      ConnectionDeviceIdentity(bluetoothPeripheralID: id)
    }
    let context = ConnectionRemovalContext(
      radioID: identity.radioID,
      bluetoothPeripheralID: id,
      identity: identity,
      requestID: desiredRequest?.id,
      generation: installedLink?.generation
    )
    let work = startRemoval(
      context, policy: .bluetoothAssociation(pairingFailed: pairingFailed),
      reason: pairingFailed ? .pairingFailed : .deviceRemovedFromSettings, sourceIsCurrent: true
    )
    Task { @MainActor in
      if case let .failure(error) = await work.result {
        self.logger.warning("Association removal failed: \(RustErrorBridge.describeError(error))")
      }
    }
  }
}
