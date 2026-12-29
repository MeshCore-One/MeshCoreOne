import Foundation
internal import MC1FFIBindings

public enum ReactionStatus: UInt8, Sendable, Codable, Hashable {
  case incoming = 0
  case outgoingPending = 1
  case outgoingSent = 2
  case outgoingDelivered = 3
  case outgoingFailed = 4

  public var isOutgoing: Bool {
    self != .incoming
  }

  public var hasFailed: Bool {
    self == .outgoingFailed
  }
}

public struct ReactionSummaryItem: Sendable, Equatable, Hashable, Identifiable {
  public let emoji: String
  public let count: Int

  public var id: String { emoji }

  public init(emoji: String, count: Int) {
    self.emoji = emoji
    self.count = count
  }

  public static func parse(_ summary: String?) -> [ReactionSummaryItem] {
    guard let summary, !summary.isEmpty else { return [] }
    return parseReactionSummary(summary: summary).map {
      ReactionSummaryItem(emoji: $0.emoji, count: Int($0.count))
    }
  }
}

// MARK: - Sendable DTO

public struct ReactionDTO: Sendable, Equatable, Hashable, Identifiable {
  public let id: UUID
  public var messageID: UUID
  public let emoji: String
  public let senderName: String
  public let messageHash: String
  public let rawText: String
  public let receivedAt: Date
  public var contactID: UUID?
  public var radioID: UUID
  public var status: ReactionStatus
  public var failureSeen: Bool

  public init(
    id: UUID = UUID(),
    messageID: UUID,
    emoji: String,
    senderName: String,
    messageHash: String,
    rawText: String,
    receivedAt: Date = Date(),
    contactID: UUID? = nil,
    radioID: UUID,
    status: ReactionStatus = .incoming,
    failureSeen: Bool = false
  ) {
    self.id = id
    self.messageID = messageID
    self.emoji = emoji
    self.senderName = senderName
    self.messageHash = messageHash
    self.rawText = rawText
    self.receivedAt = receivedAt
    self.contactID = contactID
    self.radioID = radioID
    self.status = status
    self.failureSeen = failureSeen
  }
}
