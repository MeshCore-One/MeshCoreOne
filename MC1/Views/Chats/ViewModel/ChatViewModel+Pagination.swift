import MC1Services
import SwiftUI

extension ChatViewModel {
  // MARK: - Pagination

  /// Load older messages when user scrolls near the top.
  func loadOlderMessages() async {
    await loadPagedMessages(direction: "older") {
      try await timeline.loadOlder()
    }
  }

  /// Load newer messages when scrolling down in a detached historical window.
  func loadNewerMessages() async {
    await loadPagedMessages(direction: "newer") {
      try await timeline.loadNewer()
    }
  }

  private func loadPagedMessages(
    direction: String,
    fetch: () async throws -> [MessageDTO]
  ) async {
    guard dataStore != nil else { return }

    let channel = currentChannel

    do {
      let loadedMessages = try await fetch()
      guard !loadedMessages.isEmpty else { return }

      if let channel {
        registerChannelSenders(from: loadedMessages, radioID: channel.radioID)
      }
    } catch {
      errorBannerMessage = L10n.Chats.Chats.Error.loadOlderMessagesFailed
      logger.error("Failed to load \(direction) messages: \(error)")
    }
  }
}
