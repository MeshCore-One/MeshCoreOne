import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Observation
import Testing

@Suite("TelemetrySharingState")
@MainActor
struct TelemetrySharingStateTests {
  @Observable
  @MainActor
  final class DeviceBox {
    var device: DeviceDTO?
    init(_ device: DeviceDTO?) {
      self.device = device
    }
  }

  private func makeDevice(
    radioID: UUID,
    base: UInt8 = 1,
    location: UInt8 = 1,
    environment: UInt8 = 0
  ) -> DeviceDTO {
    DeviceDTO(
      id: UUID(),
      radioID: radioID,
      publicKey: Data(repeating: 0xC2, count: ProtocolLimits.publicKeySize),
      nodeName: "Relay",
      firmwareVersion: 14,
      firmwareVersionString: "1.15.0",
      manufacturerName: "Test",
      buildDate: "2026-01-01",
      maxContacts: 100,
      maxChannels: 8,
      frequency: 915_000,
      bandwidth: 250_000,
      spreadingFactor: 10,
      codingRate: 5,
      txPower: 20,
      maxTxPower: 20,
      latitude: 0,
      longitude: 0,
      blePin: 0,
      clientRepeat: false,
      manualAddContacts: false,
      multiAcks: 2,
      telemetryModeBase: base,
      telemetryModeLoc: location,
      telemetryModeEnv: environment,
      advertLocationPolicy: 0,
      lastConnected: Date(),
      lastContactSync: 0,
      isActive: true,
      ocvPreset: nil,
      customOCVArrayString: nil
    )
  }

  private func makeChatContact(
    id: UUID = UUID(),
    radioID: UUID,
    flags: UInt8
  ) -> ContactDTO {
    ContactDTO(
      id: id,
      radioID: radioID,
      publicKey: Data(repeating: 0xA3, count: ProtocolLimits.publicKeySize),
      name: "Mara Chen",
      typeRawValue: ContactType.chat.rawValue,
      flags: flags,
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
      unreadCount: 0
    )
  }

  @Test
  func `offline load via dataStore renders unavailable rows and transition to ready enables switches`() async throws {
    let radioID = UUID()
    let store = try PersistenceStore.createContainer(inMemory: true)
    let persistence = PersistenceStore(modelContainer: store)
    let contact = makeChatContact(radioID: radioID, flags: 0x06)
    try await persistence.saveContact(contact)

    var device: DeviceDTO?
    var connectionState: DeviceConnectionState = .disconnected

    let state = TelemetrySharingState(contactID: contact.id)
    state.configure(
      contactService: { nil },
      dataStore: { persistence },
      connectedDevice: { device },
      connectionState: { connectionState }
    )
    state.activate()
    await state.reload()

    #expect(state.contact?.id == contact.id)
    #expect(state.displayedFlags == 0x06)
    #expect(state.matchingDeviceModes == nil)
    for category in TelemetryCategory.allCases {
      #expect(!state.showsSwitch(for: category))
      #expect(state.statusText(for: category) == L10n.Settings.Telemetry.Sharing.unavailable)
    }

    device = makeDevice(radioID: UUID(), base: 1, location: 1, environment: 0)
    connectionState = .ready
    #expect(state.matchingDeviceModes == nil)
    #expect(!state.showsSwitch(for: .base))
    #expect(state.statusText(for: .base) == L10n.Settings.Telemetry.Sharing.unavailable)

    device = makeDevice(radioID: radioID, base: 1, location: 1, environment: 0)
    await state.reload()
    #expect(state.showsSwitch(for: .base))
    #expect(state.showsSwitch(for: .location))
    #expect(!state.showsSwitch(for: .environment))
    #expect(state.statusText(for: .environment) == TelemetryAudience.off.localizedTitle)
    #expect(state.isGranted(for: .base))
    #expect(state.isGranted(for: .location))
  }

  @Test
  func `tab switch deactivate and activate clears optimistic saving ignores stale result and reloads persisted flags`() async throws {
    let suite = "test.telemetrysharing.tab.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }

    let container = try TestRustContainer()
    let transport = TestRadioTransport()
    let contactKey = Data(repeating: 0xA3, count: ProtocolLimits.publicKeySize)
    await transport.setContact(MeshContact(
      id: UUID().uuidString,
      publicKey: contactKey,
      type: .chat,
      flags: [.telemetryBase],
      outPathLength: 0,
      outPath: Data(),
      advertisedName: "Mara Chen",
      lastAdvertisement: Date(timeIntervalSince1970: 0),
      latitude: 0,
      longitude: 0,
      lastModified: Date(timeIntervalSince1970: 0)
    ))
    let pairing = MockAccessorySetupKitService(requiresActiveSession: false)
    pairing.isSessionActive = false
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      transport: transport,
      pairing: pairing
    )
    do {
      _ = try await manager.connect(to: UUID())
      let services = try #require(manager.services)
      let radioID = try #require(manager.connectedDevice?.radioID)
      let seededContact = try #require(
        try await services.dataStore.fetchContacts(radioID: radioID).first { $0.publicKey == contactKey }
      )
      let offlineContainer = try PersistenceStore.createContainer(inMemory: true)
      defer { offlineContainer.shutdown() }
      let offlineStore = PersistenceStore(modelContainer: offlineContainer)
      try await offlineStore.saveContact(seededContact)
      let device = makeDevice(radioID: radioID, base: 1, location: 1, environment: 1)

