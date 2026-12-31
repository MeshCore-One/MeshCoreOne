import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Security
import Testing

@Suite("Watchlist refresh", .timeLimit(.minutes(1)))
@MainActor
struct WatchlistRefreshCoordinatorTests {
  @Test
  func `loadReadings hydrates repeater battery, companion telemetry voltage, and persisted failures`() async throws {
    let fixture = try await Fixture()
    defer { fixture.shutdown() }

    let repeater = fixture.makeContact(type: .repeater, byte: 0xA1, name: "North")
    let companion = fixture.makeContact(type: .chat, byte: 0xA2, name: "Field")
    try await fixture.store.saveContact(repeater)
    try await fixture.store.saveContact(companion)

    let nowEpoch = Date().timeIntervalSince1970.rounded()
    let repeaterTime = Date(timeIntervalSince1970: nowEpoch - 86400)
    let companionTime = Date(timeIntervalSince1970: nowEpoch - 86300)

    try await fixture.store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      timestamp: repeaterTime,
      nodePublicKey: repeater.publicKey,
      batteryMillivolts: 3850
    ))
    try await fixture.store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      timestamp: companionTime,
      nodePublicKey: companion.publicKey,
      sampleKind: .telemetry,
      telemetryEntries: [
        TelemetrySnapshotEntry(channel: NodeStatusSnapshotDTO.selfTelemetryChannel, sensorType: .voltage, value: 4.12)
      ]
    ))
    try await fixture.connectRadio(contacts: [repeater, companion])
    try await fixture.seedWatchlistFailure(contact: repeater, kind: .noReply)

    await fixture.coordinator.loadReadings(for: [repeater, companion], radioID: fixture.radioID)

    #expect(fixture.coordinator.batteryReadings[repeater.id] == .init(millivolts: 3850, savedAt: repeaterTime))
    #expect(fixture.coordinator.batteryReadings[companion.id] == .init(millivolts: 4120, savedAt: companionTime))
    #expect(fixture.coordinator.failedContactIDs == [repeater.id])
    #expect(fixture.coordinator.timedOutContactIDs == [repeater.id])
    #expect(fixture.coordinator.failures[repeater.id]?.kind == .noReply)
  }

  @Test
  func `loadReadings resets readings and failures when switching radios`() async throws {
    let fixture = try await Fixture()
    defer { fixture.shutdown() }

    let first = fixture.makeContact(type: .repeater, byte: 0xB1, name: "Alpha")
    try await fixture.store.saveContact(first)
    try await fixture.store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      timestamp: Date(timeIntervalSince1970: Date().timeIntervalSince1970.rounded() - 86400),
      nodePublicKey: first.publicKey,
      batteryMillivolts: 3900
    ))
    try await fixture.connectRadio(contacts: [first])
    try await fixture.seedWatchlistFailure(contact: first, kind: .deviceLocked)

    await fixture.coordinator.loadReadings(for: [first], radioID: fixture.radioID)
    #expect(fixture.coordinator.batteryReadings[first.id]?.millivolts == 3900)
    #expect(fixture.coordinator.failedContactIDs == [first.id])
    #expect(fixture.coordinator.timedOutContactIDs.isEmpty)

    let otherRadioID = UUID()
    await fixture.coordinator.loadReadings(for: [], radioID: otherRadioID)
    #expect(fixture.coordinator.batteryReadings.isEmpty)
    #expect(fixture.coordinator.failures.isEmpty)
  }

  @Test
  func `clearFailure removes the entry in memory and persists the deletion in SQLite`() async throws {
    let fixture = try await Fixture()
    defer { fixture.shutdown() }

    let contact = fixture.makeContact(type: .repeater, byte: 0xC1, name: "Relay")
    try await fixture.store.saveContact(contact)
    try await fixture.connectRadio(contacts: [contact])
    try await fixture.seedWatchlistFailure(contact: contact, kind: .noReply)

    await fixture.coordinator.loadReadings(for: [contact], radioID: fixture.radioID)
    #expect(fixture.coordinator.failedContactIDs == [contact.id])

    fixture.coordinator.clearFailure(for: contact)
    #expect(fixture.coordinator.failedContactIDs.isEmpty)
    try await waitUntil("persisted watchlist failure should be deleted") {
      await (try? fixture.store.fetchWatchlistFailures(radioID: fixture.radioID).isEmpty) == true
    }
  }

  @Test
  func `refresh ignores disconnected state and empty or ineligible inputs`() async throws {
    let fixture = try await Fixture(connectionState: .disconnected)
    defer { fixture.shutdown() }

    let repeater = fixture.makeContact(type: .repeater, byte: 0xD1, name: "Relay")
    let room = fixture.makeContact(type: .room, byte: 0xD2, name: "Room")
    try await fixture.store.saveContact(repeater)
    try await fixture.store.saveContact(room)
    try await fixture.connectRadio(contacts: [repeater, room])
    await fixture.coordinator.loadReadings(for: [repeater, room], radioID: fixture.radioID)

    fixture.coordinator.refresh([repeater])
    #expect(!fixture.coordinator.isRefreshing)
    #expect(fixture.coordinator.activeContactID == nil)

    fixture.connectionState = .ready
    fixture.coordinator.refresh([])
    #expect(!fixture.coordinator.isRefreshing)

    fixture.coordinator.refresh([room])
    #expect(!fixture.coordinator.isRefreshing)
    #expect(fixture.coordinator.failedContactIDs.isEmpty)

    fixture.coordinator.refresh([repeater])
    try await waitUntil("eligible repeater refresh while ready should execute") {
      if fixture.clock.sleeperCount > 0 { fixture.clock.advance(by: .seconds(10)) }
      return fixture.coordinator.failedContactIDs.contains(repeater.id) && !fixture.coordinator.isRefreshing
    }
    #expect(fixture.contactChanges >= 1)
  }

  @Test
  func `syncFailures clears stale failures on radio switch and preserves badges on transient store error`() async throws {
    let fixture = try await Fixture()
    defer { fixture.shutdown() }

    let repeater = fixture.makeContact(type: .repeater, byte: 0xD5, name: "OldRadioRelay")
    try await fixture.store.saveContact(repeater)
    try await fixture.connectRadio(contacts: [repeater])
    try await fixture.seedWatchlistFailure(contact: repeater, kind: .noReply)
    await fixture.coordinator.loadReadings(for: [repeater], radioID: fixture.radioID)
    #expect(fixture.coordinator.failedContactIDs == [repeater.id])

    let otherRadioID = UUID()
    let otherDeviceID = UUID()
    let otherPublicKey = Data(repeating: 0x02, count: ProtocolLimits.publicKeySize)
    let otherRepeater = ContactDTO(
      id: UUID(),
      radioID: otherRadioID,
      publicKey: Data(repeating: 0xD6, count: ProtocolLimits.publicKeySize),
      name: "NewRadioRelay",
      nodeType: .repeater,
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
      isMyNode: true
    )
    _ = await fixture.manager?.disconnect(reason: .userInitiated)
    try await fixture.store.saveDevice(DeviceDTO.testFixture(
      radioID: otherRadioID,
      publicKey: otherPublicKey,
      nodeName: "OtherRadio",
      connectionMethods: [.bluetooth(peripheralUUID: otherDeviceID, displayName: "OtherRadio")]
    ))
    try await fixture.store.saveContact(otherRepeater)
    let otherRadio = TestRadioTransport(publicKey: otherPublicKey)
    await otherRadio.setContact(Fixture.meshContact(from: otherRepeater))
    let (otherBridge, resolvedOtherRadioID) = try await fixture.container.connectTestRadio(otherRadio, deviceID: otherDeviceID)
    defer { otherBridge.close() }
    #expect(resolvedOtherRadioID == otherRadioID)

    fixture.radioIDOverride = otherRadioID
    fixture.coordinator.refresh([otherRepeater])
    try await waitUntil("radio switch should clear stale failures from prior radio") {
      fixture.coordinator.failedContactIDs.isEmpty
    }

    try await fixture.seedWatchlistFailure(contact: otherRepeater, kind: .noReply, radio: otherRadio)
    await fixture.coordinator.loadReadings(for: [otherRepeater], radioID: otherRadioID)
    #expect(fixture.coordinator.failedContactIDs == [otherRepeater.id])

    fixture.container.shutdown()
    await #expect(throws: (any Error).self) {
      _ = try await fixture.store.fetchWatchlistFailures(radioID: otherRadioID)
    }
    fixture.coordinator.refresh([otherRepeater])
    await Task.yield()
    await fixture.coordinator.loadReadings(for: [otherRepeater], radioID: otherRadioID)
    #expect(!fixture.coordinator.isRefreshing)
    #expect(fixture.coordinator.failedContactIDs == [otherRepeater.id])
  }

  @Test
  func `refresh projects Rust runtime watchlist failure and clears active state on completion`() async throws {
    let fixture = try await Fixture()
    defer { fixture.shutdown() }

    let repeater = fixture.makeContact(type: .repeater, byte: 0xE1, name: "Unreachable", isMyNode: true)
    try await fixture.store.saveContact(repeater)
    try await fixture.connectRadio(contacts: [repeater])
    await fixture.coordinator.loadReadings(for: [repeater], radioID: fixture.radioID)

    fixture.coordinator.refresh([repeater])
    try await waitUntil("watchlist failure should be projected from Rust runtime") {
      if fixture.clock.sleeperCount > 0 { fixture.clock.advance(by: .seconds(10)) }
      return fixture.coordinator.failedContactIDs.contains(repeater.id) && !fixture.coordinator.isRefreshing
    }

    #expect(fixture.coordinator.activeContactID == nil)
    #expect(fixture.coordinator.activePhase == nil)
    #expect(fixture.coordinator.progress == nil)
    #expect(fixture.contactChanges >= 1)
  }

  @Test
  func `shutdown cancels observers and resets all projected state`() async throws {
    let fixture = try await Fixture()
    defer { fixture.shutdown() }

    let repeater = fixture.makeContact(type: .repeater, byte: 0xF1, name: "Relay")
    try await fixture.store.saveContact(repeater)
    try await fixture.store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      timestamp: Date(timeIntervalSince1970: Date().timeIntervalSince1970.rounded() - 86400),
      nodePublicKey: repeater.publicKey,
      batteryMillivolts: 4000
    ))
    try await fixture.connectRadio(contacts: [repeater])
    try await fixture.seedWatchlistFailure(contact: repeater, kind: .other)

    await fixture.coordinator.loadReadings(for: [repeater], radioID: fixture.radioID)
    #expect(!fixture.coordinator.batteryReadings.isEmpty)
    #expect(!fixture.coordinator.failures.isEmpty)

    fixture.coordinator.shutdown()
    #expect(!fixture.coordinator.isRefreshing)
    #expect(fixture.coordinator.activeContactID == nil)
    #expect(fixture.coordinator.activePhase == nil)
    #expect(fixture.coordinator.progress == nil)
    #expect(fixture.coordinator.failures.isEmpty)
    #expect(fixture.coordinator.partialWarnings.isEmpty)
    #expect(fixture.coordinator.batteryReadings.isEmpty)
  }

  @MainActor
  private final class Fixture {
    let clock = TestRustClock(initialUnixSeconds: UInt32(Date().timeIntervalSince1970))
    let keychainStore = TestKeychainStore()
    let container: TestRustContainer
    var manager: ConnectionManager?
    var radio: TestRadioTransport?
    let store: PersistenceStore
    var services: ServiceContainer
    let radioID: UUID
    let deviceID: UUID
    var radioIDOverride: UUID?
    let selfPublicKey: Data
    let coordinator = WatchlistRefreshCoordinator()
    var connectionState: DeviceConnectionState
    var contactChanges = 0
    private let stateStream: AsyncStream<DeviceConnectionState>
    private let stateContinuation: AsyncStream<DeviceConnectionState>.Continuation
    private var suite: String?

    init(connectionState: DeviceConnectionState = .ready) async throws {
      self.connectionState = connectionState
      (stateStream, stateContinuation) = AsyncStream.makeStream(of: DeviceConnectionState.self)
      let selfKey = Data(repeating: 0x01, count: ProtocolLimits.publicKeySize)
      selfPublicKey = selfKey
      let id = try TestRustSeed.canonicalRadioID(publicKey: selfKey)
      let devID = UUID()
      radioID = id
      deviceID = devID
      let seeded = DeviceDTO.testFixture(
        radioID: id,
        publicKey: selfKey,
        nodeName: "Test Radio",
        connectionMethods: [.bluetooth(peripheralUUID: devID, displayName: nil)]
      )
      container = try TestRustSeed.openContainer(
        devices: [seeded],
        clock: clock,
        keychainStore: keychainStore
      )
      store = PersistenceStore(modelContainer: container)
      services = ServiceContainer(host: container.host, dataStore: store, radioID: id)

      coordinator.configure(
        store: store,
        now: { Date(timeIntervalSince1970: 1_700_000_500) },
        onContactsChanged: { [weak self] in
          self?.contactChanges += 1
        },
        dependencies: WatchlistRefreshCoordinator.Dependencies(
          host: { [weak self] in self?.container.host },
          contactService: { [weak self] in self?.services.contactService },
          radioID: { [weak self] in self?.radioIDOverride ?? self?.radioID },
          selfPublicKey: { [weak self] in self?.selfPublicKey },
          connectionState: { [weak self] in self?.connectionState ?? .disconnected },
          connectionStates: { [weak self] in
            self?.stateStream ?? AsyncStream { $0.finish() }
          }
        )
      )
      coordinator.noteRuntimeAttached(container.host)
    }

    static func meshContact(from contact: ContactDTO) -> MeshContact {
      MeshContact(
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
      )
    }

    func connectRadio(contacts: [ContactDTO] = []) async throws {
      let suiteName = "test.watchlist.\(UUID().uuidString)"
      let defaults = try #require(UserDefaults(suiteName: suiteName))
      suite = suiteName
      let transport = TestRadioTransport(publicKey: selfPublicKey)
      for contact in contacts {
        await transport.setContact(Self.meshContact(from: contact))
      }
      radio = transport
      let picker = MockAccessorySetupKitService(requiresActiveSession: false)
      picker.isSessionActive = false
      let mgr = ConnectionManager(
        modelContainer: container,
        defaults: defaults,
        stateMachine: MockBLEStateMachine(),
        transport: transport,
        pairing: picker
      )
      manager = mgr
      _ = try await mgr.connect(to: deviceID)
      services = try #require(mgr.services)
    }

    func disconnectRadio() async {
      await radio?.releaseAllGates()
      if let manager {
        _ = await manager.disconnect(reason: .userInitiated)
      }
    }

    func seedWatchlistFailure(
      contact: ContactDTO,
      kind: RustWatchlistFailure.Kind,
      radio overrideRadio: TestRadioTransport? = nil
    ) async throws {
      let targetRadio = try #require(overrideRadio ?? radio)
      await targetRadio.rejectNext(.sendStatusRequest, count: 1, code: ErrorCode.notFound.rawValue)
      switch kind {
      case .deviceLocked:
        keychainStore.setForcedStatus(errSecInteractionNotAllowed)
      case .other:
        keychainStore.setForcedStatus(errSecIO)
      case .noReply:
        keychainStore.setForcedStatus(nil)
        await targetRadio.holdReplies(for: .sendLogin)
      }
      defer {
        keychainStore.setForcedStatus(nil)
      }
      try await services.contactService.startWatchlistRefresh(contactIDs: [contact.id])
      try await waitUntil("Rust runtime should persist watchlist failure") {
        if kind == .noReply, self.clock.sleeperCount > 0 {
          self.clock.advance(by: .seconds(10))
        }
        let failures = await (try? self.store.fetchWatchlistFailures(radioID: contact.radioID)) ?? []
        return failures.contains { $0.contactID == contact.id && $0.kind == kind }
      }
      await targetRadio.releaseReplies(for: .sendLogin)
      await targetRadio.discardHeldReplies(for: .sendLogin)
    }

    func makeContact(
      type: ContactType,
      byte: UInt8,
      name: String,
      isMyNode: Bool = true
    ) -> ContactDTO {
      ContactDTO(
        id: UUID(),
        radioID: radioID,
        publicKey: Data(repeating: byte, count: ProtocolLimits.publicKeySize),
        name: name,
        nodeType: ContactNodeType(contactType: type),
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
        isMyNode: isMyNode
      )
    }

    func shutdown() {
      coordinator.shutdown()
      stateContinuation.finish()
      let manager = manager
      let radio = radio
      let services = services
      let container = container
      let suite = suite
      Task { @MainActor in
        await radio?.releaseAllGates()
        if let manager {
          _ = await manager.disconnect(reason: .userInitiated)
        } else {
          await services.tearDown()
        }
        container.shutdown()
        if let suite {
          UserDefaults().removePersistentDomain(forName: suite)
        }
      }
    }
  }
}
