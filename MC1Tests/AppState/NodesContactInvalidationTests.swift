import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import SwiftUI
import Testing

@Suite("Nodes contact invalidation", .timeLimit(.minutes(1)))
@MainActor
struct NodesContactInvalidationTests {
  private enum ConfirmedSelection: CaseIterable, Sendable {
    case matching, reopened, replacement, discovery
  }

  private enum LookupReplacement: CaseIterable, Sendable {
    case otherContact, clearAndReopen, radio, services, servicesVersion, cancelledSubscription
  }

  @Test(arguments: ConfirmedSelection.allCases)
  private func `confirmed removal clears only the matching root while Nodes is hidden`(
    _ selection: ConfirmedSelection
  ) async throws {
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: Data(repeating: 1, count: ProtocolLimits.publicKeySize))
    let contact = makeContact(radioID: radioID)
    let replacement = selection == .replacement ? makeContact(radioID: radioID, byte: 0xBB) : nil
    let seededContacts = [contact] + (replacement.map { [$0] } ?? [])
    let fixture = try await makeConnectedFixture(radioID: radioID, contacts: seededContacts)
    defer { fixture.stop() }
    let routes = NodesNavigationState(containerMode: .compactStack)
    let oldBinding = try openHistory(contact, appState: fixture.appState, routes: routes)
    let oldPath = oldBinding.wrappedValue
    let navigation = fixture.appState.navigation
    navigation.selectedTab = AppTab.map.rawValue
    var expectedID: UUID? = contact.id
    switch selection {
    case .matching:
      expectedID = nil
    case .reopened:
      navigation.nodesSelection = nil
      navigation.navigateToContactDetail(contact)
      navigation.selectedTab = AppTab.map.rawValue
      expectedID = nil
    case .replacement:
      let replacement = try #require(replacement)
      navigation.navigateToContactDetail(replacement)
      navigation.selectedTab = AppTab.map.rawValue
      expectedID = replacement.id
    case .discovery:
      navigation.navigateToDiscovery()
      navigation.selectedTab = AppTab.map.rawValue
      expectedID = nil
    }
    let revision = navigation.nodesPresentationRevision
    let contactsBefore = fixture.appState.contactsVersion
    let snapshot = try #require(fixture.appState.connectionManager.currentConnection)
    fixture.appState.wireSyncDataEvents(snapshot: snapshot)
    try await fixture.appState.wireDeviceUpdateCallbacks(snapshot: snapshot)
    let deletionStream = snapshot.services.advertisementService.events()
    let deletionObserved = Task {
      for await event in deletionStream {
        if case let .contactDeletedCleanup(ids) = event, ids.contains(contact.id) {
          return true
        }
      }
      return false
    }
    defer { deletionObserved.cancel() }
    let radio = try #require(fixture.radio)
    await radio.inject(Data([ResponseCode.contactDeleted.rawValue]) + contact.publicKey)
    try await waitUntil("contact deletion should persist in store") {
      await (try? fixture.appState.connectionManager.persistenceStore.fetchContact(id: contact.id)) == nil
    }
    try await waitUntil("contactsVersion should advance after deletion") {
      fixture.appState.contactsVersion > contactsBefore
    }
    #expect(await deletionObserved.value)
    if selection == .matching || selection == .reopened {
      try await waitUntil("matching nodes selection should clear") {
        navigation.nodesSelection?.rootContact?.id == nil && navigation.nodesPresentationRevision > revision
      }
    }

