import Foundation

public struct PowerOffSuperseded: Error, Sendable {
  public init() {}
}

extension ConnectionManager {
  func powerOffSuppressesReconnect(for deviceID: UUID) -> Bool {
    powerOffBlocksReconnect && powerOffOperation?.deviceID == deviceID
  }

  var powerOffBlocksReconnect: Bool {
    guard let powerOffOperation else { return false }
    return !powerOffOperation.settled && !powerOffOperation.invalidated
  }

  public var powerOffCancelAvailable: Bool {
    _ = powerOffCancelGeneration
    guard let powerOffOperation, !powerOffOperation.settled else { return true }
    return !powerOffOperation.didSubmit
  }

  public func powerOffOwnsCleanup(_ token: UUID) -> Bool {
    powerOffCleanupToken == token
  }

  @discardableResult
  public func powerOffCurrentLink() async throws -> UUID {
    if let active = powerOffOperation, !active.settled, let worker = active.worker {
      return try await worker.value
    }
    guard let link = installedLink, let device = connectedDevice else {
      throw SettingsServiceError.notConnected
    }

    let operation = PowerOffOperation(
      linkGeneration: link.generation,
      deviceID: device.id
    )
    powerOffOperation = operation
    stopReconnectionWatchdog()
    cancelWiFiReconnection()

    let settingsService = link.services.settingsService
    let worker = Task { @MainActor () throws -> UUID in
      var resumeReconnect = false
      defer { self.releasePowerOff(operation, resumeReconnect: resumeReconnect) }

      if Task.isCancelled {
        resumeReconnect = true
        throw CancellationError()
      }
      if operation.invalidated {
        throw PowerOffSuperseded()
      }

      operation.didSubmit = true
      operation.submissionTime = CFAbsoluteTimeGetCurrent()
      self.powerOffCancelGeneration &+= 1

      do {
        try await settingsService.powerOff()
      } catch {
        if operation.invalidated {
          throw PowerOffSuperseded()
        }
        if operation.remoteLossAfterSubmission {
          try await self.completeOwnedPowerOff(operation)
          return operation.id
        }
        resumeReconnect = true
        throw error
      }

      if operation.invalidated {
        throw PowerOffSuperseded()
      }
      try await self.completeOwnedPowerOff(operation)
      return operation.id
    }
    operation.worker = worker

    return try await withTaskCancellationHandler {
      try await worker.value
    } onCancel: {
      Task { @MainActor in
        if !operation.didSubmit {
          worker.cancel()
        }
      }
    }
  }

  func notePowerOffRemoteLoss(deviceID: UUID?, eventTime: CFAbsoluteTime) {
    guard let deviceID, let operation = powerOffOperation, !operation.settled, !operation.invalidated else { return }
    guard operation.deviceID == deviceID else { return }
    guard let submittedAt = operation.submissionTime, eventTime >= submittedAt else { return }
    operation.remoteLossAfterSubmission = true
  }

  func invalidatePowerOffIfReplaced(newGeneration: UUID?) {
    guard let newGeneration else { return }
    powerOffCleanupToken = nil
    guard let operation = powerOffOperation, !operation.settled else { return }
    guard newGeneration != operation.linkGeneration else { return }
    operation.invalidated = true
    if !operation.didSubmit {
      operation.worker?.cancel()
    }
  }

  func invalidatePowerOffForConnectionChange() {
    powerOffCleanupToken = nil
    guard let operation = powerOffOperation, !operation.settled else { return }
    operation.invalidated = true
    if !operation.didSubmit {
      operation.worker?.cancel()
    }
  }

  private func completeOwnedPowerOff(_ operation: PowerOffOperation) async throws {
    guard !operation.invalidated else { throw PowerOffSuperseded() }
    powerOffCleanupToken = operation.id
    await disconnect(reason: .powerOff)
    if operation.invalidated {
      powerOffCleanupToken = nil
      throw PowerOffSuperseded()
    }
  }

  private func releasePowerOff(_ operation: PowerOffOperation, resumeReconnect: Bool) {
    operation.settled = true
    if powerOffOperation?.id == operation.id {
      powerOffOperation = nil
    }
    powerOffCancelGeneration &+= 1
    guard resumeReconnect, !operation.invalidated else { return }
    guard connectionIntent.wantsConnection else { return }
    if desiredRequest?.target.transportType == .wifi, connectionState == .connecting {
      if !isHandlingWiFiDisconnection {
        startWiFiReconnection()
      }
      return
    }
    guard connectionState == .disconnected else { return }
    startReconnectionWatchdog()
  }
}

@MainActor
final class PowerOffOperation {
  let id = UUID()
  let linkGeneration: UUID
  let deviceID: UUID
  var worker: Task<UUID, Error>?
  var didSubmit = false
  var submissionTime: CFAbsoluteTime?
  var invalidated = false
  var settled = false
  var remoteLossAfterSubmission = false

  init(linkGeneration: UUID, deviceID: UUID) {
    self.linkGeneration = linkGeneration
    self.deviceID = deviceID
  }
}