      let state = TelemetrySharingState(contactID: seededContact.id)
      state.configure(
        contactService: { services.contactService },
        dataStore: { offlineStore },
        connectedDevice: { device },
        connectionState: { .ready }
      )

      state.activate()
      await state.reload()
      #expect(state.displayedFlags == 0x02)

      await transport.holdReplies(for: .updateContact)
      state.setCategory(.location, granted: true)
      try await waitUntil("toggle write begins") {
        await transport.heldReplyCount(for: .updateContact) == 1
      }
      #expect(state.isSaving)
      #expect(state.displayedFlags == 0x06)

      state.deactivate()
      #expect(!state.isSaving)

      let updatedContact = makeChatContact(id: seededContact.id, radioID: radioID, flags: 0x0A)
      try await offlineStore.saveContact(updatedContact)

      state.activate()
      await state.reload()
      #expect(state.displayedFlags == 0x0A)
      #expect(!state.isSaving)

      await transport.releaseReplies(for: .updateContact)
      try await waitUntil("held updateContact finishes") {
        await transport.heldReplyCount(for: .updateContact) == 0
      }
      await Task.yield()
      await Task.yield()

      #expect(state.displayedFlags == 0x0A)
      #expect(state.errorMessage == nil)
      #expect(!state.isSaving)

      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
    } catch {
      await transport.releaseAllGates()
      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
      throw error
    }
  }

  @Test
  func `configuration invalidates pre-configure readers and tracks live device updates`() async throws {
    let radioID = UUID()
    let store = try PersistenceStore.createContainer(inMemory: true)
    let persistence = PersistenceStore(modelContainer: store)
    let contact = makeChatContact(radioID: radioID, flags: 0x06)
    try await persistence.saveContact(contact)

    let box = DeviceBox(makeDevice(radioID: radioID, base: 1, location: 1, environment: 0))
    let state = TelemetrySharingState(contactID: contact.id)

    await confirmation("Pre-configure reader invalidated") { changed in
      let initialDevice = withObservationTracking {
        (state.connectedDevice, state.matchingDeviceModes)
      } onChange: {
        changed()
      }
      #expect(initialDevice.0 == nil)
      #expect(initialDevice.1 == nil)

      state.configure(
        contactService: { nil },
        dataStore: { persistence },
        connectedDevice: { box.device },
        connectionState: { .ready }
      )
    }

    state.activate()
    await state.reload()
    #expect(state.matchingDeviceModes == TelemetryModes(base: 1, location: 1, environment: 0))

    await confirmation("Live device update invalidated") { changed in
      let tracked = withObservationTracking {
        state.showsSwitch(for: .location)
      } onChange: {
        changed()
      }
      #expect(tracked)

      box.device = makeDevice(radioID: radioID, base: 1, location: 0, environment: 0)
      #expect(!state.showsSwitch(for: .location))
    }
  }

  @Test
  func `statusText reflects base gating and dependent everyone status`() async throws {
    let radioID = UUID()
    let store = try PersistenceStore.createContainer(inMemory: true)
    let persistence = PersistenceStore(modelContainer: store)
    var contact = makeChatContact(radioID: radioID, flags: 0x00)
    try await persistence.saveContact(contact)

    var device = makeDevice(radioID: radioID, base: 0, location: 2, environment: 2)
    let state = TelemetrySharingState(contactID: contact.id)
    state.configure(
      contactService: { nil },
      dataStore: { persistence },
      connectedDevice: { device },
      connectionState: { .ready }
    )
    state.activate()
    await state.reload()

    for category in TelemetryCategory.allCases {
      #expect(state.statusText(for: category) == TelemetryAudience.off.localizedTitle)
    }

    device = makeDevice(radioID: radioID, base: 1, location: 1, environment: 2)
    #expect(state.statusText(for: .environment) == L10n.Settings.Telemetry.Sharing.requiresBattery)

    try await persistence.saveContact(makeChatContact(id: contact.id, radioID: radioID, flags: ContactFlags.telemetryBase.rawValue))
    await state.reload()
    #expect(state.statusText(for: .environment) == L10n.Settings.Telemetry.Sharing.included)

    device = makeDevice(radioID: radioID, base: 2, location: 0, environment: 2)
    contact = try #require(state.contact)
    #expect(contact.id == state.contact?.id)
    #expect(state.statusText(for: .base) == TelemetryAudience.everyone.localizedTitle)
    #expect(state.statusText(for: .location) == TelemetryAudience.off.localizedTitle)
    #expect(state.statusText(for: .environment) == TelemetryAudience.everyone.localizedTitle)
  }
}
