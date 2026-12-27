import Foundation

extension ConnectionManager {
  private enum BLERecoveryTiming {
    static let uiTimeout: Duration = .seconds(15)
    static let maxUIWindow: Duration = .seconds(60)
    static let rebuildRetry: Duration = .seconds(2)
  }

  @discardableResult
  func beginBLERecovery(deviceID: UUID, requestID: UUID) -> ActiveBLERecovery {
    clearBLERecovery()
    let recovery = ActiveBLERecovery(
      id: UUID(),
      generation: bleRecoveryGeneration,
      deviceID: deviceID,
      requestID: requestID
    )
    activeBLERecovery = recovery
    return recovery
  }

  func isCurrentBLERecovery(_ recovery: ActiveBLERecovery) -> Bool {
    activeBLERecovery == recovery
  }

  func isRebuildingBLERecovery(_ recovery: ActiveBLERecovery) -> Bool {
    isCurrentBLERecovery(recovery) && bleRecoveryRebuildID == recovery.id
  }

  func cancelBLERecoveryTimeout() {
    bleRecoveryTimeoutID = nil
    bleRecoveryTimeoutTask?.cancel()
    bleRecoveryTimeoutTask = nil
  }

  func clearBLERecovery() {
    cancelBLERecoveryTimeout()
    bleRecoveryRebuildTask?.cancel()
    bleRecoveryRebuildTask = nil
    bleRecoveryRebuildID = nil
    activeBLERecovery = nil
    bleRecoveryGeneration += 1
  }

  func armBLERecoveryTimeout(_ recovery: ActiveBLERecovery) {
    guard isCurrentBLERecovery(recovery), !isRebuildingBLERecovery(recovery) else { return }
    cancelBLERecoveryTimeout()
    let timeoutID = UUID()
    bleRecoveryTimeoutID = timeoutID
    let clock = reconnectionClock
    let elapsed = clock.elapsedSinceNow()
    bleRecoveryTimeoutTask = Task { @MainActor [weak self] in
      while !Task.isCancelled {
        do {
          try await clock.sleep(for: BLERecoveryTiming.uiTimeout)
        } catch {
          return
        }
        guard let self, self.isCurrentBLERecovery(recovery), self.bleRecoveryTimeoutID == timeoutID else { return }
        let autoReconnecting = await self.stateMachine.isAutoReconnecting
        guard self.isCurrentBLERecovery(recovery), self.bleRecoveryTimeoutID == timeoutID, !Task.isCancelled else { return }
        if autoReconnecting, elapsed() < BLERecoveryTiming.maxUIWindow {
          continue
        }
        self.bleRecoveryTimeoutTask = nil
        self.bleRecoveryTimeoutID = nil
        if let request = self.desiredRequest, request.id == recovery.requestID, self.installedLink == nil {
          self.publishPending(request, phase: .disconnected)
          if let receipt = self.currentLossReceipt, self.isCurrent(receipt) {
            await self.onConnectionLost?(receipt)
          }
        }
        if !autoReconnecting, self.isCurrentBLERecovery(recovery) {
          self.activeBLERecovery = nil
        }
        return
      }
    }
  }

  func restartBLERecoveryTimeout(deviceID: UUID) {
    guard let recovery = activeBLERecovery, recovery.deviceID == deviceID else { return }
    armBLERecoveryTimeout(recovery)
  }

  func completeBLERecovery(_ recovery: ActiveBLERecovery) async {
    guard isCurrentBLERecovery(recovery), bleRecoveryRebuildID != recovery.id else { return }
    cancelBLERecoveryTimeout()
    bleRecoveryRebuildID = recovery.id
    let task = Task { @MainActor [weak self] in
      guard let self else { return }
      var rebuilt = false
      do {
        try await self.rebuildBLEStack(recovery)
        rebuilt = self.isCurrentBLERecovery(recovery) && !Task.isCancelled
      } catch {
        if self.isCurrentBLERecovery(recovery), !Task.isCancelled {
          do {
            try await self.reconnectionClock.sleep(for: BLERecoveryTiming.rebuildRetry)
            if self.isCurrentBLERecovery(recovery), !Task.isCancelled {
              try await self.rebuildBLEStack(recovery)
              rebuilt = self.isCurrentBLERecovery(recovery) && !Task.isCancelled
            }
          } catch {}
        }
      }
      guard self.bleRecoveryRebuildID == recovery.id else { return }
      self.bleRecoveryRebuildID = nil
      self.bleRecoveryRebuildTask = nil
      guard self.isCurrentBLERecovery(recovery) else { return }
      if !rebuilt {
        await self.finishBLERecoveryFailure(recovery)
      }
      if self.isCurrentBLERecovery(recovery) {
        self.activeBLERecovery = nil
      }
    }
    bleRecoveryRebuildTask = task
    await task.value
  }

