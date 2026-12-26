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
    let pushEvents = host.pushEvents()
    stopWiFiHeartbeat()
    source.services.settingsService.radioWiFiState.closeAdmission()

    do {
      try await source.services.facades.settingsFacade.importIdentityKey(key)
    } catch {
      if installedLink === source, owns(source), connectionState == .ready {
        source.services.settingsService.radioWiFiState.openAdmission()
        if source.target.transportType == .wifi, wifiHeartbeatTask == nil {
          startWiFiHeartbeat()
        }
      }
      throw error
    }

    var iterator = pushEvents.makeAsyncIterator()
    var committedIdentity: (deviceID: UUID, radioID: UUID, publicKey: Data)?

    while true {
      guard let event = await iterator.next() else {
        try Task.checkCancellation()
        throw ConnectionError.notConnected
      }
      try Task.checkCancellation()

      switch event {
      case let .identityImportFailed(failure):
        if installedLink?.rustGeneration == rustGeneration {
          _ = await disconnect(reason: .identityImportFailed)
        }
        throw Self.mapIdentityReceiptFailure(failure)

      case let .identityImportSucceeded(rawDeviceID, rawRadioID, rawPublicKey):
        guard let newDeviceID = UUID(ffiBytes: rawDeviceID),
              let newRadioID = UUID(ffiBytes: rawRadioID) else {
          throw ConnectionError.notConnected
        }
        committedIdentity = (deviceID: newDeviceID, radioID: newRadioID, publicKey: rawPublicKey)

      case let .syncCompleted(_, summary)
        where committedIdentity != nil && summary.contacts != .clean:
        guard let identity = committedIdentity else { throw ConnectionError.notConnected }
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

      case let .connectionStateChanged(.ready(generation, _, _, _))
        where committedIdentity != nil && generation == rustGeneration:
        guard let identity = committedIdentity else { throw ConnectionError.notConnected }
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

      case let .syncExhausted(_, generation)
        where committedIdentity != nil && generation == rustGeneration:
        guard let identity = committedIdentity else { throw ConnectionError.notConnected }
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

      case let .connectionStateChanged(.disconnected(generation))
        where generation == nil || generation == rustGeneration:
        throw ConnectionError.notConnected

      default:
        continue
      }
    }
  }

  private static func mapIdentityReceiptFailure(_ failure: IdentityReceiptFailure) -> any Error {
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
