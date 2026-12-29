import MC1Services
import SwiftUI

/// Horizontal row of reaction badges displayed below message bubbles
struct ReactionBadgesView: View {
  let items: [ReactionSummaryItem]
  var failedReactions: [ReactionDTO] = []
  /// Emoji to pre-select in `ReactionDetailsSheet`, or `nil` for overflow (first tab).
  let onSelect: (String?) -> Void
  var onRetryFailedReaction: ((ReactionDTO) -> Void)?
  var onDeleteFailedReaction: ((ReactionDTO) -> Void)?

  private var visibleReactions: [ReactionSummaryItem] {
    Array(items.prefix(3))
  }

  private var overflowCount: Int {
    max(0, items.count - 3)
  }

  var body: some View {
    if !items.isEmpty || !failedReactions.isEmpty {
      HStack(spacing: 0) {
        ForEach(visibleReactions) { reaction in
          Button {
            onSelect(reaction.emoji)
          } label: {
            ReactionBadge(emoji: reaction.emoji, count: reaction.count)
          }
          .buttonStyle(.plain)
          .accessibilityLabel(L10n.Chats.Reactions.badge(reaction.emoji.emojiAccessibilityName, reaction.count))
          .accessibilityHint(L10n.Chats.Reactions.badgeHint)
        }

        if overflowCount > 0 {
          Button {
            onSelect(nil)
          } label: {
            OverflowBadge(count: overflowCount)
          }
          .buttonStyle(.plain)
          .accessibilityLabel(L10n.Chats.Reactions.moreBadge(overflowCount))
          .accessibilityHint(L10n.Chats.Reactions.moreBadgeHint)
        }

        ForEach(failedReactions) { reaction in
          FailedReactionBadge(
            reaction: reaction,
            onRetry: { onRetryFailedReaction?(reaction) },
            onDelete: { onDeleteFailedReaction?(reaction) }
          )
        }
      }
    }
  }
}

private struct FailedReactionBadge: View {
  @Environment(\.appTheme) private var theme
  @Environment(\.colorSchemeContrast) private var colorSchemeContrast
  let reaction: ReactionDTO
  let onRetry: () -> Void
  let onDelete: () -> Void

  var body: some View {
    Menu {
      Button {
        onRetry()
      } label: {
        Label(L10n.Chats.Chats.Message.Action.retry, systemImage: "arrow.clockwise")
      }
      Button(role: .destructive) {
        onDelete()
      } label: {
        Label(L10n.Chats.Chats.Message.Action.delete, systemImage: "trash")
      }
    } label: {
      HStack(spacing: 4) {
        Image(systemName: "exclamationmark.circle.fill")
          .font(.caption)
          .foregroundStyle(.white)
        Text(reaction.emoji)
          .font(.subheadline)
      }
      .padding(.horizontal, 10)
      .padding(.vertical, 4)
      .background(
        AppColors.Message.outgoingBubbleFailed(highContrast: colorSchemeContrast == .increased),
        in: .capsule
      )
      .overlay(Capsule().strokeBorder(theme.surfaces?.canvas ?? Color(.systemBackground), lineWidth: 2))
    }
    .accessibilityLabel("\(reaction.emoji.emojiAccessibilityName), \(L10n.Chats.Chats.Row.failedSend)")
  }
}

private struct ReactionBadge: View {
  @Environment(\.appTheme) private var theme
  let emoji: String
  let count: Int

  var body: some View {
    HStack(spacing: 4) {
      Text(emoji)
        .font(.subheadline)
      if count > 1 {
        Text(count, format: .number)
          .font(.footnote)
          .foregroundStyle(.secondary)
      }
    }
    .padding(.horizontal, 10)
    .padding(.vertical, 4)
    .background(theme.incomingBubbleColor, in: .capsule)
    .overlay(Capsule().strokeBorder(theme.surfaces?.canvas ?? Color(.systemBackground), lineWidth: 2))
  }
}

private struct OverflowBadge: View {
  @Environment(\.appTheme) private var theme
  let count: Int

  var body: some View {
    Text("+\(count)")
      .font(.footnote)
      .foregroundStyle(.secondary)
      .padding(.horizontal, 10)
      .padding(.vertical, 4)
      .background(theme.incomingBubbleColor, in: .capsule)
      .overlay(Capsule().strokeBorder(theme.surfaces?.canvas ?? Color(.systemBackground), lineWidth: 2))
  }
}

#Preview {
  VStack(spacing: 20) {
    ReactionBadgesView(
      items: [
        ReactionSummaryItem(emoji: "👍", count: 3),
        ReactionSummaryItem(emoji: "❤️", count: 2),
        ReactionSummaryItem(emoji: "😂", count: 1)
      ],
      onSelect: { _ in }
    )

    ReactionBadgesView(
      items: [
        ReactionSummaryItem(emoji: "👍", count: 5),
        ReactionSummaryItem(emoji: "❤️", count: 3),
        ReactionSummaryItem(emoji: "😂", count: 2),
        ReactionSummaryItem(emoji: "😮", count: 1),
        ReactionSummaryItem(emoji: "😢", count: 1),
        ReactionSummaryItem(emoji: "🎉", count: 1)
      ],
      onSelect: { _ in }
    )

    ReactionBadgesView(
      items: [],
      onSelect: { _ in }
    )
  }
  .padding()
}
