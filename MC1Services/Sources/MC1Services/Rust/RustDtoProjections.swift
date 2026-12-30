import Foundation
internal import MC1FFIBindings

public struct RustNeighborBaseline: Sendable, Equatable {
  public let previousSnapshot: NodeStatusSnapshotDTO?
  public let seenPrefixes: Set<Data>

  public init(previousSnapshot: NodeStatusSnapshotDTO?, seenPrefixes: Set<Data>) {
    self.previousSnapshot = previousSnapshot
    self.seenPrefixes = seenPrefixes
  }
}

public struct RustWatchlistFailure: Sendable, Equatable {
  public enum Kind: Sendable, Equatable {
    case noReply
    case deviceLocked
    case other
  }

  public let contactID: UUID
  public let kind: Kind
  public let failedAt: Date

  public init(contactID: UUID, kind: Kind, failedAt: Date) {
    self.contactID = contactID
    self.kind = kind
    self.failedAt = failedAt
  }
}

enum RustUtf8HighlightBridge {
  static func utf8SpanToUtf16Range(
    in text: String,
    byteOffset: UInt32,
    byteLength: UInt32
  ) -> NSRange? {
    guard byteLength > 0 else { return nil }
    let startByte = Int(byteOffset)
    let (endByte, overflow) = startByte.addingReportingOverflow(Int(byteLength))
    guard !overflow, startByte >= 0, endByte <= text.utf8.count else {
      return nil
    }

    var currentUtf8 = 0
    var currentUtf16 = 0
    var resolvedStartUtf16: Int?

    for scalar in text.unicodeScalars {
      if currentUtf8 == startByte {
        resolvedStartUtf16 = currentUtf16
      }
      currentUtf8 += scalar.utf8.count
      currentUtf16 += scalar.utf16.count
      if currentUtf8 == endByte {
        guard let startUtf16 = resolvedStartUtf16 else { return nil }
        return NSRange(location: startUtf16, length: currentUtf16 - startUtf16)
      }
      if currentUtf8 > endByte {
        return nil
      }
    }
    return nil
  }

  static func utf16RangeToUtf8Highlight(
    in text: String,
    range: NSRange
  ) -> MC1FFIBindings.TextRuleHighlight? {
    guard range.location != NSNotFound, range.location >= 0, range.length > 0 else {
      return nil
    }
    let (endUtf16, overflow) = range.location.addingReportingOverflow(range.length)
    guard !overflow, endUtf16 <= text.utf16.count else {
      return nil
    }

    var currentUtf8 = 0
    var currentUtf16 = 0
    var resolvedStartUtf8: Int?

    for scalar in text.unicodeScalars {
      if currentUtf16 == range.location {
        resolvedStartUtf8 = currentUtf8
      }
      currentUtf8 += scalar.utf8.count
      currentUtf16 += scalar.utf16.count
      if currentUtf16 == endUtf16 {
        guard let startUtf8 = resolvedStartUtf8,
              let location = UInt32(exactly: startUtf8),
              let length = UInt32(exactly: currentUtf8 - startUtf8) else {
          return nil
        }
        return MC1FFIBindings.TextRuleHighlight(location: location, length: length)
      }
      if currentUtf16 > endUtf16 {
        return nil
      }
    }
    return nil
  }
}

private func decodeRequiredUUID(_ bytes: Data) throws -> UUID {
  guard let uuid = UUID(ffiBytes: bytes) else {
    throw PersistenceStoreError.fetchFailed("Invalid UUID bytes in Rust FFI payload.")
  }
  return uuid
}

extension MC1Services.PairingState {
  init(ffi: MC1FFIBindings.PairingState) {
    switch ffi {
    case .paired: self = .paired
    case .ghost: self = .ghost
    case .importedUnpaired: self = .importedUnpaired
    }
  }
}

extension ConnectionMethod {
  init?(ffi: MC1FFIBindings.RadioEndpoint) {
    switch ffi {
    case let .bluetooth(address, displayName):
      guard case let .coreBluetoothUuid(peripheralUuid) = address,
            let uuid = UUID(ffiBytes: peripheralUuid) else {
        return nil
      }
      self = .bluetooth(peripheralUUID: uuid, displayName: displayName)
    case let .wifi(wifi):
      self = .wifi(host: wifi.host, port: wifi.port, displayName: wifi.displayName)
    }
  }

  var ffiRadioEndpoint: MC1FFIBindings.RadioEndpoint {
    switch self {
    case let .bluetooth(peripheralUUID, displayName):
      .bluetooth(address: .coreBluetoothUuid(peripheralUUID.ffiBytes), displayName: displayName)
    case let .wifi(host, port, displayName):
      .wifi(MC1FFIBindings.WifiEndpoint(displayName: displayName, host: host, port: port))
    }
  }
}

extension DeviceDTO {
  init(ffi: MC1FFIBindings.DeviceDto) throws {
    try self.init(
      radioID: decodeRequiredUUID(ffi.radioId),
      publicKey: ffi.publicKey,
      nodeName: ffi.nodeName,
      firmwareVersion: ffi.firmwareVersion,
      firmwareVersionString: ffi.firmwareVersionString,
      manufacturerName: ffi.manufacturerName,
      buildDate: ffi.buildDate,
      maxContacts: ffi.maxContacts,
      maxChannels: ffi.maxChannels,
      frequency: ffi.frequency,
      bandwidth: ffi.bandwidth,
      spreadingFactor: ffi.spreadingFactor,
      codingRate: ffi.codingRate,
      txPower: ffi.txPower,
      maxTxPower: ffi.maxTxPower,
      latitude: ffi.latitude,
      longitude: ffi.longitude,
      blePin: ffi.blePin,
      clientRepeat: ffi.clientRepeat,
      pathHashMode: ffi.pathHashMode,
      defaultFloodScopeName: ffi.defaultFloodScopeName,
      preRepeatFrequency: ffi.preRepeatFrequency,
      preRepeatBandwidth: ffi.preRepeatBandwidth,
      preRepeatSpreadingFactor: ffi.preRepeatSpreadingFactor,
      preRepeatCodingRate: ffi.preRepeatCodingRate,
      manualAddContacts: ffi.manualAddContacts,
      autoAddConfig: ffi.autoAddConfig,
      autoAddMaxHops: ffi.autoAddMaxHops,
      multiAcks: ffi.multiAcks,
      telemetryModeBase: ffi.telemetryModeBase,
      telemetryModeLoc: ffi.telemetryModeLoc,
      telemetryModeEnv: ffi.telemetryModeEnv,
      advertLocationPolicy: ffi.advertLocationPolicy,
      lastConnected: Date(timeIntervalSince1970: ffi.lastConnected),
      lastContactSync: ffi.lastContactSync,
      pairingState: MC1Services.PairingState(ffi: ffi.pairingState),
      ocvPreset: ffi.ocvPreset,
      customOCVArrayString: ffi.customOcvArrayString,
      connectionMethods: ffi.endpoints.compactMap(ConnectionMethod.init(ffi:)),
      knownRegions: ffi.knownRegions,
      appliedRadioPresetID: ffi.appliedRadioPresetId
    )
  }
}