    #expect(navigation.nodesSelection?.rootContact?.id == expectedID)
    #expect(navigation.selectedTab == AppTab.map.rawValue)
    #expect((navigation.nodesSelection == .discovery) == (selection == .discovery))
    #expect(routes.sidebarPath == [.blockedContacts])
    if selection == .matching || selection == .reopened {
      #expect(navigation.nodesPresentationRevision > revision)
      #expect(routes.detailPath(in: navigation).isEmpty)
      oldBinding.wrappedValue = oldPath
      #expect(navigation.nodesSelection?.rootContact == nil)
      oldBinding.wrappedValue = []
      #expect(routes.compactPath(in: navigation) == [.blockedContacts])
    } else {
      #expect(navigation.nodesPresentationRevision == revision)
    }
  }

  @Test
  func `contactsChanged prunes a missing selected contact without a mounted Nodes view`() async throws {
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: Data(repeating: 1, count: ProtocolLimits.publicKeySize))
    let contact = makeContact(radioID: radioID)
    let fixture = try await makeConnectedFixture(radioID: radioID, contacts: [contact])
    defer { fixture.stop() }
    let routes = NodesNavigationState(containerMode: .compactStack)
    let oldBinding = try openHistory(contact, appState: fixture.appState, routes: routes)
    let oldPath = oldBinding.wrappedValue
    fixture.appState.navigation.selectedTab = AppTab.map.rawValue
    try fixture.appState.wireSyncDataEvents(snapshot: #require(fixture.appState.connectionManager.currentConnection))
    let listener = try #require(fixture.appState.syncDataEventsTask)
    try await fixture.services.contactService.removeContact(radioID: radioID, publicKey: contact.publicKey)

    fixture.services.syncCoordinator.notifyContactsChanged()
    await fixture.services.syncCoordinator.retire()
    await listener.value

    #expect(fixture.appState.contactsVersion >= 1)
    #expect(fixture.appState.navigation.nodesSelection?.rootContact == nil)
    #expect(routes.detailPath(in: fixture.appState.navigation).isEmpty)
    oldBinding.wrappedValue = oldPath
    #expect(fixture.appState.navigation.nodesSelection?.rootContact == nil)
    oldBinding.wrappedValue = []
    #expect(routes.compactPath(in: fixture.appState.navigation) == [.blockedContacts])
  }

  @Test(arguments: [false, true])
  func `existing contact survives contact refresh while connected or manually disconnected`(
    disconnected: Bool
  ) async throws {
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: Data(repeating: 1, count: ProtocolLimits.publicKeySize))
    let contact = makeContact(radioID: radioID)
    let fixture = try await makeConnectedFixture(radioID: radioID, contacts: [contact])
    defer { fixture.stop() }
    fixture.appState.navigation.navigateToContactDetail(contact)
    try fixture.appState.wireSyncDataEvents(snapshot: #require(fixture.appState.connectionManager.currentConnection))
    let listener = try #require(fixture.appState.syncDataEventsTask)
    if disconnected {
      _ = await fixture.appState.connectionManager.disconnect(reason: .userInitiated)
      fixture.appState.navigation.navigateToContactDetail(contact)
    }
    fixture.services.syncCoordinator.notifyContactsChanged()
    await fixture.services.syncCoordinator.retire()
    await listener.value
    #expect(fixture.appState.navigation.nodesSelection?.rootContact?.id == contact.id)
  }

  @Test
  func `failed authoritative fetch does not invalidate a selected contact`() async throws {
    let fixture = try await makeConnectedFixture()
    defer { fixture.stop() }
    let contact = makeContact(radioID: fixture.radioID)
    fixture.appState.navigation.navigateToContactDetail(contact)
    try fixture.appState.wireSyncDataEvents(snapshot: #require(fixture.appState.connectionManager.currentConnection), nodesContactExists: { _ in
      throw LookupError.unavailable
    })
    let listener = try #require(fixture.appState.syncDataEventsTask)
    fixture.services.syncCoordinator.notifyContactsChanged()
    await fixture.services.syncCoordinator.retire()
    await listener.value
    #expect(fixture.appState.navigation.nodesSelection?.rootContact?.id == contact.id)
  }

  @Test(arguments: LookupReplacement.allCases)
  private func `suspended missing-contact fetch cannot invalidate a replacement owner`(
    _ replacement: LookupReplacement
  ) async throws {
    let fixture = try await makeConnectedFixture()
    defer { fixture.stop() }
    let contact = makeContact(radioID: fixture.radioID)
    let appState = fixture.appState
    let navigation = appState.navigation
    navigation.navigateToContactDetail(contact)
    navigation.selectedTab = AppTab.map.rawValue
    let entered = Gate()
    let resume = Gate()
    let store = appState.connectionManager.persistenceStore
    try appState.wireSyncDataEvents(snapshot: #require(fixture.appState.connectionManager.currentConnection), nodesContactExists: { id in
      let exists = try await store.fetchContact(id: id) != nil
      await entered.open()
      await resume.wait()
      return exists
    })
    let listener = try #require(appState.syncDataEventsTask)
    fixture.services.syncCoordinator.notifyContactsChanged()
    await entered.wait()
    var expectedID = contact.id
    switch replacement {
    case .otherContact:
      let other = makeContact(radioID: fixture.radioID, byte: 0xBB)
      navigation.navigateToContactDetail(other)
      expectedID = other.id
    case .clearAndReopen:
      navigation.nodesSelection = nil
      navigation.navigateToContactDetail(contact)
    case .radio:
      _ = await appState.connectionManager.disconnect(reason: .userInitiated)
      appState.connectionManager.persistConnection(deviceID: UUID(), radioID: UUID(), deviceName: "Replacement")
      navigation.navigateToContactDetail(contact)
    case .services:
      _ = try await appState.connectionManager.connect(to: UUID(), forceReconnect: true)
      navigation.navigateToContactDetail(contact)
    case .servicesVersion:
      appState.bumpServicesVersion()
    case .cancelledSubscription:
      listener.cancel()
    }
    await resume.open()
    await fixture.services.syncCoordinator.retire()
    await listener.value
    #expect(navigation.nodesSelection?.rootContact?.id == expectedID)
  }

  private func openHistory(
    _ contact: ContactDTO, appState: AppState, routes: NodesNavigationState
  ) throws -> Binding<[NodesRoute]> {
    routes.compactBinding(in: appState.navigation).wrappedValue = [.blockedContacts]
    appState.navigation.navigateToContactDetail(contact)
    let root = try #require(NodesNavigationState.root(in: appState.navigation))
    let history = NodesRoute.savedHistory(.init(publicKey: contact.publicKey, radioID: contact.radioID))
    routes.compactBinding(in: appState.navigation).wrappedValue = [.blockedContacts, root, history]
    routes.openMap(presentationID: UUID(), in: appState.navigation)
    return routes.compactBinding(in: appState.navigation)
  }

  private func makeContact(radioID: UUID, byte: UInt8 = 0xAA) -> ContactDTO {
    let publicKey = Data(repeating: byte, count: ProtocolLimits.publicKeySize)
    let id = (try? TestRustSeed.canonicalContactID(radioID: radioID, publicKey: publicKey)) ?? UUID()
    return ContactDTO(
      id: id,
      radioID: radioID,
      publicKey: publicKey,
      name: "Alex",
      nodeType: .chat,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: 0,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0
    )
  }

  private func makeConnectedFixture(
    radioID seededRadioID: UUID? = nil,
    contacts: [ContactDTO] = []
  ) async throws -> Fixture {
    let suite = "NodesContactInvalidationTests.\(UUID())"
    let defaults = try #require(UserDefaults(suiteName: suite))
    defaults.removePersistentDomain(forName: suite)
    let publicKey = Data(repeating: 1, count: ProtocolLimits.publicKeySize)
    let deviceID = UUID()
    let devices: [DeviceDTO] = if let seededRadioID {
      [DeviceDTO.testFixture(
        radioID: seededRadioID,
        publicKey: publicKey,
        nodeName: "Fixture",
        connectionMethods: [.bluetooth(peripheralUUID: deviceID, displayName: "Fixture")]
      )]
    } else {
      []
    }
    let container = try TestRustSeed.openContainer(devices: devices, contacts: contacts)
    let radio = TestRadioTransport(publicKey: publicKey)
    for contact in contacts {
      await radio.setContact(MeshContact(
        id: contact.id.uuidString,
        publicKey: contact.publicKey,
        type: contact.type,
        flags: ContactFlags(rawValue: contact.flags),
        outPathLength: contact.outPathLength,
        outPath: contact.outPath,
        advertisedName: contact.name,
        lastAdvertisement: Date(timeIntervalSince1970: TimeInterval(contact.lastAdvertTimestamp)),
        latitude: contact.latitude,
        longitude: contact.longitude,
        lastModified: Date(timeIntervalSince1970: TimeInterval(contact.lastModified))
      ))
    }
    let picker = MockAccessorySetupKitService(requiresActiveSession: false)
    picker.isSessionActive = false
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      transport: radio,
      pairing: picker
    )
    let appState = AppState(
      modelContainer: container, isPlaceholder: true, defaults: defaults, injectedConnectionManager: manager
    )
    _ = try await manager.connect(to: deviceID)
    let services = try #require(manager.services)
    let radioID = try #require(manager.connectedDevice?.radioID)
    return Fixture(
      container: container, appState: appState, services: services, radio: radio, radioID: radioID, defaults: defaults, suite: suite
    )
  }

  private struct Fixture {
    let container: TestRustContainer
    let appState: AppState
    let services: ServiceContainer
    let radio: TestRadioTransport?
    let radioID: UUID
    let defaults: UserDefaults
    let suite: String

    @MainActor
    func stop() {
      appState.shutdown()
      let manager = appState.connectionManager
      let radio = radio
      let services = services
      let container = container
      let suite = suite
      Task { @MainActor in
        await radio?.releaseAllGates()
        _ = await manager.disconnect(reason: .userInitiated)
        await services.tearDown()
        container.shutdown()
        UserDefaults().removePersistentDomain(forName: suite)
      }
    }
  }

  private enum LookupError: Error {
    case unavailable
  }

  private actor Gate {
    private var isOpen = false
    private var waiter: CheckedContinuation<Void, Never>?

    func wait() async {
      guard !isOpen else { return }
      await withCheckedContinuation { waiter = $0 }
    }

    func open() {
      isOpen = true
      waiter?.resume()
      waiter = nil
    }
  }

  @Test
  func `a missing board child returns to the board and a live child stays`() async throws {
    let radioID = UUID()
    let harness = try await ConnectedAppTestHarness(preSeededRadioID: radioID)
    defer { Task { await harness.close() } }
    let snapshot = try await harness.connect()
    let appState = harness.appState
    let repeater = makeRepeater(radioID: radioID, name: "Ridge")
    let routes = NodesNavigationState(containerMode: .compactStack)
    appState.navigation.navigateToWatchlist(radioID: radioID)
    routes.openContact(repeater, in: appState.navigation)
    let root = try #require(NodesNavigationState.root(in: appState.navigation))

    await appState.invalidateMissingNodesContact(from: snapshot.generation) { _ in true }
    #expect(appState.navigation.nodesSelection?.contact?.id == repeater.id)

    await appState.invalidateMissingNodesContact(from: snapshot.generation) { _ in false }
    #expect(appState.navigation.nodesSelection?.contact == nil)
    #expect(routes.compactPath(in: appState.navigation) == [root])
  }

  private func makeRepeater(radioID: UUID, name: String) -> ContactDTO {
    ContactDTO(
      id: UUID(),
      radioID: radioID,
      publicKey: Data(repeating: 0x44, count: ProtocolLimits.publicKeySize),
      name: name,
      nodeType: .repeater,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: 0,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0,
      isMyNode: true
    )
  }
}
