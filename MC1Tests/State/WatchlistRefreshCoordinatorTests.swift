import Foundation
@testable import MC1
@testable import MC1Services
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

    let repeaterTime = Date(timeIntervalSince1970: 1_700_000_100)
    let companionTime = Date(timeIntervalSince1970: 1_700_000_200)
    let failureTime = Date(timeIntervalSince1970: 1_700_000_300)

    try await fixture.store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      timestamp: repeaterTime,
      nodePublicKey: repeater.publicKey,
      batteryMillivolts: 3850
    ))
    try await fixture.store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      timestamp: companionTime,
      nodePublicKey: companion.publicKey,
      telemetryEntries: [
        TelemetrySnapshotEntry(channel: NodeStatusSnapshotDTO.selfTelemetryChannel, type: LPPSensorType.voltage.name, value: 4.12)
      ]
    ))
    try await fixture.store.saveWatchlistFailure(
      radioID: fixture.radioID,
      contactID: repeater.id,
      kind: .noReply,
      failedAt: failureTime
    )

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
      timestamp: Date(timeIntervalSince1970: 1_700_000_100),
      nodePublicKey: first.publicKey,
      batteryMillivolts: 3900
    ))
    try await fixture.store.saveWatchlistFailure(
      radioID: fixture.radioID,
      contactID: first.id,
      kind: .deviceLocked,
      failedAt: Date(timeIntervalSince1970: 1_700_000_200)
    )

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
    try await fixture.store.saveWatchlistFailure(
      radioID: fixture.radioID,
      contactID: contact.id,
      kind: .noReply,
      failedAt: Date(timeIntervalSince1970: 1_700_000_100)
    )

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
    let fixture = try await Fixture(connectionState: .disconnected, connectRadio: true)
    defer { fixture.shutdown() }

    let repeater = fixture.makeContact(type: .repeater, byte: 0xD1, name: "Relay")
    let room = fixture.makeContact(type: .room, byte: 0xD2, name: "Room")
    try await fixture.store.saveContact(repeater)
    try await fixture.store.saveContact(room)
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
      fixture.coordinator.failedContactIDs.contains(repeater.id) && !fixture.coordinator.isRefreshing
    }
    #expect(fixture.contactChanges >= 1)
  }

  @Test
  func `syncFailures clears stale failures on radio switch and preserves badges on transient store error`() async throws {
    let fixture = try await Fixture(connectRadio: true)
    defer { fixture.shutdown() }

    let repeater = fixture.makeContact(type: .repeater, byte: 0xD5, name: "OldRadioRelay")
    try await fixture.store.saveContact(repeater)
    try await fixture.store.saveWatchlistFailure(
      radioID: fixture.radioID,
      contactID: repeater.id,
      kind: .noReply,
      failedAt: Date(timeIntervalSince1970: 1_700_000_100)
    )
    await fixture.coordinator.loadReadings(for: [repeater], radioID: fixture.radioID)
    #expect(fixture.coordinator.failedContactIDs == [repeater.id])

    let otherRadioID = UUID()
    let otherRepeater = ContactDTO(
      id: UUID(),
      radioID: otherRadioID,
      publicKey: Data(repeating: 0xD6, count: ProtocolLimits.publicKeySize),
      name: "NewRadioRelay",
      typeRawValue: ContactType.repeater.rawValue,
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
    fixture.radioIDOverride = otherRadioID
    fixture.coordinator.refresh([otherRepeater])
    try await waitUntil("radio switch should clear stale failures from prior radio") {
      fixture.coordinator.failedContactIDs.isEmpty
    }

    try await fixture.store.saveContact(otherRepeater)
    try await fixture.store.saveWatchlistFailure(
      radioID: otherRadioID,
      contactID: otherRepeater.id,
      kind: .noReply,
      failedAt: Date(timeIntervalSince1970: 1_700_000_200)
    )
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
    let fixture = try await Fixture(connectRadio: true)
    defer { fixture.shutdown() }

    let repeater = fixture.makeContact(type: .repeater, byte: 0xE1, name: "Unreachable", isMyNode: true)
    try await fixture.store.saveContact(repeater)
    await fixture.coordinator.loadReadings(for: [repeater], radioID: fixture.radioID)

    fixture.coordinator.refresh([repeater])
    try await waitUntil("watchlist failure should be projected from Rust runtime") {
      fixture.coordinator.failedContactIDs.contains(repeater.id) && !fixture.coordinator.isRefreshing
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
      timestamp: Date(timeIntervalSince1970: 1_700_000_100),
      nodePublicKey: repeater.publicKey,
      batteryMillivolts: 4000
    ))
    try await fixture.store.saveWatchlistFailure(
      radioID: fixture.radioID,
      contactID: repeater.id,
      kind: .other,
      failedAt: Date(timeIntervalSince1970: 1_700_000_200)
    )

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
    let container: TestRustContainer
    let manager: ConnectionManager?
    let radio: ConnectionTestRadioTransport?
    let store: PersistenceStore
    let services: ServiceContainer
    let radioID: UUID
    var radioIDOverride: UUID?
    let selfPublicKey: Data
    let coordinator = WatchlistRefreshCoordinator()
    var connectionState: DeviceConnectionState
    var contactChanges = 0
    private let stateStream: AsyncStream<DeviceConnectionState>
    private let stateContinuation: AsyncStream<DeviceConnectionState>.Continuation
    private let suite: String?

    init(connectionState: DeviceConnectionState = .ready, connectRadio: Bool = false) async throws {
      self.connectionState = connectionState
      (stateStream, stateContinuation) = AsyncStream.makeStream(of: DeviceConnectionState.self)
      container = try PersistenceStore.createContainer(inMemory: true)
      let selfKey = Data(repeating: 0x01, count: ProtocolLimits.publicKeySize)
      selfPublicKey = selfKey

      if connectRadio {
        let suiteName = "test.watchlist.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suiteName))
        suite = suiteName
        let transport = ConnectionTestRadioTransport(publicKey: selfKey)
        radio = transport
        let picker = MockAccessorySetupKitService()
        picker.isSessionActive = false
        let mgr = ConnectionManager(
          modelContainer: container,
          defaults: defaults,
          stateMachine: MockBLEStateMachine(),
          transport: transport,
          pairing: AccessorySetupPairingService(accessorySetupKit: picker, requiresActiveSession: false)
        )
        manager = mgr
        _ = try await mgr.connect(to: UUID())
        services = try #require(mgr.services)
        radioID = try #require(mgr.connectedDevice?.radioID)
        store = mgr.persistenceStore
      } else {
        suite = nil
        radio = nil
        manager = nil
        store = PersistenceStore(modelContainer: container)
        let id = UUID()
        radioID = id
        services = ServiceContainer(host: container.host, dataStore: store, radioID: id)
      }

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
        typeRawValue: type.rawValue,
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
