import CryptoKit
import Foundation
internal import MC1FFIBindings
import Security

public enum RustMediaPrefixGuards {
  public static func hasMCOImagePrefix(_ text: String) -> Bool {
    MCOImageCodec.isMCOImageText(text)
  }

  public static func hasLeadingMeshSeqPrefix(_ text: String) -> Bool {
    let utf8 = text.utf8
    var index = utf8.startIndex
    while index < utf8.endIndex, isASCIIWhitespace(utf8[index]) {
      index = utf8.index(after: index)
    }
    return text[index...].hasPrefix(MeshSeqCodec.textPrefix)
  }

  private static func isASCIIWhitespace(_ byte: UInt8) -> Bool {
    byte == 0x20 || byte == 0x09 || byte == 0x0A || byte == 0x0D
  }
}

public struct RustPreparedChannelSend: Sendable, Equatable {
  public let canonicalText: String
  public let senderNodeName: String?
  public let forceGroupText: Bool
  public let wireByteCount: Int
  public let maxWireBytes: Int

  public init(
    canonicalText: String,
    senderNodeName: String?,
    forceGroupText: Bool,
    wireByteCount: Int,
    maxWireBytes: Int
  ) {
    self.canonicalText = canonicalText
    self.senderNodeName = senderNodeName
    self.forceGroupText = forceGroupText
    self.wireByteCount = wireByteCount
    self.maxWireBytes = maxWireBytes
  }
}

public final class RustMessageFacade: Sendable {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore

  public init(host: RustRuntimeHost, dataStore: RustDataStore) {
    self.host = host
    self.dataStore = dataStore
  }

