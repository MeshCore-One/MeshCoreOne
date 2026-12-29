import Foundation

/// Uniquely identifies a (radio, conversation) pair so a single
/// `ChatCoordinator` instance can be shared across multiple
/// `ChatViewModel`s — iPad split view, sheet dismissal, navigation
/// transitions. The `ChatCoordinatorRegistry` keys its dictionary on
/// this value.
public struct ChatConversationID: Hashable, Sendable {
  public let radioID: UUID
  let conversation: ConversationKey

  enum ConversationKey: Hashable {
    case dm(contactID: UUID)
    case channel(channelID: UUID)
  }
}

public extension ChatConversationID {
  static func dm(radioID: UUID, contactID: UUID) -> ChatConversationID {
    ChatConversationID(radioID: radioID, conversation: .dm(contactID: contactID))
  }

  static func channel(radioID: UUID, channelID: UUID) -> ChatConversationID {
    ChatConversationID(radioID: radioID, conversation: .channel(channelID: channelID))
  }
}

public extension ChatConversationID {
  private static let keySeparator = "|"
  private static let dmKeySegment = "dm"
  private static let channelKeySegment = "ch"

  /// Pinned encoding used as the `DraftStore` dictionary key; changing it orphans persisted drafts.
  var draftStorageKey: String {
    switch conversation {
    case let .dm(contactID):
      [radioID.uuidString, Self.dmKeySegment, contactID.uuidString]
        .joined(separator: Self.keySeparator)
    case let .channel(channelID):
      [radioID.uuidString, Self.channelKeySegment, channelID.uuidString]
        .joined(separator: Self.keySeparator)
    }
  }
}

extension ChatConversationID {
  static func legacyChannelDraftStorageKey(radioID: UUID, channelIndex: UInt8) -> String {
    [radioID.uuidString, channelKeySegment, String(channelIndex)]
      .joined(separator: keySeparator)
  }

  static func parseLegacyChannelDraftStorageKey(_ key: String) -> (radioID: UUID, channelIndex: UInt8)? {
    let parts = key.split(separator: keySeparator, omittingEmptySubsequences: false)
    guard parts.count == 3,
          parts[1] == channelKeySegment,
          let radioID = UUID(uuidString: String(parts[0])),
          let channelIndex = UInt8(parts[2]) else {
      return nil
    }
    return (radioID, channelIndex)
  }
}
