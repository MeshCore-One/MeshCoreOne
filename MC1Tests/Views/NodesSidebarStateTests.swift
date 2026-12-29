import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Nodes retained sidebar state", .timeLimit(.minutes(1)))
@MainActor
struct NodesSidebarStateTests {
  @Test
  func `sidebar ignores outgoing renderer search focus and scroll updates`() {
    let state = ContactsSidebarState()
    defer { state.end() }
    let visibleID = UUID()
    state.searchText = "Alex"
    state.scrollPositionID = visibleID
    state.isSearchFocused = true

    state.beginContainerSwap(epoch: 1)
    state.updateSearchText("", containerSwapEpoch: 0)
    state.updateSearchFocus(false, containerSwapEpoch: 0)
    state.updateScrollPosition(UUID(), containerSwapEpoch: 0)
    state.updateScrollPosition(nil, containerSwapEpoch: 1)

    #expect(state.searchText == "Alex")
    #expect(state.scrollPositionID == visibleID)
    #expect(state.isSearchFocused)

    state.updateSearchFocus(false, containerSwapEpoch: 1)
    #expect(!state.isSearchFocused)
  }

  @Test
  func `top clearing accepts only the current active renderer`() {
    let state = ContactsSidebarState()
    let visibleID = UUID()
    state.scrollPositionID = visibleID
    state.beginContainerSwap(epoch: 1)
    state.clearScrollPosition(containerSwapEpoch: 0)
    #expect(state.scrollPositionID == visibleID)
    state.clearScrollPosition(containerSwapEpoch: 1)
    #expect(state.scrollPositionID == nil)
    state.updateScrollPosition(visibleID, containerSwapEpoch: 1)
    state.end()
    state.clearScrollPosition(containerSwapEpoch: 1)
    #expect(state.scrollPositionID == visibleID)
  }

  @Test
  func `Discovery ignores outgoing renderer and ended entry updates`() {
    let state = DiscoveryState()
    defer { state.end() }
    let visibleID = UUID()
    state.searchText = "Alex"
    state.scrollPositionID = visibleID
    state.isSearchFocused = true

    state.beginContainerSwap(epoch: 1)
    state.updateSearchText("", containerSwapEpoch: 0)
    state.updateSearchFocus(false, containerSwapEpoch: 0)
    state.updateScrollPosition(UUID(), containerSwapEpoch: 0)
    state.updateScrollPosition(nil, containerSwapEpoch: 1)

    #expect(state.searchText == "Alex")
    #expect(state.scrollPositionID == visibleID)
    #expect(state.isSearchFocused)

    state.end()
    state.updateSearchText("", containerSwapEpoch: 1)
    state.updateSearchFocus(false, containerSwapEpoch: 1)
    state.updateScrollPosition(UUID(), containerSwapEpoch: 1)
    #expect(state.isSearchFocused)
    #expect(state.searchText == "Alex")
    #expect(state.scrollPositionID == visibleID)
  }

  @Test
  func `Blocked Contacts rejects outgoing renderer and ended entry scroll updates`() {
    let state = BlockedContactsState()
    let visibleID = UUID()
    state.scrollPositionID = visibleID
    state.beginContainerSwap(epoch: 1)
    state.updateScrollPosition(UUID(), containerSwapEpoch: 0)
    state.updateScrollPosition(nil, containerSwapEpoch: 1)
    #expect(state.scrollPositionID == visibleID)

    state.end()
    state.updateScrollPosition(UUID(), containerSwapEpoch: 1)
    #expect(state.scrollPositionID == visibleID)
  }