extension TextRulesPreference.Kind {
  init(ffi: MC1FFIBindings.TextRulesKind) {
    switch ffi {
    case .publicChannel: self = .publicChannel
    case .hashtagChannel: self = .hashtagChannel
    case .privateChannel: self = .privateChannel
    case .directMessage: self = .directMessage
    case .room: self = .room
    }
  }

  var ffiValue: MC1FFIBindings.TextRulesKind {
    switch self {
    case .publicChannel: .publicChannel
    case .hashtagChannel: .hashtagChannel
    case .privateChannel: .privateChannel
    case .directMessage: .directMessage
    case .room: .room
    }
  }
}

extension TextRulesPreference.Key {
  init?(ffi: MC1FFIBindings.TextRulesKey) {
    guard let radioID = UUID(ffiBytes: ffi.radioId),
          let conversationID = UUID(ffiBytes: ffi.conversationId) else {
      return nil
    }
    self.init(radioID: radioID, conversationID: conversationID)
  }

  var ffiValue: MC1FFIBindings.TextRulesKey {
    MC1FFIBindings.TextRulesKey(
      radioId: radioID.ffiBytes,
      conversationId: conversationID.ffiBytes
    )
  }
}

extension TextRulesPreference.Selection {
  init(ffi: MC1FFIBindings.TextRulesSelection) {
    switch ffi {
    case .off:
      self = .off
    case .all:
      self = .all
    case let .fixed(keys):
      self = .fixed(Set(keys.compactMap(TextRulesPreference.Key.init(ffi:))))
    }
  }

  var ffiValue: MC1FFIBindings.TextRulesSelection {
    switch self {
    case .off:
      return .off
    case .all:
      return .all
    case let .fixed(keys):
      let sorted = keys.sorted {
        if $0.radioID.uuidString != $1.radioID.uuidString {
          return $0.radioID.uuidString < $1.radioID.uuidString
        }
        return $0.conversationID.uuidString < $1.conversationID.uuidString
      }
      return .fixed(sorted.map(\.ffiValue))
    }
  }
}

extension TextRulesPreference.Rule.LookIn {
  init(ffi: MC1FFIBindings.TextRuleLookIn) {
    switch ffi {
    case .message: self = .message
    case .sender: self = .sender
    case .messageOrSender: self = .messageOrSender
    }
  }

  var ffiValue: MC1FFIBindings.TextRuleLookIn {
    switch self {
    case .message: .message
    case .sender: .sender
    case .messageOrSender: .messageOrSender
    }
  }
}

extension TextRulesPreference.Rule.Match {
  init(ffi: MC1FFIBindings.TextRuleMatchKind) {
    switch ffi {
    case .contains: self = .contains
    case .wholeField: self = .wholeField
    }
  }

  var ffiValue: MC1FFIBindings.TextRuleMatchKind {
    switch self {
    case .contains: .contains
    case .wholeField: .wholeField
    }
  }
}

extension TextRulesPreference.Rule {
  init(ffi: MC1FFIBindings.TextRule) throws {
    try self.init(
      id: decodeRequiredUUID(ffi.id),
      phrase: ffi.phrase,
      lookIn: LookIn(ffi: ffi.lookIn),
      match: Match(ffi: ffi.matchKind)
    )
  }

  var ffiValue: MC1FFIBindings.TextRule {
    MC1FFIBindings.TextRule(
      id: id.ffiBytes,
      phrase: phrase,
      lookIn: lookIn.ffiValue,
      matchKind: match.ffiValue
    )
  }
}

extension TextRulesPreference.RuleMatch {
  init(ffi: MC1FFIBindings.TextRuleMatch, body: String, sender: String?) throws {
    let bodyHighlights = ffi.bodyHighlights.compactMap { span in
      RustUtf8HighlightBridge.utf8SpanToUtf16Range(
        in: body,
        byteOffset: span.location,
        byteLength: span.length
      ).map(Highlight.init)
    }
    let senderHighlights: [Highlight] = if let sender {
      ffi.senderHighlights.compactMap { span in
        RustUtf8HighlightBridge.utf8SpanToUtf16Range(
          in: sender,
          byteOffset: span.location,
          byteLength: span.length
        ).map(Highlight.init)
      }
    } else {
      []
    }
    try self.init(
      rule: TextRulesPreference.Rule(ffi: ffi.rule),
      bodyHighlights: bodyHighlights,
      senderHighlights: senderHighlights
    )
  }

  func ffiValue(body: String, sender: String?) -> MC1FFIBindings.TextRuleMatch {
    let ffiBodyHighlights = bodyHighlights.compactMap { highlight in
      RustUtf8HighlightBridge.utf16RangeToUtf8Highlight(in: body, range: highlight.nsRange)
    }
    let ffiSenderHighlights: [MC1FFIBindings.TextRuleHighlight] = if let sender {
      senderHighlights.compactMap { highlight in
        RustUtf8HighlightBridge.utf16RangeToUtf8Highlight(in: sender, range: highlight.nsRange)
      }
    } else {
      []
    }
    return MC1FFIBindings.TextRuleMatch(
      rule: rule.ffiValue,
      bodyHighlights: ffiBodyHighlights,
      senderHighlights: ffiSenderHighlights
    )
  }
}

extension TextRulesPreference {
  init(ffi: MC1FFIBindings.TextRulesPreference) throws {
    self.init()
    for kind in Kind.allCases {
      if let ffiSelection = ffi.selections[kind.ffiValue] {
        setSelection(Selection(ffi: ffiSelection), for: kind)
      } else {
        setSelection(.off, for: kind)
      }
    }
    for rule in ffi.rules {
      try append(Rule(ffi: rule))
    }
  }

  var ffiValue: MC1FFIBindings.TextRulesPreference {
    var map: [MC1FFIBindings.TextRulesKind: MC1FFIBindings.TextRulesSelection] = [:]
    for kind in Kind.allCases {
      map[kind.ffiValue] = selection(for: kind).ffiValue
    }
    return MC1FFIBindings.TextRulesPreference(
      selections: map,
      rules: rules.map(\.ffiValue)
    )
  }
}

