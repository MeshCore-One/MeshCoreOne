import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import SwiftUI
import Testing

@Suite("ChatLinkRouter Tests")
@MainActor
struct ChatLinkRouterTests {
  private func makeAppState() -> AppState {
    AppState()
  }

  @Test
  func `Returns false for plain https URLs (caller falls through to systemAction)`() throws {
    let appState = makeAppState()
    let url = try #require(URL(string: "https://apple.com"))
    let result = ChatLinkRouter.route(url, appState: appState)
    #expect(result == false)
  }

  @Test
  func `Returns false for mailto URLs (caller falls through to systemAction)`() throws {
    let appState = makeAppState()
    let url = try #require(URL(string: "mailto:test@example.com"))
    let result = ChatLinkRouter.route(url, appState: appState)
    #expect(result == false)
  }

  @Test
  func `Returns true for meshcoreone hashtag URLs and stages a pending hashtag`() async throws {
    let appState = makeAppState()
    let url = try #require(URL(string: "meshcoreone://hashtag/general"))
    let result = ChatLinkRouter.route(url, appState: appState)
    #expect(result == true)
    try await Task.sleep(for: .milliseconds(50))
    #expect(appState.navigation.pendingHashtag?.id == "#general")
  }

  @Test
  func `Returns true for meshcore map URLs and stages map focus immediately`() throws {
    let appState = makeAppState()
    let url = try #require(URL(string: "meshcore://map?lat=37.7749&lon=-122.4194"))
    let result = ChatLinkRouter.route(url, appState: appState)
    #expect(result == true)
    #expect(appState.navigation.pendingMapFocus != nil)
  }

  @Test
  func `Returns true for malformed hashtag URLs without crashing`() async throws {
    let appState = makeAppState()
    let url = try #require(URL(string: "meshcoreone://hashtag"))
    let result = ChatLinkRouter.route(url, appState: appState)
    #expect(result == true)
    try await Task.sleep(for: .milliseconds(50))
    #expect(appState.navigation.pendingHashtag == nil)
  }

  // MARK: - routeExternalOpen

  @Test
  func `routeExternalOpen stages a pending contact and switches to the Chats tab`() async throws {
    let appState = makeAppState()
    appState.navigation.selectedTab = AppTab.nodes.rawValue
    let publicKey = String(repeating: "ab", count: ProtocolLimits.publicKeySize)
    let url = try #require(URL(string: "meshcore://contact/add?name=NGC-MB&public_key=\(publicKey)&type=1"))

    let handled = ChatLinkRouter.routeExternalOpen(url, appState: appState)

    #expect(handled)
    #expect(appState.navigation.selectedTab == AppTab.chats.rawValue)
    try await Task.sleep(for: .milliseconds(50))
    #expect(appState.navigation.pendingContactLink != nil)
  }

  @Test
  func `routeExternalOpen stages a pending channel and switches to the Chats tab`() async throws {
    let appState = makeAppState()
    appState.navigation.selectedTab = AppTab.nodes.rawValue
    let secret = String(repeating: "ab", count: 16) // 32 hex chars = 16-byte channel secret
    let url = try #require(
      URL(string: "meshcore://channel/add?name=Test&secret=\(secret)&region_scope=testregion")
    )

    let handled = ChatLinkRouter.routeExternalOpen(url, appState: appState)