  @Test
  func `Blocked Contacts loads blocked contacts offline from offlineDataStore`() async throws {
    let fixture = try makeFixture()
    defer { fixture.cleanUp() }
    #expect(fixture.appState.services == nil)
    let store = try #require(fixture.appState.offlineDataStore)
    let blocked = ContactDTO.testFixture(
      radioID: fixture.radioID,
      publicKey: Data(repeating: 0xC1, count: ProtocolLimits.publicKeySize),
      name: "Blocked Node",
      isBlocked: true
    )
    let allowed = ContactDTO.testFixture(
      radioID: fixture.radioID,
      publicKey: Data(repeating: 0xC2, count: ProtocolLimits.publicKeySize),
      name: "Allowed Node",
      isBlocked: false
    )
    try await store.saveContact(blocked)
    try await store.saveContact(allowed)

    let state = BlockedContactsState()
    defer { state.end() }
    state.configure(appState: fixture.appState)
    state.reloadIfNeeded(appState: fixture.appState)

    try await waitUntil("BlockedContactsState should load offline blocked contacts") {
      !state.isLoading && state.contacts.map(\.id) == [blocked.id]
    }
    #expect(state.errorMessage == nil)
  }

  @Test
  func `initial Favorites choice is applied once and preserves a user's later segment`() {
    let model = ContactsViewModel()
    model.contacts = [makeContact(isFavorite: true)]
    model.hasLoadedOnce = true
    let state = ContactsSidebarState(viewModel: model)

    state.firstLoadCompleted()
    #expect(state.selectedSegment == .favorites)

    state.selectedSegment = .contacts
    state.beginContainerSwap(epoch: 1)
    state.firstLoadCompleted()
    #expect(state.selectedSegment == .contacts)
  }

  @Test
  func `reloadIfNeeded with nil currentRadioID clears contacts and marks loaded`() async throws {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let suiteName = "NodesSidebarStateTests.\(UUID())"
    let defaults = try #require(UserDefaults(suiteName: suiteName))
    defer { defaults.removePersistentDomain(forName: suiteName) }
    let appState = AppState(modelContainer: container, isPlaceholder: true, defaults: defaults)
    #expect(appState.currentRadioID == nil)

    let model = ContactsViewModel()
    let staleContact = makeContact(isFavorite: true)
    model.contacts = [staleContact]
    model.inboundHopByKey = [staleContact.publicKey: 2]
    model.pendingRemovalIDs = [staleContact.id]
    model.deletingIDs = [staleContact.id]
    model.isLoading = true
    #expect(!model.hasLoadedOnce)

    let state = ContactsSidebarState(viewModel: model)
    defer { state.end() }
    state.configure(appState: appState)
    state.reloadIfNeeded(appState: appState)
    await state.loadTask?.value

    #expect(model.contacts.isEmpty)
    #expect(model.inboundHopByKey.isEmpty)
    #expect(model.pendingRemovalIDs.isEmpty)
    #expect(model.deletingIDs.isEmpty)
    #expect(!model.isLoading)
    #expect(model.hasLoadedOnce)
  }

  @Test
  func `sidebar loads once per data identity and ignores reload requests after ending`() async throws {
    let fixture = try makeFixture()
    defer { fixture.cleanUp() }
    let store = fixture.appState.connectionManager.persistenceStore
    _ = try await store.saveContact(radioID: fixture.radioID, from: frame(name: "Alex", byte: 0x11))
    let state = ContactsSidebarState()
    defer { state.end() }
    state.configure(appState: fixture.appState)
    state.reloadIfNeeded(appState: fixture.appState)
    await state.loadTask?.value
    #expect(state.viewModel.contacts.map(\.name) == ["Alex"])

    _ = try await store.saveContact(radioID: fixture.radioID, from: frame(name: "Blair", byte: 0x22))
    state.beginContainerSwap(epoch: 1)
    state.configure(appState: fixture.appState)
    state.reloadIfNeeded(appState: fixture.appState)
    await state.loadTask?.value
    #expect(state.viewModel.contacts.map(\.name) == ["Alex"])

    fixture.appState.contactsVersion += 1
    state.reloadIfNeeded(appState: fixture.appState)
    await state.loadTask?.value
    #expect(Set(state.viewModel.contacts.map(\.name)) == ["Alex", "Blair"])

    state.end()
    _ = try await store.saveContact(radioID: fixture.radioID, from: frame(name: "Casey", byte: 0x33))
    fixture.appState.contactsVersion += 1
    state.configure(appState: fixture.appState)
    state.reloadIfNeeded(appState: fixture.appState)
    await state.loadTask?.value
    #expect(Set(state.viewModel.contacts.map(\.name)) == ["Alex", "Blair"])
  }

