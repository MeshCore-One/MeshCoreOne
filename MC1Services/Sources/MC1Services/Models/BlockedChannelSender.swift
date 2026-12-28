import Foundation

// MARK: - Sendable DTO

/// A sendable snapshot of BlockedChannelSender for cross-actor transfers.
public struct BlockedChannelSenderDTO: Sendable, Equatable, Identifiable, Codable {
  public let id: UUID
  public let name: String
  public var radioID: UUID
  public let dateBlocked: Date

  public init(
    id: UUID = UUID(),
    name: String,
    radioID: UUID,
    dateBlocked: Date = .now
  ) {
    self.id = id
    self.name = name
    self.radioID = radioID
    self.dateBlocked = dateBlocked
  }
}