  @discardableResult
  public func enqueueDirectMessage(
    messageID: UUID = UUID(),
    contactID: UUID,
    text: String,
    textType: TextType = .plain,
    replyToID: UUID? = nil,
    isResend: Bool = false,
    isSingleAttempt: Bool = false
  ) async throws -> UUID {
    do {
      try await host.dispatch(
        .enqueueDirectMessage(
          messageId: messageID.ffiBytes,
          contactId: contactID.ffiBytes,
          text: text,
          textType: textType.rawValue,
          replyToId: replyToID?.ffiBytes,
          isResend: isResend,
          isSingleAttempt: isSingleAttempt
        )
      )
      return messageID
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
  }

  public func prepareMCOImageForResend(_ message: MessageDTO) async throws -> MessageDTO {
    guard RustMediaPrefixGuards.hasMCOImagePrefix(message.text),
          message.mcoImage != nil else {
      return message
    }
    var refreshed = message
    do {
      if message.channelIndex != nil {
        let device = try await dataStore.fetchDevice(radioID: message.radioID)
        let effectiveSenderName = if let stored = message.senderNodeName, !stored.isEmpty {
          stored
        } else {
          device?.nodeName ?? ""
        }
        if let senderNodeName = message.senderNodeName {
          let prepared: RustPreparedChannelSend
          do {
            prepared = try await prepareChannelMessage(
              message.text,
              radioID: message.radioID,
              forceGroupText: false
            )
          } catch MessageServiceError.messageTooLong {
            guard device?.supportsChannelData == true else {
              throw MessageServiceError.messageTooLong
            }
            let datagramPayload = try MCOImageCodec.channelAppPayload(fromText: message.text)
            let canonical = try MCOImageCodec.text(fromAppPayload: datagramPayload)
            try Self.requireChannelDatagramWireBudget(
              payloadByteCount: datagramPayload.count,
              senderNodeName: effectiveSenderName
            )
            refreshed.text = try MCOImageCodec.refreshNonce(in: canonical)
            return refreshed
          }
          refreshed.text = try MCOImageCodec.refreshNonce(in: prepared.canonicalText)
          if prepared.forceGroupText {
            guard refreshed.text.utf8.count <= prepared.maxWireBytes else {
              throw MessageServiceError.messageTooLong
            }
          } else {
            let payload = try MCOImageCodec.appPayload(fromText: refreshed.text)
            try Self.requireChannelDatagramWireBudget(
              payloadByteCount: payload.count,
              senderNodeName: senderNodeName.isEmpty ? effectiveSenderName : senderNodeName
            )
          }
        } else {
          let prepared = try await prepareChannelMessage(
            message.text,
            radioID: message.radioID,
            forceGroupText: true
          )
          refreshed.text = try MCOImageCodec.refreshNonce(in: prepared.canonicalText)
          guard refreshed.text.utf8.count <= prepared.maxWireBytes else {
            throw MessageServiceError.messageTooLong
          }
        }
      } else {
        refreshed.text = try MCOImageCodec.refreshNonce(in: message.text)
        guard refreshed.text.utf8.count <= ProtocolLimits.maxDirectMessageLength else {
          throw MessageServiceError.messageTooLong
        }
      }
    } catch let error as MCOImageCodecError {
      switch error {
      case .unsupported:
        throw MessageServiceError.sendFailed("Unsupported MCO image payload.")
      case .damaged:
        throw MessageServiceError.sendFailed("Damaged MCO image payload.")
      }
    }
    return refreshed
  }

  private static func requireChannelDatagramWireBudget(
    payloadByteCount: Int,
    senderNodeName: String
  ) throws {
    let wireBytes = MCOImageTransport.framedByteCount(
      appPayloadByteCount: payloadByteCount,
      senderNameByteCount: senderNodeName.utf8.count
    )
    guard !senderNodeName.isEmpty,
          wireBytes <= MCOImageWireBudget.maximumChannelDataBytes else {
      throw MessageServiceError.messageTooLong
    }
  }

  public func prepareChannelMessage(
    _ text: String,
    radioID: UUID,
    forceGroupText: Bool = false
  ) async throws -> RustPreparedChannelSend {
    let rawRadioID = radioID.ffiBytes
    do {
      let prepared = try await host.runRead { runtime in
        try runtime.prepareChannelMessage(
          radioId: rawRadioID,
          text: text,
          forceGroupText: forceGroupText
        )
      }
      return RustPreparedChannelSend(
        canonicalText: prepared.canonicalText,
        senderNodeName: prepared.senderNodeName,
        forceGroupText: prepared.forceGroupText,
        wireByteCount: Int(prepared.wireByteCount),
        maxWireBytes: Int(prepared.maxWireBytes)
      )
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
  }

  @discardableResult
  public func enqueueChannelMessage(
    messageID: UUID = UUID(),
    channelIndex: UInt8,
    text: String,
    textType: TextType = .plain,
    isResend: Bool = false,
    forceGroupText: Bool = false
  ) async throws -> UUID {
    do {
      try await host.dispatch(
        .enqueueChannelMessage(
          messageId: messageID.ffiBytes,
          channelIndex: channelIndex,
          text: text,
          textType: textType.rawValue,
          isResend: isResend,
          forceGroupText: forceGroupText
        )
      )
      return messageID
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
  }

  @discardableResult
  public func enqueueReaction(
    messageID: UUID? = nil,
    targetMessageID: UUID,
    emoji: String,
    contactID: UUID?,
    channelIndex: UInt8?,
    senderName: String
  ) async throws -> UUID {
    let resolvedID = messageID ?? UUID()
    do {
      try await host.dispatch(
        .enqueueReaction(
          messageId: resolvedID.ffiBytes,
          targetMessageId: targetMessageID.ffiBytes,
          emoji: emoji,
          contactId: contactID?.ffiBytes,
          channelIndex: channelIndex,
          senderName: senderName
        )
      )
      return resolvedID
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
  }

  public func setDmSendBudget(directAttempts: Int, floodAttempts: Int) async throws {
    do {
      try await host.dispatch(
        .setDmSendBudget(
          directAttempts: UInt8(clamping: max(0, directAttempts)),
          floodAttempts: UInt8(clamping: max(0, floodAttempts))
        )
      )
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
  }

  public func setActiveConversation(contactID: UUID?, channelIndex: UInt8?) async throws {
    do {
      try await host.dispatch(
        .setActiveConversation(contactId: contactID?.ffiBytes, channelIndex: channelIndex)
      )
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
  }

  public func setActiveRoomSession(sessionID: UUID?) async throws {
    do {
      try await host.dispatch(.setActiveRoomSession(sessionId: sessionID?.ffiBytes))
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
  }

  public func setTextRulesPreference(_ preference: TextRulesPreference?) async throws {
    do {
      try await host.dispatch(.setTextRulesPreference(preference: preference?.ffiValue))
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
  }

  public func statusEvents() -> AsyncStream<MessageStatusEvent> {
    let pushStream = host.pushEvents()
    return AsyncStream { continuation in
      let task = Task { [dataStore] in
        for await event in pushStream {
          switch event {
          case let .messageStatusResolved(rawID, rawStatus, roundTripTime, timestampUpdated):
            guard let messageID = UUID(ffiBytes: rawID) else { continue }
            let status = MessageStatus(rawValue: Int(rawStatus)) ?? .pending
            if status == .failed {
              continuation.yield(.failed(messageID: messageID))
            } else {
              continuation.yield(
                .statusResolved(
                  messageID: messageID,
                  status: status,
                  roundTripTime: roundTripTime,
                  timestampUpdated: timestampUpdated
                )
              )
            }
          case let .messageRetrying(rawID, attempt, maxAttempts):
            guard let messageID = UUID(ffiBytes: rawID) else { continue }
            continuation.yield(
              .retrying(
                messageID: messageID,
                attempt: Int(attempt),
                maxAttempts: Int(maxAttempts)
              )
            )
          case let .messageResent(rawID):
            guard let messageID = UUID(ffiBytes: rawID) else { continue }
            continuation.yield(.resent(messageID: messageID))
          case let .reactionCommitted(_, rawID, summary, _, _):
            guard let messageID = UUID(ffiBytes: rawID) else { continue }
            continuation.yield(.reactionAccepted(messageID: messageID, summary: summary))
          case let .routingChanged(rawContactID):
            guard let contactID = UUID(ffiBytes: rawContactID),
                  let contact = try? await dataStore.fetchContact(id: contactID) else {
              continue
            }
            continuation.yield(.routingChanged(contactID: contactID, isFlood: contact.isFloodRouted))
          default:
            continue
          }
        }
        continuation.finish()
      }
      continuation.onTermination = { _ in
        task.cancel()
      }
    }
  }
}

public final class RustContactFacade: Sendable {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore

  public init(host: RustRuntimeHost, dataStore: RustDataStore) {
    self.host = host
    self.dataStore = dataStore
  }

  public func addOrUpdateContact(_ contact: ContactDTO) async throws {
    guard host.connectionState.radioIDOrNil == contact.radioID else {
      throw ContactServiceError.notConnected
    }
    let meshContact = contact.ffiMeshContact
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.applyRadioWrite(write: .addContact(contact: meshContact), clock: clock)
      }
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }
  }

  public func removeContact(contactID: UUID) async throws {
    try await performContactMutation(contactID: contactID, action: .removeContact)
  }

  public func removeLocalContact(contactID: UUID) async throws {
    try await dataStore.deleteContact(id: contactID)
  }

  public func resetPath(contactID: UUID) async throws {
    try await performContactMutation(contactID: contactID, action: .resetPath)
  }

  public func setPath(contactID: UUID, outPathLength: UInt8, outPath: Data) async throws {
    try await performContactMutation(
      contactID: contactID,
      action: .setPath(outPathLength: outPathLength, outPath: outPath)
    )
  }

  public func discoverPath(
    contactID: UUID,
    isBackground: Bool = false
  ) async throws -> MC1Services.PathInfo {
    let rawID = contactID.ffiBytes
    do {
      let ffiPath = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.discoverContactPath(
          contactId: rawID,
          isBackground: isBackground,
          clock: clock,
          cancel: cancel
        )
      }
      return MC1Services.PathInfo(ffi: ffiPath)
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }
  }

  public func shareContact(publicKey: Data) async throws {
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.applyRadioWrite(write: .shareContact(publicKey: publicKey), clock: clock)
      }
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }
  }

  public func setContactFavorite(contactID: UUID, isFavorite: Bool) async throws {
    try await performContactMutation(
      contactID: contactID,
      action: .setFavorite(isFavorite: isFavorite)
    )
  }

  public func setTelemetryPermissions(
    contactID: UUID,
    shareLocation: Bool,
    shareEnvironment: Bool,
    shareBase: Bool
  ) async throws {
    try await performContactMutation(
      contactID: contactID,
      action: .setTelemetryPermissions(
        shareLocation: shareLocation,
        shareEnvironment: shareEnvironment,
        shareBase: shareBase
      )
    )
  }

  public func setRemoteCLIAllowed(contactID: UUID, allowed: Bool) async throws {
    try await performContactMutation(
      contactID: contactID,
      action: .setRemoteCliAllowed(allowed: allowed)
    )
  }

  public func setWatchlistMembership(contactID: UUID, isMember: Bool) async throws {
    try await performContactMutation(
      contactID: contactID,
      action: .setWatchlistWrite(isMember: isMember)
    )
  }

  public func startWatchlistRefreshAll() async throws {
    do {
      try await host.dispatch(.startWatchlistRefresh(scope: .all))
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }
  }

  public func startWatchlistRefreshSkippingFailed() async throws {
    do {
      try await host.dispatch(.startWatchlistRefresh(scope: .skippingFailed))
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }
  }

  public func startWatchlistRefreshFailedOnly() async throws {
    do {
      try await host.dispatch(.startWatchlistRefresh(scope: .failedOnly))
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }
  }

  public func startWatchlistRefresh(contactIDs: [UUID]) async throws {
    guard !contactIDs.isEmpty else { return }
    do {
      try await host.dispatch(
        .startWatchlistRefresh(scope: .contacts(contactIDs.map(\.ffiBytes)))
      )
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }
  }

  public func cancelWatchlistRefresh() async throws {
    do {
      try await host.dispatch(.cancelWatchlistRefresh)
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }
  }

  public func clearWatchlistFailure(radioID: UUID, contactID: UUID) async throws {
    do {
      try await host.dispatch(
        .clearWatchlistFailure(radioId: radioID.ffiBytes, contactId: contactID.ffiBytes)
      )
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }
  }

  private func performContactMutation(
    contactID: UUID,
    action: ContactMutationAction
  ) async throws {
    let rawID = contactID.ffiBytes
    do {
      try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.mutateContact(
          contactId: rawID,
          action: action,
          clock: clock,
          cancel: cancel
        )
      }
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }
  }
}

public final class RustChannelFacade: Sendable {
  public static let publicChannelSecret = Data([
    0x8B, 0x33, 0x87, 0xE9, 0xC5, 0xCD, 0xEA, 0x6A,
    0xC9, 0xE5, 0xED, 0xBA, 0xA1, 0x15, 0xCD, 0x72
  ])
  private static let secretByteCount = 16

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore

  public init(host: RustRuntimeHost, dataStore: RustDataStore) {
    self.host = host
    self.dataStore = dataStore
  }

  public static func deriveSecret(from passphrase: String) -> Data {
    Data(SHA256.hash(data: Data(passphrase.utf8)).prefix(secretByteCount))
  }

  public func setChannel(
    radioID: UUID,
    index: UInt8,
    name: String,
    passphrase: String
  ) async throws {
    try await setChannelWithSecret(
      radioID: radioID,
      index: index,
      name: name,
      secret: Self.deriveSecret(from: passphrase)
    )
  }

  public func setChannelWithSecret(
    radioID: UUID,
    index: UInt8,
    name: String,
    secret: Data
  ) async throws {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw ChannelServiceError.notConnected
    }
    guard secret.count == Self.secretByteCount else {
      throw ChannelServiceError.secretHashingFailed
    }
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.applyRadioWrite(
          write: .setChannel(channelIndex: index, name: name, secret16: secret),
          clock: clock
        )
      }
    } catch {
      throw RustErrorBridge.mapChannelError(error)
    }
  }

  public func clearChannel(radioID: UUID, index: UInt8) async throws {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw ChannelServiceError.notConnected
    }
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.applyRadioWrite(
          write: .clearChannel(channelIndex: index),
          clock: clock
        )
      }
    } catch {
      throw RustErrorBridge.mapChannelError(error)
    }
  }

  public func clearChannelMessages(radioID: UUID, channelIndex: UInt8) async throws {
    try await dataStore.deleteMessagesForChannel(radioID: radioID, channelIndex: channelIndex)
    if let channel = try await dataStore.fetchChannel(radioID: radioID, index: channelIndex) {
      try await dataStore.clearChannelUnreadCount(channelID: channel.id)
      _ = try await dataStore.markMentionsSeen(radioID: radioID, channelIndex: channelIndex)
    }
  }

  public func setupPublicChannel(radioID: UUID) async throws {
    try await setChannelWithSecret(
      radioID: radioID,
      index: 0,
      name: "Public",
      secret: Self.publicChannelSecret
    )
  }

  public func getChannels(radioID: UUID) async throws -> [ChannelDTO] {
    try await dataStore.fetchChannels(radioID: radioID)
  }

  public func getChannel(radioID: UUID, index: UInt8) async throws -> ChannelDTO? {
    try await dataStore.fetchChannel(radioID: radioID, index: index)
  }
}

