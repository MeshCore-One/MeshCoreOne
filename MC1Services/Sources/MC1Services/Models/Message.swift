import Foundation

/// Direct-message outgoing delivery status.
public enum DmDeliveryStatus: String, Sendable, Codable, Equatable, Hashable {
  case pending
  case sent
  case delivered
  case failed
}

/// Channel and room broadcast outgoing delivery status (no end-to-end delivered state).
public enum BroadcastDeliveryStatus: String, Sendable, Codable, Equatable, Hashable {
  case pending
  case sent
  case failed
}

/// Delivery lifecycle split by reception vs DM-outgoing vs channel broadcast.
public enum MessageStatus: Sendable, Codable, Equatable, Hashable {
  case received
  case dmOutgoing(DmDeliveryStatus)
  case channelOutgoing(BroadcastDeliveryStatus)

  public var isReceived: Bool {
    if case .received = self { return true }
    return false
  }

  public var isPending: Bool {
    switch self {
    case .dmOutgoing(.pending), .channelOutgoing(.pending): true
    default: false
    }
  }

  public var isSent: Bool {
    switch self {
    case .dmOutgoing(.sent), .channelOutgoing(.sent): true
    default: false
    }
  }

  public var isDelivered: Bool {
    if case .dmOutgoing(.delivered) = self { return true }
    return false
  }

  public var isFailed: Bool {
    switch self {
    case .dmOutgoing(.failed), .channelOutgoing(.failed): true
    default: false
    }
  }

  private enum CodingKeys: String, CodingKey {
    case dmOutgoing
    case channelOutgoing
  }

  public init(from decoder: Decoder) throws {
    if let single = try? decoder.singleValueContainer(),
       let raw = try? single.decode(String.self) {
      if raw == "received" {
        self = .received
        return
      }
      throw DecodingError.dataCorruptedError(
        in: single,
        debugDescription: "Unknown MessageStatus string: \(raw)"
      )
    }
    let container = try decoder.container(keyedBy: CodingKeys.self)
    if container.contains(.dmOutgoing) {
      self = try .dmOutgoing(container.decode(DmDeliveryStatus.self, forKey: .dmOutgoing))
    } else if container.contains(.channelOutgoing) {
      self = try .channelOutgoing(container.decode(BroadcastDeliveryStatus.self, forKey: .channelOutgoing))
    } else {
      throw DecodingError.dataCorrupted(
        DecodingError.Context(codingPath: decoder.codingPath, debugDescription: "Invalid MessageStatus payload")
      )
    }
  }

  public func encode(to encoder: Encoder) throws {
    switch self {
    case .received:
      var single = encoder.singleValueContainer()
      try single.encode("received")
    case let .dmOutgoing(status):
      var container = encoder.container(keyedBy: CodingKeys.self)
      try container.encode(status, forKey: .dmOutgoing)
    case let .channelOutgoing(status):
      var container = encoder.container(keyedBy: CodingKeys.self)
      try container.encode(status, forKey: .channelOutgoing)
    }
  }
}

/// Message direction
public enum MessageDirection: Int, Sendable, Codable {
  case incoming = 0
  case outgoing = 1
}

public enum MessageTransport: UInt8, Sendable, Codable {
  case text = 0
  case channelDataMCOImage = 1
  case channelDataMeshSeq = 2
}

public enum MessagePayloadKind: UInt8, Sendable, Codable, Hashable {
  case text = 0
  case mcoImage = 1
  case meshSeq = 2
}

public enum MessageContent: Sendable, Hashable {
  case text(String, hasInlineMedia: Bool)
  case mcoImageBytes(Data)
  case meshSeqBytes(Data)
}

// MARK: - Sendable DTO

