import Foundation
@testable import MC1
@testable import MC1Services
import Testing

@Suite("Navigation State Tests")
@MainActor
struct NavigationStateTests {
  // MARK: - Test Helpers

  private static func makeContact(
    id: UUID = UUID(),
    name: String = "TestContact"
  ) -> ContactDTO {
    ContactDTO(
      id: id,
      radioID: UUID(),
      publicKey: Data(repeating: 0xAA, count: 32),
      name: name,
      typeRawValue: 0x01,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: nil,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0,
      unreadMentionCount: 0,
      ocvPreset: nil,
      customOCVArrayString: nil
    )
  }

  private static func makeChannel(
    id: UUID = UUID(),
    name: String = "TestChannel",
    index: UInt8 = 0
  ) -> ChannelDTO {
    ChannelDTO(
      id: id,
      radioID: UUID(),
      slotIndex: index,
      name: name,
      secret: Data(),
      isEnabled: true,
      lastMessageDate: nil,
      unreadCount: 0,
      unreadMentionCount: 0,
      notificationLevel: .all,
      isPinned: false
    )
  }

  private static func makeRoomSession(
    id: UUID = UUID(),
    name: String = "TestRoom",
    isConnected: Bool = false
  ) -> RemoteNodeSessionDTO {
    RemoteNodeSessionDTO(
      id: id,
      radioID: UUID(),
      publicKey: Data(repeating: 0xBB, count: 32),
      name: name,
      role: .roomServer,
      latitude: 0,
      longitude: 0,
      isConnected: isConnected,
      permissionLevel: .readWrite,
      lastConnectedDate: nil,
      lastBatteryMillivolts: nil,
      lastUptimeSeconds: nil,
      lastNoiseFloor: nil,
      unreadCount: 0,
      notificationLevel: .all,
      isPinned: false,
      lastRxAirtimeSeconds: nil,
      neighborCount: 0,
      lastSyncTimestamp: 0,
      lastMessageDate: nil
    )
  }

  // MARK: - Cross-kind replacement

  @Test
  func `cross-kind navigation replaces prior scroll targets and room authentication`() {
    let appState = AppState()
    let contact = Self.makeContact()
    let channel = Self.makeChannel()
    let connectedRoom = Self.makeRoomSession(isConnected: true)
    let disconnectedRoom = Self.makeRoomSession(isConnected: false)

    appState.navigation.navigateToChat(with: contact, scrollToMessageID: UUID())
    appState.navigation.navigateToRoom(with: connectedRoom)
    #expect(appState.navigation.pendingScrollTarget == nil)
    #expect(appState.navigation.chatsSelectedRoute == .room(connectedRoom))

    appState.navigation.navigateToChat(with: contact, scrollToMessageID: UUID())
    appState.navigation.navigateToChannel(with: channel)
    #expect(appState.navigation.pendingScrollTarget == nil)
    #expect(appState.navigation.chatsSelectedRoute == .channel(channel))

    appState.navigation.navigateToRoom(with: disconnectedRoom)
    #expect(appState.navigation.pendingRoomAuthentication == disconnectedRoom)
    #expect(appState.navigation.chatsSelectedRoute == nil)

    appState.navigation.navigateToChat(with: contact)
    #expect(appState.navigation.pendingRoomAuthentication == nil)
    #expect(appState.navigation.chatsSelectedRoute == .direct(contact))
  }

  @Test
  func `presentDisconnectedRoom clears the route without changing tabs`() {
    let appState = AppState()
    let contact = Self.makeContact()
    let session = Self.makeRoomSession(isConnected: false)
    appState.navigation.navigateToChat(with: contact)
    appState.navigation.selectedTab = AppTab.nodes.rawValue

    appState.navigation.presentDisconnectedRoom(session)

    #expect(appState.navigation.selectedTab == AppTab.nodes.rawValue)
    #expect(appState.navigation.chatsSelectedRoute == nil)
    #expect(appState.navigation.pendingRoomAuthentication == session)
  }

  @Test
  func `disconnected navigateToRoom closes an open direct and selects Chats`() {
    let appState = AppState()
    let contact = Self.makeContact()
    let session = Self.makeRoomSession(isConnected: false)
    appState.navigation.navigateToChat(with: contact)

    appState.navigation.navigateToRoom(with: session)

    #expect(appState.navigation.chatsSelectedRoute == nil)
    #expect(appState.navigation.pendingRoomAuthentication == session)
    #expect(appState.navigation.selectedTab == AppTab.chats.rawValue)
  }

  @Test
  func `refreshChatsSelection presents a room that dropped while selected`() {
    let appState = AppState()
    let connected = Self.makeRoomSession(isConnected: true)
    let disconnected = Self.makeRoomSession(id: connected.id, isConnected: false)
    appState.navigation.setChatsRoute(.room(connected))

    appState.navigation.refreshChatsSelection(
      from: [.room(disconnected)],
      retainingDirectContactIDs: nil
    )

    #expect(appState.navigation.chatsSelectedRoute == nil)
    #expect(appState.navigation.pendingRoomAuthentication == disconnected)
    #expect(appState.navigation.lastSelectedRoomIsConnected == nil)
  }