private final class FloodRetryBridgeObserver: FfiFloodRetryObserver {
  private let callback: @Sendable () -> Void

  init(callback: @escaping @Sendable () -> Void) {
    self.callback = callback
  }

  func onRetryingViaFlood() {
    callback()
  }
}

public final class RustRemoteNodeFacade: Sendable {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore

  public init(host: RustRuntimeHost, dataStore: RustDataStore) {
    self.host = host
    self.dataStore = dataStore
  }

  public func hasStoredPassword(publicKey: Data) throws -> Bool {
    guard !publicKey.isEmpty else { return false }
    return try host.secretStore.hasPassword(forNodeKey: publicKey)
  }

  public func loginNode(
    publicKey: Data,
    role: RemoteNodeRole,
    name: String,
    password: String?,
    rememberPassword: Bool = true,
    preserveStoredWhenNotRemembered: Bool = false,
    requireAdmin: Bool = false,
    isBackground: Bool = false,
    useFloodOverride: Bool = false,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> RustRemoteLoginResult {
    let source = Self.makePasswordSource(password: password, requireStoredWhenNil: true)
    let persistence: LoginPasswordPersistence = if password == nil {
      .preserveStored
    } else if rememberPassword {
      .storeOrDelete(remember: true)
    } else if preserveStoredWhenNotRemembered {
      .preserveStored
    } else {
      .storeOrDelete(remember: false)
    }
    return try await performLogin(
      target: .node(
        publicKey: publicKey,
        role: role.rawValue,
        name: name,
        password: source,
        passwordPersistence: persistence,
        requireAdmin: requireAdmin,
        isBackground: isBackground,
        useFloodOverride: useFloodOverride
      ),
      onRetryingViaFlood: onRetryingViaFlood
    )
  }

  public func connectSensor(
    contactID: UUID,
    password: String?,
    rememberPassword: Bool = true,
    requireAdmin: Bool = true,
    useFloodOverride: Bool = false,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> RustRemoteLoginResult {
    let source = Self.makePasswordSource(password: password, requireStoredWhenNil: true)
    let persistence: LoginPasswordPersistence = password != nil
      ? .storeOrDelete(remember: rememberPassword)
      : .preserveStored
    return try await performLogin(
      target: .sensor(
        contactId: contactID.ffiBytes,
        password: source,
        passwordPersistence: persistence,
        requireAdmin: requireAdmin,
        useFloodOverride: useFloodOverride
      ),
      onRetryingViaFlood: onRetryingViaFlood
    )
  }

  public func joinRoom(
    contactID: UUID,
    password: String?,
    rememberPassword: Bool = true,
    useFloodOverride: Bool = false,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> RustRemoteLoginResult {
    let source = Self.makePasswordSource(password: password, requireStoredWhenNil: false)
    let persistence: LoginPasswordPersistence = password != nil
      ? .storeOrDelete(remember: rememberPassword)
      : .preserveStored
    return try await performLogin(
      target: .joinRoom(
        contactId: contactID.ffiBytes,
        password: source,
        passwordPersistence: persistence,
        useFloodOverride: useFloodOverride
      ),
      onRetryingViaFlood: onRetryingViaFlood
    )
  }

  public func reconnectRoom(
    sessionID: UUID,
    useFloodOverride: Bool = false,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> RustRemoteLoginResult {
    try await performLogin(
      target: .reconnectRoom(
        sessionId: sessionID.ffiBytes,
        useFloodOverride: useFloodOverride
      ),
      onRetryingViaFlood: onRetryingViaFlood
    )
  }

  public func logout(sessionID: UUID) async throws {
    do {
      try await host.dispatch(.logoutRemoteNode(sessionId: sessionID.ffiBytes))
    } catch {
      throw RustErrorBridge.mapRemoteNodeError(error)
    }
  }

  public func removeSession(sessionID: UUID) async throws {
    do {
      try await host.dispatch(.removeRemoteNodeSession(sessionId: sessionID.ffiBytes))
    } catch {
      throw RustErrorBridge.mapRemoteNodeError(error)
    }
  }

  public func sendRawCLICommand(
    sessionID: UUID,
    command: String,
    acceptsAnyResponse: Bool = false,
    timeout: Duration? = nil
  ) async throws -> String {
    let target = FfiCliTarget.session(
      sessionId: sessionID.ffiBytes,
      acceptsAnyResponse: acceptsAnyResponse
    )
    return try await performRemoteCLI(target: target, command: command, timeout: timeout)
  }

  public func sendContactCLICommand(
    contactID: UUID,
    command: String,
    timeout: Duration? = nil
  ) async throws -> String {
    try await performRemoteCLI(
      target: .contact(contactId: contactID.ffiBytes),
      command: command,
      timeout: timeout
    )
  }

  public func requestStatus(
    publicKey: Data,
    contactTypeRaw: UInt8? = nil,
    isBackground: Bool = false,
    allowFloodFallback: Bool = true
  ) async throws -> MC1Services.StatusResponse {
    let target = FfiRemoteTarget(
      publicKey: publicKey,
      isBackground: isBackground,
      allowFloodFallback: allowFloodFallback
    )
    let response = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.requestRemoteStatus(
        target: target,
        contactTypeRaw: contactTypeRaw,
        clock: clock,
        cancel: cancel
      )
    }
    return MC1Services.StatusResponse(ffi: response)
  }

  public func requestTelemetry(
    publicKey: Data,
    isBackground: Bool = false,
    allowFloodFallback: Bool = true
  ) async throws -> RustDecodedTelemetry {
    let target = FfiRemoteTarget(
      publicKey: publicKey,
      isBackground: isBackground,
      allowFloodFallback: allowFloodFallback
    )
    let decoded = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.requestRemoteTelemetry(
        target: target,
        clock: clock,
        cancel: cancel
      )
    }
    return RustDecodedTelemetry(ffi: decoded)
  }

  public func requestOwnerInfo(
    publicKey: Data,
    isBackground: Bool = false,
    allowFloodFallback: Bool = true
  ) async throws -> MC1Services.OwnerInfoResponse {
    let target = FfiRemoteTarget(
      publicKey: publicKey,
      isBackground: isBackground,
      allowFloodFallback: allowFloodFallback
    )
    let info = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.requestRemoteOwnerInfo(
        target: target,
        clock: clock,
        cancel: cancel
      )
    }
    return MC1Services.OwnerInfoResponse(ffi: info)
  }

  public func requestNeighbours(
    publicKey: Data,
    count: UInt8 = 10,
    offset: UInt16 = 0,
    orderBy: UInt8 = 0,
    pubkeyPrefixLength: UInt8 = 6,
    isBackground: Bool = false,
    allowFloodFallback: Bool = true
  ) async throws -> MC1Services.NeighboursResponse {
    let target = FfiRemoteTarget(
      publicKey: publicKey,
      isBackground: isBackground,
      allowFloodFallback: allowFloodFallback
    )
    let page = FfiNeighboursPage(count: count, offset: offset)
    let result = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.requestRemoteNeighbours(
        target: target,
        page: page,
        orderBy: orderBy,
        pubkeyPrefixLength: pubkeyPrefixLength,
        clock: clock,
        cancel: cancel
      )
    }
    return MC1Services.NeighboursResponse(ffi: result)
  }