/// A sendable snapshot of Message for cross-actor transfers
public struct MessageDTO: Sendable, Equatable, Hashable, Identifiable {
  public var id: UUID
  public var admittedSeq: Int64
  public var radioID: UUID
  public var contactID: UUID?
  public var channelID: UUID?
  public var text: String
  public var timestamp: UInt32
  public var createdAt: Date
  public var sortDate: Date
  public var direction: MessageDirection
  public var status: MessageStatus
  public var textType: TextType
  public var ackCode: UInt32?
  public var pathLength: UInt8
  public var snr: Double?
  public var rssi: Int?
  public var pathNodes: Data?
  public var senderKeyPrefix: Data?
  public var senderNodeName: String?
  public var replyToID: UUID?
  public var roundTripTime: UInt32?
  public var heardRepeats: Int
  public var sendCount: Int
  public var retryAttempt: Int
  public var maxRetryAttempts: Int
  public var deduplicationKey: String?
  public var linkPreviewURL: String?
  public var linkPreviewTitle: String?
  public var linkPreviewImageData: Data?
  public var linkPreviewIconData: Data?
  public var linkPreviewFetched: Bool
  public var containsSelfMention: Bool
  public var mentionSeen: Bool
  public var failureSeen: Bool
  public var timestampCorrected: Bool
  public var senderTimestamp: UInt32?
  public var reactionSummary: String?
  public var reactionSummaryItems: [ReactionSummaryItem]
  public var reactionTargetMessageID: UUID?
  public var reactionSenderName: String?
  public var routeType: RouteType?
  public var regionScope: String?
  /// Sorted multi-match set. Empty when the backup key is missing.
  public var regionScopeMatches: [String]
  public var transportRawValue: UInt8?
  public var payloadKind: MessagePayloadKind
  public var mediaBlob: Data?
  public var hasWireSendTime: Bool
  public var hasInlineMedia: Bool
  public var content: MessageContent

  /// Memberwise initializer for creating DTOs directly
  public init(
    id: UUID,
    admittedSeq: Int64 = 0,
    radioID: UUID,
    contactID: UUID?,
    channelID: UUID?,
    text: String,
    timestamp: UInt32,
    createdAt: Date,
    sortDate: Date? = nil,
    direction: MessageDirection,
    status: MessageStatus,
    textType: TextType,
    ackCode: UInt32?,
    pathLength: UInt8,
    snr: Double?,
    rssi: Int? = nil,
    pathNodes: Data? = nil,
    senderKeyPrefix: Data?,
    senderNodeName: String?,
    replyToID: UUID?,
    roundTripTime: UInt32?,
    heardRepeats: Int,
    sendCount: Int = 1,
    retryAttempt: Int,
    maxRetryAttempts: Int,
    deduplicationKey: String? = nil,
    linkPreviewURL: String? = nil,
    linkPreviewTitle: String? = nil,
    linkPreviewImageData: Data? = nil,
    linkPreviewIconData: Data? = nil,
    linkPreviewFetched: Bool = false,
    containsSelfMention: Bool = false,
    mentionSeen: Bool = false,
    failureSeen: Bool = false,
    timestampCorrected: Bool = false,
    senderTimestamp: UInt32? = nil,
    reactionSummary: String? = nil,
    reactionSummaryItems: [ReactionSummaryItem]? = nil,
    reactionTargetMessageID: UUID? = nil,
    reactionSenderName: String? = nil,
    routeType: RouteType? = nil,
    regionScope: String? = nil,
    regionScopeMatches: [String] = [],
    transportRawValue: UInt8? = nil,
    payloadKind: MessagePayloadKind? = nil,
    mediaBlob: Data? = nil,
    hasWireSendTime: Bool? = nil,
    hasInlineMedia: Bool? = nil,
    content: MessageContent? = nil
  ) {
    self.id = id
    self.admittedSeq = admittedSeq
    self.radioID = radioID
    self.contactID = contactID
    self.channelID = channelID
    self.text = text
    self.timestamp = timestamp
    self.createdAt = createdAt
    self.sortDate = sortDate ?? createdAt
    self.direction = direction
    self.status = status
    self.textType = textType
    self.ackCode = ackCode
    self.pathLength = pathLength
    self.snr = snr
    self.rssi = rssi
    self.pathNodes = pathNodes
    self.senderKeyPrefix = senderKeyPrefix
    self.senderNodeName = senderNodeName
    self.replyToID = replyToID
    self.roundTripTime = roundTripTime
    self.heardRepeats = heardRepeats
    self.sendCount = sendCount
    self.retryAttempt = retryAttempt
    self.maxRetryAttempts = maxRetryAttempts
    self.deduplicationKey = deduplicationKey
    self.linkPreviewURL = linkPreviewURL
    self.linkPreviewTitle = linkPreviewTitle
    self.linkPreviewImageData = linkPreviewImageData
    self.linkPreviewIconData = linkPreviewIconData
    self.linkPreviewFetched = linkPreviewFetched
    self.containsSelfMention = containsSelfMention
    self.mentionSeen = mentionSeen
    self.failureSeen = failureSeen
    self.timestampCorrected = timestampCorrected
    self.senderTimestamp = senderTimestamp
    self.reactionSummary = reactionSummary
    if let reactionSummaryItems {
      self.reactionSummaryItems = reactionSummaryItems
    } else if let reactionSummary, !reactionSummary.isEmpty {
      self.reactionSummaryItems = ReactionSummaryItem.parse(reactionSummary)
    } else {
      self.reactionSummaryItems = []
    }
    self.reactionTargetMessageID = reactionTargetMessageID
    self.reactionSenderName = reactionSenderName
    self.routeType = routeType
    self.regionScope = regionScope
    self.regionScopeMatches = regionScopeMatches
    self.transportRawValue = transportRawValue

    let resolvedPayloadKind: MessagePayloadKind = if let payloadKind {
      payloadKind
    } else if let content {
      switch content {
      case .text: .text
      case .mcoImageBytes: .mcoImage
      case .meshSeqBytes: .meshSeq
      }
    } else if let transportRawValue, let transport = MessageTransport(rawValue: transportRawValue) {
      switch transport {
      case .text: .text
      case .channelDataMCOImage: .mcoImage
      case .channelDataMeshSeq: .meshSeq
      }
    } else {
      .text
    }
    self.payloadKind = resolvedPayloadKind
    self.mediaBlob = mediaBlob

    let resolvedHasInlineMedia: Bool = if let hasInlineMedia {
      hasInlineMedia
    } else if case let .text(_, inlineMedia) = content {
      inlineMedia
    } else if resolvedPayloadKind == .text {
      MCOImageCodec.hasMCOImagePrefix(text) || MeshSeqCodec.containsTextPrefix(text)
    } else {
      false
    }
    self.hasInlineMedia = resolvedHasInlineMedia
    self.content = content ?? .text(text, hasInlineMedia: resolvedHasInlineMedia)

    self.hasWireSendTime = if let hasWireSendTime {
      hasWireSendTime
    } else if channelID != nil, resolvedPayloadKind == .meshSeq {
      (senderTimestamp ?? timestamp) != 0
    } else if channelID != nil, resolvedPayloadKind == .mcoImage {
      direction == .outgoing
    } else {
      true
    }
  }

