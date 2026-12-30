import MC1Services
import SwiftUI

/// A single row in the mention suggestions popup
struct MentionSuggestionRow: View {
  let suggestion: MentionSuggestion

  var body: some View {
    HStack(spacing: 12) {
      switch suggestion {
      case let .contact(contact):
        ContactAvatar(contact: contact, size: 32)
      case let .channelSender(sender):
        ContactAvatar(name: sender.display, size: 32)
      }

      Text(suggestion.displayName)
        .lineLimit(1)

      Spacer()
    }
    .padding(.horizontal, 12)
    .padding(.vertical, 8)
    .contentShape(.rect)
    .accessibilityElement(children: .combine)
    .accessibilityLabel(L10n.Chats.Chats.Mention.Accessibility.label(suggestion.displayName))
    .accessibilityHint(suggestion.isSavedContact
      ? L10n.Chats.Chats.Mention.Accessibility.hintContact
      : L10n.Chats.Chats.Mention.Accessibility.hintChannel)
  }
}