extension TextRulesPreference.Conversation {
  init?(ffi: MC1FFIBindings.TextRulesConversation) {
    guard let key = TextRulesPreference.Key(ffi: ffi.key) else { return nil }
    self.init(
      key: key,
      kind: TextRulesPreference.Kind(ffi: ffi.kind),
      name: ffi.name,
      radioName: ffi.radioName
    )
  }
}

extension RecentlyBlockedMessageDTO {
  init?(ffi: MC1FFIBindings.RecentlyBlockedMessageDto) {
    guard let ruleMatch = ffi.ruleMatch,
          let id = UUID(ffiBytes: ffi.id),
          let radioID = UUID(ffiBytes: ffi.radioId),
          let match = try? TextRulesPreference.RuleMatch(ffi: ruleMatch, body: ffi.body, sender: ffi.sender) else {
      return nil
    }
    let identity = Identity(
      radioID: radioID,
      conversationID: ffi.conversationId.flatMap(UUID.init(ffiBytes:)),
      senderPrefix: ffi.senderPrefix,
      senderTimestamp: ffi.senderTimestamp,
      textType: ffi.textTypeRawValue,
      wireText: ffi.wireText
    )
    self.init(
      id: id,
      identity: identity,
      arrivedAt: Date(timeIntervalSince1970: ffi.arrivedAt),
      body: ffi.body,
      sender: ffi.sender,
      conversationName: ffi.conversationName,
      radioName: ffi.radioName,
      match: match,
      contactID: ffi.contactId.flatMap(UUID.init(ffiBytes:))
    )
  }

  var ffiValue: MC1FFIBindings.RecentlyBlockedMessageDto {
    MC1FFIBindings.RecentlyBlockedMessageDto(
      id: id.ffiBytes,
      radioId: identity.radioID.ffiBytes,
      conversationId: identity.conversationID?.ffiBytes,
      senderPrefix: identity.senderPrefix,
      senderTimestamp: identity.senderTimestamp,
      textTypeRawValue: identity.textType,
      wireText: identity.wireText,
      arrivedAt: arrivedAt.timeIntervalSince1970,
      body: body,
      sender: sender,
      conversationName: conversationName,
      radioName: radioName,
      ruleMatch: match.ffiValue(body: body, sender: sender),
      contactId: contactID?.ffiBytes
    )
  }
}

extension RoutingHashWidth {
  init(ffi: MC1FFIBindings.RoutingHashWidth) {
    switch ffi {
    case .oneByte: self = .oneByte
    case .twoByte: self = .twoByte
    case .threeByte: self = .threeByte
    }
  }

  var ffiValue: MC1FFIBindings.RoutingHashWidth {
    switch self {
    case .oneByte: .oneByte
    case .twoByte: .twoByte
    case .threeByte: .threeByte
    }
  }
}

extension TraceHashWidth {
  init(ffi: MC1FFIBindings.TraceHashWidth) {
    switch ffi {
    case .oneByte: self = .oneByte
    case .twoByte: self = .twoByte
    case .fourByte: self = .fourByte
    case .eightByte: self = .eightByte
    }
  }

  var ffiValue: MC1FFIBindings.TraceHashWidth {
    switch self {
    case .oneByte: .oneByte
    case .twoByte: .twoByte
    case .fourByte: .fourByte
    case .eightByte: .eightByte
    }
  }
}

extension OutboundRoute {
  init(ffi: MC1FFIBindings.OutboundRoute) {
    switch ffi {
    case .flood:
      self = .flood
    case let .direct(hashWidth, hops):
      self = .direct(hashWidth: RoutingHashWidth(ffi: hashWidth), hops: hops)
    }
  }
}

extension PacketPath {
  init(ffi: MC1FFIBindings.PacketPath) {
    switch ffi {
    case let .traversedFloodHops(hashWidth, hopCount, hops):
      self = .traversedFloodHops(hashWidth: RoutingHashWidth(ffi: hashWidth), hopCount: hopCount, hops: hops)
    case let .remainingDirectHops(hashWidth, hopCount, hops):
      self = .remainingDirectHops(hashWidth: RoutingHashWidth(ffi: hashWidth), hopCount: hopCount, hops: hops)
    case let .outboundRoute(route):
      self = .outboundRoute(route: OutboundRoute(ffi: route))
    }
  }
}

extension ContactNodeType {
  init(ffi: MC1FFIBindings.ContactNodeType) {
    switch ffi {
    case .chat: self = .chat
    case .repeater: self = .repeater
    case .room: self = .room
    case .sensor: self = .sensor
    case let .unknown(raw): self = .unknown(raw)
    }
  }
}

extension MeshNodeCoordinate {
  init(ffi: MC1FFIBindings.MeshNodeCoordinate) {
    self.init(latitude: ffi.latitude, longitude: ffi.longitude)
  }
}

extension MeshNodeSource {
  init(ffi: MC1FFIBindings.MeshNodeSource) {
    switch ffi {
    case .savedContact: self = .savedContact
    case .discoveredOnly: self = .discoveredOnly
    case .merged: self = .merged
    }
  }
}

extension MeshNodeEntry {
  init(ffi: MC1FFIBindings.MeshNodeEntry) throws {
    try self.init(
      radioID: decodeRequiredUUID(ffi.radioId),
      publicKey: ffi.publicKey,
      source: MeshNodeSource(ffi: ffi.source),
      contactID: ffi.contactId.flatMap(UUID.init(ffiBytes:)),
      discoveredNodeID: ffi.discoveredNodeId.flatMap(UUID.init(ffiBytes:)),
      name: ffi.name,
      nickname: ffi.nickname,
      displayName: ffi.displayName,
      nodeType: ContactNodeType(ffi: ffi.nodeType),
      coordinate: ffi.coordinate.map(MeshNodeCoordinate.init(ffi:)),
      lastAdvertTimestamp: ffi.lastAdvertTimestamp,
      lastHeard: ffi.lastHeard.map(Date.init(timeIntervalSince1970:)),
      outPathLength: ffi.outPathLength,
      outPath: ffi.outPath,
      inboundHopCount: ffi.inboundHopCount.map(Int.init),
      inboundHopAdvertTimestamp: ffi.inboundHopAdvertTimestamp,
      isFavorite: ffi.isFavorite,
      isBlocked: ffi.isBlocked,
      isMyNode: ffi.isMyNode
    )
  }
}

