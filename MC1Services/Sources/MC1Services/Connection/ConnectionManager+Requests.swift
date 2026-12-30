import Foundation

private enum AdmissionWorkerInstallation {
  @TaskLocal static var isActive = false
}

extension ConnectionManager {
  public var connectionRequestID: UUID? {
    currentOwnerID
  }

  public func isCurrent(_ failure: ConnectionRequestFailure) -> Bool {
    desiredRequest?.id == failure.requestID
  }

  func owns(_ request: ConnectionRequest) -> Bool {
    desiredRequest === request
  }

  func requireOwnership(_ request: ConnectionRequest) throws {
    do {
      try Task.checkCancellation()
    } catch {
      logLifecycle("admissionRejected", context: lifecycleContext(request: request, attempt: request.attempt, link: nil), reason: "cancelledCaller")
      throw error
    }
    guard owns(request) else {
      logLifecycle("admissionRejected", context: lifecycleContext(request: request, attempt: request.attempt, link: nil), reason: "supersededRequest")
      throw CancellationError()
    }
  }

  func requireAttemptOwnership(_ request: ConnectionRequest, _ attempt: ConnectionAttempt) throws {
    // Admission follows this task, the current request, and this attempt.
    try requireOwnership(request)
    guard request.attempt === attempt else {
      logLifecycle("admissionRejected", context: lifecycleContext(request: request, attempt: attempt, link: nil), reason: "supersededAttempt")
      throw CancellationError()
    }
    if request.removedIdentities.contains(where: { $0.matches(attempt.identity) }) {
      logLifecycle("admissionRejected", context: lifecycleContext(request: request, attempt: attempt, link: nil), reason: "removedIdentity")
      _ = beginDisconnect(reason: .forgetDevice)
      throw CancellationError()
    }
  }

  func requestConnection(
    targets: [ConnectionRequest.Target],
    origin: ConnectionRequest.Origin,
    forceReconnect: Bool,
    operation: (@MainActor @Sendable (ConnectionRequest) async throws -> ConnectionResult)? = nil
  ) async throws -> ConnectionResult {
    try Task.checkCancellation()
    if let link = installedLink, targets.first == link.target, !forceReconnect,
       connectionState.isOperational {
      return .operational(link.snapshot)
    }
    // Forced recovery replaces the session even while its BLE rebuild still owns the cycle.
    let forceRecovery = origin == .recovery && forceReconnect
    if !forceRecovery,
       let request = desiredRequest, request.target == targets.first,
       let recovery = activeBLERecovery, recovery.requestID == request.id,
       !forceReconnect || connectionState != .disconnected || isRebuildingBLERecovery(recovery) {
      if connectionState == .connecting, !isRebuildingBLERecovery(recovery) {
        restartBLERecoveryTimeout(deviceID: recovery.deviceID)
      }
      return .handoff(requestID: request.id)
    }
    if origin == .explicit || origin == .pairing,
       case let .bluetooth(deviceID) = targets.first,
       pairing.isSessionActive, !pairing.isDeviceConnectable(deviceID) {
      throw ConnectionError.deviceNotFound
    }
    let previous = desiredRequest
    let request = ConnectionRequest(
      targets: targets, origin: origin, forceReconnect: forceReconnect,
      continuing: origin == .recovery || origin == .launch ? previous : nil
    )
    desiredRequest = request
    terminalDisconnectID = nil
    logLifecycle("admitted", context: lifecycleContext(request: request, attempt: nil, link: nil))
    previous?.revokeAttempt()
    previous?.worker?.cancel()
    clearBLERecovery()
    stopReconnectionWatchdog()
    cancelWiFiReconnection()
    connectionIntent = .wantsConnection
    persistIntent()
    let barrier = beginOwnedRetirement(
      previousRequest: previous, phase: .connecting, closePhysical: true
    )
    let worker = Task { @MainActor in
      try await AdmissionWorkerInstallation.$isActive.withValue(true) {
        // Ownership first so a superseded worker cannot publish into its successor.
        // A current cancellation joins this admission's retirement, then uses the ordinary outcome.
        guard self.owns(request) else { return ConnectionResult.superseded }
        if Task.isCancelled {
          await barrier.value
          return await self.settleCurrentCancellation(request)
        }
        await barrier.value
        guard self.owns(request) else { return ConnectionResult.superseded }
        if Task.isCancelled {
          return await self.settleCurrentCancellation(request)
        }
        await self.metadataCommitTask?.value
        guard self.owns(request) else { return ConnectionResult.superseded }
        if Task.isCancelled {
          return await self.settleCurrentCancellation(request)
        }
        if let operation { return try await operation(request) }
        return try await self.runConnectionRequest(request)
      }
    }
    request.worker = worker
    return try await withTaskCancellationHandler {
      let result = try await worker.value
      if Task.isCancelled { return .cancelled }
      return result
    } onCancel: {
      Task { @MainActor [weak self] in
        guard let self, self.owns(request), request.committedGeneration == nil else { return }
        request.worker?.cancel()
        guard self.owns(request), request.committedGeneration == nil else { return }
        request.admissionAttempt?.revoke()
      }
    }
  }