  public func fetchAllNeighbours(
    publicKey: Data,
    orderBy: UInt8 = 0,
    pubkeyPrefixLength: UInt8 = 6,
    isBackground: Bool = false,
    allowFloodFallback: Bool = true
  ) async throws -> MC1Services.NeighboursResponse {
    let target = FfiRemoteTarget(
      publicKey: publicKey,
      isBackground: isBackground,
      allowFloodFallback: allowFloodFallback
    )
    let result = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.requestRemoteNeighbours(
        target: target,
        page: nil,
        orderBy: orderBy,
        pubkeyPrefixLength: pubkeyPrefixLength,
        clock: clock,
        cancel: cancel
      )
    }
    return MC1Services.NeighboursResponse(ffi: result)
  }

  private static let sensorListCommand = "sensor list"
  private static let sensorGetPrefix = "sensor get "
  private static let sensorValuePrefix = "> "
  private static let missingSensorValueResponse = "null"

  public func fetchSensorSettings(sessionID: UUID) async throws -> [SensorSetting] {
    var settings: [SensorSetting] = []
    var keys: Set<String> = []
    var expectedTotal: UInt32?
    var offset: UInt32 = 0
    var visitedOffsets: Set<UInt32> = []

    while visitedOffsets.insert(offset).inserted {
      try Task.checkCancellation()
      let command = offset == 0 ? Self.sensorListCommand : "\(Self.sensorListCommand) \(offset)"
      let rawResponse = try await sendRawCLICommand(
        sessionID: sessionID,
        command: command,
        acceptsAnyResponse: true
      )
      let page: SensorSettingsPage
      do {
        page = try parseSensorSettingsPage(response: rawResponse, offset: offset)
      } catch {
        throw RustErrorBridge.mapRemoteNodeError(error)
      }
      guard expectedTotal == nil || expectedTotal == page.total else {
        throw RemoteNodeError.invalidResponse
      }
      expectedTotal = page.total
      for ffiSetting in page.settings {
        let setting = SensorSetting(ffi: ffiSetting)
        guard keys.insert(setting.key).inserted else {
          throw RemoteNodeError.invalidResponse
        }
        settings.append(setting)
      }
      guard let nextOffset = page.next, nextOffset > offset else {
        break
      }
      offset = nextOffset
    }
    return settings
  }

  public func setSensorSetting(
    sessionID: UUID,
    setting: SensorSetting,
    value: String
  ) async throws -> SensorSetting {
    let command = try setting.command(setting: value)
    let response: String
    do {
      response = try await sendRawCLICommand(
        sessionID: sessionID,
        command: command,
        acceptsAnyResponse: true
      )
    } catch RemoteNodeError.timeout, RemoteNodeError.sessionError {
      throw RemoteNodeError.sensorOutcomeUnknown
    }
    do {
      try validateSensorSettingReply(response: response)
    } catch {
      let mapped = RustErrorBridge.mapRemoteNodeError(error)
      if case RemoteNodeError.sensorSettingRejected = mapped {
        throw RemoteNodeError.sensorSettingRejected
      }
      throw RemoteNodeError.sensorOutcomeUnknown
    }
    do {
      let verified = try await sendRawCLICommand(
        sessionID: sessionID,
        command: Self.sensorGetPrefix + setting.key,
        acceptsAnyResponse: true
      )
      guard try Self.parseSensorGetValue(verified) == value else {
        throw RemoteNodeError.sensorOutcomeUnknown
      }
      return SensorSetting(key: setting.key, value: value)
    } catch is CancellationError {
      throw CancellationError()
    } catch RemoteNodeError.cancelled {
      throw RemoteNodeError.cancelled
    } catch {
      throw RemoteNodeError.sensorOutcomeUnknown
    }
  }

  private static func parseSensorGetValue(_ response: String) throws -> String? {
    if response == missingSensorValueResponse {
      return nil
    }
    guard response.hasPrefix(sensorValuePrefix) else {
      throw RemoteNodeError.invalidResponse
    }
    return String(response.dropFirst(sensorValuePrefix.count))
  }

  public func rebootSensor(sessionID: UUID) async throws {
    _ = try await sendRawCLICommand(
      sessionID: sessionID,
      command: "reboot",
      acceptsAnyResponse: true
    )
  }

  private func performLogin(
    target: FfiRemoteLoginTarget,
    onRetryingViaFlood: (@Sendable () -> Void)?
  ) async throws -> RustRemoteLoginResult {
    let observer = onRetryingViaFlood.map(FloodRetryBridgeObserver.init)
    let outcome = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.loginRemote(
        target: target,
        onFloodRetry: observer,
        clock: clock,
        cancel: cancel
      )
    }
    return try RustRemoteLoginResult(ffi: outcome)
  }

  private func performRemoteCLI(
    target: FfiCliTarget,
    command: String,
    timeout: Duration?
  ) async throws -> String {
    let timeoutMs = timeout.map(Self.durationToMilliseconds)
    return try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.sendRemoteCli(
        target: target,
        command: command,
        timeoutMs: timeoutMs,
        clock: clock,
        cancel: cancel
      )
    }
  }

  private static func makePasswordSource(
    password: String?,
    requireStoredWhenNil: Bool
  ) -> LoginPasswordSource {
    if let password {
      return .explicit(Data(password.utf8))
    }
    return requireStoredWhenNil ? .storedRequired : .storedOrEmpty
  }

  private static func durationToMilliseconds(_ duration: Duration) -> UInt64 {
    let (seconds, attoseconds) = duration.components
    guard seconds >= 0 else { return 1 }
    let wholeMs = UInt64(seconds) * 1000
    let fracMs = UInt64(max(0, attoseconds) / 1_000_000_000_000_000)
    return max(1, wholeMs + fracMs)
  }
}