extension MeshNodePrefixMatch {
  init(ffi: MC1FFIBindings.MeshNodePrefixMatch) throws {
    switch ffi {
    case .none:
      self = .none
    case let .unique(entry):
      self = try .unique(MeshNodeEntry(ffi: entry))
    case let .ambiguous(entries):
      self = try .ambiguous(entries.map(MeshNodeEntry.init(ffi:)))
    }
  }
}

extension MeshNodeDirectory {
  init(ffi: MC1FFIBindings.MeshNodeDirectory) throws {
    try self.init(
      radioID: decodeRequiredUUID(ffi.radioId),
      entries: ffi.entries.map(MeshNodeEntry.init(ffi:))
    )
  }
}

extension ContactDTO {
  init(ffi c: MC1FFIBindings.ContactDto) throws {
    let id = try decodeRequiredUUID(c.id)
    self = try ContactDTO(
      id: id,
      radioID: decodeRequiredUUID(c.radioId),
      publicKey: c.publicKey,
      name: c.name,
      nodeType: ContactNodeType(ffi: c.nodeType),
      flags: c.flags,
      outPathLength: c.outPathLength,
      outPath: c.outPath,
      lastAdvertTimestamp: c.lastAdvertTimestamp,
      latitude: c.latitude,
      longitude: c.longitude,
      lastModified: c.lastModified,
      lastHeardTimestamp: c.lastHeardTimestamp,
      nickname: c.nickname,
      isBlocked: c.isBlocked,
      isMuted: c.isMuted,
      isFavorite: c.isFavorite,
      isPinned: c.isPinned,
      lastMessageDate: c.lastMessageDate.map(Date.init(timeIntervalSince1970:)),
      unreadCount: Int(c.unreadCount),
      unreadMentionCount: Int(c.unreadMentionCount),
      lastReadWatermark: c.lastReadWatermark,
      hasUnreadReminder: c.hasUnreadReminder,
      ocvPreset: c.ocvPreset,
      customOCVArrayString: c.customOcvArrayString,
      avatarImageData: c.avatarImageData,
      isMyNode: c.isMyNode,
      isVirtualLocalCli: c.isVirtualLocalCli,
      myNodeFirmwareVersion: c.myNodeFirmwareVersion,
      hasAvatar: c.hasAvatar || c.avatarImageData != nil,
      avatarUpdatedAt: c.avatarUpdatedAt.map(Date.init(timeIntervalSince1970:))
    )
  }
}

extension FloodScope {
  init(ffi: MC1FFIBindings.FloodScope) {
    switch ffi {
    case .inherit: self = .inherit
    case .unscoped: self = .unscoped
    case let .named(name): self = .named(name)
    }
  }

  var ffiValue: MC1FFIBindings.FloodScope {
    switch self {
    case .inherit: .inherit
    case .unscoped: .unscoped
    case let .named(name): .named(name)
    }
  }
}

extension MC1Services.ChannelKind {
  init(ffi: MC1FFIBindings.ChannelKind) {
    switch ffi {
    case .public: self = .public
    case .hashtag: self = .hashtag
    case .private: self = .private
    }
  }
}

extension ChannelDTO {
  init(ffi c: MC1FFIBindings.ChannelDto) throws {
    let id = try decodeRequiredUUID(c.id)
    self = try ChannelDTO(
      id: id,
      radioID: decodeRequiredUUID(c.radioId),
      slotIndex: c.slotIndex,
      kind: MC1Services.ChannelKind(ffi: c.kind),
      name: c.name,
      secret: c.secret,
      isEnabled: c.isEnabled,
      lastMessageDate: c.lastMessageDate.map(Date.init(timeIntervalSince1970:)),
      unreadCount: Int(c.unreadCount),
      unreadMentionCount: Int(c.unreadMentionCount),
      lastReadWatermark: c.lastReadWatermark,
      hasUnreadReminder: c.hasUnreadReminder,
      notificationLevel: NotificationLevel(rawValue: Int(c.notificationLevel)) ?? .all,
      isPinned: c.isPinned,
      floodScope: FloodScope(ffi: c.floodScope)
    )
  }
}

extension MessagePayloadKind {
  init(ffi: MC1FFIBindings.MessagePayloadKind) {
    switch ffi {
    case .text: self = .text
    case .mcoImage: self = .mcoImage
    case .meshSeq: self = .meshSeq
    }
  }

  var ffiValue: MC1FFIBindings.MessagePayloadKind {
    switch self {
    case .text: .text
    case .mcoImage: .mcoImage
    case .meshSeq: .meshSeq
    }
  }
}

extension MessageContent {
  init(ffi: MC1FFIBindings.FfiMessageContent) {
    switch ffi {
    case let .text(text, hasInlineMedia):
      self = .text(text, hasInlineMedia: hasInlineMedia)
    case let .mcoImageBytes(bytes):
      self = .mcoImageBytes(bytes)
    case let .meshSeqBytes(bytes):
      self = .meshSeqBytes(bytes)
    }
  }
}

extension ReactionSummaryItem {
  init(ffi: MC1FFIBindings.FfiReactionSummary) {
    self.init(emoji: ffi.emoji, count: Int(ffi.count))
  }
}

extension ReactionStatus {
  init(ffi: MC1FFIBindings.ReactionStatus) {
    switch ffi {
    case .incoming: self = .incoming
    case .outgoingPending: self = .outgoingPending
    case .outgoingSent: self = .outgoingSent
    case .outgoingDelivered: self = .outgoingDelivered
    case .outgoingFailed: self = .outgoingFailed
    }
  }
}

extension DmDeliveryStatus {
  init(ffi: MC1FFIBindings.DmDeliveryStatus) {
    switch ffi {
    case .pending: self = .pending
    case .sent: self = .sent
    case .delivered: self = .delivered
    case .failed: self = .failed
    }
  }
}

extension BroadcastDeliveryStatus {
  init(ffi: MC1FFIBindings.BroadcastDeliveryStatus) {
    switch ffi {
    case .pending: self = .pending
    case .sent: self = .sent
    case .failed: self = .failed
    }
  }
}

extension MessageStatus {
  init(ffi: MC1FFIBindings.MessageStatus) {
    switch ffi {
    case .received: self = .received
    case let .dmOutgoing(status): self = .dmOutgoing(DmDeliveryStatus(ffi: status))
    case let .channelOutgoing(status): self = .channelOutgoing(BroadcastDeliveryStatus(ffi: status))
    }
  }
}

extension RoomMessageStatus {
  init(ffi: MC1FFIBindings.RoomMessageStatus) {
    switch ffi {
    case .received: self = .received
    case let .outgoing(status): self = .outgoing(BroadcastDeliveryStatus(ffi: status))
    }
  }
}

