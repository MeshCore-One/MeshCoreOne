import Foundation
internal import MC1FFIBindings

private enum IdentityImportEventAction {
  case recordCommitted(radioID: UUID, publicKey: Data)
  case recordSyncClean(Bool)
  case fail(IdentityReceiptFailure)
  case disconnected
  case finalize(promoteReady: Bool, cleanRecipientData: Bool?)
  case ignore
}

extension ConnectionManager {
  public func importIdentity(_ key: Data) async throws {
    try Task.checkCancellation()
    guard let source = installedLink, let host = rustHost else {
      throw ConnectionError.notConnected
    }
    guard !source.synthetic else {
      throw MeshCoreError.featureDisabled
    }
    guard key.count == ProtocolLimits.privateKeySize, owns(source) else {
      throw ConnectionError.notConnected
    }

    let rustGeneration = source.rustGeneration
    let pushEvents = host.pushEvents()
    try await source.services.settingsService.importIdentityKey(key)

    var committed: (radioID: UUID, publicKey: Data)?
    var lastSyncClean: Bool?
    for await event in pushEvents {
      try Task.checkCancellation()
      switch Self.classifyIdentityImportEvent(
        event,
        rustGeneration: rustGeneration,
        committedRadioID: committed?.radioID
      ) {
      case let .recordCommitted(radioID, publicKey):
        committed = (radioID: radioID, publicKey: publicKey)

      case let .recordSyncClean(isClean):
        lastSyncClean = isClean

      case let .fail(failure):
        if installedLink?.rustGeneration == rustGeneration {
          _ = await disconnect(reason: .identityImportFailed)
        }
        throw Self.mapIdentityReceiptFailure(failure)

      case .disconnected:
        throw ConnectionError.notConnected

      case let .finalize(promoteReady, cleanRecipientData):
        guard let identity = committed else { continue }
        try await finalizeCommittedIdentity(
          host: host,
          rustGeneration: rustGeneration,
          radioID: identity.radioID,
          publicKey: identity.publicKey,
          promoteReady: promoteReady,
          hasCleanRecipientData: cleanRecipientData ?? lastSyncClean
        )
        return

      case .ignore:
        break
      }
    }

    throw ConnectionError.notConnected
  }

  private static func classifyIdentityImportEvent(
    _ event: PushEvent,
    rustGeneration: UInt64,
    committedRadioID: UUID?
  ) -> IdentityImportEventAction {
    switch event {
    case let .identityImportSucceeded(eventRadioID, eventPublicKey):
      return .recordCommitted(radioID: eventRadioID.uuid, publicKey: eventPublicKey.data)

    case let .identityImportFailed(failure):
      return .fail(failure)

    case let .connectionStateChanged(.disconnected(generation, _)):
      return generation == nil || generation == rustGeneration ? .disconnected : .ignore

    case let .syncCompleted(eventRadioID, summary):
      guard committedRadioID == eventRadioID.uuid else { return .ignore }
      let isClean = summary.contacts == .clean && summary.channels == .clean
      return summary.contacts != .clean
        ? .finalize(promoteReady: false, cleanRecipientData: isClean)
        : .recordSyncClean(isClean)

    case let .connectionStateChanged(.ready(generation, eventRadioID, _, _, _)):
      guard generation == rustGeneration, committedRadioID == eventRadioID.uuid else { return .ignore }
      return .finalize(promoteReady: true, cleanRecipientData: nil)

    case let .syncExhausted(_, generation):
      guard generation == rustGeneration, committedRadioID != nil else { return .ignore }
      return .finalize(promoteReady: false, cleanRecipientData: nil)

    default:
      return .ignore
    }
  }

  private func finalizeCommittedIdentity(
    host: RustRuntimeHost,
    rustGeneration: UInt64,
    radioID: UUID,
    publicKey: Data,
    promoteReady: Bool,
    hasCleanRecipientData: Bool?
  ) async throws {
    await applyIdentityRotation(
      host: host,
      rustGeneration: rustGeneration,
      newRadioID: radioID,
      newPublicKey: publicKey
    )
    guard let active = installedLink,
          active.rustGeneration == rustGeneration,
          active.device.radioID == radioID,
          active.device.publicKey == publicKey,
          owns(active) else {
      throw ConnectionError.notConnected
    }
    if promoteReady {
      let isClean = hasCleanRecipientData ?? active.pendingCleanRecipientData ?? true
      await promoteLinkToReady(active, hasCleanRecipientData: isClean)
      guard installedLink === active, owns(active) else {
        throw ConnectionError.notConnected
      }
      consecutiveRebuildFailures = 0
      stopReconnectionWatchdog()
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