  func installAttempt(_ attempt: ConnectionAttempt, on request: ConnectionRequest, ownedByAdmissionWorker: Bool) {
    request.attempt = attempt
    if ownedByAdmissionWorker {
      request.admissionAttempt = attempt
    }
  }

  private enum AttemptErrorDisposition {
    case propagateFailure(ConnectionRequestFailure)
    case superseded
    case handedOff
    case cancelled
    case retryAfterBackoff(delay: TimeInterval)
    case advanceToNextTarget
  }

  private static func classifyAttemptError(
    _ error: any Error,
    ownsRequest: Bool,
    handedOff: Bool,
    taskCancelled: Bool,
    isTerminalError: Bool,
    attempt: Int,
    maxAttempts: Int
  ) -> AttemptErrorDisposition {
    if let failure = error as? ConnectionRequestFailure {
      return .propagateFailure(failure)
    }
    guard ownsRequest else { return .superseded }
    if handedOff { return .handedOff }
    if error is CancellationError || taskCancelled {
      return .cancelled
    }
    if isTerminalError || attempt >= maxAttempts {
      return .advanceToNextTarget
    }
    return .retryAfterBackoff(delay: Self.connectRetryBaseDelay * pow(2, Double(attempt - 1)))
  }

  private func runConnectionRequest(_ request: ConnectionRequest) async throws -> ConnectionResult {
    var lastError: any Error = ConnectionError.deviceNotFound
    for index in request.targets.indices {
      request.targetIndex = index
      let count = connectAttemptBudget(for: request)
      attemptLoop: for attempt in 1...count {
        do {
          try requireOwnership(request)
          if attempt == 1 {
            if request.origin == .simulator { return try await establishSimulator(request) }
            if case let .bluetooth(deviceID) = request.target,
               try await handOffBluetoothIfNeeded(request, deviceID: deviceID) {
              return .handoff(requestID: request.id)
            }
          }
          return try await establishAttempt(request, preservePhysicalBLE: false)
        } catch {
          lastError = error
          let disposition = Self.classifyAttemptError(
            error,
            ownsRequest: owns(request),
            handedOff: request.handedOff,
            taskCancelled: Task.isCancelled,
            isTerminalError: isTerminalConnectError(error),
            attempt: attempt,
            maxAttempts: count
          )
          switch disposition {
          case let .propagateFailure(failure):
            throw failure
          case .superseded:
            return .superseded
          case .handedOff:
            return .handoff(requestID: request.id)
          case .cancelled:
            return await settleCurrentCancellation(request)
          case let .retryAfterBackoff(delay):
            do {
              try await reconnectionClock.sleep(for: .seconds(delay))
            } catch {
              return await settleCurrentCancellation(request)
            }
          case .advanceToNextTarget:
            break attemptLoop
          }
        }
      }
    }
    guard owns(request) else { return .superseded }
    if request.origin == .launch,
       let bluetoothIndex = request.targets.firstIndex(where: { $0.transportType == .bluetooth }) {
      request.targetIndex = bluetoothIndex
    }
    publishPending(request, phase: .disconnected)
    if let receipt = currentLossReceipt, isCurrent(receipt) { await onConnectionLost?(receipt) }
    throw ConnectionRequestFailure(requestID: request.id, underlying: lastError)
  }

  private func connectAttemptBudget(for request: ConnectionRequest) -> Int {
    guard request.origin != .simulator, case .bluetooth = request.target else { return 1 }
    return (request.forceReconnect && !pairing.hasSystemPairingRegistry)
      ? Self.unverifiedConnectAttempts
      : Self.defaultConnectAttempts
  }

