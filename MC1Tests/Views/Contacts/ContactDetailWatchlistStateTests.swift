import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Contact details Watchlist membership")
@MainActor
struct ContactDetailWatchlistStateTests {
  @Test
  func `membership does not start before the connection is ready`() async throws {
    let radioID = UUID()
    let harness = try await ConnectedAppTestHarness(
      publicKey: Data(repeating: 0x11, count: ProtocolLimits.publicKeySize),
      nodeName: "Radio",
      preSeededRadioID: radioID
    )
    defer { Task { await harness.close() } }
    let state = makeState(appState: harness.appState, radioID: radioID, isMyNode: false)
    defer { state.end() }

    // Disconnected
    state.requestWatchlistMembership(true)
    #expect(state.actionTasks[.watchlistMembership(true)] == nil)
    #expect(!state.currentContact.isMyNode)
    #expect(state.errorMessage == nil)

    // Connecting (held during appStart)
    await harness.radio.holdReplies(for: .appStart)
    let connectingTask = Task { try? await harness.connect() }
    try await waitUntil("connection should enter connecting") {
      harness.manager.connectionState == .connecting
    }
    state.requestWatchlistMembership(true)
    #expect(state.actionTasks[.watchlistMembership(true)] == nil)
    #expect(!state.currentContact.isMyNode)
    #expect(state.errorMessage == nil)

    // Syncing (held during getContacts)
    await harness.radio.holdReplies(for: .getContacts)
    await harness.radio.releaseReplies(for: .appStart)
    try await waitUntil("connection should enter syncing") {
      harness.manager.connectionState == .syncing
    }
    state.requestWatchlistMembership(true)
    #expect(state.actionTasks[.watchlistMembership(true)] == nil)
    #expect(!state.currentContact.isMyNode)
    #expect(state.errorMessage == nil)

    await harness.radio.releaseAllGates()
    _ = await connectingTask.value
  }

  @Test
  func `membership waits for confirmation and ignores a repeat tap`() async throws {
    let radioID = UUID()
    let harness = try await ConnectedAppTestHarness(
      publicKey: Data(repeating: 0x11, count: ProtocolLimits.publicKeySize),
      nodeName: "Radio",
      preSeededRadioID: radioID
    )
    defer { Task { await harness.close() } }
    let state = makeState(appState: harness.appState, radioID: radioID, isMyNode: false)
    try await seedContact(state.currentContact, on: harness)
    _ = try await harness.connect()
    defer { state.end() }

    await harness.radio.holdReplies(for: .updateContact)
    state.requestWatchlistMembership(true)
    let task = try #require(state.actionTasks[.watchlistMembership(true)])
    #expect(state.isSettingWatchlistMembership)
    try await waitUntil("watchlist command should reach radio") {
      await harness.radio.heldReplyCount(for: .updateContact) == 1
    }
    state.requestWatchlistMembership(true)
    #expect(await harness.radio.heldReplyCount(for: .updateContact) == 1)
    await harness.radio.releaseReplies(for: .updateContact)
    await task.value

    #expect(state.currentContact.isMyNode)
    #expect(state.currentContact.isFavorite)
    #expect(state.errorMessage == nil)
    #expect(!state.isSettingWatchlistMembership)
  }

  @Test
  func `a failed membership leaves the mark off`() async throws {
    let radioID = UUID()
    let harness = try await ConnectedAppTestHarness(
      publicKey: Data(repeating: 0x11, count: ProtocolLimits.publicKeySize),
      nodeName: "Radio",
      preSeededRadioID: radioID
    )
    defer { Task { await harness.close() } }
    let state = makeState(appState: harness.appState, radioID: radioID, isMyNode: false)
    try await seedContact(state.currentContact, on: harness)
    _ = try await harness.connect()
    defer { state.end() }

    await harness.radio.setResponsePackets(
      for: .updateContact,
      packets: [Data([ResponseCode.error.rawValue, 0x01])]
    )
    state.requestWatchlistMembership(true)
    await state.actionTasks[.watchlistMembership(true)]?.value

    #expect(!state.currentContact.isMyNode)
    #expect(state.errorMessage != nil)
  }

  @Test
  func `ending the detail does not apply a membership that has not finished`() async throws {
    let radioID = UUID()
    let harness = try await ConnectedAppTestHarness(
      publicKey: Data(repeating: 0x11, count: ProtocolLimits.publicKeySize),
      nodeName: "Radio",
      preSeededRadioID: radioID
    )
    defer { Task { await harness.close() } }
    let state = makeState(appState: harness.appState, radioID: radioID, isMyNode: false)
    try await seedContact(state.currentContact, on: harness)
    _ = try await harness.connect()

    await harness.radio.holdReplies(for: .updateContact)
    state.requestWatchlistMembership(true)
    let task = try #require(state.actionTasks[.watchlistMembership(true)])
    try await waitUntil("watchlist command should reach radio") {
      await harness.radio.heldReplyCount(for: .updateContact) == 1
    }
    state.end()
    await harness.radio.releaseReplies(for: .updateContact)
    await task.value
    #expect(!state.currentContact.isMyNode)
  }

