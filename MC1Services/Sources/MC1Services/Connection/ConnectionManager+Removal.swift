import Foundation

extension ConnectionManager {
  enum RemovalPolicy {
    case wholeDevice(deleteData: Bool)
    case bluetoothAssociation(pairingFailed: Bool)
  }

  enum SystemRemovalPolicy {
    case required
    case bestEffort
  }

  public func captureCurrentRemoval() -> ConnectionRemovalContext? {
    guard let device = connectedDevice else { return nil }
    return ConnectionRemovalContext(
      radioID: device.radioID,
      bluetoothPeripheralID: device.bluetoothPeripheralID ?? installedLink?.target.deviceID,
      device: device,
      requestID: desiredRequest?.id,
      generation: installedLink?.generation
    )
  }

  func captureRemoval(radioID: UUID) async throws -> ConnectionRemovalContext {
    let requestID = desiredRequest?.id
    let generation = installedLink?.generation
    let device = try await persistenceStore.fetchDevice(radioID: radioID)
    return ConnectionRemovalContext(
      radioID: radioID,
      bluetoothPeripheralID: device?.bluetoothPeripheralID,
      device: device,
      requestID: requestID,
      generation: generation
    )
  }

  func captureRemoval(bluetoothPeripheralID: UUID) async throws -> ConnectionRemovalContext {
    let requestID = desiredRequest?.id
    let generation = installedLink?.generation
    let device = try await persistenceStore.fetchDevice(bluetoothPeripheralID: bluetoothPeripheralID)
    return ConnectionRemovalContext(
      radioID: device?.radioID,
      bluetoothPeripheralID: bluetoothPeripheralID,
      device: device,
      requestID: requestID,
      generation: generation
    )
  }