extension MessageDTO {
  init(ffi view: MC1FFIBindings.FfiMessageView) throws {
    try self.init(
      ffi: view.message,
      content: MessageContent(ffi: view.content),
      reactionSummaryItems: view.reactionSummary.map(ReactionSummaryItem.init(ffi:))
    )
  }

  init(
    ffi m: MC1FFIBindings.MessageDto,
    content: MessageContent? = nil,
    reactionSummaryItems: [ReactionSummaryItem]? = nil
  ) throws {
    try self.init(
      id: decodeRequiredUUID(m.id),
      admittedSeq: m.admittedSeq,
      radioID: decodeRequiredUUID(m.radioId),
      contactID: m.contactId.flatMap(UUID.init(ffiBytes:)),
      channelID: m.channelId.flatMap(UUID.init(ffiBytes:)),
      text: m.text,
      timestamp: m.timestamp,
      createdAt: Date(timeIntervalSince1970: m.createdAt),
      sortDate: Date(timeIntervalSince1970: m.sortDate),
      direction: MessageDirection(rawValue: Int(m.direction)) ?? .outgoing,
      status: MessageStatus(ffi: m.status),
      textType: TextType(rawValue: m.textType) ?? .plain,
      ackCode: m.ackCode,
      pathLength: m.pathLength,
      snr: m.snr,
      rssi: m.rssi.map(Int.init),
      pathNodes: m.pathNodes,
      senderKeyPrefix: m.senderKeyPrefix,
      senderNodeName: m.senderNodeName,
      replyToID: m.replyToId.flatMap(UUID.init(ffiBytes:)),
      roundTripTime: m.roundTripTime,
      heardRepeats: Int(m.heardRepeats),
      sendCount: Int(m.sendCount),
      retryAttempt: Int(m.retryAttempt),
      maxRetryAttempts: Int(m.maxRetryAttempts),
      deduplicationKey: m.deduplicationKey,
      linkPreviewURL: m.linkPreviewUrl,
      linkPreviewTitle: m.linkPreviewTitle,
      linkPreviewImageData: m.linkPreviewImageData,
      linkPreviewIconData: m.linkPreviewIconData,
      linkPreviewFetched: m.linkPreviewFetched,
      containsSelfMention: m.containsSelfMention,
      mentionSeen: m.mentionSeen,
      failureSeen: m.failureSeen,
      timestampCorrected: m.timestampCorrected,
      senderTimestamp: m.senderTimestamp,
      reactionSummary: m.reactionSummary,
      reactionSummaryItems: reactionSummaryItems,
      reactionTargetMessageID: nil,
      reactionSenderName: nil,
      routeType: m.routeType.flatMap(RouteType.init(rawValue:)),
      regionScope: m.regionScope,
      regionScopeMatches: m.regionScopeMatches,
      transportRawValue: m.transportRawValue,
      payloadKind: MessagePayloadKind(ffi: m.payloadKind),
      mediaBlob: m.mediaBlob,
      hasWireSendTime: m.hasWireSendTime,
      hasInlineMedia: m.hasInlineMedia,
      content: content
    )
  }
}

extension MessagePageCursor {
  init(ffi: MC1FFIBindings.MessagePageCursor) throws {
    try self.init(
      sortDate: Date(timeIntervalSince1970: ffi.sortDate),
      timestamp: ffi.timestamp,
      createdAt: Date(timeIntervalSince1970: ffi.createdAt),
      id: decodeRequiredUUID(ffi.id)
    )
  }

  var ffiValue: MC1FFIBindings.MessagePageCursor {
    MC1FFIBindings.MessagePageCursor(
      sortDate: sortDate.timeIntervalSince1970,
      timestamp: timestamp,
      createdAt: createdAt.timeIntervalSince1970,
      id: id.ffiBytes
    )
  }
}

extension MessageCursorPage {
  init(ffi: MC1FFIBindings.FfiMessageCursorPage) throws {
    try self.init(
      messages: ffi.messages.map(MessageDTO.init(ffi:)),
      hasMore: ffi.hasMore,
      boundaryCursor: ffi.boundaryCursor.map(MessagePageCursor.init(ffi:))
    )
  }
}

extension CenteredMessageWindow {
  init(ffi: MC1FFIBindings.FfiCenteredMessageWindow) throws {
    try self.init(
      messages: ffi.messages.map(MessageDTO.init(ffi:)),
      hasMoreOlder: ffi.hasMoreOlder,
      hasMoreNewer: ffi.hasMoreNewer,
      oldestCursor: ffi.oldestCursor.map(MessagePageCursor.init(ffi:)),
      newestCursor: ffi.newestCursor.map(MessagePageCursor.init(ffi:))
    )
  }
}

extension MessageRepeatDTO {
  init(ffi: MC1FFIBindings.MessageRepeatDto) throws {
    try self.init(
      id: decodeRequiredUUID(ffi.id),
      messageID: decodeRequiredUUID(ffi.messageId),
      receivedAt: Date(timeIntervalSince1970: ffi.receivedAt),
      pathNodes: ffi.pathNodes,
      pathLength: ffi.pathLength,
      snr: ffi.snr,
      rssi: ffi.rssi.map(Int.init),
      rxLogEntryID: ffi.rxLogEntryId.flatMap(UUID.init(ffiBytes:))
    )
  }
}

extension ReactionDTO {
  init(ffi: MC1FFIBindings.ReactionDto) throws {
    try self.init(
      id: decodeRequiredUUID(ffi.id),
      messageID: decodeRequiredUUID(ffi.messageId),
      emoji: ffi.emoji,
      senderName: ffi.senderName,
      messageHash: ffi.messageHash,
      rawText: ffi.rawText,
      receivedAt: Date(timeIntervalSince1970: ffi.receivedAt),
      contactID: ffi.contactId.flatMap(UUID.init(ffiBytes:)),
      radioID: decodeRequiredUUID(ffi.radioId),
      status: ReactionStatus(ffi: ffi.status),
      failureSeen: ffi.failureSeen
    )
  }
}

extension RemoteSecretScope {
  init(ffi: MC1FFIBindings.SecretScope) {
    switch ffi {
    case .roomMember: self = .roomMember
    case .remoteAdmin: self = .remoteAdmin
    }
  }

  var ffiValue: MC1FFIBindings.SecretScope {
    switch self {
    case .roomMember: .roomMember
    case .remoteAdmin: .remoteAdmin
    }
  }
}

