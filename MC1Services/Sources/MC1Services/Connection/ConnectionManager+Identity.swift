import Foundation
internal import MC1FFIBindings

extension ConnectionManager {
  public func importIdentity(_ key: Data) async throws {
    try Task.checkCancellation()
    while let existing = inFlightSwitchover {
      await existing.task.value
      try Task.checkCancellation()
    }
    guard let source = installedLink, let host = rustHost else {
      throw ConnectionError.notConnected
    }
    guard source.target.method != nil else {
      throw MeshCoreError.featureDisabled
    }
    guard key.count == ProtocolLimits.privateKeySize else {
      throw ConnectionError.notConnected
    }
    guard owns(source) else {
      throw ConnectionError.notConnected
    }

    let rustGeneration = source.rustGeneration
    let pending = PendingIdentityImport(rustGeneration: rustGeneration)
    pendingIdentityImport = pending
    defer {
      if pendingIdentityImport === pending {
        pendingIdentityImport = nil
      }
    }

    try await source.services.settingsService.importIdentityKey(key)

    while true {
      try Task.checkCancellation()
      if let failureError = pending.failureError {
        throw failureError
      }
      if pending.didSettle, let identity = pending.committedIdentity {
        await ensureInPlaceIdentitySwitchover(
          host: host,
          rustGeneration: rustGeneration,
          newDeviceID: identity.deviceID,
          newRadioID: identity.radioID,
          newPublicKey: identity.publicKey
        )
        guard let active = installedLink,
              active.rustGeneration == rustGeneration,
              active.device.radioID == identity.radioID,
              owns(active) else {
          throw ConnectionError.notConnected
        }
        return
      }
      try await pending.waitForSignal()
    }
  }

  static func mapIdentityReceiptFailure(_ failure: IdentityReceiptFailure) -> any Error {
    switch failure {
    case .staleSource:
      ConnectionError.deviceNotFound
    case let .deviceError(code):
      MeshCoreError.deviceError(code: code)
    case .featureDisabled:
      MeshCoreError.featureDisabled
    case .identityImportFailed:
      ConnectionError.notConnected
    }
  }
}