  @Test
  func `eligible companions start membership while V-contacts, sensors, rooms, and other radios do not`() async throws {
    let radioID = UUID()
    let selfKey = Data(repeating: 0x11, count: ProtocolLimits.publicKeySize)
    let harness = try await ConnectedAppTestHarness(
      publicKey: selfKey,
      nodeName: "Radio",
      preSeededRadioID: radioID
    )
    defer { Task { await harness.close() } }
    let chat = makeState(appState: harness.appState, radioID: radioID, isMyNode: false, type: .chat)
    try await seedContact(chat.currentContact, on: harness)
    _ = try await harness.connect()
    await harness.radio.holdReplies(for: .updateContact)
    defer { chat.end() }
    chat.requestWatchlistMembership(true)
    #expect(chat.actionTasks[.watchlistMembership(true)] != nil)

    let vKey = try #require(VContactIdentity.publicKey(forSelfPublicKey: selfKey))
    let vContact = makeState(appState: harness.appState, radioID: radioID, isMyNode: false, type: .chat, publicKey: vKey)
    defer { vContact.end() }
    vContact.requestWatchlistMembership(true)
    #expect(vContact.actionTasks[.watchlistMembership(true)] == nil)

    let sensor = makeState(appState: harness.appState, radioID: radioID, isMyNode: false, type: .sensor)
    defer { sensor.end() }
    sensor.requestWatchlistMembership(true)
    #expect(sensor.actionTasks[.watchlistMembership(true)] == nil)

    let room = makeState(appState: harness.appState, radioID: radioID, isMyNode: false, type: .room)
    defer { room.end() }
    room.requestWatchlistMembership(true)
    #expect(room.actionTasks[.watchlistMembership(true)] == nil)

    let unknown = makeState(appState: harness.appState, radioID: radioID, isMyNode: false, nodeType: .unknown(0x7F))
    defer { unknown.end() }
    unknown.requestWatchlistMembership(true)
    #expect(unknown.actionTasks[.watchlistMembership(true)] == nil)

    let other = makeState(appState: harness.appState, radioID: UUID(), isMyNode: false)
    defer { other.end() }
    other.requestWatchlistMembership(true)
    #expect(other.actionTasks[.watchlistMembership(true)] == nil)
  }

  @Test
  func `offline and cross-radio detail resolves isVContact from offlineDataStore`() async throws {
    let radioID = UUID()
    let otherRadioID = UUID()
    let selfKey = Data(repeating: 0x31, count: ProtocolLimits.publicKeySize)
    let otherKey = Data(repeating: 0x32, count: ProtocolLimits.publicKeySize)
    let vKey = try #require(VContactIdentity.publicKey(forSelfPublicKey: selfKey))

    let harness = try await ConnectedAppTestHarness(
      publicKey: otherKey,
      nodeName: "Other",
      preSeededRadioID: otherRadioID
    )
    defer { Task { await harness.close() } }
    let appState = harness.appState
    appState.connectionManager.persistConnection(deviceID: UUID(), radioID: radioID, deviceName: "Radio")
    let store = try #require(appState.offlineDataStore)
    try await store.saveDevice(DeviceDTO.testFixture(radioID: radioID, publicKey: selfKey, nodeName: "Radio"))

    let vOffline = makeState(appState: appState, radioID: radioID, isMyNode: false, type: .chat, publicKey: vKey)
    defer { vOffline.end() }
    vOffline.setActive(true, appState: appState)
    try await waitUntil { vOffline.isVContact }

    _ = try await harness.connect()
    let vCrossRadio = makeState(appState: appState, radioID: radioID, isMyNode: false, type: .chat, publicKey: vKey)
    defer { vCrossRadio.end() }
    vCrossRadio.setActive(true, appState: appState)
    try await waitUntil { vCrossRadio.isVContact }

    let companion = makeState(
      appState: appState,
      radioID: radioID,
      isMyNode: false,
      type: .chat,
      publicKey: Data(repeating: 0x55, count: ProtocolLimits.publicKeySize)
    )
    defer { companion.end() }
    companion.setActive(true, appState: appState)
    try await Task.sleep(for: .milliseconds(50))
    #expect(!companion.isVContact)
  }

  private func seedContact(_ contact: ContactDTO, on harness: ConnectedAppTestHarness) async throws {
    try await harness.manager.persistenceStore.saveContact(contact)
    await harness.radio.setContact(MeshContact(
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

  private func makeState(
    appState: AppState,
    radioID: UUID,
    isMyNode: Bool,
    type: ContactType = .repeater,
    nodeType: ContactNodeType? = nil,
    publicKey: Data = Data(repeating: 0x44, count: ProtocolLimits.publicKeySize)
  ) -> ContactDetailState {
    let state = ContactDetailState(contact: ContactDTO.testFixture(
      radioID: radioID,
      publicKey: publicKey,
      name: "Ridge",
      nodeType: nodeType ?? ContactNodeType(contactType: type),
      lastHeardTimestamp: 0,
      isMyNode: isMyNode
    ))
    state.configure(appState: appState) {}
    return state
  }
}