  @Test
  func `refreshChatsSelection keeps a room opened while disconnected`() {
    let appState = AppState()
    let disconnected = Self.makeRoomSession(isConnected: false)
    appState.navigation.setChatsRoute(.room(disconnected))
    #expect(appState.navigation.lastSelectedRoomIsConnected == false)

    appState.navigation.refreshChatsSelection(
      from: [.room(disconnected)],
      retainingDirectContactIDs: nil
    )
    #expect(appState.navigation.chatsSelectedRoute == .room(disconnected))
    #expect(appState.navigation.pendingRoomAuthentication == nil)
  }

  @Test
  func `refreshChatsSelection clears an unmatched channel or room`() {
    let appState = AppState()
    appState.navigation.setChatsRoute(.channel(Self.makeChannel()))
    appState.navigation.refreshChatsSelection(from: [], retainingDirectContactIDs: [])
    #expect(appState.navigation.chatsSelectedRoute == nil)

    appState.navigation.setChatsRoute(.room(Self.makeRoomSession(isConnected: false)))
    appState.navigation.refreshChatsSelection(from: [], retainingDirectContactIDs: nil)
    #expect(appState.navigation.chatsSelectedRoute == nil)
    #expect(appState.navigation.pendingRoomAuthentication == nil)
  }

  // MARK: - Reaction scroll consumption

  @Test
  func `takePendingScrollTarget consumes only the matching conversation`() {
    let appState = AppState()
    let contact = Self.makeContact()
    let other = Self.makeContact(name: "Other")
    let messageID = UUID()
    appState.navigation.navigateToChat(with: contact, scrollToMessageID: messageID)

    let stolen = appState.navigation.takePendingScrollTarget(
      matchingKind: .direct,
      conversationID: other.id
    )
    #expect(stolen == nil)
    #expect(appState.navigation.pendingScrollToMessageID == messageID)

    let taken = appState.navigation.takePendingScrollTarget(
      matchingKind: .direct,
      conversationID: contact.id
    )
    #expect(taken == messageID)
    #expect(appState.navigation.pendingScrollTarget == nil)

    let again = appState.navigation.takePendingScrollTarget(
      matchingKind: .direct,
      conversationID: contact.id
    )
    #expect(again == nil)
  }

  @Test
  func `repeated reaction taps mint distinct request identities`() {
    let appState = AppState()
    let contact = Self.makeContact()
    let messageID = UUID()

    appState.navigation.navigateToChat(with: contact, scrollToMessageID: messageID)
    let first = appState.navigation.pendingScrollTarget?.requestID
    appState.navigation.navigateToChat(with: contact, scrollToMessageID: messageID)
    let second = appState.navigation.pendingScrollTarget?.requestID

    #expect(first != nil)
    #expect(second != nil)
    #expect(first != second)
    #expect(appState.navigation.pendingScrollToMessageID == messageID)
  }

  @Test
  func `explicit root navigation bumps generation for the same conversation`() {
    let appState = AppState()
    let contact = Self.makeContact()

    appState.navigation.navigateToChat(with: contact)
    let afterFirst = appState.navigation.chatsRootNavigationGeneration
    appState.navigation.selectedTab = AppTab.nodes.rawValue
    let afterTabSwitch = appState.navigation.chatsRootNavigationGeneration
    appState.navigation.navigateToChat(with: contact)

    #expect(afterFirst == 1)
    #expect(afterTabSwitch == afterFirst)
    #expect(appState.navigation.chatsRootNavigationGeneration == 2)
    #expect(appState.navigation.chatsSelectedRoute == .direct(contact))
  }

  // MARK: - Payload identity

  @Test
  func `ChatRoute equality ignores payload refresh`() {
    let id = UUID()
    let original = Self.makeContact(id: id, name: "Original")
    let refreshed = Self.makeContact(id: id, name: "Renamed")

    #expect(ChatRoute.direct(original) == ChatRoute.direct(refreshed))
    #expect(ChatRoute.direct(original) != ChatRoute.direct(Self.makeContact(name: "Other")))
  }