extension PrefixMatch {
  init(ffi: MC1FFIBindings.PrefixMatch) throws {
    switch ffi {
    case .none:
      self = .none
    case let .unique(contact):
      self = try .unique(ContactDTO(ffi: contact))
    case .ambiguous:
      self = .ambiguous
    }
  }
}

extension FieldPatch where Value == String {
  var ffiStringPatch: FfiStringPatch {
    switch self {
    case .unchanged: .unchanged
    case .clear: .clear
    case let .set(value): .set(value: value)
    }
  }
}

extension FieldPatch where Value == OCVPatchValue {
  var ffiOcvPatch: FfiOcvPatch {
    switch self {
    case .unchanged: .unchanged
    case .clear: .clear
    case let .set(value): .set(preset: value.preset, customArray: value.customArray)
    }
  }
}

extension RoomMembershipDTO {
  init(ffi view: MC1FFIBindings.RoomMembershipView) throws {
    let m = view.membership
    let id = try decodeRequiredUUID(m.id)
    let fallbackLastMessageDate: Date? = m.lastSyncTimestamp > 0
      ? Date(timeIntervalSince1970: TimeInterval(m.lastSyncTimestamp))
      : nil
    self = try RoomMembershipDTO(
      id: id,
      radioID: decodeRequiredUUID(m.radioId),
      publicKey: m.publicKey,
      name: m.name,
      latitude: m.latitude,
      longitude: m.longitude,
      isConnected: view.isConnected,
      permissionLevel: RoomPermissionLevel(rawValue: m.permissionLevel) ?? .guest,
      lastConnectedDate: m.lastConnectedDate.map(Date.init(timeIntervalSince1970:)),
      unreadCount: Int(m.unreadCount),
      lastReadWatermark: m.lastReadWatermark,
      hasUnreadReminder: m.hasUnreadReminder,
      notificationLevel: NotificationLevel(rawValue: Int(m.notificationLevel)) ?? .all,
      isPinned: m.isPinned,
      lastSyncTimestamp: m.lastSyncTimestamp,
      lastMessageDate: m.lastMessageDate.map(Date.init(timeIntervalSince1970:)) ?? fallbackLastMessageDate
    )
  }
}

extension RemoteAdminTargetDTO {
  init(ffi view: MC1FFIBindings.RemoteAdminTargetView) throws {
    let t = view.target
    self = try RemoteAdminTargetDTO(
      id: decodeRequiredUUID(t.id),
      radioID: decodeRequiredUUID(t.radioId),
      publicKey: t.publicKey,
      name: t.name,
      role: RemoteNodeRole(rawValue: t.role) ?? .repeater,
      latitude: t.latitude,
      longitude: t.longitude,
      isConnected: view.isConnected,
      permissionLevel: RoomPermissionLevel(rawValue: t.permissionLevel) ?? .guest,
      lastConnectedDate: t.lastConnectedDate.map(Date.init(timeIntervalSince1970:))
    )
  }
}

extension RoomPostAuthor {
  init(ffi: MC1FFIBindings.RoomPostAuthor) {
    switch ffi {
    case .selfLocal:
      self = .selfLocal
    case let .remote(prefix):
      self = .remote(prefix: prefix)
    }
  }
}

extension RoomMessageDTO {
  init(ffi: MC1FFIBindings.RoomMessageDto) throws {
    try self.init(
      id: decodeRequiredUUID(ffi.id),
      admittedSeq: ffi.admittedSeq,
      roomMembershipID: decodeRequiredUUID(ffi.roomMembershipId),
      author: RoomPostAuthor(ffi: ffi.author),
      authorName: ffi.authorName,
      text: ffi.text,
      timestamp: ffi.timestamp,
      createdAt: Date(timeIntervalSince1970: ffi.createdAt),
      deduplicationKey: ffi.deduplicationKey,
      status: RoomMessageStatus(ffi: ffi.status),
      ackCode: ffi.ackCode,
      roundTripTime: ffi.roundTripTime,
      retryAttempt: Int(ffi.retryAttempt),
      maxRetryAttempts: Int(ffi.maxRetryAttempts),
      failureSeen: ffi.failureSeen,
      hasInlineMedia: ffi.hasInlineMedia
    )
  }
}

extension RxLogEntryDTO {
  init(ffi: MC1FFIBindings.RxLogEntryDto) throws {
    try self.init(
      id: decodeRequiredUUID(ffi.id),
      radioID: decodeRequiredUUID(ffi.radioId),
      receivedAt: Date(timeIntervalSince1970: ffi.receivedAt),
      snr: ffi.snr,
      rssi: ffi.rssi.map(Int.init),
      routeType: UInt8(exactly: ffi.routeType).flatMap(RouteType.init(rawValue:)) ?? .flood,
      payloadType: UInt8(exactly: ffi.payloadType).flatMap(PayloadType.init(rawValue:)) ?? .unknown,
      payloadVersion: UInt8(exactly: ffi.payloadVersion) ?? 0,
      transportCode: ffi.transportCode,
      pathLength: UInt8(exactly: ffi.pathLength) ?? 0,
      pathNodes: ffi.pathNodes,
      packetPayload: ffi.packetPayload,
      rawPayload: ffi.rawPayload,
      packetHash: ffi.packetHash,
      channelID: ffi.channelId.flatMap(UUID.init(ffiBytes:)),
      channelName: ffi.channelName,
      decryptStatus: DecryptStatus(rawValue: Int(ffi.decryptStatus)) ?? .notApplicable,
      fromContactName: ffi.fromContactName,
      toContactName: ffi.toContactName,
      senderTimestamp: ffi.senderTimestamp.flatMap { UInt32(exactly: $0) },
      regionScope: ffi.regionScope,
      regionScopeMatches: ffi.regionScopeMatches,
      payloadTypeBits: UInt8(ffi.payloadTypeBits & 0x0F),
      decodedText: ffi.decodedText,
      datagramDataType: ffi.datagramDataType,
      datagramData: ffi.datagramData,
      packetPath: ffi.summary.packetPath.map(PacketPath.init(ffi:)),
      traceHashWidth: ffi.summary.traceHashWidth.map(TraceHashWidth.init(ffi:))
    )
  }
}

extension NeighborSnapshotEntry {
  init(ffi: MC1FFIBindings.NeighborSnapshotEntryDto) {
    self.init(
      publicKeyPrefix: ffi.publicKeyPrefix,
      snr: ffi.snr,
      secondsAgo: Int(ffi.secondsAgo)
    )
  }
}

extension SnapshotSampleKind {
  init(ffi: MC1FFIBindings.SnapshotSampleKind) {
    switch ffi {
    case .status: self = .status
    case .telemetry: self = .telemetry
    case .neighbors: self = .neighbors
    case .locationFix: self = .locationFix
    }
  }