  @discardableResult
  func removeDevice(
    _ context: ConnectionRemovalContext,
    policy: RemovalPolicy,
    reason: DisconnectReason,
    systemPolicy: SystemRemovalPolicy
  ) async throws -> ConnectionRemovalResult {
    guard ownsRemovalSource(context) else { return .superseded }
    if case .wholeDevice(deleteData: true) = policy {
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
    let operationID = UUID()
    removalOperationID = operationID
    removalDeviceID = context.bluetoothPeripheralID
    defer {
      if removalOperationID == operationID { removalOperationID = nil; removalDeviceID = nil }
    }
    if let peripheralID = context.bluetoothPeripheralID {
      do {
        switch systemPolicy {
        case .required:
          _ = try await pairing.removeDevice(peripheralID)
        case .bestEffort:
          _ = try? await pairing.removeDevice(peripheralID)
        }
      } catch DevicePairingError.cancelled {
        return .cancelled
      } catch {
        guard ownsRemoval(context, operationID: operationID) else { return .superseded }
        throw error
      }
    }
    return try await startRemoval(
      context, policy: policy, reason: reason,
      sourceIsCurrent: ownsRemoval(context, operationID: operationID)
    ).value
  }

  private func ownsRemoval(_ context: ConnectionRemovalContext, operationID: UUID) -> Bool {
    removalOperationID == operationID && ownsRemovalSource(context)
  }

  func ownsRemovalSource(_ context: ConnectionRemovalContext) -> Bool {
    desiredRequest?.id == context.requestID
      && (context.generation == nil || desiredRequest?.committedGeneration == context.generation)
  }

  func startRemoval(
    _ context: ConnectionRemovalContext,
    policy: RemovalPolicy,
    reason: DisconnectReason,
    sourceIsCurrent: Bool
  ) -> Task<ConnectionRemovalResult, Error> {
    let sourceLink = installedLink
    let affectsConnection = removalMatchesCurrent(context, policy: policy)
    if sourceIsCurrent, case .wholeDevice = policy, let request = desiredRequest,
       !request.removedIdentities.contains(context.identity) {
      request.removedIdentities.append(context.identity)
    }
    let terminal = sourceIsCurrent && affectsConnection ? beginDisconnect(reason: reason) : nil
    // Captured here, including when confirmation arrives after the Link is already detached.
    // Waiting on this task ensures Rust disconnects before demote/delete; a nil task is already drained.
    let admittedWriterDrain = retirementTask
    let notifyOwnerID = terminal?.receipt.requestID ?? context.requestID
    let metadata: Task<DeviceDTO?, Error> = enqueueMetadata { store in
      await admittedWriterDrain?.value
      // A newer pairing of the same handle owns its new association and row.
      if !sourceIsCurrent,
         let peripheralID = context.bluetoothPeripheralID,
         self.pairing.isDeviceConnectable(peripheralID) {
        return nil
      }
      if !sourceIsCurrent,
         let peripheralID = context.bluetoothPeripheralID,
         self.removalMatchesCurrent(context, policy: .wholeDevice(deleteData: false)) {
        return try await store.removeBluetoothMethod(peripheralID: peripheralID)
      }
      switch policy {
      case .wholeDevice:
        if let current = try await self.resolveRemovalDevice(context.identity, store: store) {
          try await store.demoteDeviceToGhost(radioID: current.radioID)
          await self.clearPersistedConnection(forRadioID: current.radioID, notifyingRequestID: notifyOwnerID)
          if let currentPeripheralID = current.bluetoothPeripheralID {
            await self.clearPersistedConnection(for: currentPeripheralID, notifyingRequestID: notifyOwnerID)
          }
        } else if let radioID = context.radioID {
          await self.clearPersistedConnection(forRadioID: radioID, notifyingRequestID: notifyOwnerID)
        }
        if let peripheralID = context.bluetoothPeripheralID {
          await self.clearPersistedConnection(for: peripheralID, notifyingRequestID: notifyOwnerID)
        }
      case let .bluetoothAssociation(pairingFailed):
        guard let peripheralID = context.bluetoothPeripheralID else { return nil }
        if self.pairing.hasSystemPairingRegistry, self.pairing.isDeviceConnectable(peripheralID) {
          await self.clearPersistedConnection(for: peripheralID, notifyingRequestID: notifyOwnerID)
          return nil
        }
        if let kept = try await store.removeBluetoothMethod(peripheralID: peripheralID) {
          return kept
        }
        if let current = try await self.resolveRemovalDevice(context.identity, store: store) {
          if pairingFailed {
            try await store.deleteDevice(radioID: current.radioID)
          } else {
            try await store.demoteDeviceToGhost(radioID: current.radioID)
          }
          await self.clearPersistedConnection(forRadioID: current.radioID, notifyingRequestID: notifyOwnerID)
        }
        await self.clearPersistedConnection(for: peripheralID, notifyingRequestID: notifyOwnerID)
      }
      return nil
    }
    return Task { @MainActor in
      await terminal?.barrier.value
      let kept: DeviceDTO?
      do {
        kept = try await metadata.value
      } catch {
        if let terminal {
          guard self.isCurrent(terminal.receipt) else { return .superseded }
        } else {
          guard self.ownsRemovalSource(context) else { return .superseded }
        }
        throw error
      }
      if let kept, let sourceLink, self.installedLink === sourceLink, self.owns(sourceLink),
         sourceLink.device.radioID == kept.radioID {
        self.setPublishedDevice(kept)
      }
      guard let terminal, self.isCurrent(terminal.receipt) else { return .superseded }
      await self.onConnectionLost?(terminal.receipt)
      return .removed(terminal.receipt)
    }
  }

  func removalMatchesCurrent(_ context: ConnectionRemovalContext, policy: RemovalPolicy) -> Bool {
    switch policy {
    case .wholeDevice:
      if let device = connectedDevice, context.identity.matches(ConnectionDeviceIdentity(device)) { return true }
      if let attempt = desiredRequest?.attempt, context.identity.matches(attempt.identity) { return true }
      if let target = desiredRequest?.target, context.identity.matches(target: target) { return true }
      if let peripheralID = context.bluetoothPeripheralID, desiredRequest?.target.deviceID == peripheralID { return true }
      return false
    case .bluetoothAssociation:
      guard let peripheralID = context.bluetoothPeripheralID else { return false }
      return desiredRequest?.target == .bluetooth(peripheralID)
        || (currentTransportType == .bluetooth && connectedDevice?.bluetoothPeripheralID == peripheralID)
    }
  }

  func resolveRemovalDevice(
    _ identity: ConnectionDeviceIdentity, store: PersistenceStore
  ) async throws -> DeviceDTO? {
    if let radioID = identity.radioID, let device = try await store.fetchDevice(radioID: radioID) { return device }
    if let peripheralID = identity.bluetoothPeripheralID,
       let device = try await store.fetchDevice(bluetoothPeripheralID: peripheralID) { return device }
    if let key = identity.publicKey { return try await store.fetchDevice(publicKey: key) }
    return nil
  }
}
