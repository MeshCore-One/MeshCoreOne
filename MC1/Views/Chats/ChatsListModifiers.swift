import MC1Services
import SwiftUI

/// Search, compose, and reload chrome for the conversation list.
struct ChatsListModifiers: ViewModifier {
  @Environment(\.appState) private var appState
  @Environment(\.appTheme) private var theme
  @Environment(\.scenePhase) private var scenePhase

  let viewModel: ConversationListViewModel

  @Binding var searchText: String
  @Binding var showingNewChat: Bool
  @Binding var showingChannelOptions: Bool

  let onAnnounceOfflineStateIfNeeded: () -> Void

  func body(content: Content) -> some View {
    content
      .themedCanvas(theme)
      .navigationTitle(L10n.Chats.Chats.title)
      // Always-visible drawer keeps search below the large title. Default toolbar
      // placement on iOS 26 draws both in the same slot.
      .searchable(
        text: $searchText,
        placement: .navigationBarDrawer(displayMode: .always),
        prompt: L10n.Chats.Chats.Search.placeholder
      )
      .toolbar {
        bleStatusToolbarItem()
        ToolbarItem(placement: .automatic) {
          Menu {
            Button {
              showingNewChat = true
            } label: {
              Label(L10n.Chats.Chats.Compose.newChat, systemImage: "person")
            }

            Button {
              showingChannelOptions = true
            } label: {
              Label(L10n.Chats.Chats.Compose.newChannel, systemImage: "number")
            }
          } label: {
            Label(L10n.Chats.Chats.Compose.newMessage, systemImage: "square.and.pencil")
          }
        }
      }
      .task {
        viewModel.configure(
          dependencies: ConversationListViewModel.Dependencies(
            dataStore: { appState.offlineDataStore },
            notificationService: { appState.services?.notificationService },
            syncCoordinator: { appState.syncCoordinator },
            connectionState: { appState.connectionState },
            currentRadioID: { appState.currentRadioID }
          )
        )
        await viewModel.requestConversationReload()?.value
        onAnnounceOfflineStateIfNeeded()
      }
      .task(id: scenePhase != .background) {
        guard scenePhase != .background else { return }
        if viewModel.hasLoadedOnce {
          await viewModel.refreshFailedSendIndicators()
        }
        for await event in appState.messageEventStream.events() {
          if viewModel.shouldRefreshFailedSendIndicators(for: event) {
            await viewModel.refreshFailedSendIndicators()
          }
        }
      }
      .onChange(of: appState.servicesVersion) { _, _ in
        guard scenePhase != .background else { return }
        viewModel.requestConversationReload()
      }
      .onChange(of: appState.conversationsVersion) { _, _ in
        viewModel.requestConversationReload()
      }
      .onChange(of: appState.connectionState) { _, newState in
        if newState == .disconnected, scenePhase != .background {
          viewModel.requestConversationReload()
        }
      }
      // Surfaces direct-message and room delete failures; the channel retry alert lives on
      // ChatsConversationSheets, and only one can present since deletes happen one at a time.
      .errorAlert(Binding(
        get: { viewModel.errorMessage },
        set: { viewModel.errorMessage = $0 }
      ))
  }
}
