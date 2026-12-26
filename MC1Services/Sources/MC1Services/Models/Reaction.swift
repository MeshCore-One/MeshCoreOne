import Foundation

// MARK: - Sendable DTO

public struct ReactionDTO: Sendable, Equatable, Hashable, Identifiable, Codable {
  public let id: UUID
  public var messageID: UUID
  public let emoji: String
  public let senderName: String
  public let messageHash: String
  public let rawText: String
  public let receivedAt: Date
  /// Mutable so backup import can rewrite it in lockstep with the parent channel
  /// message when a channel relocates to a different local slot.
  public var channelIndex: UInt8?
  public var contactID: UUID?
  public var radioID: UUID

  public init(
    id: UUID = UUID(),
    messageID: UUID,
    emoji: String,
    senderName: String,
    messageHash: String,
    rawText: String,
    receivedAt: Date = Date(),
    channelIndex: UInt8? = nil,
    contactID: UUID? = nil,
    radioID: UUID
  ) {
    self.id = id
    self.messageID = messageID
    self.emoji = emoji
    self.senderName = senderName
    self.messageHash = messageHash
    self.rawText = rawText
    self.receivedAt = receivedAt
    self.channelIndex = channelIndex
    self.contactID = contactID
    self.radioID = radioID
  }
}