  public var resolvedTransport: MessageTransport? {
    guard let transportRawValue else { return nil }
    return MessageTransport(rawValue: transportRawValue) ?? .text
  }

  public var isOutgoing: Bool {
    direction == .outgoing
  }

  public var isChannelMessage: Bool {
    channelID != nil
  }

  /// Timestamp to use for reaction hash computation.
  /// Uses original sender timestamp if available (for incoming messages with corrected timestamps),
  /// otherwise uses the stored timestamp.
  public var reactionTimestamp: UInt32 {
    senderTimestamp ?? timestamp
  }

  public var isPending: Bool {
    status.isPending
  }

  public var hasFailed: Bool {
    status.isFailed
  }

  /// Returns a new MessageDTO with the given mutations applied.
  public func copy(_ mutations: (inout MessageDTO) -> Void) -> MessageDTO {
    var copy = self
    mutations(&copy)
    return copy
  }

  /// Date used for display and sorting (local receive time)
  public var date: Date {
    createdAt
  }

  /// Date derived from the sender's device clock (may differ from `date` if the sender's clock is skewed)
  public var senderDate: Date {
    Date(timeIntervalSince1970: TimeInterval(timestamp))
  }

  /// Raw, uncorrected send time the sender stamped on the wire.
  /// Unlike `senderDate`, this is not clock-corrected, so a skewed
  /// sender clock surfaces its literal value.
  public var wireSentDate: Date {
    Date(timeIntervalSince1970: TimeInterval(senderTimestamp ?? timestamp))
  }

  /// Hop count from a path-length byte `decodePathLen` accepts. A rejected byte, including 0xFF, has none.
  public var hopCount: Int? {
    decodePathLen(pathLength)?.hopCount
  }