public final class RustRoomServerFacade: Sendable {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let remoteNodeFacade: RustRemoteNodeFacade

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore,
    remoteNodeFacade: RustRemoteNodeFacade
  ) {
    self.host = host
    self.dataStore = dataStore
    self.remoteNodeFacade = remoteNodeFacade
  }

  public func joinRoom(
    contactID: UUID,
    password: String?,
    rememberPassword: Bool = true,
    useFloodOverride: Bool = false,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> RustRemoteLoginResult {
    try await remoteNodeFacade.joinRoom(
      contactID: contactID,
      password: password,
      rememberPassword: rememberPassword,
      useFloodOverride: useFloodOverride,
      onRetryingViaFlood: onRetryingViaFlood
    )
  }

  public func reconnectRoom(
    sessionID: UUID,
    useFloodOverride: Bool = false,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> RustRemoteLoginResult {
    try await remoteNodeFacade.reconnectRoom(
      sessionID: sessionID,
      useFloodOverride: useFloodOverride,
      onRetryingViaFlood: onRetryingViaFlood
    )
  }

  public func leaveRoom(sessionID: UUID) async throws {
    let rawID = sessionID.ffiBytes
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.leaveRoom(sessionId: rawID, clock: clock)
      }
    } catch {
      throw RustErrorBridge.mapRemoteNodeError(error)
    }
  }

  public func refreshMessages(sessionID: UUID) async throws {
    let rawID = sessionID.ffiBytes
    try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.refreshRoomMessages(
        sessionId: rawID,
        clock: clock,
        cancel: cancel
      )
    }
  }

  @discardableResult
  public func postMessage(
    sessionID: UUID,
    messageID: UUID = UUID(),
    text: String
  ) async throws -> UUID {
    let rawSessionID = sessionID.ffiBytes
    let rawMessageID = messageID.ffiBytes
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.sendRoomMessage(
          sessionId: rawSessionID,
          messageId: rawMessageID,
          text: text,
          clock: clock
        )
      }
      return messageID
    } catch {
      throw RustErrorBridge.mapRemoteNodeError(error)
    }
  }

  public func retryMessage(messageID: UUID) async throws {
    let rawMessageID = messageID.ffiBytes
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.retryRoomMessage(messageId: rawMessageID, clock: clock)
      }
    } catch {
      throw RustErrorBridge.mapRemoteNodeError(error)
    }
  }

  public func fetchMessages(
    radioID: UUID,
    sessionID: UUID,
    limit: Int? = nil,
    offset: Int? = nil
  ) async throws -> [RoomMessageDTO] {
    try await dataStore.fetchRoomMessages(
      radioID: radioID,
      sessionID: sessionID,
      limit: limit,
      offset: offset
    )
  }

  public func markAsRead(sessionID: UUID) async throws {
    try await dataStore.resetRoomUnreadCount(sessionID)
  }
}

