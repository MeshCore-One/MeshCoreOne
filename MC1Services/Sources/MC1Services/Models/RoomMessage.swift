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

// MARK: - Sendable DTO

/// A sendable snapshot of RoomMessage for cross-actor transfers
public struct RoomMessageDTO: Sendable, Equatable, Identifiable, Hashable {
  public let id: UUID
  public var sessionID: UUID
  public let authorKeyPrefix: Data
  public let authorName: String?
  public let text: String
  public let timestamp: UInt32
  public let createdAt: Date
  public let isFromSelf: Bool
  public let deduplicationKey: String
  public let statusRawValue: Int
  public let ackCode: UInt32?
  public let roundTripTime: UInt32?
  public let retryAttempt: Int
  public let maxRetryAttempts: Int
  public let failureSeen: Bool
  public let hasInlineMedia: Bool

  public init(
    id: UUID = UUID(),
    sessionID: UUID,
    authorKeyPrefix: Data,
    authorName: String? = nil,
    text: String,
    timestamp: UInt32,
    createdAt: Date = Date(),
    isFromSelf: Bool = false,
    status: MessageStatus = .delivered,
    ackCode: UInt32? = nil,
    roundTripTime: UInt32? = nil,
    retryAttempt: Int = 0,
    maxRetryAttempts: Int = 0,
    failureSeen: Bool = false,
    hasInlineMedia: Bool? = nil
  ) {
    self.id = id
    self.sessionID = sessionID
    self.authorKeyPrefix = authorKeyPrefix
    self.authorName = authorName
    self.text = text
    self.timestamp = timestamp
    self.createdAt = createdAt
    self.isFromSelf = isFromSelf
    statusRawValue = status.rawValue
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
      authorKeyPrefix: authorKeyPrefix,
      text: text
    )
  }

  init(
    id: UUID,
    sessionID: UUID,
    authorKeyPrefix: Data,
    authorName: String?,
    text: String,
    timestamp: UInt32,
    createdAt: Date,
    isFromSelf: Bool,
    deduplicationKey: String,
    statusRawValue: Int,
    ackCode: UInt32?,
    roundTripTime: UInt32?,
    retryAttempt: Int,
    maxRetryAttempts: Int,
    failureSeen: Bool,
    hasInlineMedia: Bool
  ) {
    self.id = id
    self.sessionID = sessionID
    self.authorKeyPrefix = authorKeyPrefix
    self.authorName = authorName
    self.text = text
    self.timestamp = timestamp
    self.createdAt = createdAt
    self.isFromSelf = isFromSelf
    self.deduplicationKey = deduplicationKey
    self.statusRawValue = statusRawValue
    self.ackCode = ackCode
    self.roundTripTime = roundTripTime
    self.retryAttempt = retryAttempt
    self.maxRetryAttempts = maxRetryAttempts
    self.failureSeen = failureSeen
    self.hasInlineMedia = hasInlineMedia
  }

  public var authorDisplayName: String {
    authorName ?? authorKeyPrefix.map { String(format: "%02X", $0) }.joined()
  }

  public var date: Date {
    Date(timeIntervalSince1970: TimeInterval(timestamp))
  }

  public var status: MessageStatus {
    MessageStatus(rawValue: statusRawValue) ?? .delivered
  }
}
