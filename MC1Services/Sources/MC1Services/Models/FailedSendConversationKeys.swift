import Foundation

/// Conversation identities with at least one unseen outgoing `.failed` send.
/// Channel IDs are resolved under the query `radioID` so list mapping cannot attach another radio's slot.
public struct FailedSendConversationKeys: Sendable, Equatable {
  public let contactIDs: Set<UUID>
  public let channelIDs: Set<UUID>
  public let roomMembershipIDs: Set<UUID>
  public let unseenFailedDMCount: Int
  public let newestFailedDMRepeatsHeard: Int
  public let newestFailedDMContactID: UUID?

  public init(
    contactIDs: Set<UUID> = [],
    channelIDs: Set<UUID> = [],
    roomMembershipIDs: Set<UUID> = [],
    unseenFailedDMCount: Int = 0,
    newestFailedDMRepeatsHeard: Int = 0,
    newestFailedDMContactID: UUID? = nil
  ) {
    self.contactIDs = contactIDs
    self.channelIDs = channelIDs
    self.roomMembershipIDs = roomMembershipIDs
    self.unseenFailedDMCount = unseenFailedDMCount
    self.newestFailedDMRepeatsHeard = newestFailedDMRepeatsHeard
    self.newestFailedDMContactID = newestFailedDMContactID
  }

  public static let empty = FailedSendConversationKeys()
}