  public var isFloodRouted: Bool {
    if channelID != nil { return true }
    if let routeType { return routeType == .flood || routeType == .tcFlood }
    return pathLength != ProtocolLimits.floodPathSentinel
  }

  /// Whether this message was direct-routed (pre-built path, hops consumed in transit).
  public var isDirectRouted: Bool {
    !isFloodRouted
  }

  /// Hash size per hop in bytes (1, 2, or 3), derived from pathLength upper 2 bits
  public var pathHashSize: Int {
    decodePathLen(pathLength)?.hashSize ?? 1
  }

  /// Hash size per hop in bytes (1, 2, or 3) when the path length byte encodes a
  /// valid hash mode; nil for reserved modes or the no-path marker (0xFF).
  public var pathHashSizeIfKnown: Int? {
    decodePathLen(pathLength)?.hashSize
  }

  /// Each hop as its raw hash bytes plus uppercase hex, e.g. `[(0xA3, "A3"), (0x7F, "7F")]`.
  /// The raw bytes are needed to match a hop against a repeater's public-key prefix.
  public var pathHops: [(data: Data, hex: String)] {
    guard let pathNodes else { return [] }
    return pathNodes.pathHops(hashSize: pathHashSize)
  }

  /// Path nodes as hex strings for display, chunked by hash size
  public var pathNodesHex: [String] {
    pathHops.map(\.hex)
  }

  /// Path as arrow-separated string (e.g., "A3 → 7F → 42")
  public var pathString: String {
    pathNodesHex.joined(separator: " → ")
  }

  /// Path as comma-separated string for clipboard (e.g., "A3,7F,42")
  public var pathStringForClipboard: String {
    pathNodesHex.joined(separator: ",")
  }

  // MARK: - Same-Sender Reordering

  /// Maximum time window (in seconds) within which consecutive messages from the same sender
  /// are re-sorted by sender timestamp to preserve intended send order.
  private static let sameSenderReorderWindow: TimeInterval = 5

  /// Reorders messages within narrow same-sender clusters by sender timestamp.
  ///
  /// Expects input already sorted by `sortDate` (the display sort key). When multiple
  /// messages from the same sender fall within a short window, mesh relay may deliver them
  /// out of order. This function detects those clusters and re-sorts them by the sender's
  /// claimed timestamp to restore the intended conversation order. The cluster window is
  /// measured on `sortDate` — the same key the input is sorted by — so it stays non-negative
  /// and cannot pull together rows that are far apart on the display axis.
  public static func reorderSameSenderClusters(_ messages: [MessageDTO]) -> [MessageDTO] {
    guard messages.count > 1 else { return messages }

    var result = messages
    var clusterStart = 0

    while clusterStart < result.count {
      var clusterEnd = clusterStart + 1

      // Extend the cluster while consecutive messages match the same sender/direction
      // and fall within the reorder window
      while clusterEnd < result.count {
        let gap = result[clusterEnd].sortDate.timeIntervalSince(result[clusterEnd - 1].sortDate)
        guard isSameSender(result[clusterEnd], result[clusterEnd - 1]),
              gap <= sameSenderReorderWindow else { break }
        clusterEnd += 1
      }

      // Sort the cluster by sender timestamp if it contains more than one message
      if clusterEnd - clusterStart > 1 {
        let sorted = result[clusterStart..<clusterEnd].sorted {
          if $0.timestamp != $1.timestamp { return $0.timestamp < $1.timestamp }
          return $0.createdAt < $1.createdAt
        }
        result.replaceSubrange(clusterStart..<clusterEnd, with: sorted)
      }

      clusterStart = clusterEnd
    }

    return result
  }

  private static func isSameSender(_ a: MessageDTO, _ b: MessageDTO) -> Bool {
    guard a.direction == b.direction, a.isChannelMessage == b.isChannelMessage else { return false }

    // For channel messages, compare sender node name (nil = unknown, treat as different).
    // senderNodeName isn't unique — two users with the same name may be falsely clustered.
    if a.isChannelMessage {
      guard let nameA = a.senderNodeName, let nameB = b.senderNodeName else { return false }
      return nameA == nameB
    }

    // For DMs, same-direction messages share the same sender
    return true
  }
}
