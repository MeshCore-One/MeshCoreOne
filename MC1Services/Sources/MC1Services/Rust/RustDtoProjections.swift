import Foundation
internal import MC1FFIBindings

public struct LegacyPreviewBlobs: Sendable, Equatable {
  public let imageData: Data?
  public let iconData: Data?

  public init(imageData: Data?, iconData: Data?) {
    self.imageData = imageData
    self.iconData = iconData
  }
}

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

private func decodeRequiredUUID(_ bytes: Data) -> UUID {
  UUID(ffiBytes: bytes) ?? UUID()
}

extension ConnectionMethod {
  init?(ffi: MC1FFIBindings.ConnectionMethodDto) {
    switch ffi {
    case let .bluetooth(displayName, peripheralUuid):
      guard let uuid = UUID(ffiBytes: peripheralUuid) else { return nil }
      self = .bluetooth(peripheralUUID: uuid, displayName: displayName)
    case let .wifi(displayName, host, port):
      self = .wifi(host: host, port: port, displayName: displayName)
    }
  }

  var ffiValue: MC1FFIBindings.ConnectionMethodDto {
    switch self {
    case let .bluetooth(peripheralUUID, displayName):
      .bluetooth(displayName: displayName, peripheralUuid: peripheralUUID.ffiBytes)
    case let .wifi(host, port, displayName):
      .wifi(displayName: displayName, host: host, port: port)
    }
  }
}

extension DeviceDTO {
  init(ffi: MC1FFIBindings.DeviceDto) {
    self.init(
      id: decodeRequiredUUID(ffi.id),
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
      isActive: ffi.isActive,
      ocvPreset: ffi.ocvPreset,
      customOCVArrayString: ffi.customOcvArrayString,
      connectionMethods: ffi.connectionMethods.compactMap(ConnectionMethod.init(ffi:)),
      knownRegions: ffi.knownRegions,
      appliedRadioPresetID: ffi.appliedRadioPresetId
    )
  }
}

extension TextRulesPreference.Override {
  init(ffi: MC1FFIBindings.TextRulesOverride) {
    switch ffi {
    case .inherit: self = .inherit
    case .on: self = .on
    case .off: self = .off
    }
  }

