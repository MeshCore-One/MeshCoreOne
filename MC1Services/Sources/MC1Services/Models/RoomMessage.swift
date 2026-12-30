import Foundation
internal import MC1FFIBindings

// MARK: - Deduplication

public extension RoomMessageDTO {
  /// Generate a deduplication key for message uniqueness.
  /// Uses timestamp + author prefix + first 8 chars of content hash.
  static func generateDeduplicationKey(
    timestamp: UInt32,
    authorKeyPrefix: Data,
    text: String
  ) -> String {
    roomMessageDedupKey(timestamp: timestamp, authorKeyPrefix: authorKeyPrefix, text: text)
  }
}

/// Room message status split by incoming reception vs broadcast outgoing delivery.
public enum RoomMessageStatus: Sendable, Codable, Equatable, Hashable {
  case received
  case outgoing(BroadcastDeliveryStatus)

  public var isReceived: Bool {
    if case .received = self { return true }
    return false
  }

  public var isPending: Bool {
    if case .outgoing(.pending) = self { return true }
    return false
  }

  public var isSent: Bool {
    if case .outgoing(.sent) = self { return true }
    return false
  }

  public var isFailed: Bool {
    if case .outgoing(.failed) = self { return true }
    return false
  }

  private enum CodingKeys: String, CodingKey {
    case outgoing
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
        debugDescription: "Unknown RoomMessageStatus string: \(raw)"
      )
    }
    let container = try decoder.container(keyedBy: CodingKeys.self)
    if container.contains(.outgoing) {
      self = try .outgoing(container.decode(BroadcastDeliveryStatus.self, forKey: .outgoing))
    } else {
      throw DecodingError.dataCorrupted(
        DecodingError.Context(codingPath: decoder.codingPath, debugDescription: "Invalid RoomMessageStatus payload")
      )
    }
  }

  public func encode(to encoder: Encoder) throws {
    switch self {
    case .received:
      var single = encoder.singleValueContainer()
      try single.encode("received")
    case let .outgoing(status):
      var container = encoder.container(keyedBy: CodingKeys.self)
      try container.encode(status, forKey: .outgoing)
    }
  }
}

// MARK: - Author

public enum RoomPostAuthor: Sendable, Equatable, Hashable {
  case selfLocal
  case remote(prefix: Data?)

  public var isFromSelf: Bool {
    self == .selfLocal
  }

  public var keyPrefix: Data? {
    switch self {
    case .selfLocal: nil
    case let .remote(prefix): prefix
    }
  }
}

// MARK: - Sendable DTO

/// A sendable snapshot of RoomMessage for cross-actor transfers
public struct RoomMessageDTO: Sendable, Equatable, Identifiable, Hashable {
  public let id: UUID
  public let admittedSeq: Int64
  public var roomMembershipID: UUID
  public let author: RoomPostAuthor
  public let authorName: String?
  public let text: String
  public let timestamp: UInt32
  public let createdAt: Date
  public let deduplicationKey: String
  public let status: RoomMessageStatus
  public let ackCode: UInt32?
  public let roundTripTime: UInt32?
  public let retryAttempt: Int
  public let maxRetryAttempts: Int
  public let failureSeen: Bool
  public let hasInlineMedia: Bool

  public var authorKeyPrefix: Data {
    author.keyPrefix ?? Data()
  }

  public var isFromSelf: Bool {
    author.isFromSelf
  }

  public init(
    id: UUID = UUID(),
    admittedSeq: Int64 = 0,
    roomMembershipID: UUID,
    author: RoomPostAuthor,
    authorName: String? = nil,
    text: String,
    timestamp: UInt32,
    createdAt: Date = Date(),
    status: RoomMessageStatus? = nil,
    ackCode: UInt32? = nil,
    roundTripTime: UInt32? = nil,
    retryAttempt: Int = 0,
    maxRetryAttempts: Int = 0,
    failureSeen: Bool = false,
    hasInlineMedia: Bool? = nil
  ) {
    self.id = id
    self.admittedSeq = admittedSeq
    self.roomMembershipID = roomMembershipID
    self.author = author
    self.authorName = authorName
    self.text = text
    self.timestamp = timestamp
    self.createdAt = createdAt
    self.status = status ?? (author.isFromSelf ? .outgoing(.pending) : .received)
    self.ackCode = ackCode
    self.roundTripTime = roundTripTime
    self.retryAttempt = retryAttempt
    self.maxRetryAttempts = maxRetryAttempts
    self.failureSeen = failureSeen
    self.hasInlineMedia = hasInlineMedia ?? (
      MCOImageCodec.hasMCOImagePrefix(text) || MeshSeqCodec.containsTextPrefix(text)
    )
    deduplicationKey = RoomMessageDTO.generateDeduplicationKey(
      timestamp: timestamp,
      authorKeyPrefix: author.keyPrefix ?? Data(),
      text: text
    )
  }

  init(
    id: UUID,
    admittedSeq: Int64,
    roomMembershipID: UUID,
    author: RoomPostAuthor,
    authorName: String?,
    text: String,
    timestamp: UInt32,
    createdAt: Date,
    deduplicationKey: String,
    status: RoomMessageStatus,
    ackCode: UInt32?,
    roundTripTime: UInt32?,
    retryAttempt: Int,
    maxRetryAttempts: Int,
    failureSeen: Bool,
    hasInlineMedia: Bool
  ) {
    self.id = id
    self.admittedSeq = admittedSeq
    self.roomMembershipID = roomMembershipID
    self.author = author
    self.authorName = authorName
    self.text = text
    self.timestamp = timestamp
    self.createdAt = createdAt
    self.deduplicationKey = deduplicationKey
    self.status = status
    self.ackCode = ackCode
    self.roundTripTime = roundTripTime
    self.retryAttempt = retryAttempt
    self.maxRetryAttempts = maxRetryAttempts
    self.failureSeen = failureSeen
    self.hasInlineMedia = hasInlineMedia
  }

  public var authorDisplayName: String {
    authorName ?? author.keyPrefix?.map { String(format: "%02X", $0) }.joined() ?? ""
  }

  public var date: Date {
    Date(timeIntervalSince1970: TimeInterval(timestamp))
  }
}
