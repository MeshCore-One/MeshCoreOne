import MC1Services
import OSLog
import SwiftUI

private let logger = Logger(subsystem: "com.mc1", category: "BlockedChannelSendersView")

/// Settings screen listing blocked channel sender names with swipe-to-unblock.
struct BlockedChannelSendersView: View {
  @Environment(\.appState) private var appState
  @Environment(\.appTheme) private var theme

  @State private var blockedSenders: [BlockedChannelSenderDTO] = []
  @State private var isLoading = false

  var body: some View {
    Group {
      if isLoading {
        ProgressView()
      } else if blockedSenders.isEmpty {
        ContentUnavailableView(
          L10n.Settings.Blocking.ChannelSenders.Empty.title,
          systemImage: "hand.raised.slash",
          description: Text(L10n.Settings.Blocking.ChannelSenders.Empty.description)
        )
      } else {
        List {
          ForEach(blockedSenders) { sender in
            VStack(alignment: .leading, spacing: 4) {
              Text(sender.name)
                .font(.body)
              Text(sender.dateBlocked, format: .dateTime.month().day().year())
                .font(.caption)
                .foregroundStyle(.secondary)
            }
          }
          .onDelete(perform: unblock)
          .themedRowBackground(theme)
        }
        .themedCanvas(theme)
      }
    }
    .navigationTitle(L10n.Settings.Blocking.ChannelSenders.title)
    .toolbar {
      if !blockedSenders.isEmpty {
        EditButton()
      }
    }
    .task {
      await loadBlockedSenders()
    }
  }

  private func loadBlockedSenders() async {
    guard let dataStore = appState.services?.dataStore ?? appState.offlineDataStore,
          let radioID = appState.currentRadioID else { return }
    isLoading = true
    defer { isLoading = false }

    do {
      blockedSenders = try await dataStore.fetchBlockedChannelSenders(
        radioID: radioID
      )
    } catch {
      logger.error("Failed to load blocked channel senders: \(error)")
      blockedSenders = []
    }
  }

  private func unblock(at offsets: IndexSet) {
    let sendersToUnblock = offsets.map { blockedSenders[$0] }
    blockedSenders.remove(atOffsets: offsets)

    Task {
      guard let dataStore = appState.services?.dataStore ?? appState.offlineDataStore,
            let radioID = appState.currentRadioID else { return }

      for sender in sendersToUnblock {
        do {
          try await dataStore.deleteBlockedChannelSender(
            radioID: radioID,
            name: sender.name
          )
        } catch {
          logger.error("Failed to delete blocked sender '\(sender.name)': \(error)")
        }
      }

      if let services = appState.services {
        services.syncCoordinator.notifyConversationsChanged()
      } else {
        appState.refreshConversations()
      }
    }
  }
}