  var ffiValue: MC1FFIBindings.TextRulesOverride {
    switch self {
    case .inherit: .inherit
    case .on: .on
    case .off: .off
    }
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
  init(ffi: MC1FFIBindings.TextRule) {
    self.init(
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
  init(ffi: MC1FFIBindings.TextRuleMatch, body: String, sender: String?) {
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
    self.init(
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
  init(ffi: MC1FFIBindings.TextRulesPreference) {
    self.init()
    for kind in Kind.allCases {
      if let ffiSelection = ffi.selections[kind.ffiValue] {
        setSelection(Selection(ffi: ffiSelection), for: kind)
      } else {
        setSelection(.off, for: kind)
      }
    }
    for rule in ffi.rules {
      append(Rule(ffi: rule))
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
      radioName: ffi.radioName,
      override: TextRulesPreference.Override(ffi: ffi.textRulesOverride)
    )
  }
}

extension RecentlyBlockedMessageDTO {
  init?(ffi: MC1FFIBindings.RecentlyBlockedMessageDto) {
    guard let ruleMatch = ffi.ruleMatch,
          let id = UUID(ffiBytes: ffi.id),
          let radioID = UUID(ffiBytes: ffi.radioId) else {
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
      match: TextRulesPreference.RuleMatch(ffi: ruleMatch, body: ffi.body, sender: ffi.sender),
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

extension ContactDTO {
  init(ffi meta: MC1FFIBindings.ContactWithAvatarMeta) {
    let c = meta.contact
    let id = decodeRequiredUUID(c.id)
    var dto = ContactDTO(
      id: id,
      radioID: decodeRequiredUUID(c.radioId),
      publicKey: c.publicKey,
      name: c.name,
      typeRawValue: c.typeRawValue,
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
      ocvPreset: c.ocvPreset,
      customOCVArrayString: c.customOcvArrayString,
      avatarImageData: c.avatarImageData,
      isMyNode: c.isMyNode,
      myNodeFirmwareVersion: c.myNodeFirmwareVersion,
      hasAvatar: meta.hasAvatar || c.avatarImageData != nil,
      avatarUpdatedAt: meta.avatarUpdatedAt.map(Date.init(timeIntervalSince1970:))
    )
    dto.textRulesID = id
    dto.textRulesOverride = TextRulesPreference.Override(ffi: meta.textRulesOverride)
    self = dto
  }
}

extension ChannelFloodScope {
  var ffiValue: MC1FFIBindings.ChannelFloodScope {
    switch self {
    case .inherit: .inherit
    case .allRegions: .allRegions
    case let .region(name): .region(name)
    }
  }
}

extension ChannelDTO {
  init(ffi meta: MC1FFIBindings.ChannelWithLocalMeta) {
    let c = meta.channel
    let id = decodeRequiredUUID(c.id)
    var dto = ChannelDTO(
      id: id,
      radioID: decodeRequiredUUID(c.radioId),
      index: c.index,
      name: c.name,
      secret: c.secret,
      isEnabled: c.isEnabled,
      lastMessageDate: c.lastMessageDate.map(Date.init(timeIntervalSince1970:)),
      unreadCount: Int(c.unreadCount),
      unreadMentionCount: Int(c.unreadMentionCount),
      notificationLevel: NotificationLevel(rawValue: Int(c.notificationLevel)) ?? .all,
      isPinned: c.isPinned,
      floodScopeModeRawValue: c.floodScopeModeRawValue,
      regionScope: c.regionScope
    )
    dto.textRulesID = id
    dto.textRulesOverride = TextRulesPreference.Override(ffi: meta.textRulesOverride)
    self = dto
  }
}

extension MessageDTO {
  init(ffi row: MC1FFIBindings.MessageSummaryRow) {
    let m = row.message
    self.init(
      id: decodeRequiredUUID(m.id),
      radioID: decodeRequiredUUID(m.radioId),
      contactID: m.contactId.flatMap(UUID.init(ffiBytes:)),
      channelIndex: m.channelIndex,
      text: m.text,
      timestamp: m.timestamp,
      createdAt: Date(timeIntervalSince1970: m.createdAt),
      sortDate: Date(timeIntervalSince1970: m.sortDate),
      direction: MessageDirection(rawValue: Int(m.direction)) ?? .outgoing,
      status: MessageStatus(rawValue: Int(m.status)) ?? .pending,
      textType: TextType(rawValue: m.textType) ?? .plain,
      ackCode: m.ackCode,
      pathLength: m.pathLength,
      snr: m.snr,
      rssi: m.rssi.map(Int.init),
      pathNodes: m.pathNodes,
      senderKeyPrefix: m.senderKeyPrefix,
      senderNodeName: m.senderNodeName,
      isRead: m.isRead,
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
      reactionTargetMessageID: m.reactionTargetMessageId.flatMap(UUID.init(ffiBytes:)),
      reactionSenderName: m.reactionSenderName,
      routeType: m.routeType.flatMap(RouteType.init(rawValue:)),
      regionScope: m.regionScope,
      regionScopeMatches: m.regionScopeMatches,
      hasLegacyPreviewBlobs: row.hasLegacyPreviewBlobs
    )
  }
}

extension MessagePageCursor {
  init(ffi: MC1FFIBindings.MessagePageCursor) {
    self.init(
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
  init(ffi: MC1FFIBindings.MessageSummaryCursorPage) {
    self.init(
      messages: ffi.messages.map(MessageDTO.init(ffi:)),
      hasMore: ffi.hasMore,
      boundaryCursor: ffi.boundaryCursor.map(MessagePageCursor.init(ffi:))
    )
  }
}

extension CenteredMessageWindow {
  init(ffi: MC1FFIBindings.CenteredMessageSummaryWindow) {
    self.init(
      messages: ffi.messages.map(MessageDTO.init(ffi:)),
      hasMoreOlder: ffi.hasMoreOlder,
      hasMoreNewer: ffi.hasMoreNewer,
      oldestCursor: ffi.oldestCursor.map(MessagePageCursor.init(ffi:)),
      newestCursor: ffi.newestCursor.map(MessagePageCursor.init(ffi:))
    )
  }
}

extension MessageRepeatDTO {
  init(ffi: MC1FFIBindings.MessageRepeatDto) {
    self.init(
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
  init(ffi: MC1FFIBindings.ReactionDto) {
    self.init(
      id: decodeRequiredUUID(ffi.id),
      messageID: decodeRequiredUUID(ffi.messageId),
      emoji: ffi.emoji,
      senderName: ffi.senderName,
      messageHash: ffi.messageHash,
      rawText: ffi.rawText,
      receivedAt: Date(timeIntervalSince1970: ffi.receivedAt),
      channelIndex: ffi.channelIndex,
      contactID: ffi.contactId.flatMap(UUID.init(ffiBytes:)),
      radioID: decodeRequiredUUID(ffi.radioId)
    )
  }
}

extension RemoteNodeSessionDTO {
  init(ffi row: MC1FFIBindings.FfiRemoteSessionRow) {
    let s = row.meta.session
    let id = decodeRequiredUUID(s.id)
    let fallbackLastMessageDate: Date? = s.lastSyncTimestamp > 0
      ? Date(timeIntervalSince1970: TimeInterval(s.lastSyncTimestamp))
      : nil
    var dto = RemoteNodeSessionDTO(
      id: id,
      radioID: decodeRequiredUUID(s.radioId),
      publicKey: s.publicKey,
      name: s.name,
      role: RemoteNodeRole(rawValue: s.role) ?? .repeater,
      latitude: s.latitude,
      longitude: s.longitude,
      isConnected: row.isConnected,
      permissionLevel: RoomPermissionLevel(rawValue: s.permissionLevel) ?? .guest,
      lastConnectedDate: s.lastConnectedDate.map(Date.init(timeIntervalSince1970:)),
      lastBatteryMillivolts: s.lastBatteryMillivolts,
      lastUptimeSeconds: s.lastUptimeSeconds,
      lastNoiseFloor: s.lastNoiseFloor,
      unreadCount: Int(s.unreadCount),
      notificationLevel: NotificationLevel(rawValue: Int(s.notificationLevel)) ?? .all,
      isPinned: s.isPinned,
      lastRxAirtimeSeconds: s.lastRxAirtimeSeconds,
      neighborCount: Int(s.neighborCount),
      lastSyncTimestamp: s.lastSyncTimestamp,
      lastMessageDate: s.lastMessageDate.map(Date.init(timeIntervalSince1970:)) ?? fallbackLastMessageDate
    )
    dto.textRulesID = id
    dto.textRulesOverride = TextRulesPreference.Override(ffi: row.meta.textRulesOverride)
    self = dto
  }
}

extension RoomMessageDTO {
  init(ffi: MC1FFIBindings.RoomMessageDto) {
    self.init(
      id: decodeRequiredUUID(ffi.id),
      sessionID: decodeRequiredUUID(ffi.sessionId),
      authorKeyPrefix: ffi.authorKeyPrefix,
      authorName: ffi.authorName,
      text: ffi.text,
      timestamp: ffi.timestamp,
      createdAt: Date(timeIntervalSince1970: ffi.createdAt),
      isFromSelf: ffi.isFromSelf,
      deduplicationKey: ffi.deduplicationKey,
      statusRawValue: Int(ffi.statusRawValue),
      ackCode: ffi.ackCode,
      roundTripTime: ffi.roundTripTime,
      retryAttempt: Int(ffi.retryAttempt),
      maxRetryAttempts: Int(ffi.maxRetryAttempts),
      failureSeen: ffi.failureSeen
    )
  }
}

extension RxLogEntryDTO {
  init(ffi: MC1FFIBindings.RxLogEntryDto) {
    self.init(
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
      channelIndex: ffi.channelIndex.flatMap { UInt8(exactly: $0) },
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
      datagramData: ffi.datagramData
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

extension TelemetrySnapshotEntry {
  init(ffi: MC1FFIBindings.TelemetrySnapshotEntryDto) {
    self.init(
      channel: Int(ffi.channel),
      type: ffi.entryType,
      value: ffi.value
    )
  }

  var ffiValue: MC1FFIBindings.TelemetrySnapshotEntryDto {
    MC1FFIBindings.TelemetrySnapshotEntryDto(
      channel: Int64(channel),
      entryType: type,
      value: value
    )
  }
}

extension NodeStatusSnapshotDTO {
  init(ffi: MC1FFIBindings.NodeStatusSnapshotDto) {
    self.init(
      id: decodeRequiredUUID(ffi.id),
      timestamp: Date(timeIntervalSince1970: ffi.timestamp),
      nodePublicKey: ffi.nodePublicKey,
      selfRadioID: ffi.selfRadioId.flatMap(UUID.init(ffiBytes:)),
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
      telemetryEntries: ffi.telemetryEntries?.map(TelemetrySnapshotEntry.init(ffi:)),
      latitude: ffi.latitude,
      longitude: ffi.longitude,
      altitude: ffi.altitude
    )
  }
}

extension TracePathRunDTO {
  init(ffi: MC1FFIBindings.TracePathRunDto) {
    self.init(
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
  init(ffi: MC1FFIBindings.SavedTracePathDto) {
    self.init(
      id: decodeRequiredUUID(ffi.id),
      radioID: decodeRequiredUUID(ffi.radioId),
      name: ffi.name,
      pathBytes: ffi.pathBytes,
      hashSize: Int(ffi.hashSize),
      createdDate: Date(timeIntervalSince1970: ffi.createdDate),
      runs: ffi.runs.map(TracePathRunDTO.init(ffi:))
    )
  }
}

extension BlockedChannelSenderDTO {
  init(ffi: MC1FFIBindings.BlockedChannelSenderDto) {
    self.init(
      id: decodeRequiredUUID(ffi.id),
      name: ffi.name,
      radioID: decodeRequiredUUID(ffi.radioId),
      dateBlocked: Date(timeIntervalSince1970: ffi.dateBlocked)
    )
  }
}

extension DiscoveredNodeDTO {
  init(ffi: MC1FFIBindings.DiscoveredNodeDto) {
    self.init(
      id: decodeRequiredUUID(ffi.id),
      radioID: decodeRequiredUUID(ffi.radioId),
      publicKey: ffi.publicKey,
      name: ffi.name,
      typeRawValue: ffi.typeRawValue,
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
  init(ffi: MC1FFIBindings.DebugLogEntryDto) {
    self.init(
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
    guard let radioID = UUID(ffiBytes: ffi.radioId),
          let deviceID = UUID(ffiBytes: ffi.deviceId),
          let pairingID = UUID(ffiBytes: ffi.pairingId) else {
      return nil
    }
    self.init(
      radioID: radioID,
      deviceID: deviceID,
      pairingID: pairingID,
      radioName: ffi.radioName,
      isFactoryReset: ffi.isFactoryReset
    )
  }
}

extension FailedSendConversationKeys {
  init(ffi: MC1FFIBindings.FfiFailedSendConversationKeys) {
    self.init(
      contactIDs: Set(ffi.contactIds.compactMap(UUID.init(ffiBytes:))),
      channelIDs: Set(ffi.channelIds.compactMap(UUID.init(ffiBytes:))),
      roomSessionIDs: Set(ffi.roomSessionIds.compactMap(UUID.init(ffiBytes:)))
    )
  }
}

extension LegacyPreviewBlobs {
  init(ffi: MC1FFIBindings.LegacyMessagePreviewBlobs) {
    self.init(imageData: ffi.imageData, iconData: ffi.iconData)
  }
}

extension RustNeighborBaseline {
  init(ffi: MC1FFIBindings.FfiNeighborBaseline) {
    self.init(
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
      .direct(radioId: radioID.ffiBytes, contactId: contactID.ffiBytes)
    case let .channel(channelIndex):
      .channel(radioId: radioID.ffiBytes, channelIndex: channelIndex)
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
  static let mecpCandidateFloor = 200
  private static let cancellationStride = 500

  private struct MatchedHit<Raw: RawSearchHit, Extra> {
    let raw: Raw
    let id: UUID
    let extra: Extra
    let displayText: String
    let originalIndex: Int
  }

  private static func postFilterHits<Raw: RawSearchHit, Extra, Output>(
    rawHits: [Raw],
    query: ChatSearchQuery,
    limit: Int,
    extractExtra: (Raw) -> Extra?,
    project: (MatchedHit<Raw, Extra>) -> Output
  ) throws -> [Output] {
    guard !query.isEmpty, limit > 0 else { return [] }
    var seenIDs: Set<UUID> = []
    var matched: [MatchedHit<Raw, Extra>] = []
    matched.reserveCapacity(min(rawHits.count, limit))

    for (index, raw) in rawHits.enumerated() {
      if index.isMultiple(of: cancellationStride) {
        try Task.checkCancellation()
      }
      guard let id = UUID(ffiBytes: raw.id),
            let extra = extractExtra(raw),
            seenIDs.insert(id).inserted else {
        continue
      }
      let fallbackHex = (!raw.isOutgoing && raw.senderName == nil)
        ? raw.authorKeyPrefix?.uppercaseHexString()
        : nil
      guard query.matches(
        rawText: raw.text,
        senderName: raw.senderName,
        fallbackHexPrefix: fallbackHex
      ) else {
        continue
      }
      matched.append(
        MatchedHit(
          raw: raw,
          id: id,
          extra: extra,
          displayText: ChatSearchQuery.normalizeSearchableText(raw.text),
          originalIndex: index
        )
      )
    }

    matched.sort { lhs, rhs in
      if lhs.raw.sortDate != rhs.raw.sortDate {
        return lhs.raw.sortDate > rhs.raw.sortDate
      }
      if lhs.raw.timestamp != rhs.raw.timestamp {
        return lhs.raw.timestamp > rhs.raw.timestamp
      }
      return lhs.originalIndex < rhs.originalIndex
    }

    return matched.prefix(limit).map(project)
  }

  static func postFilterConversationHits(
    rawHits: [MC1FFIBindings.ConversationSearchHit],
    query: ChatSearchQuery,
    limit: Int
  ) throws -> [ConversationSearchHit] {
    try postFilterHits(
      rawHits: rawHits,
      query: query,
      limit: limit,
      extractExtra: { _ in () },
      project: { entry in
        ConversationSearchHit(
          id: entry.id,
          sortDate: Date(timeIntervalSince1970: entry.raw.sortDate),
          timestamp: entry.raw.timestamp,
          displayText: entry.displayText,
          senderName: entry.raw.senderName,
          isOutgoing: entry.raw.isOutgoing
        )
      }
    )
  }

  static func postFilterGlobalHits(
    rawHits: [MC1FFIBindings.GlobalMessageSearchHit],
    query: ChatSearchQuery,
    limit: Int
  ) throws -> [GlobalMessageSearchHit] {
    try postFilterHits(
      rawHits: rawHits,
      query: query,
      limit: limit,
      extractExtra: { UUID(ffiBytes: $0.conversationId) },
      project: { entry in
        GlobalMessageSearchHit(
          id: entry.id,
          conversationID: entry.extra,
          conversationKind: GlobalMessageSearchHit.ConversationKind(ffi: entry.raw.conversationKind),
          channelIndex: entry.raw.channelIndex,
          conversationTitle: entry.raw.conversationTitle,
          senderName: entry.raw.senderName,
          isOutgoing: entry.raw.isOutgoing,
          displayText: entry.displayText,
          sortDate: Date(timeIntervalSince1970: entry.raw.sortDate),
          timestamp: entry.raw.timestamp
        )
      }
    )
  }
}