    #expect(handled)
    #expect(appState.navigation.selectedTab == AppTab.chats.rawValue)
    try await Task.sleep(for: .milliseconds(50))
    #expect(appState.navigation.pendingChannelLink?.name == "Test")
    #expect(appState.navigation.pendingChannelLink?.regionScope == "testregion")
  }

  @Test
  func `Existing channel match navigates without applying URL region_scope`() async throws {
    let suiteName = "test.chat-link-router.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suiteName))
    let container = try PersistenceStore.createContainer(inMemory: true)
    let appState = AppState(modelContainer: container, isPlaceholder: true, defaults: defaults)
    defer {
      appState.shutdown()
      container.shutdown()
      defaults.removePersistentDomain(forName: suiteName)
    }
    let radioID = UUID()
    let deviceID = UUID()
    let secret = Data(repeating: 0xCD, count: ProtocolLimits.channelSecretSize)
    let existing = ChannelDTO(
      id: UUID(),
      radioID: radioID,
      slotIndex: 1,
      name: "Ops",
      secret: secret,
      isEnabled: true,
      lastMessageDate: nil,
      unreadCount: 0,
      floodScope: .region("Germany")
    )

    appState.connectionManager.persistConnection(
      deviceID: deviceID,
      radioID: radioID,
      deviceName: "TestRadio"
    )

    let store = try #require(appState.offlineDataStore)
    try await store.saveChannel(existing)
    let saved = try #require(try await store.fetchChannel(id: existing.id))

    let secretHex = secret.uppercaseHexString()
    let url = try #require(
      URL(string: "meshcore://channel/add?name=Ops&secret=\(secretHex)&region_scope=attacker")
    )
    let handled = ChatLinkRouter.route(url, appState: appState)
    #expect(handled)
    try await Task.sleep(for: .milliseconds(80))

    #expect(appState.navigation.pendingChannelLink == nil)
    #expect(appState.navigation.chatsSelectedRoute == .channel(saved))
    if case let .channel(opened) = appState.navigation.chatsSelectedRoute {
      #expect(opened.floodScope == .region("Germany"))
    }

    let fetched = try await store.fetchChannel(id: existing.id)
    #expect(fetched?.floodScope == .region("Germany"))
  }

  @Test
  func `Hashtag tap matches by derived secret, not display name`() async throws {
    let suiteName = "test.chat-link-router.hashtag.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suiteName))
    let container = try PersistenceStore.createContainer(inMemory: true)
    let appState = AppState(modelContainer: container, isPlaceholder: true, defaults: defaults)
    defer {
      appState.shutdown()
      container.shutdown()
      defaults.removePersistentDomain(forName: suiteName)
    }

    let radioID = UUID()
    appState.connectionManager.persistConnection(
      deviceID: UUID(),
      radioID: radioID,
      deviceName: "TestRadio"
    )
    let store = try #require(appState.offlineDataStore)

    // A private channel named "#ops" with a non-hashtag secret must not match `#ops`.
    let decoy = ChannelDTO(
      id: UUID(),
      radioID: radioID,
      slotIndex: 1,
      name: "#ops",
      secret: Data(repeating: 0xEE, count: ProtocolLimits.channelSecretSize),
      isEnabled: true,
      lastMessageDate: nil,
      unreadCount: 0
    )
    try await store.saveChannel(decoy)

    let url = try #require(URL(string: "meshcoreone://hashtag/ops"))
    #expect(ChatLinkRouter.route(url, appState: appState))
    try await waitUntil("Decoy channel with matching name must stage join instead of navigating") {
      appState.navigation.pendingHashtag?.id == "#ops"
    }
    #expect(appState.navigation.chatsSelectedRoute == nil)

    // Now add the real hashtag channel (derived secret) with a different display name.
    appState.navigation.pendingHashtag = nil
    let realHashtag = ChannelDTO(
      id: UUID(),
      radioID: radioID,
      slotIndex: 2,
      name: "Ops Custom Label",
      secret: ChannelService.hashSecret("#ops"),
      isEnabled: true,
      lastMessageDate: nil,
      unreadCount: 0
    )
    try await store.saveChannel(realHashtag)
    let savedReal = try #require(try await store.fetchChannel(id: realHashtag.id))

    #expect(ChatLinkRouter.route(url, appState: appState))
    try await waitUntil("Hashtag tap must navigate by derived secret") {
      appState.navigation.chatsSelectedRoute == .channel(savedReal)
    }
    #expect(appState.navigation.pendingHashtag == nil)
  }

  @Test
  func `routeExternalOpen restores the previous tab for meshcoreone status URLs`() throws {
    let appState = makeAppState()
    appState.navigation.selectedTab = AppTab.nodes.rawValue
    let url = try #require(URL(string: "meshcoreone://status"))

    let handled = ChatLinkRouter.routeExternalOpen(url, appState: appState)

    #expect(handled == false)
    #expect(appState.navigation.selectedTab == AppTab.nodes.rawValue)
  }

  @Test
  func `routeExternalOpen ends on the map tab for meshcore map URLs`() throws {
    let appState = makeAppState()
    appState.navigation.selectedTab = AppTab.nodes.rawValue
    let url = try #require(URL(string: "meshcore://map?lat=37.7749&lon=-122.4194"))

    let handled = ChatLinkRouter.routeExternalOpen(url, appState: appState)

    #expect(handled)
    #expect(appState.navigation.selectedTab == AppTab.map.rawValue)
    #expect(appState.navigation.pendingMapFocus != nil)
  }

  @Test
  func `routeExternalOpen restores the previous tab for a malformed meshcore URL`() throws {
    let appState = makeAppState()
    appState.navigation.selectedTab = AppTab.nodes.rawValue
    let url = try #require(URL(string: "meshcore://garbage"))

    let handled = ChatLinkRouter.routeExternalOpen(url, appState: appState)

    #expect(handled == false)
    #expect(appState.navigation.selectedTab == AppTab.nodes.rawValue)
  }

  @Test
  func `routeExternalOpen stages a pending hashtag and switches to the Chats tab`() async throws {
    let appState = makeAppState()
    appState.navigation.selectedTab = AppTab.nodes.rawValue
    let url = try #require(URL(string: "meshcoreone://hashtag/general"))

    let handled = ChatLinkRouter.routeExternalOpen(url, appState: appState)

    #expect(handled)
    #expect(appState.navigation.selectedTab == AppTab.chats.rawValue)
    try await Task.sleep(for: .milliseconds(50))
    #expect(appState.navigation.pendingHashtag?.id == "#general")
  }

  @Test
  func `meshcoreone chats URL switches to the Chats tab`() throws {
    let appState = makeAppState()
    appState.navigation.selectedTab = AppTab.nodes.rawValue
    let url = try #require(URL(string: "meshcoreone://chats"))

    let handled = ChatLinkRouter.routeExternalOpen(url, appState: appState)

    #expect(handled)
    #expect(appState.navigation.selectedTab == AppTab.chats.rawValue)
    #expect(appState.navigation.chatsSelectedRoute == nil)
  }

  @Test
  func `meshcoreone chats direct URL navigates to matching-radio contact`() async throws {
    let suiteName = "test.chat-link-router.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suiteName))
    let container = try PersistenceStore.createContainer(inMemory: true)
    let appState = AppState(modelContainer: container, isPlaceholder: true, defaults: defaults)
    defer {
      appState.shutdown()
      container.shutdown()
      defaults.removePersistentDomain(forName: suiteName)
    }

    let radioID = UUID()
    let deviceID = UUID()
    let contact = ContactDTO(
      id: UUID(),
      radioID: radioID,
      publicKey: Data(repeating: 0x42, count: ProtocolLimits.publicKeySize),
      name: "Alice",
      typeRawValue: 1,
      flags: 0,
      outPathLength: 0xFF,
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
      unreadCount: 0
    )

    appState.connectionManager.persistConnection(
      deviceID: deviceID,
      radioID: radioID,
      deviceName: "TestRadio"
    )
    let store = try #require(appState.offlineDataStore)
    try await store.saveContact(contact)
    let saved = try #require(try await store.fetchContact(id: contact.id))

    appState.navigation.selectedTab = AppTab.nodes.rawValue
    let url = try #require(URL(string: "meshcoreone://chats/direct/\(contact.id.uuidString)"))

    let handled = ChatLinkRouter.routeExternalOpen(url, appState: appState)

    #expect(handled)
    #expect(appState.navigation.selectedTab == AppTab.chats.rawValue)
    try await waitUntil("Expected direct chat route for matching contact") {
      appState.navigation.chatsSelectedRoute == .direct(saved)
    }
  }

  @Test
  func `meshcoreone chats direct URL ignores wrong-radio contact while staying on Chats tab`() async throws {
    let suiteName = "test.chat-link-router.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suiteName))
    let container = try PersistenceStore.createContainer(inMemory: true)
    let appState = AppState(modelContainer: container, isPlaceholder: true, defaults: defaults)
    defer {
      appState.shutdown()
      container.shutdown()
      defaults.removePersistentDomain(forName: suiteName)
    }

    let activeRadioID = UUID()
    let otherRadioID = UUID()
    let deviceID = UUID()
    let foreignContact = ContactDTO(
      id: UUID(),
      radioID: otherRadioID,
      publicKey: Data(repeating: 0x24, count: ProtocolLimits.publicKeySize),
      name: "Bob",
      typeRawValue: 1,
      flags: 0,
      outPathLength: 0xFF,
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
      unreadCount: 0
    )
    let localContact = ContactDTO(
      id: UUID(),
      radioID: activeRadioID,
      publicKey: Data(repeating: 0x42, count: ProtocolLimits.publicKeySize),
      name: "Alice",
      typeRawValue: 1,
      flags: 0,
      outPathLength: 0xFF,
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
      unreadCount: 0
    )

    appState.connectionManager.persistConnection(
      deviceID: deviceID,
      radioID: activeRadioID,
      deviceName: "TestRadio"
    )
    let store = try #require(appState.offlineDataStore)
    try await store.saveContact(foreignContact)
    try await store.saveContact(localContact)
    let savedForeign = try #require(try await store.fetchContact(id: foreignContact.id))
    let savedLocal = try #require(try await store.fetchContact(id: localContact.id))
    #expect(savedForeign.radioID == otherRadioID)
    #expect(savedLocal.radioID == activeRadioID)

    appState.navigation.selectedTab = AppTab.nodes.rawValue
    let url = try #require(URL(string: "meshcoreone://chats/direct/\(foreignContact.id.uuidString)"))

    let handled = ChatLinkRouter.routeExternalOpen(url, appState: appState)
    #expect(handled)
    #expect(appState.navigation.selectedTab == AppTab.chats.rawValue)

    await ChatLinkRouter.resolveDirectChat(contactID: foreignContact.id, appState: appState)
    #expect(appState.navigation.chatsSelectedRoute == nil)
    #expect(appState.navigation.selectedTab == AppTab.chats.rawValue)

    await ChatLinkRouter.resolveDirectChat(contactID: localContact.id, appState: appState)
    #expect(appState.navigation.chatsSelectedRoute == .direct(savedLocal))
  }
}
