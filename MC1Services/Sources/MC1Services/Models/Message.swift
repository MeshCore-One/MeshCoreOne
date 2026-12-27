import Foundation

/// Message delivery status
public enum MessageStatus: Int, Sendable, Codable {
  case pending = 0
  case sending = 1
  case sent = 2
  case delivered = 3
  case failed = 4
  case retrying = 5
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

// MARK: - Sendable DTO

/// A sendable snapshot of Message for cross-actor transfers
public struct MessageDTO: Sendable, Equatable, Hashable, Identifiable, Codable {
  public var id: UUID
  public var radioID: UUID
  public var contactID: UUID?
  public var channelIndex: UInt8?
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
  public var isRead: Bool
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
  public var reactionTargetMessageID: UUID?
  public var reactionSenderName: String?
  public var routeType: RouteType?
  public var regionScope: String?
  /// Sorted multi-match set. Empty when the backup key is missing.
  public var regionScopeMatches: [String]
  public var transportRawValue: UInt8?
  public var hasLegacyPreviewBlobs: Bool = false

  /// Explicit Codable so backups predating ``sortDate`` decode cleanly.
  /// Legacy envelopes have no `sortDate` key; it falls back to `createdAt`,
  /// which must be decoded first. Every other field decodes exactly as the
  /// synthesized Codable did, preserving the existing wire format.
  private enum CodingKeys: String, CodingKey {
    case id, radioID, contactID, channelIndex, text, timestamp, createdAt,
         sortDate, direction, status, textType, ackCode, pathLength, snr, rssi,
         pathNodes, senderKeyPrefix, senderNodeName, isRead, replyToID,
         roundTripTime, heardRepeats, sendCount, retryAttempt, maxRetryAttempts,
         deduplicationKey, linkPreviewURL, linkPreviewTitle, linkPreviewImageData,
         linkPreviewIconData, linkPreviewFetched, containsSelfMention, mentionSeen,
         failureSeen, timestampCorrected, senderTimestamp, reactionSummary,
         reactionTargetMessageID, reactionSenderName, routeType,
         regionScope, regionScopeMatches, transportRawValue
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    id = try container.decode(UUID.self, forKey: .id)
    radioID = try container.decode(UUID.self, forKey: .radioID)
    contactID = try container.decodeIfPresent(UUID.self, forKey: .contactID)
    channelIndex = try container.decodeIfPresent(UInt8.self, forKey: .channelIndex)
    text = try container.decode(String.self, forKey: .text)
    timestamp = try container.decode(UInt32.self, forKey: .timestamp)
    let createdAt = try container.decode(Date.self, forKey: .createdAt)
    self.createdAt = createdAt
    sortDate = try container.decodeIfPresent(Date.self, forKey: .sortDate) ?? createdAt
    direction = try container.decode(MessageDirection.self, forKey: .direction)
    status = try container.decode(MessageStatus.self, forKey: .status)
    textType = try container.decode(TextType.self, forKey: .textType)
    ackCode = try container.decodeIfPresent(UInt32.self, forKey: .ackCode)
    pathLength = try container.decode(UInt8.self, forKey: .pathLength)
    snr = try container.decodeIfPresent(Double.self, forKey: .snr)
    rssi = try container.decodeIfPresent(Int.self, forKey: .rssi)
    pathNodes = try container.decodeIfPresent(Data.self, forKey: .pathNodes)
    senderKeyPrefix = try container.decodeIfPresent(Data.self, forKey: .senderKeyPrefix)
    senderNodeName = try container.decodeIfPresent(String.self, forKey: .senderNodeName)
    isRead = try container.decode(Bool.self, forKey: .isRead)
    replyToID = try container.decodeIfPresent(UUID.self, forKey: .replyToID)
    roundTripTime = try container.decodeIfPresent(UInt32.self, forKey: .roundTripTime)
    heardRepeats = try container.decode(Int.self, forKey: .heardRepeats)
    sendCount = try container.decode(Int.self, forKey: .sendCount)
    retryAttempt = try container.decode(Int.self, forKey: .retryAttempt)
    maxRetryAttempts = try container.decode(Int.self, forKey: .maxRetryAttempts)
    deduplicationKey = try container.decodeIfPresent(String.self, forKey: .deduplicationKey)
    linkPreviewURL = try container.decodeIfPresent(String.self, forKey: .linkPreviewURL)
    linkPreviewTitle = try container.decodeIfPresent(String.self, forKey: .linkPreviewTitle)
    linkPreviewImageData = try container.decodeIfPresent(Data.self, forKey: .linkPreviewImageData)
    linkPreviewIconData = try container.decodeIfPresent(Data.self, forKey: .linkPreviewIconData)
    linkPreviewFetched = try container.decode(Bool.self, forKey: .linkPreviewFetched)
    containsSelfMention = try container.decode(Bool.self, forKey: .containsSelfMention)
    mentionSeen = try container.decode(Bool.self, forKey: .mentionSeen)
    failureSeen = try container.decodeIfPresent(Bool.self, forKey: .failureSeen) ?? false
    timestampCorrected = try container.decode(Bool.self, forKey: .timestampCorrected)
    senderTimestamp = try container.decodeIfPresent(UInt32.self, forKey: .senderTimestamp)
    reactionSummary = try container.decodeIfPresent(String.self, forKey: .reactionSummary)
    reactionTargetMessageID = try container.decodeIfPresent(UUID.self, forKey: .reactionTargetMessageID)
    reactionSenderName = try container.decodeIfPresent(String.self, forKey: .reactionSenderName)
    routeType = try container.decodeIfPresent(RouteType.self, forKey: .routeType)
    regionScope = try container.decodeIfPresent(String.self, forKey: .regionScope)
    // Missing key → []; do not invent matches from regionScope.
    regionScopeMatches = try container.decodeIfPresent([String].self, forKey: .regionScopeMatches) ?? []
    transportRawValue = try container.decodeIfPresent(UInt8.self, forKey: .transportRawValue)
    hasLegacyPreviewBlobs = false
  }