  static let connectRetryBaseDelay: TimeInterval = 0.3

  private func settleCurrentCancellation(_ request: ConnectionRequest) async -> ConnectionResult {
    guard owns(request) else { return .superseded }
    publishPending(request, phase: .disconnected)
    if let receipt = currentLossReceipt, isCurrent(receipt) { await onConnectionLost?(receipt) }
    return .cancelled
  }

  private func connectRejectionBelongsToRestoredLink(_ error: any Error, attempt: ConnectionAttempt) async -> Bool {
    guard attempt.target.transportType == .bluetooth,
          let deviceID = attempt.target.deviceID,
          let ble = error as? BLEError, case .connectionFailed = ble else { return false }
    let phase = await stateMachine.linkDiagnostics.phase
    switch phase {
    case .restoringState, .autoReconnecting, .connected:
      break
    default:
      return false
    }
    return await stateMachine.connectedDeviceID == deviceID
  }

  private func isTerminalConnectError(_ error: any Error) -> Bool {
    guard let error = error as? BLEError else { return error is CancellationError }
    return switch error {
    case .authenticationFailed, .bluetoothPoweredOff, .bluetoothUnavailable, .bluetoothUnauthorized,
         .deviceNotFound: true
    default: false
    }
  }

  func establishAttempt(_ request: ConnectionRequest, preservePhysicalBLE: Bool) async throws -> ConnectionResult {
    try requireOwnership(request)
    let predecessor = retirementTask
    await predecessor?.value
    try requireOwnership(request)
    await metadataCommitTask?.value
    try requireOwnership(request)
    guard let host = rustHost, let bridge = engineBridge else {
      throw ConnectionError.notConnected
    }
    let attempt = ConnectionAttempt(target: request.target)
    installAttempt(attempt, on: request, ownedByAdmissionWorker: AdmissionWorkerInstallation.isActive)
    logLifecycle("attemptStarted", context: lifecycleContext(request: request, attempt: attempt, link: nil))
    do {
      let resource = try await openRustConnectionResource(
        request,
        attempt: attempt,
        host: host,
        bridge: bridge,
        preservePhysicalBLE: preservePhysicalBLE
      )
      return try await driveRustAttemptEstablishment(
        request,
        attempt: attempt,
        resource: resource,
        host: host,
        synthetic: false
      )
    } catch {
      // Preserve the peripheral only after the handoff adopts it. A false
      // return still retires the attempt and closes the link.
      if owns(request), !preservePhysicalBLE, !request.forceReconnect,
         await connectRejectionBelongsToRestoredLink(error, attempt: attempt),
         let deviceID = attempt.target.deviceID,
         await (try? handOffToOwningBluetoothLink(request, deviceID: deviceID)) == true {
        request.handedOff = true
      }
      if attempt.preservePhysicalOnDrop,
         owns(request),
         !request.handedOff,
         attempt.target.transportType == .bluetooth,
         let deviceID = attempt.target.deviceID,
         !radioEraseBlocksReconnect,
         !shouldDeferOpportunisticReconnect || request.origin == .pairing {
        let autoReconnecting = await stateMachine.isAutoReconnecting
        let connectedID = await stateMachine.connectedDeviceID
        let origin = await transport.lifecycleOrigin
        if owns(request), !request.handedOff, autoReconnecting, connectedID == deviceID,
           let origin, origin.deviceID == deviceID {
          await enterBLERecovery(request, origin: origin)
        }
      }
      let establishmentError: any Error = if error is CancellationError, !attempt.isActive, owns(request), request.attempt === attempt,
                                             !Task.isCancelled, request.worker?.isCancelled != true, !request.handedOff {
        ConnectionError.notConnected
      } else {
        error
      }
      let handedOff = owns(request) && request.handedOff && attempt.target.transportType == .bluetooth
      let preserveOnDrop = attempt.preservePhysicalOnDrop && attempt.target.transportType == .bluetooth
      await retireFailedAttempt(
        request,
        attempt: attempt,
        closePhysical: !preservePhysicalBLE && !handedOff && !preserveOnDrop
      )
      throw establishmentError
    }
  }

  func resultForRetiredLink(_ request: ConnectionRequest) -> ConnectionResult {
    guard owns(request) else { return .superseded }
    if let link = installedLink, link.requestID == request.id { return .operational(link.snapshot) }
    return .handoff(requestID: request.id)
  }
}
