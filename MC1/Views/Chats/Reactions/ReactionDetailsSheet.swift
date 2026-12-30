// MC1/Views/Chats/Reactions/ReactionDetailsSheet.swift
import MC1Services
import OSLog
import SwiftUI

/// Sheet showing who reacted with each emoji.
struct ReactionDetailsSheet: View {
  let messageID: UUID
  var initialEmoji: String?

  @Environment(\.appState) private var appState
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.appTheme) private var theme

  private let logger = Logger(subsystem: "com.mc1", category: "ReactionDetailsSheet")

  @State private var reactions: [ReactionDTO] = []
  @State private var selectedEmoji: String?
  @State private var isLoading = true
  @State private var errorMessage: String?

  private var emojiGroups: [(emoji: String, reactions: [ReactionDTO])] {
    Dictionary(grouping: reactions, by: \.emoji)
      .map { (emoji: $0.key, reactions: $0.value) }
      .sorted { lhs, rhs in
        if lhs.reactions.count != rhs.reactions.count {
          return lhs.reactions.count > rhs.reactions.count
        }
        let lhsEarliest = lhs.reactions.map(\.receivedAt).min() ?? .distantPast
        let rhsEarliest = rhs.reactions.map(\.receivedAt).min() ?? .distantPast
        return lhsEarliest < rhsEarliest
      }
  }

  private var selectedReactions: [ReactionDTO] {
    emojiGroups.first { $0.emoji == selectedEmoji }?.reactions ?? []
  }

  var body: some View {
    NavigationStack {
      VStack(spacing: 0) {
        if isLoading {
          ProgressView()
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if reactions.isEmpty {
          ContentUnavailableView(
            L10n.Chats.Reactions.EmptyState.title,
            systemImage: "face.smiling",
            description: Text(L10n.Chats.Reactions.EmptyState.description)
          )
        } else {
          emojiTabsView
          Divider()
          senderListView
        }
      }
      .navigationTitle(L10n.Chats.Reactions.title)
      .errorAlert($errorMessage)
      .task {
        await loadReactions()
      }
    }
    .presentationDetents([.medium, .large])
    .presentationDragIndicator(.visible)
  }

  private var emojiTabsView: some View {
    ScrollView(.horizontal) {
      HStack(spacing: 8) {
        ForEach(emojiGroups, id: \.emoji) { group in
          Button {
            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.2)) {
              selectedEmoji = group.emoji
            }
          } label: {
            EmojiTab(
              emoji: group.emoji,
              count: group.reactions.count,
              isSelected: selectedEmoji == group.emoji
            )
          }
          .buttonStyle(.plain)
        }
      }
      .padding()
    }
    .scrollIndicators(.hidden)
  }

  private var senderListView: some View {
    List(selectedReactions) { reaction in
      HStack(spacing: 8) {
        Text(reaction.senderName)
        Spacer()
        if reaction.status.hasFailed {
          Button(L10n.Chats.Chats.Message.Action.retry) {
            Task { await retryReaction(reaction) }
          }
          .font(.caption.weight(.semibold))
          .buttonStyle(.bordered)
          Button(role: .destructive) {
            Task { await deleteReaction(reaction) }
          } label: {
            Image(systemName: "trash")
              .font(.caption)
          }
          .buttonStyle(.borderless)
          .accessibilityLabel(L10n.Chats.Chats.Message.Action.delete)
        } else {
          Text(reaction.receivedAt, format: .relative(presentation: .named))
            .foregroundStyle(.secondary)
            .font(.caption)
        }
      }
    }
    .listStyle(.plain)
    .themedCanvas(theme)
  }

  private func retryReaction(_ reaction: ReactionDTO) async {
    guard let messageService = appState.services?.messageService else {
      errorMessage = L10n.Chats.Chats.Alert.UnableToSend.message
      return
    }
    do {
      try await messageService.retryReaction(id: reaction.id)
      await loadReactions()
    } catch {
      logger.debug("Failed to retry reaction \(reaction.id): \(error)")
      errorMessage = ChatViewModel.copyForEnqueueFailure(error)
    }
  }

  private func deleteReaction(_ reaction: ReactionDTO) async {
    guard let messageService = appState.services?.messageService else {
      errorMessage = MessageServiceError.notConnected.userFacingMessage
      return
    }
    do {
      try await messageService.deleteReaction(id: reaction.id)
      await loadReactions()
    } catch {
      logger.debug("Failed to delete reaction \(reaction.id): \(error)")
      errorMessage = error.userFacingMessage
    }
  }

  private func loadReactions() async {
    guard let dataStore = appState.services?.dataStore else {
      isLoading = false
      return
    }

    do {
      reactions = try await dataStore.fetchReactions(for: messageID)
      selectedEmoji = Self.resolvedSelection(
        preferred: selectedEmoji ?? initialEmoji,
        available: emojiGroups.map(\.emoji)
      )
    } catch {
      logger.debug("Failed to fetch reactions for message \(messageID): \(error)")
    }

    isLoading = false
  }
}

extension ReactionDetailsSheet {
  /// Uses `preferred` when it is still in `available`; otherwise the first group so overflow
  /// and a vanished reaction still land on a tab.
  static func resolvedSelection(preferred: String?, available: [String]) -> String? {
    if let preferred, available.contains(preferred) {
      return preferred
    }
    return available.first
  }
}

private struct EmojiTab: View {
  let emoji: String
  let count: Int
  let isSelected: Bool

  var body: some View {
    HStack(spacing: 4) {
      Text(emoji)
      Text(count, format: .number)
        .font(.caption)
        .bold()
    }
    .padding(.horizontal, 12)
    .padding(.vertical, 8)
    .background(isSelected ? Color.accentColor : Color.clear, in: .capsule)
    .foregroundStyle(isSelected ? .white : .primary)
    .accessibilityAddTraits(isSelected ? .isSelected : [])
  }
}

#Preview {
  ReactionDetailsSheet(messageID: UUID())
    .environment(\.appState, AppState())
}