  @Test
  func `favourite membership stays cached until contact invalidation`() async throws {
    let fixture = try makeFixture()
    defer { fixture.cleanUp() }
    let store = fixture.appState.connectionManager.persistenceStore
    let saved = try await store.saveContact(radioID: fixture.radioID, from: frame(name: "Alex", byte: 0x11))
    let state = ContactsSidebarState()
    defer { state.end() }
    state.configure(appState: fixture.appState)
    state.selectedSegment = .favorites
    state.reloadIfNeeded(appState: fixture.appState)
    await state.loadTask?.value
    #expect(favoriteNames(in: state) == [])

    let stored = try #require(try await store.fetchContact(id: saved.id))
    try await store.saveContact(stored.with(isFavorite: true))
    state.reloadIfNeeded(appState: fixture.appState)
    await state.loadTask?.value
    #expect(favoriteNames(in: state) == [])

    fixture.appState.contactsVersion += 1
    state.reloadIfNeeded(appState: fixture.appState)
    await state.loadTask?.value
    #expect(favoriteNames(in: state) == ["Alex"])

    let favorited = try #require(try await store.fetchContact(id: saved.id))
    try await store.saveContact(favorited.with(isFavorite: false))
    state.reloadIfNeeded(appState: fixture.appState)
    await state.loadTask?.value
    #expect(favoriteNames(in: state) == ["Alex"])

    fixture.appState.contactsVersion += 1
    state.reloadIfNeeded(appState: fixture.appState)
    await state.loadTask?.value
    #expect(favoriteNames(in: state) == [])
  }

  @Test
  func `Discovery scroll phase defers live reload until idle and clears missing scroll bookmark`() async throws {
    let radioID = UUID()
    let harness = try await ConnectedAppTestHarness(
      publicKey: Data(repeating: 1, count: ProtocolLimits.publicKeySize),
      nodeName: "Fixture",
      preSeededRadioID: radioID
    )
    defer { Task { await harness.close() } }
    let store = harness.manager.persistenceStore
    let (initial, _) = try await store.upsertDiscoveredNode(radioID: radioID, from: frame(name: "Alpha", byte: 0x61))
    _ = try await harness.connect()

    let model = DiscoveryViewModel(reloadDebounce: .milliseconds(20))
    let state = DiscoveryState(viewModel: model)
    defer { state.end() }
    state.configure(appState: harness.appState)
    state.reloadIfNeeded(appState: harness.appState)
    try await waitUntil("initial load") { model.hasLoadedOnce }
    state.scrollPositionID = initial.id

    state.updateScrollPhase(.interacting, containerSwapEpoch: 0)
    // Outgoing renderer phase change must not clear active scroll deferral.
    state.beginContainerSwap(epoch: 1)
    state.updateScrollPhase(.interacting, containerSwapEpoch: 1)
    state.updateScrollPhase(.idle, containerSwapEpoch: 0)

    var advert = TestMeshLink.contactFrame(
      publicKey: Data(repeating: 0x62, count: ProtocolLimits.publicKeySize),
      name: "Beta",
      typeRawValue: ContactType.chat.rawValue,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 1,
      lastModified: 1
    )
    advert[0] = ResponseCode.newAdvertisement.rawValue
    await harness.radio.inject(advert)
    try await waitUntil("discovered node Beta should persist") {
      let nodes = await (try? store.fetchDiscoveredNodes(radioID: radioID)) ?? []
      return nodes.contains { $0.name == "Beta" }
    }
    harness.appState.contactsVersion += 1
    state.reloadIfNeeded(appState: harness.appState)
    #expect(model.visibleNodes.map(\.name) == ["Alpha"])

    state.updateScrollPhase(.idle, containerSwapEpoch: 1)
    try await waitUntil("deferred reload should publish Beta") {
      Set(model.visibleNodes.map(\.name)) == ["Alpha", "Beta"]
    }

    await model.deleteDiscoveredNode(initial)
    #expect(state.scrollPositionID == nil)
  }