  /// Memberwise initializer for creating DTOs directly
  public init(
    id: UUID,
    radioID: UUID,
    contactID: UUID?,
    channelIndex: UInt8?,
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
    isRead: Bool,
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
    reactionTargetMessageID: UUID? = nil,
    reactionSenderName: String? = nil,
    routeType: RouteType? = nil,
    regionScope: String? = nil,
    regionScopeMatches: [String] = [],
    transportRawValue: UInt8? = nil,
    hasLegacyPreviewBlobs: Bool = false
  ) {
    self.id = id
    self.radioID = radioID
    self.contactID = contactID
    self.channelIndex = channelIndex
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
    self.isRead = isRead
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
    self.reactionTargetMessageID = reactionTargetMessageID
    self.reactionSenderName = reactionSenderName
    self.routeType = routeType
    self.regionScope = regionScope
    self.regionScopeMatches = regionScopeMatches
    self.transportRawValue = transportRawValue
    self.hasLegacyPreviewBlobs = hasLegacyPreviewBlobs
  }

  public var resolvedTransport: MessageTransport? {
    guard let transportRawValue else { return nil }
    return MessageTransport(rawValue: transportRawValue) ?? .text
  }

  public var isOutgoing: Bool {
    direction == .outgoing
  }

  public var isChannelMessage: Bool {
    channelIndex != nil
  }

  /// Timestamp to use for reaction hash computation.
  /// Uses original sender timestamp if available (for incoming messages with corrected timestamps),
  /// otherwise uses the stored timestamp.
  public var reactionTimestamp: UInt32 {
    senderTimestamp ?? timestamp
  }

  public var isPending: Bool {
    status == .pending || status == .sending
  }

  public var hasFailed: Bool {
    status == .failed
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

  /// Whether this message was flood-routed (broadcast).
  /// Priority: channelIndex (channels are always flood) → routeType from RxLog → pathLength inference.
  public var isFloodRouted: Bool {
    if channelIndex != nil { return true }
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