public final class RustSettingsFacade: Sendable {
  public let host: RustRuntimeHost

  public init(host: RustRuntimeHost) {
    self.host = host
  }

  public func getBattery() async throws -> MC1Services.BatteryInfo {
    do {
      let ffi = try await host.runAsyncOp { runtime, clock in
        try await runtime.getBattery(clock: clock)
      }
      return MC1Services.BatteryInfo(ffi: ffi)
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  public func getStatsRadio() async throws -> MC1Services.RadioStats {
    do {
      let ffi = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.getStatsRadio(clock: clock, cancel: cancel)
      }
      return MC1Services.RadioStats(ffi: ffi)
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  public func getTime() async throws -> Date {
    do {
      let seconds = try await host.runAsyncOp { runtime, clock in
        try await runtime.getTime(clock: clock)
      }
      return Date(timeIntervalSince1970: TimeInterval(seconds))
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  public func setTime(_ date: Date = .now) async throws {
    let unixSecs = UInt32(clamping: max(0, Int64(date.timeIntervalSince1970)))
    try await applyWrite(.setTime(unixSecs: unixSecs))
  }

  public func queryDevice() async throws -> MC1Services.DeviceCapabilities {
    do {
      let ffi = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.queryDevice(clock: clock, cancel: cancel)
      }
      return MC1Services.DeviceCapabilities(ffi: ffi)
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  public func getSelfTelemetry() async throws -> RustDecodedTelemetry {
    do {
      let ffi = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.getSelfTelemetry(clock: clock, cancel: cancel)
      }
      return RustDecodedTelemetry(ffi: ffi)
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  public func getCustomVars() async throws -> [String: String] {
    do {
      return try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.getCustomVars(clock: clock, cancel: cancel)
      }
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  public func setCustomVar(key: String, value: String) async throws {
    try await applyWrite(.setCustomVar(key: key, value: value))
  }

  public func refreshDeviceInfo() async throws -> MC1Services.SelfInfo {
    do {
      let ffi = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.refreshDeviceInfo(clock: clock, cancel: cancel)
      }
      return MC1Services.SelfInfo(ffi: ffi)
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  public func getDefaultFloodScope() async throws -> String? {
    do {
      return try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.getDefaultFloodScope(clock: clock, cancel: cancel)
      }
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  @discardableResult
  public func setDefaultFloodScopeVerified(_ name: String?) async throws -> String? {
    do {
      return try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.setDefaultFloodScope(name: name, clock: clock, cancel: cancel)
      }
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  @discardableResult
  public func setPathHashModeVerified(_ mode: UInt8) async throws -> UInt8 {
    do {
      return try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.setPathHashMode(mode: mode, clock: clock, cancel: cancel)
      }
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  @discardableResult
  public func setDeviceGPSEnabledVerified(
    _ enabled: Bool
  ) async throws -> (isSupported: Bool, isEnabled: Bool) {
    do {
      let state = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.setDeviceGpsEnabled(enabled: enabled, clock: clock, cancel: cancel)
      }
      return (isSupported: state.isSupported, isEnabled: state.isEnabled)
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  public func getAutoAddConfig() async throws -> MC1Services.AutoAddConfig {
    do {
      let config = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.getAutoAddConfig(clock: clock, cancel: cancel)
      }
      return MC1Services.AutoAddConfig(ffi: config)
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  @discardableResult
  public func setAutoAddConfigVerified(
    _ config: MC1Services.AutoAddConfig
  ) async throws -> MC1Services.AutoAddConfig {
    let ffiConfig = config.ffiValue
    do {
      let updated = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.setAutoAddConfig(config: ffiConfig, clock: clock, cancel: cancel)
      }
      return MC1Services.AutoAddConfig(ffi: updated)
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  public func runCliCommand(_ command: String) async throws -> String {
    do {
      return try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.runRadioCliCommand(
          command: command,
          clock: clock,
          cancel: cancel
        )
      }
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  public func applyRadioPresetVerified(presetID: String) async throws {
    try await applyWrite(.applyRadioPreset(presetId: presetID))
  }

  public func setRadioParamsVerified(
    frequencyKHz: UInt32,
    bandwidthHz: UInt32,
    spreadingFactor: UInt8,
    codingRate: UInt8,
    clientRepeat: Bool? = nil,
    appliedRadioPresetID: String? = nil,
    preserveLiveRepeat: Bool = false
  ) async throws {
    try await applyWrite(
      .setRadioParams(
        frequencyKhz: frequencyKHz,
        bandwidthHz: bandwidthHz,
        spreadingFactor: spreadingFactor,
        codingRate: codingRate,
        clientRepeat: clientRepeat,
        appliedRadioPresetId: appliedRadioPresetID,
        preserveLiveRepeat: preserveLiveRepeat
      )
    )
  }

  public func setRadioFrequencyVerified(
    frequencyKHz: UInt32,
    clientRepeat: Bool? = nil
  ) async throws {
    try await applyWrite(
      .setRadioFrequency(frequencyKhz: frequencyKHz, clientRepeat: clientRepeat)
    )
  }

  public func setTxPowerVerified(_ power: Int8) async throws {
    try await applyWrite(.setTxPower(power: power))
  }

  public func setNodeNameVerified(_ name: String) async throws {
    try await applyWrite(.setNodeName(name: name))
  }

  public func setLocationVerified(latitude: Double, longitude: Double) async throws {
    try await applyWrite(.setLocation(latitude: latitude, longitude: longitude, manual: false))
  }

  public func setManualLocationVerified(latitude: Double, longitude: Double) async throws {
    try await applyWrite(.setLocation(latitude: latitude, longitude: longitude, manual: true))
  }

  public func setLatitudeVerified(_ latitude: Double) async throws {
    try await applyWrite(.setLatitude(latitude: latitude))
  }

  public func setLongitudeVerified(_ longitude: Double) async throws {
    try await applyWrite(.setLongitude(longitude: longitude))
  }

  public func setBlePin(_ pin: UInt32) async throws {
    try await applyWrite(.setDevicePin(pin: pin))
  }

  public func setOtherParamsVerified(_ intent: MC1Services.OtherParamsIntent) async throws {
    try await applyWrite(.applyOtherParams(intent: intent.ffiValue))
  }

  public func sendSelfAdvertisement(flood: Bool = true) async throws {
    try await applyWrite(.sendAdvertisement(flood: flood))
  }

  public func powerOff() async throws {
    try await applyWrite(.powerOff)
  }

  public func reboot() async throws {
    try await applyWrite(.reboot)
  }

  public func beginRadioErase(
    deviceID: UUID,
    radioID: UUID,
    isFactoryReset: Bool
  ) async throws {
    do {
      try await host.dispatch(
        .beginRadioErase(
          deviceId: deviceID.ffiBytes,
          radioId: radioID.ffiBytes,
          isFactoryReset: isFactoryReset
        )
      )
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  public func readRadioWiFiCredentials() async throws -> RustRadioWiFiCredentials {
    do {
      let credentials = try await host.runAsyncOp { runtime, clock in
        try await runtime.readRadioWifiCredentials(clock: clock)
      }
      return RustRadioWiFiCredentials(ffi: credentials)
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  public func setRadioWiFiEnabled(_ enabled: Bool) async throws {
    try await applyWrite(.setWiFiEnabled(enabled: enabled))
  }

  public func saveRadioWiFiCredentials(ssid: String?, password: String?) async throws {
    let encodedPassword = password.map { Data($0.utf8) }
    try await applyWrite(.saveWiFiCredentials(ssid: ssid, password: encodedPassword))
  }

  public func clearRadioWiFi() async throws {
    try await applyWrite(.clearWiFi)
  }

  public func importIdentityKey(_ privateKey64: Data) async throws {
    do {
      try await host.runWrite { [host] runtime in
        try runtime.importIdentityKey(privateKey64: privateKey64, clock: host.currentClock())
      }
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  public func sendTrace(
    tag: UInt32? = nil,
    authCode: UInt32 = 0,
    flags: UInt8 = 0,
    path: Data
  ) async throws -> MC1Services.MessageSentInfo {
    let resolvedTag = tag ?? host.nextTraceTag()
    do {
      let sent = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.sendTrace(
          tag: resolvedTag,
          authCode: authCode,
          flags: flags,
          path: path,
          clock: clock,
          cancel: cancel
        )
      }
      return MC1Services.MessageSentInfo(ffi: sent)
    } catch {
      throw RustErrorBridge.mapMeshCoreError(error)
    }
  }

  @discardableResult
  public func sendNodeDiscoverRequest(
    filter: UInt8,
    prefixOnly: Bool = false,
    tag: UInt32? = nil,
    since: UInt32? = nil
  ) async throws -> UInt32 {
    let resolvedTag = tag ?? host.nextTraceTag()
    do {
      return try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.sendNodeDiscoverRequest(
          filter: filter,
          prefixOnly: prefixOnly,
          tag: resolvedTag,
          sinceSecs: since,
          clock: clock,
          cancel: cancel
        )
      }
    } catch {
      throw RustErrorBridge.mapMeshCoreError(error)
    }
  }

  public func discoverRegions(
    knownRegions: [String],
    tag: UInt32? = nil
  ) async -> RegionDiscoveryService.Outcome {
    let resolvedTag = tag ?? host.nextTraceTag()
    do {
      let outcome = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.discoverRegions(
          knownRegions: knownRegions,
          tag: resolvedTag,
          clock: clock,
          cancel: cancel
        )
      }
      return RegionDiscoveryService.Outcome(ffi: outcome)
    } catch {
      return .sendFailed
    }
  }

  public func setRemoteFloodFallbackEnabled(_ enabled: Bool) async throws {
    do {
      try await host.dispatch(.setRemoteFloodFallbackEnabled(enabled: enabled))
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  public func triggerFullSync(forceFullSync: Bool = false) async throws {
    do {
      try await host.dispatch(.triggerFullSync(forceFullSync: forceFullSync))
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  private func applyWrite(_ write: FfiRadioWrite) async throws {
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.applyRadioWrite(write: write, clock: clock)
      }
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }
}

private final class ConfigImportProgressBridgeObserver: FfiConfigImportProgressObserver {
  private let callback: @Sendable (ImportProgress) -> Void

  init(callback: @escaping @Sendable (ImportProgress) -> Void) {
    self.callback = callback
  }

  func onProgress(step: ConfigImportStep, current: UInt32, total: UInt32) {
    callback(
      ImportProgress(
        step: ImportStep(ffi: step),
        current: Int(current),
        total: Int(total)
      )
    )
  }
}

public final class RustNodeConfigFacade: Sendable {
  public let host: RustRuntimeHost

  public init(host: RustRuntimeHost) {
    self.host = host
  }

  public func exportConfigJSON(sections: ConfigSections) async throws -> String {
    let ffiSections = sections.ffiValue
    do {
      return try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.exportNodeConfig(
          sections: ffiSections,
          clock: clock,
          cancel: cancel
        )
      }
    } catch {
      throw RustErrorBridge.mapNodeConfigError(error)
    }
  }

  public func exportConfig(sections: ConfigSections) async throws -> MeshCoreNodeConfig {
    let json = try await exportConfigJSON(sections: sections)
    return try JSONDecoder().decode(MeshCoreNodeConfig.self, from: Data(json.utf8))
  }

  public func previewImportJSON(
    _ nodeConfigJSON: String,
    sections: ConfigSections
  ) async throws -> ImportPreview {
    let ffiSections = sections.ffiValue
    do {
      let overwritesExisting = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.previewNodeConfigImport(
          nodeConfigJson: nodeConfigJSON,
          sections: ffiSections,
          clock: clock,
          cancel: cancel
        )
      }
      return ImportPreview(channelsOverwriteExisting: overwritesExisting)
    } catch {
      throw RustErrorBridge.mapNodeConfigError(error)
    }
  }

  public func previewImport(
    _ config: MeshCoreNodeConfig,
    sections: ConfigSections
  ) async throws -> ImportPreview {
    let json = try Self.encodeNodeConfig(config)
    return try await previewImportJSON(json, sections: sections)
  }

  public func importConfigJSON(
    _ nodeConfigJSON: String,
    sections: ConfigSections,
    onProgress: (@Sendable (ImportProgress) -> Void)? = nil
  ) async throws {
    let ffiSections = sections.ffiValue
    let observer = onProgress.map(ConfigImportProgressBridgeObserver.init)
    do {
      try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.importNodeConfig(
          nodeConfigJson: nodeConfigJSON,
          sections: ffiSections,
          progress: observer,
          clock: clock,
          cancel: cancel
        )
      }
    } catch {
      throw RustErrorBridge.mapNodeConfigError(error)
    }
  }

  public func importConfig(
    _ config: MeshCoreNodeConfig,
    sections: ConfigSections,
    onProgress: (@Sendable (ImportProgress) -> Void)? = nil
  ) async throws {
    let json = try Self.encodeNodeConfig(config)
    try await importConfigJSON(json, sections: sections, onProgress: onProgress)
  }

  private static func encodeNodeConfig(_ config: MeshCoreNodeConfig) throws -> String {
    let encoder = JSONEncoder()
    encoder.outputFormatting = .sortedKeys
    let data = try encoder.encode(config)
    return String(decoding: data, as: UTF8.self)
  }
}

public final class RustRxLogFacade: Sendable {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore

  public init(host: RustRuntimeHost, dataStore: RustDataStore) {
    self.host = host
    self.dataStore = dataStore
  }

  public func entryStream() -> AsyncStream<RxLogEntryDTO> {
    let rawStream = host.rxLogEntries()
    return AsyncStream(bufferingPolicy: .bufferingNewest(RustRuntimeHost.rxLogBufferCapacity)) { continuation in
      let task = Task {
        for await raw in rawStream {
          continuation.yield(RxLogEntryDTO(ffi: raw))
        }
        continuation.finish()
      }
      continuation.onTermination = { _ in
        task.cancel()
      }
    }
  }

  public func fetchEntries(
    radioID: UUID,
    limit: Int = 500,
    offset: Int = 0
  ) async throws -> [RxLogEntryDTO] {
    try await dataStore.fetchRxLogEntries(radioID: radioID, limit: limit, offset: offset)
  }

  public func clearEntries(radioID: UUID) async throws {
    try await dataStore.clearRxLogEntries(radioID: radioID)
  }
}

public enum RustKeyGenerationFacade {
  private static let seedByteCount = 32
  private static let keygenQueue = DispatchQueue(
    label: "com.mc1.rust.keygen",
    qos: .userInitiated,
    attributes: .concurrent
  )

  public static func generateIdentity(
    hexPrefix: String?,
    host: RustRuntimeHost? = nil
  ) async throws -> (expandedPrivateKey: Data, publicKey: Data) {
    let normalized = hexPrefix?.uppercased()
    if let normalized, normalized.count >= 2,
       normalized.hasPrefix("00") || normalized.hasPrefix("FF") {
      throw KeyGenerationError.reservedPrefix
    }

    var seed = Data(count: seedByteCount)
    let status = seed.withUnsafeMutableBytes { rawBuffer -> OSStatus in
      guard let base = rawBuffer.baseAddress else { return errSecParam }
      return SecRandomCopyBytes(kSecRandomDefault, seedByteCount, base)
    }
    guard status == errSecSuccess else {
      throw KeyGenerationError.randomGenerationFailed
    }
    let seedCopy = seed

    let run: (FfiCancelToken) async throws -> (expandedPrivateKey: Data, publicKey: Data) = { cancelToken in
      try await withCheckedThrowingContinuation { continuation in
        keygenQueue.async {
          do {
            let generated = try generateVanityKeypair(
              seed32: seedCopy,
              prefixHex: normalized,
              cancel: cancelToken
            )
            continuation.resume(
              returning: (
                expandedPrivateKey: generated.expandedPrivateKey,
                publicKey: generated.publicKey
              )
            )
          } catch FfiError.Cancelled {
            continuation.resume(throwing: CancellationError())
          } catch FfiError.InvalidArgument {
            continuation.resume(throwing: KeyGenerationError.invalidKey)
          } catch FfiError.Keygen {
            continuation.resume(throwing: KeyGenerationError.maxAttemptsExceeded)
          } catch {
            continuation.resume(throwing: KeyGenerationError.maxAttemptsExceeded)
          }
        }
      }
    }

    if let host {
      return try await host.withBackgroundCancelToken(run)
    }
    return try await RustRuntimeHost.withCancelToken(run)
  }
}

public struct RustServiceFacades: Sendable {
  public let dataStore: RustDataStore
  public let backupService: RustBackupService
  public let messageFacade: RustMessageFacade
  public let contactFacade: RustContactFacade
  public let channelFacade: RustChannelFacade
  public let remoteNodeFacade: RustRemoteNodeFacade
  public let roomServerFacade: RustRoomServerFacade
  public let settingsFacade: RustSettingsFacade
  public let nodeConfigFacade: RustNodeConfigFacade
  public let rxLogFacade: RustRxLogFacade

  public init(host: RustRuntimeHost, dataStore: RustDataStore? = nil) {
    let store = dataStore ?? RustDataStore(host: host)
    let remote = RustRemoteNodeFacade(host: host, dataStore: store)
    self.dataStore = store
    backupService = RustBackupService(host: host)
    messageFacade = RustMessageFacade(host: host, dataStore: store)
    contactFacade = RustContactFacade(host: host, dataStore: store)
    channelFacade = RustChannelFacade(host: host, dataStore: store)
    remoteNodeFacade = remote
    roomServerFacade = RustRoomServerFacade(host: host, dataStore: store, remoteNodeFacade: remote)
    settingsFacade = RustSettingsFacade(host: host)
    nodeConfigFacade = RustNodeConfigFacade(host: host)
    rxLogFacade = RustRxLogFacade(host: host, dataStore: store)
  }
}
