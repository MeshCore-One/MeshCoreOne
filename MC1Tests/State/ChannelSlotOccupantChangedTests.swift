import Foundation
@testable import MC1
@testable import MC1Services
import Testing
import UserNotifications

@Suite("Channel Slot Occupant Changed")
@MainActor
struct ChannelSlotOccupantChangedTests {
  private func makeDefaults() -> UserDefaults {
    let suiteName = "test.channel-slot.\(UUID().uuidString)"
    let defaults = UserDefaults(suiteName: suiteName)!
    defaults.removePersistentDomain(forName: suiteName)
    return defaults
  }

  private func makeChannel(radioID: UUID, slotIndex: UInt8?) -> ChannelDTO {
    ChannelDTO(
      id: UUID(),
      radioID: radioID,
      slotIndex: slotIndex,
      name: slotIndex.map { "Channel \($0)" } ?? "Archived",
      secret: Data(repeating: slotIndex ?? 0xAA, count: ProtocolLimits.channelSecretSize),
      isEnabled: true,
      lastMessageDate: nil,
      unreadCount: 0,
      unreadMentionCount: 0,
      notificationLevel: .all,
      isPinned: false
    )
  }

  @Test
  func `closes open chat for a changed slot, stops playback, and preserves ChannelId draft`() async {
    let defaults = makeDefaults()
    let radioID = UUID()
    let channel = makeChannel(radioID: radioID, slotIndex: 5)
    let draftID = ChatConversationID.channel(radioID: radioID, channelID: channel.id)
    DraftStore(defaults: defaults).setDraft("unsent", for: draftID)
    let appState = AppState(defaults: defaults)
    defer { appState.shutdown() }
    let playbackTarget = MeshSeqPlaybackTarget.message(id: UUID(), scope: .chat(draftID))
    appState.meshSeqPlaybackController.toggleLoop(target: playbackTarget, canonicalText: "", defaultLoop: false)
    #expect(appState.meshSeqPlaybackController.resolvedLoop(for: playbackTarget, defaultLoop: false))
    appState.navigation.chatsSelectedRoute = .channel(channel)

    await appState.handleChannelSlotOccupantChanged(radioID: radioID, indices: [5])

    #expect(appState.navigation.chatsSelectedRoute == nil)
    #expect(!appState.meshSeqPlaybackController.resolvedLoop(for: playbackTarget, defaultLoop: false))
    #expect(DraftStore(defaults: defaults).draft(for: draftID) == "unsent")
  }

  @Test
  func `leaves an open chat on another slot, unslotted channel, or other radio alone`() async {
    let appState = AppState()
    defer { appState.shutdown() }
    let radioID = UUID()
    let channel = makeChannel(radioID: radioID, slotIndex: 3)
    appState.navigation.chatsSelectedRoute = .channel(channel)

    await appState.handleChannelSlotOccupantChanged(radioID: radioID, indices: [5])
    await appState.handleChannelSlotOccupantChanged(radioID: UUID(), indices: [3])

    #expect(appState.navigation.chatsSelectedRoute == .channel(channel))

    let unslotted = makeChannel(radioID: radioID, slotIndex: nil)
    appState.navigation.chatsSelectedRoute = .channel(unslotted)
    await appState.handleChannelSlotOccupantChanged(radioID: radioID, indices: [0, 3, 5])
    #expect(appState.navigation.chatsSelectedRoute == .channel(unslotted))
  }

  @Test
  func `dismisses the open channel and clears its scroll target for the changed slot`() async {
    let appState = AppState()
    defer { appState.shutdown() }
    let radioID = UUID()
    let channel = makeChannel(radioID: radioID, slotIndex: 5)
    appState.navigation.navigateToChannel(with: channel, scrollToMessageID: UUID())

    await appState.handleChannelSlotOccupantChanged(radioID: radioID, indices: [5])

    #expect(appState.navigation.chatsSelectedRoute == nil)
    #expect(appState.navigation.pendingScrollTarget == nil)
  }

  @Test
  func `batched delivered notification filter selects only the changed radio legacy slots`() async {
    let radioA = UUID()
    let radioB = UUID()
    func makeRequest(id: String, radioID: UUID, channelIndex: Int) -> UNNotificationRequest {
      let content = UNMutableNotificationContent()
      content.userInfo = [
        "radioID": radioID.uuidString,
        "channelIndex": channelIndex
      ]
      return UNNotificationRequest(identifier: id, content: content, trigger: nil)
    }

    let requests = [
      makeRequest(id: "a-1", radioID: radioA, channelIndex: 1),
      makeRequest(id: "a-3", radioID: radioA, channelIndex: 3),
      makeRequest(id: "a-4", radioID: radioA, channelIndex: 4),
      makeRequest(id: "b-1", radioID: radioB, channelIndex: 1)
    ]
    let ops = NotificationService.SystemOperations(
      setBadgeCount: { _ in },
      deliveredRequests: { requests },
      removeDeliveredNotifications: { _ in }
    )

    let removed = await NotificationService.deliveredNotificationIdentifiers(
      forChannelIDs: [],
      radioID: radioA,
      legacyChannelIndices: [1, 3],
      systemOperations: ops
    )
    #expect(Set(removed) == Set(["a-1", "a-3"]))
  }
}