  @Test
  func `an ended detail cannot hide a committed mark from the sidebar`() async throws {
    let fixture = try makeFixture()
    defer { fixture.cleanUp() }
    let store = fixture.appState.connectionManager.persistenceStore
    let saved = try await store.saveContact(radioID: fixture.radioID, from: ContactFrame(
      publicKey: Data(repeating: 0x44, count: ProtocolLimits.publicKeySize),
      type: .repeater,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      name: "Ridge",
      lastAdvertTimestamp: 1,
      latitude: 0,
      longitude: 0,
      lastModified: 1
    ))
    let state = ContactsSidebarState()
    defer { state.end() }
    state.configure(appState: fixture.appState)
    state.reloadIfNeeded(appState: fixture.appState)
    await state.loadTask?.value
    let listed = try #require(state.viewModel.contacts.first)
    let detail = ContactDetailState(contact: listed)
    detail.configure(appState: fixture.appState) {}
    detail.end()

    let marked = try await store.updateWatchlistMembership(
      contactID: saved.id, radioID: fixture.radioID, isMember: true
    )
    #expect(marked.isMyNode)
    #expect(!detail.currentContact.isMyNode)
    fixture.appState.contactsVersion += 1
    state.reloadIfNeeded(appState: fixture.appState)
    await state.loadTask?.value
    #expect(state.viewModel.contacts.first?.isMyNode == true)
    #expect(fixture.appState.navigation.nodesSelection?.watchlistRadioID == nil)
  }

  private struct Fixture {
    let appState: AppState
    let radioID: UUID
    let defaults: UserDefaults
    let suiteName: String

    func cleanUp() {
      defaults.removePersistentDomain(forName: suiteName)
    }
  }

  private func makeFixture() throws -> Fixture {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let suiteName = "NodesSidebarStateTests.\(UUID())"
    let defaults = try #require(UserDefaults(suiteName: suiteName))
    let radioID = UUID()
    let appState = AppState(modelContainer: container, isPlaceholder: true, defaults: defaults)
    appState.connectionManager.persistConnection(deviceID: UUID(), radioID: radioID, deviceName: "Fixture")
    return Fixture(appState: appState, radioID: radioID, defaults: defaults, suiteName: suiteName)
  }

  private func favoriteNames(in state: ContactsSidebarState) -> [String] {
    state.viewModel.filteredContacts(
      searchText: "",
      segment: .favorites,
      sortOrder: .name,
      userLocation: nil
    ).map(\.name)
  }

  private func frame(name: String, byte: UInt8) -> ContactFrame {
    ContactFrame(
      publicKey: Data(repeating: byte, count: ProtocolLimits.publicKeySize),
      type: .chat,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      name: name,
      lastAdvertTimestamp: 1_700_000_000,
      latitude: 0,
      longitude: 0,
      lastModified: 1_700_000_000
    )
  }

  private func makeContact(isFavorite: Bool) -> ContactDTO {
    ContactDTO(
      id: UUID(), radioID: UUID(), publicKey: Data(repeating: 0xAB, count: ProtocolLimits.publicKeySize),
      name: "Alex", typeRawValue: ContactType.chat.rawValue, flags: 0,
      outPathLength: 0, outPath: Data(), lastAdvertTimestamp: 0,
      latitude: 0, longitude: 0, lastModified: 0, lastHeardTimestamp: nil, nickname: nil,
      isBlocked: false, isMuted: false, isFavorite: isFavorite, lastMessageDate: nil, unreadCount: 0
    )
  }
}