  var ffiValue: MC1FFIBindings.SnapshotSampleKind {
    switch self {
    case .status: .status
    case .telemetry: .telemetry
    case .neighbors: .neighbors
    case .locationFix: .locationFix
    }
  }
}

extension TelemetrySnapshotEntry {
  init?(ffi: MC1FFIBindings.TelemetrySnapshotEntryDto) {
    guard let sensorType = LPPSensorType(ffi: ffi.sensorType) else { return nil }
    self.init(
      channel: Int(ffi.channel),
      sensorType: sensorType,
      value: ffi.value,
      isMcuTemperature: ffi.isMcuTemperature
    )
  }

  var ffiValue: MC1FFIBindings.TelemetrySnapshotEntryDto {
    MC1FFIBindings.TelemetrySnapshotEntryDto(
      channel: Int64(channel),
      isMcuTemperature: isMcuTemperature,
      sensorType: sensorType.ffiValue,
      value: value
    )
  }
}

extension NodeStatusSnapshotHistory {
  init(ffi: MC1FFIBindings.NodeStatusSnapshotHistory) throws {
    try self.init(
      snapshots: ffi.snapshots.map(NodeStatusSnapshotDTO.init(ffi:)),
      hasAnyHistory: ffi.hasAnyHistory
    )
  }
}

extension NodeStatusSnapshotDTO {
  init(ffi: MC1FFIBindings.NodeStatusSnapshotDto) throws {
    try self.init(
      id: decodeRequiredUUID(ffi.id),
      timestamp: Date(timeIntervalSince1970: ffi.timestamp),
      nodePublicKey: ffi.nodePublicKey,
      selfRadioID: ffi.selfRadioId.flatMap(UUID.init(ffiBytes:)),
      sampleKind: SnapshotSampleKind(ffi: ffi.sampleKind),
      batteryMillivolts: ffi.batteryMillivolts,
      lastSNR: ffi.lastSnr,
      lastRSSI: ffi.lastRssi,
      noiseFloor: ffi.noiseFloor,
      uptimeSeconds: ffi.uptimeSeconds,
      rxAirtimeSeconds: ffi.rxAirtimeSeconds,
      packetsSent: ffi.packetsSent,
      packetsReceived: ffi.packetsReceived,
      receiveErrors: ffi.receiveErrors,
      sentDirect: ffi.sentDirect,
      sentFlood: ffi.sentFlood,
      receivedDirect: ffi.receivedDirect,
      receivedFlood: ffi.receivedFlood,
      directDuplicates: ffi.directDuplicates,
      floodDuplicates: ffi.floodDuplicates,
      postedCount: ffi.postedCount,
      postPushCount: ffi.postPushCount,
      neighborSnapshots: ffi.neighborSnapshots?.map(NeighborSnapshotEntry.init(ffi:)),
      telemetryEntries: ffi.telemetryEntries?.compactMap(TelemetrySnapshotEntry.init(ffi:)),
      latitude: ffi.latitude,
      longitude: ffi.longitude,
      altitude: ffi.altitude
    )
  }
}

extension TracePathRunDTO {
  init(ffi: MC1FFIBindings.TracePathRunDto) throws {
    try self.init(
      id: decodeRequiredUUID(ffi.id),
      date: Date(timeIntervalSince1970: ffi.date),
      success: ffi.success,
      roundTripMs: Int(ffi.roundTripMs),
      hopsSNR: ffi.hopsSnr
    )
  }

  var ffiValue: MC1FFIBindings.TracePathRunDto {
    MC1FFIBindings.TracePathRunDto(
      date: date.timeIntervalSince1970,
      endSnr: hopsSNR.last,
      hopsSnr: hopsSNR,
      id: id.ffiBytes,
      roundTripMs: Int64(roundTripMs),
      success: success
    )
  }
}

extension SavedTracePathDTO {
  init(ffi: MC1FFIBindings.SavedTracePathDto) throws {
    try self.init(
      id: decodeRequiredUUID(ffi.id),
      radioID: decodeRequiredUUID(ffi.radioId),
      name: ffi.name,
      pathBytes: ffi.pathBytes,
      hashWidth: TraceHashWidth(ffi: ffi.hashWidth),
      isAutoReturn: ffi.isAutoReturn,
      createdDate: Date(timeIntervalSince1970: ffi.createdDate),
      runs: ffi.runs.map(TracePathRunDTO.init(ffi:))
    )
  }
}

extension BlockedChannelSenderDTO {
  init(ffi: MC1FFIBindings.BlockedChannelSenderDto) throws {
    try self.init(
      id: decodeRequiredUUID(ffi.id),
      name: ffi.name,
      radioID: decodeRequiredUUID(ffi.radioId),
      dateBlocked: Date(timeIntervalSince1970: ffi.dateBlocked)
    )
  }
}

extension DiscoveredNodeDTO {
  init(ffi: MC1FFIBindings.DiscoveredNodeDto) throws {
    try self.init(
      id: decodeRequiredUUID(ffi.id),
      radioID: decodeRequiredUUID(ffi.radioId),
      publicKey: ffi.publicKey,
      name: ffi.name,
      nodeType: ContactNodeType(ffi: ffi.nodeType),
      lastHeard: Date(timeIntervalSince1970: ffi.lastHeard),
      lastAdvertTimestamp: ffi.lastAdvertTimestamp,
      latitude: ffi.latitude,
      longitude: ffi.longitude,
      outPathLength: ffi.outPathLength,
      outPath: ffi.outPath,
      inboundHopCount: ffi.inboundHopCount.map(Int.init),
      inboundHopAdvertTimestamp: ffi.inboundHopAdvertTimestamp
    )
  }
}

extension DebugLogEntryDTO {
  init(ffi: MC1FFIBindings.DebugLogEntryDto) throws {
    try self.init(
      id: decodeRequiredUUID(ffi.id),
      timestamp: Date(timeIntervalSince1970: ffi.timestamp),
      level: DebugLogLevel(rawValue: Int(ffi.level)) ?? .info,
      subsystem: ffi.subsystem,
      category: ffi.category,
      message: ffi.message
    )
  }

  var ffiValue: MC1FFIBindings.DebugLogEntryDto {
    MC1FFIBindings.DebugLogEntryDto(
      id: id.ffiBytes,
      timestamp: timestamp.timeIntervalSince1970,
      level: Int64(level.rawValue),
      subsystem: subsystem,
      category: category,
      message: message
    )
  }
}

