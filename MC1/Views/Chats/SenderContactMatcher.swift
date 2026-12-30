import Foundation
import MC1Services

/// Shared helper for resolving a channel sender's display name to stored contacts.
///
/// Channel messages carry a human-readable sender name rather than a stable ID, so
/// features that need to act on the sender (Block Sender, Send DM) rely on
/// case-insensitive name matching against the local contact list.
enum SenderContactMatcher {
  static func filter(
    contacts: [ContactDTO],
    senderName: String,
    excludeBlocked: Bool = false
  ) -> [ContactDTO] {
    guard let normalizedSender = ChannelSenderDisplayName.normalize(senderName) else {
      return []
    }
    return contacts.filter { contact in
      (!excludeBlocked || !contact.isBlocked)
        && ChannelSenderDisplayName.normalize(contact.name)?.matchKey == normalizedSender.matchKey
    }
  }
}