  func handleBLELifecycleEvent(_ event: BLELifecycleEvent) async {
    #if DEBUG
      defer { testBLELifecycleEventHandled?(event) }
    #endif
    let origin = event.origin
    guard let request = desiredRequest, request.target == .bluetooth(origin.deviceID),
          connectionIntent.wantsConnection,
          origin.eventTime >= request.admittedAt || request.physicalOrigin?.generation == origin.generation else { return }
    if let accepted = request.physicalOrigin, origin.generation < accepted.generation { return }
    switch event {
    case .remoteLinkLost:
      notePowerOffRemoteLoss(deviceID: origin.deviceID, eventTime: origin.eventTime)
    case let .autoReconnecting(_, errorInfo):
      persistDisconnectDiagnostic("source=ble.autoReconnecting, device=\(origin.deviceID.uuidString.prefix(8)), error=\(errorInfo)")
      if radioEraseBlocksReconnect {
        deferredBLERecovery = DeferredBLERecovery(
          requestID: request.id,
          origin: origin,
          reconnectedOrigin: nil
        )
        return
      }
      if shouldDeferOpportunisticReconnect, request.origin != .pairing {
        await retireLostBLE(request, origin: origin, error: nil)
        return
      }
      guard !powerOffSuppressesReconnect(for: origin.deviceID) else { return }
      await enterBLERecovery(request, origin: origin)
    case .reconnected:
      if radioEraseBlocksReconnect {
        if deferredBLERecovery?.requestID == request.id,
           deferredBLERecovery?.origin.generation == origin.generation {
          deferredBLERecovery?.reconnectedOrigin = origin
        }
        return
      }
      guard let recovery = activeBLERecovery, recovery.requestID == request.id,
            request.physicalOrigin?.generation == origin.generation else { return }
      await completeBLERecovery(recovery)
    case let .disconnected(_, error):
      if radioEraseBlocksReconnect {
        if deferredBLERecovery?.origin.deviceID == origin.deviceID {
          deferredBLERecovery = nil
        }
        return
      }
      await retireLostBLE(request, origin: origin, error: error)
    }
  }

  func enterBLERecovery(_ request: ConnectionRequest, origin: BLELifecycleOrigin) async {
    guard owns(request) else { return }
    if deferredBLERecovery?.requestID == request.id {
      deferredBLERecovery = nil
    }
    if let recovery = activeBLERecovery,
       recovery.requestID == request.id, request.physicalOrigin?.generation == origin.generation { return }
    request.physicalOrigin = origin
    request.handedOff = true
    request.binding?.revoke()
    let recovery = beginBLERecovery(deviceID: origin.deviceID, requestID: request.id)
    let barrier = beginOwnedRetirement(previousRequest: request, phase: .connecting, closePhysical: false, retainMembership: true)
    await onAutoReconnectStarted?(barrier.receipt)
    await barrier.value
    guard owns(request), isCurrentBLERecovery(recovery), installedLink == nil else { return }
    armBLERecoveryTimeout(recovery)
  }

  func rebuildBLEStack(_ recovery: ActiveBLERecovery) async throws {
    guard let request = desiredRequest, request.id == recovery.requestID,
          isCurrentBLERecovery(recovery), connectionIntent.wantsConnection,
          !powerOffBlocksReconnect, !radioEraseBlocksReconnect else { throw CancellationError() }
    await retirementTask?.value
    try requireOwnership(request)
    guard isCurrentBLERecovery(recovery),
          !powerOffBlocksReconnect, !radioEraseBlocksReconnect else { throw CancellationError() }
    _ = try await establishAttempt(request, preservePhysicalBLE: true)
    try requireOwnership(request)
  }

  func finishBLERecoveryFailure(_ recovery: ActiveBLERecovery) async {
    guard let request = desiredRequest, request.id == recovery.requestID,
          isCurrentBLERecovery(recovery) else { return }
    if connectionIntent.wantsConnection { consecutiveRebuildFailures += 1 }
    let connected = await stateMachine.isConnected
    let reconnecting = await stateMachine.isAutoReconnecting
    guard owns(request), isCurrentBLERecovery(recovery) else { return }
    let preserve = connectionIntent.wantsConnection && (connected || reconnecting)
      && consecutiveRebuildFailures <= Self.maxRebuildFailuresPreservingLink
    if !preserve, connected || reconnecting,
       consecutiveRebuildFailures > Self.maxRebuildFailuresPreservingLink {
      persistDisconnectDiagnostic("source=ble.preserveBudgetExhausted, device=\(recovery.deviceID.uuidString.prefix(8))")
    }
    let barrier = beginOwnedRetirement(previousRequest: request, phase: .disconnected, closePhysical: !preserve, retainMembership: true)
    await barrier.value
    guard isCurrent(barrier.receipt) else { return }
    await onConnectionLost?(barrier.receipt)
    guard isCurrent(barrier.receipt), connectionIntent.wantsConnection, !radioEraseBlocksReconnect else { return }
    if !preserve || reconnectionWatchdogTask == nil { startReconnectionWatchdog() }
  }

  private func retireLostBLE(_ request: ConnectionRequest, origin: BLELifecycleOrigin, error: BLEError?) async {
    guard owns(request), !radioEraseBlocksReconnect else { return }
    if let accepted = request.physicalOrigin, accepted.generation > origin.generation { return }
    if deferredBLERecovery?.requestID == request.id {
      deferredBLERecovery = nil
    }
    clearBLERecovery()
    let barrier = beginOwnedRetirement(previousRequest: request, phase: .disconnected, closePhysical: false, retainMembership: true)
    await barrier.value
    guard isCurrent(barrier.receipt) else { return }
    await onConnectionLost?(barrier.receipt)
    guard owns(request), isCurrent(barrier.receipt), !radioEraseBlocksReconnect else { return }
    if case .authenticationFailed = error { surfaceAuthenticationFailure(deviceID: origin.deviceID) }
    if connectionIntent.wantsConnection { startReconnectionWatchdog() }
  }
}

private extension Clock where Duration == Swift.Duration {
  func elapsedSinceNow() -> @Sendable () -> Duration {
    let start = now
    return { start.duration(to: now) }
  }
}
