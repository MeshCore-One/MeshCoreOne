import Foundation
import MC1Services

enum MentionSuggestion: Identifiable, Sendable, Equatable {
  case contact(ContactDTO)
  case channelSender(ChannelSenderDisplayName)

  var id: String {
    switch self {
    case let .contact(contact):
      "contact:\(contact.id.uuidString)"
    case let .channelSender(sender):
      "channel:\(sender.matchKey.stableUUID.uuidString)"
    }
  }

  var displayName: String {
    switch self {
    case let .contact(contact):
      contact.displayName
    case let .channelSender(sender):
      sender.display
    }
  }

  var mentionName: String {
    switch self {
    case let .contact(contact):
      contact.name
    case let .channelSender(sender):
      sender.display
    }
  }

  var isSavedContact: Bool {
    if case .contact = self { return true }
    return false
  }
}