  @Test
  func `refreshedPayload keeps unmatched direct and clears unmatched channel or room`() {
    let contact = Self.makeContact(name: "Messageless")
    let channel = Self.makeChannel()
    let room = Self.makeRoomSession(isConnected: true)

    #expect(ChatRoute.direct(contact).refreshedPayload(
      from: [],
      retainingDirectContactIDs: [contact.id]
    ) == .direct(contact))
    #expect(ChatRoute.direct(contact).refreshedPayload(
      from: [],
      retainingDirectContactIDs: nil
    ) == .direct(contact))
    #expect(ChatRoute.direct(contact).refreshedPayload(
      from: [],
      retainingDirectContactIDs: []
    ) == nil)
    #expect(ChatRoute.direct(contact).refreshedPayload(
      from: [],
      retainingDirectContactIDs: [UUID()]
    ) == nil)
    #expect(ChatRoute.channel(channel).refreshedPayload(from: [], retainingDirectContactIDs: nil) == nil)
    #expect(ChatRoute.room(room).refreshedPayload(from: [], retainingDirectContactIDs: [contact.id]) == nil)
  }

  @Test
  func `refreshedPayload updates matched direct payload`() {
    let id = UUID()
    let original = Self.makeContact(id: id, name: "Original")
    let refreshed = Self.makeContact(id: id, name: "Renamed")
    let conversations: [Conversation] = [.direct(refreshed)]

    let result = ChatRoute.direct(original).refreshedPayload(
      from: conversations,
      retainingDirectContactIDs: []
    )

    #expect(result == .direct(refreshed))
    guard case let .direct(contact) = result else {
      Issue.record("Expected a direct route")
      return
    }
    #expect(contact.name == "Renamed")
  }

  @Test
  func `refreshedPayload returns matched disconnected room`() {
    let id = UUID()
    let connected = Self.makeRoomSession(id: id, isConnected: true)
    let disconnected = Self.makeRoomSession(id: id, isConnected: false)
    let conversations: [Conversation] = [.room(disconnected)]

    let result = ChatRoute.room(connected).refreshedPayload(
      from: conversations,
      retainingDirectContactIDs: []
    )

    #expect(result == .room(disconnected))
    #expect(result?.roomIsConnected == false)
  }

  // MARK: - Discovery / contact exclusivity

  @Test
  func `navigateToDiscovery clears a selected contact`() {
    let appState = AppState()
    let contact = Self.makeContact()
    appState.navigation.navigateToContactDetail(contact)

    appState.navigation.navigateToDiscovery()

    #expect(appState.navigation.nodesSelection == .discovery)
    #expect(appState.navigation.nodesSelection?.rootContact == nil)
  }

  @Test
  func `navigateToContactDetail clears Discovery`() {
    let appState = AppState()
    let contact = Self.makeContact()
    appState.navigation.navigateToDiscovery()

    appState.navigation.navigateToContactDetail(contact)

    #expect(appState.navigation.nodesSelection != .discovery)
    #expect(appState.navigation.nodesSelection?.rootContact == contact)
  }

  // MARK: - Invalidation

  @Test
  func `explicit disconnect preserves offline routes`() {
    let appState = AppState()
    let contact = Self.makeContact()
    appState.navigation.chatsSelectedRoute = .direct(contact)
    appState.navigation.nodesSelection = .contact(contact)
    appState.navigation.selectedTool = .lineOfSight
    appState.navigation.selectedSetting = .notifications

    appState.navigation.clearPerDeviceSelection()

    #expect(appState.navigation.chatsSelectedRoute == .direct(contact))
    #expect(appState.navigation.nodesSelection?.rootContact == contact)
    #expect(appState.navigation.selectedTool == .lineOfSight)
    #expect(appState.navigation.selectedSetting == .notifications)
  }

  @Test
  func `explicit disconnect clears radio-dependent tool and My Device settings`() {
    let appState = AppState()
    appState.navigation.selectedTool = .tracePath
    appState.navigation.selectedSetting = .radio
    appState.navigation.chatsSelectedRoute = .direct(Self.makeContact())

    appState.navigation.clearPerDeviceSelection()

    #expect(appState.navigation.selectedTool == nil)
    #expect(appState.navigation.selectedSetting == nil)
    #expect(appState.navigation.chatsSelectedRoute != nil)
  }

  @Test
  func `full-radio invalidation clears chats, nodes, and pending conversation intents`() {
    let appState = AppState()
    let contact = Self.makeContact()
    let session = Self.makeRoomSession(isConnected: false)
    appState.navigation.navigateToChat(with: contact, scrollToMessageID: UUID())
    appState.navigation.pendingRoomAuthentication = session
    appState.navigation.nodesSelection = .discovery
    appState.navigation.selectedTool = .tracePath
    appState.navigation.selectedSetting = .radio
    appState.navigation.pendingContactLink = ContactResult(
      name: "Alex",
      publicKey: Data(repeating: 0xAB, count: 32),
      contactType: .chat
    )

    appState.navigation.clearPerRadioSelection()

    #expect(appState.navigation.chatsSelectedRoute == nil)
    #expect(appState.navigation.pendingScrollTarget == nil)
    #expect(appState.navigation.pendingRoomAuthentication == nil)
    #expect(appState.navigation.nodesSelection?.rootContact == nil)
    #expect(appState.navigation.nodesSelection != .discovery)
    #expect(appState.navigation.selectedTool == nil)
    #expect(appState.navigation.selectedSetting == nil)
    #expect(appState.navigation.pendingContactLink != nil)
  }
}