extension LinkPreviewDataDTO {
  init(ffi: MC1FFIBindings.LinkPreviewDataDto) {
    self.init(
      url: ffi.url,
      title: ffi.title,
      imageData: ffi.imageData,
      iconData: ffi.iconData,
      imageWidth: ffi.imageWidth.map(Int.init),
      imageHeight: ffi.imageHeight.map(Int.init),
      fetchedAt: Date(timeIntervalSince1970: ffi.fetchedAt)
    )
  }

  var ffiValue: MC1FFIBindings.LinkPreviewDataDto {
    MC1FFIBindings.LinkPreviewDataDto(
      url: url,
      title: title,
      imageData: imageData,
      iconData: iconData,
      imageWidth: imageWidth.map(Int64.init),
      imageHeight: imageHeight.map(Int64.init),
      fetchedAt: fetchedAt.timeIntervalSince1970
    )
  }
}

extension PendingRadioEraseDTO {
  init?(ffi: MC1FFIBindings.PendingRadioEraseDto) {
    guard let radioID = UUID(ffiBytes: ffi.radioId) else {
      return nil
    }
    let bluetoothPeripheralID: UUID? = switch ffi.bluetoothAddress {
    case let .coreBluetoothUuid(bytes):
      UUID(ffiBytes: bytes)
    case .bleMac, nil:
      nil
    }
    self.init(
      radioID: radioID,
      bluetoothPeripheralID: bluetoothPeripheralID,
      radioName: ffi.radioName,
      isFactoryReset: ffi.isFactoryReset
    )
  }
}

extension FailedSendConversationKeys {
  init(ffi: MC1FFIBindings.FfiFailedSendConversationKeys) {
    self.init(
      contactIDs: Set(ffi.contactIds.compactMap(UUID.init(ffiBytes:))),
      channelIDs: Set(ffi.channelIds.map(\.uuid)),
      roomMembershipIDs: Set(ffi.roomMembershipIds.compactMap(UUID.init(ffiBytes:))),
      unseenFailedDMCount: Int(clamping: ffi.unseenFailedDmCount),
      newestFailedDMRepeatsHeard: Int(clamping: ffi.newestFailedDmRepeatsHeard),
      newestFailedDMContactID: ffi.newestFailedDmContactId.flatMap(UUID.init(ffiBytes:))
    )
  }
}

extension RustNeighborBaseline {
  init(ffi: MC1FFIBindings.FfiNeighborBaseline) throws {
    try self.init(
      previousSnapshot: ffi.previousSnapshot.map(NodeStatusSnapshotDTO.init(ffi:)),
      seenPrefixes: Set(ffi.seenPrefixes)
    )
  }
}

extension RustWatchlistFailure {
  init?(ffi: MC1FFIBindings.WatchlistFailureEntry) {
    guard let contactID = UUID(ffiBytes: ffi.contactId) else { return nil }
    let kind: Kind = switch ffi.kind {
    case .noReply: .noReply
    case .deviceLocked: .deviceLocked
    case .other: .other
    }
    self.init(
      contactID: contactID,
      kind: kind,
      failedAt: Date(timeIntervalSince1970: TimeInterval(ffi.failedAtUnix))
    )
  }
}

extension ChatConversationID {
  var ffiConversationKey: FfiConversationKey {
    switch conversation {
    case let .dm(contactID):
      .direct(radioId: RadioId(radioID), contactId: contactID.ffiBytes)
    case let .channel(channelID):
      .channel(radioId: RadioId(radioID), channelId: ChannelId(channelID))
    }
  }
}

extension GlobalMessageSearchHit.ConversationKind {
  init(ffi: MC1FFIBindings.SearchConversationKind) {
    switch ffi {
    case .direct: self = .direct
    case .channel: self = .channel
    case .room: self = .room
    }
  }
}

private protocol RawSearchHit {
  var id: Data { get }
  var text: String { get }
  var senderName: String? { get }
  var authorKeyPrefix: Data? { get }
  var isOutgoing: Bool { get }
  var sortDate: Double { get }
  var timestamp: UInt32 { get }
}

extension MC1FFIBindings.ConversationSearchHit: RawSearchHit {}
extension MC1FFIBindings.GlobalMessageSearchHit: RawSearchHit {}

enum RustSearchProjections {
  private static let cancellationStride = 500

  private static func projectHits<Raw: RawSearchHit, Extra, Output>(
    rawHits: [Raw],
    limit: Int,
    extractExtra: (Raw) -> Extra?,
    project: (Raw, UUID, Extra, String) -> Output
  ) throws -> [Output] {
    guard limit > 0 else { return [] }
    var seenIDs: Set<UUID> = []
    var projected: [Output] = []
    projected.reserveCapacity(min(rawHits.count, limit))

    for (index, raw) in rawHits.enumerated() {
      if index.isMultiple(of: cancellationStride) {
        try Task.checkCancellation()
      }
      guard let id = UUID(ffiBytes: raw.id),
            let extra = extractExtra(raw),
            seenIDs.insert(id).inserted else {
        continue
      }
      projected.append(
        project(raw, id, extra, ChatSearchQuery.normalizeSearchableText(raw.text))
      )
      if projected.count == limit {
        break
      }
    }

    return projected
  }

  static func projectConversationHits(
    rawHits: [MC1FFIBindings.ConversationSearchHit],
    limit: Int
  ) throws -> [ConversationSearchHit] {
    try projectHits(
      rawHits: rawHits,
      limit: limit,
      extractExtra: { _ in () },
      project: { raw, id, _, displayText in
        ConversationSearchHit(
          id: id,
          sortDate: Date(timeIntervalSince1970: raw.sortDate),
          timestamp: raw.timestamp,
          displayText: displayText,
          senderName: raw.senderName,
          isOutgoing: raw.isOutgoing
        )
      }
    )
  }

  static func projectGlobalHits(
    rawHits: [MC1FFIBindings.GlobalMessageSearchHit],
    limit: Int
  ) throws -> [GlobalMessageSearchHit] {
    try projectHits(
      rawHits: rawHits,
      limit: limit,
      extractExtra: { UUID(ffiBytes: $0.conversationId) },
      project: { raw, id, conversationID, displayText in
        GlobalMessageSearchHit(
          id: id,
          conversationID: conversationID,
          conversationKind: GlobalMessageSearchHit.ConversationKind(ffi: raw.conversationKind),
          conversationTitle: raw.conversationTitle,
          senderName: raw.senderName,
          isOutgoing: raw.isOutgoing,
          displayText: displayText,
          sortDate: Date(timeIntervalSince1970: raw.sortDate),
          timestamp: raw.timestamp
        )
      }
    )
  }
}
