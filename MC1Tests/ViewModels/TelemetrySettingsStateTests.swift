import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Observation
import Testing

@Suite("TelemetrySettingsState")
@MainActor
struct TelemetrySettingsStateTests {
  @Observable
  @MainActor
  final class DeviceBox {
    var device: DeviceDTO?
    init(_ device: DeviceDTO?) {
      self.device = device
    }
  }

  private func makeDevice(
    radioID: UUID = UUID(),
    base: UInt8 = 2,
    location: UInt8 = 0,
    environment: UInt8 = 0
  ) -> DeviceDTO {
    DeviceDTO(
      radioID: radioID,
      publicKey: Data(repeating: 0xB1, count: ProtocolLimits.publicKeySize),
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
      pairingState: .paired,
      ocvPreset: nil,
      customOCVArrayString: nil
    )
  }

  private func makeChatContact(
    id: UUID = UUID(),
    radioID: UUID,
    name: String,
    flags: UInt8
  ) -> ContactDTO {
    ContactDTO(
      id: id,
      radioID: radioID,
      publicKey: Data((0..<ProtocolLimits.publicKeySize).map { UInt8(($0 + name.utf8.count) & 0xFF) }),
      name: name,
      nodeType: .chat,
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

  @MainActor
  private final class Harness {
    let container: TestRustContainer
    let transport: TestRadioTransport
    let manager: ConnectionManager
    let defaults: UserDefaults
    let suiteName: String
    let radioID: UUID
    let services: ServiceContainer

    init(contacts: [MeshContact] = [], telemetryModes: TelemetryModes? = nil) async throws {
      suiteName = "test.telemetrysettings.\(UUID().uuidString)"
      defaults = try #require(UserDefaults(suiteName: suiteName))
      defaults.removePersistentDomain(forName: suiteName)
      container = try TestRustContainer()
      transport = TestRadioTransport()
      if let telemetryModes {
        await transport.configureSelfInfo(
          telemetryModeBase: telemetryModes.base,
          telemetryModeLocation: telemetryModes.location,
          telemetryModeEnvironment: telemetryModes.environment
        )
      }
      for contact in contacts {
        await transport.setContact(contact)
      }
      let pairing = MockAccessorySetupKitService(requiresActiveSession: false)
      pairing.isSessionActive = false
      manager = ConnectionManager(
        modelContainer: container,
        defaults: defaults,
        stateMachine: MockBLEStateMachine(),
        transport: transport,
        pairing: pairing
      )
      do {
        _ = try await manager.connect(to: UUID())
        services = try #require(manager.services)
        radioID = try #require(manager.connectedDevice?.radioID)
      } catch {
        await transport.releaseAllGates()
        _ = await manager.disconnect(reason: .userInitiated)
        container.shutdown()
        defaults.removePersistentDomain(forName: suiteName)
        throw error
      }
    }

    func close() async {
      await transport.releaseAllGates()
      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
      defaults.removePersistentDomain(forName: suiteName)
    }
  }

  private func withHarness(
    contacts: [MeshContact] = [],
    telemetryModes: TelemetryModes? = nil,
    _ body: (Harness) async throws -> Void
  ) async throws {
    let harness = try await Harness(contacts: contacts, telemetryModes: telemetryModes)
    do {
      try await body(harness)
      await harness.close()
    } catch {
      await harness.close()
      throw error
    }
  }

  private func makeMeshChatContact(
    keyByte: UInt8,
    name: String,
    flags: ContactFlags
  ) -> MeshContact {
    MeshContact(
      id: UUID().uuidString,
      publicKey: Data(repeating: keyByte, count: ProtocolLimits.publicKeySize),
      type: .chat,
      flags: flags,
      outPathLength: 0,
      outPath: Data(),
      advertisedName: name,
      lastAdvertisement: Date(timeIntervalSince1970: 0),
      latitude: 0,
      longitude: 0,
      lastModified: Date(timeIntervalSince1970: 0)
    )
  }

  private func configure(
    _ state: TelemetrySettingsState,
    settingsService: @escaping @MainActor () -> SettingsService? = { nil },
    contactService: @escaping @MainActor () -> ContactService? = { nil },
    device: @escaping @MainActor () -> DeviceDTO?,
    connectionState: @escaping @MainActor () -> DeviceConnectionState = { .ready }
  ) {
    state.configure(
      settingsService: settingsService,
      contactService: contactService,
      connectedDevice: device,
      connectionState: connectionState
    )
  }

  @Test
  func `location everyone prompts first captures base audience and cancel leaves stored mode unchanged`() async throws {
    try await withHarness { harness in
      var device = makeDevice(radioID: harness.radioID, base: 2, location: 0, environment: 0)
      let state = TelemetrySettingsState()
      configure(
        state,
        settingsService: { harness.services.settingsService },
        contactService: { harness.services.contactService },
        device: { device }
      )
      state.activate()

      state.selectAudience(.everyone, for: .location)
      let firstConfirmation = try #require(state.pendingLocationEveryoneConfirmation)
      #expect(firstConfirmation.baseAudience == .everyone)
      #expect(await harness.transport.appliedOtherParamsIntents.isEmpty)
      #expect(!state.isSaving)

      state.cancelLocationEveryone(firstConfirmation)
      #expect(state.pendingLocationEveryoneConfirmation == nil)
      #expect(await harness.transport.appliedOtherParamsIntents.isEmpty)

      device = makeDevice(radioID: harness.radioID, base: 1, location: 0, environment: 0)
      state.selectAudience(.everyone, for: .location)
      let contactsConfirmation = try #require(state.pendingLocationEveryoneConfirmation)
      #expect(contactsConfirmation.baseAudience == .contacts)
      state.cancelLocationEveryone(contactsConfirmation)
      #expect(await harness.transport.appliedOtherParamsIntents.isEmpty)

      device = makeDevice(radioID: harness.radioID, base: 2, location: 0, environment: 0)
      state.selectAudience(.everyone, for: .location)
      let secondConfirmation = try #require(state.pendingLocationEveryoneConfirmation)
      state.confirmLocationEveryone(secondConfirmation)
      #expect(state.pendingLocationEveryoneConfirmation == nil)

      try await waitUntil("location mode write completes") {
        let count = await harness.transport.appliedOtherParamsIntents.count
        return !state.isSaving && count == 1
      }
      let written = try #require(await harness.transport.appliedOtherParamsIntents.first)
      #expect(written.telemetryModeLocation == TelemetryAudience.everyone.rawValue)
    }
  }

  @Test
  func `disappear during mode write resets isSaving ignores stale failure and allows post return edits`() async throws {
    try await withHarness { harness in
      let device = makeDevice(radioID: harness.radioID, base: 2, location: 0, environment: 0)
      let state = TelemetrySettingsState()
      configure(
        state,
        settingsService: { harness.services.settingsService },
        contactService: { harness.services.contactService },
        device: { device }
      )
      state.activate()

      await harness.transport.holdReplies(for: .setOtherParams)
      await harness.transport.rejectNext(.setOtherParams, count: 1, code: ErrorCode.illegalArgument.rawValue)
      state.selectAudience(.contacts, for: .base)
      try await waitUntil("first mode write starts") {
        await harness.transport.heldReplyCount(for: .setOtherParams) == 1
      }
      #expect(state.isSaving)

      state.deactivate()
      #expect(!state.isSaving)

      state.activate()
      await harness.transport.releaseReplies(for: .setOtherParams)
      try await waitUntil("held setOtherParams releases") {
        await harness.transport.heldReplyCount(for: .setOtherParams) == 0
      }
      await Task.yield()
      await Task.yield()

      #expect(state.errorMessage == nil)
      #expect(!state.isSaving)

      state.selectAudience(.everyone, for: .location)
      let confirmation = try #require(state.pendingLocationEveryoneConfirmation)
      state.confirmLocationEveryone(confirmation)
      try await waitUntil("post-return edit finishes") {
        let count = await harness.transport.appliedOtherParamsIntents.count
        return !state.isSaving && count == 1
      }
      let written = try #require(await harness.transport.appliedOtherParamsIntents.first)
      #expect(written.telemetryModeLocation == TelemetryAudience.everyone.rawValue)
      #expect(state.errorMessage == nil)
    }
  }

  @Test
  func `mid repair disappear stops before next contact and post return repair completes`() async throws {
    let contactA = makeMeshChatContact(keyByte: 0xA1, name: "Alice", flags: [.telemetryLocation])
    let contactB = makeMeshChatContact(keyByte: 0xB2, name: "Bob", flags: [.telemetryEnvironment])
    try await withHarness(
      contacts: [contactA, contactB],
      telemetryModes: TelemetryModes(base: 2, location: 1, environment: 1)
    ) { harness in
      var device = makeDevice(radioID: harness.radioID, base: 2, location: 1, environment: 1)
      let state = TelemetrySettingsState()
      configure(
        state,
        settingsService: { harness.services.settingsService },
        contactService: { harness.services.contactService },
        device: { device }
      )

      await harness.transport.holdReplies(for: .updateContact)
      state.activate()
      state.selectAudience(.contacts, for: .base)

      try await waitUntil("first repair starts") {
        await harness.transport.heldReplyCount(for: .updateContact) == 1
      }
      device = makeDevice(radioID: harness.radioID, base: 1, location: 1, environment: 1)
      state.deactivate()
      #expect(!state.isSaving)

      await harness.transport.releaseReplies(for: .updateContact)
      try await waitUntil("first repair finishes") {
        await harness.transport.heldReplyCount(for: .updateContact) == 0
      }
      await Task.yield()
      await Task.yield()
      #expect(await harness.transport.sentCount(for: .updateContact) == 1)

      device = makeDevice(radioID: harness.radioID, base: 2, location: 1, environment: 1)
      state.activate()
      state.selectAudience(.contacts, for: .base)

      try await waitUntil("post-return repair finishes") {
        let count = await harness.transport.sentCount(for: .updateContact)
        return !state.isSaving && count == 3
      }
      let stored = try await harness.services.dataStore.fetchContacts(radioID: harness.radioID)
      let chatContacts = stored.filter { $0.type == .chat }
      #expect(chatContacts.count == 2)
      #expect(chatContacts.allSatisfy { ($0.flags & ContactFlags.telemetryBase.rawValue) != 0 })
    }
  }

  @Test
  func `lagged connectedDevice holding preWriteModes allows repair to complete`() async throws {
    let contactA = makeMeshChatContact(keyByte: 0xA1, name: "Alice", flags: [.telemetryLocation])
    let contactB = makeMeshChatContact(keyByte: 0xB2, name: "Bob", flags: [.telemetryLocation])
    try await withHarness(
      contacts: [contactA, contactB],
      telemetryModes: TelemetryModes(base: 2, location: 1, environment: 0)
    ) { harness in
      var device = makeDevice(radioID: harness.radioID, base: 2, location: 1, environment: 0)
      let state = TelemetrySettingsState()
      configure(
        state,
        settingsService: { harness.services.settingsService },
        contactService: { harness.services.contactService },
        device: { device }
      )

      await harness.transport.holdReplies(for: .updateContact)
      state.activate()
      state.selectAudience(.contacts, for: .base)

      try await waitUntil("first repair begins while connectedDevice still lags at preWriteModes") {
        await harness.transport.heldReplyCount(for: .updateContact) == 1
      }
      device = makeDevice(radioID: harness.radioID, base: 1, location: 1, environment: 0)
      await harness.transport.releaseReplies(for: .updateContact)

      try await waitUntil("both contacts repair despite lagged device update") {
        let count = await harness.transport.sentCount(for: .updateContact)
        return !state.isSaving && count == 2
      }
      #expect(state.errorMessage == nil)
    }
  }

  private func emitSelfInfo(
    in harness: Harness,
    base: UInt8,
    location: UInt8,
    environment: UInt8
  ) async {
    let snap = await harness.transport.selfInfoSnapshot()
    let publicKey = harness.manager.connectedDevice?.publicKey ?? Data(repeating: 0xB1, count: ProtocolLimits.publicKeySize)
    var frame = Data([ResponseCode.selfInfo.rawValue, 1, UInt8(bitPattern: snap.txPower), 30])
    frame.append(publicKey)
    let lat = Int32((snap.latitude * 1_000_000).rounded()).littleEndian
    let lon = Int32((snap.longitude * 1_000_000).rounded()).littleEndian
    withUnsafeBytes(of: lat) { frame.append(contentsOf: $0) }
    withUnsafeBytes(of: lon) { frame.append(contentsOf: $0) }
    let packedModes = (base & 0b11) | ((location & 0b11) << 2) | ((environment & 0b11) << 4)
    frame.append(contentsOf: [snap.multiAcks, snap.advertLocationPolicy, packedModes, snap.manualAddContacts ? 1 : 0])
    withUnsafeBytes(of: snap.frequencyKHz.littleEndian) { frame.append(contentsOf: $0) }
    withUnsafeBytes(of: snap.bandwidthHz.littleEndian) { frame.append(contentsOf: $0) }
    frame.append(contentsOf: [snap.spreadingFactor, snap.codingRate])
    frame.append(contentsOf: snap.nodeName.utf8)
    await harness.transport.inject(frame)
  }

  @Test
  func `external mode divergence stops repair after observed target and on unrelated jump`() async throws {
    let contactA = makeMeshChatContact(keyByte: 0xA1, name: "Alice", flags: [.telemetryLocation])
    let contactB = makeMeshChatContact(keyByte: 0xB2, name: "Bob", flags: [.telemetryLocation])
    try await withHarness(
      contacts: [contactA, contactB],
      telemetryModes: TelemetryModes(base: 2, location: 1, environment: 0)
    ) { harness in
      let state = TelemetrySettingsState()
      configure(
        state,
        settingsService: { harness.services.settingsService },
        contactService: { harness.services.contactService },
        device: { harness.manager.connectedDevice }
      )

      await harness.transport.holdReplies(for: .updateContact)
      state.activate()
      state.selectAudience(.contacts, for: .base)
      try await waitUntil("first contact repair holds after target modes observed") {
        await harness.transport.heldReplyCount(for: .updateContact) == 1
      }
      await emitSelfInfo(in: harness, base: 2, location: 1, environment: 0)
      await harness.transport.releaseReplies(for: .updateContact)
      try await waitUntil("repair stops after divergence") { !state.isSaving }
      #expect(await harness.transport.sentCount(for: .updateContact) == 1)
    }

    try await withHarness(
      contacts: [contactA, contactB],
      telemetryModes: TelemetryModes(base: 2, location: 1, environment: 0)
    ) { harness in
      let state = TelemetrySettingsState()
      configure(
        state,
        settingsService: { harness.services.settingsService },
        contactService: { harness.services.contactService },
        device: { harness.manager.connectedDevice }
      )
      state.activate()

      await harness.transport.holdReplies(for: .getContactByKey)
      state.selectAudience(.contacts, for: .base)
      try await waitUntil("getContactByKey holds before first updateContact") {
        await harness.transport.heldReplyCount(for: .getContactByKey) == 1
      }
      await emitSelfInfo(in: harness, base: 0, location: 1, environment: 0)
      await harness.transport.releaseReplies(for: .getContactByKey)
      try await waitUntil("repair stops on unrelated mode jump") { !state.isSaving }
      #expect(await harness.transport.sentCount(for: .updateContact) == 0)
    }
  }

  @Test
  func `radioID change or non-ready connection stops repair mid loop`() async throws {
    let contactA = makeMeshChatContact(keyByte: 0xA1, name: "Alice", flags: [.telemetryLocation])
    let contactB = makeMeshChatContact(keyByte: 0xB2, name: "Bob", flags: [.telemetryLocation])
    try await withHarness(
      contacts: [contactA, contactB],
      telemetryModes: TelemetryModes(base: 2, location: 1, environment: 0)
    ) { harness in
      let state = TelemetrySettingsState()
      configure(
        state,
        settingsService: { harness.services.settingsService },
        contactService: { harness.services.contactService },
        device: { harness.manager.connectedDevice },
        connectionState: { harness.manager.connectionState }
      )

      await harness.transport.holdReplies(for: .updateContact)
      state.activate()
      state.selectAudience(.contacts, for: .base)
      try await waitUntil("first contact repair holds before disconnect") {
        await harness.transport.heldReplyCount(for: .updateContact) == 1
      }
      let disconnectTask = Task { _ = await harness.manager.disconnect(reason: .userInitiated) }
      try await waitUntil("manager disconnects") { harness.manager.services == nil }
      await harness.transport.releaseReplies(for: .updateContact)
      await disconnectTask.value
      try await waitUntil("repair stops on disconnect") { !state.isSaving }
      #expect(await harness.transport.sentCount(for: .updateContact) == 1)
    }

    try await withHarness(
      contacts: [contactA, contactB],
      telemetryModes: TelemetryModes(base: 2, location: 1, environment: 0)
    ) { harness in
      let state = TelemetrySettingsState()
      configure(
        state,
        settingsService: { harness.services.settingsService },
        contactService: { harness.services.contactService },
        device: { harness.manager.connectedDevice },
        connectionState: { harness.manager.connectionState }
      )

      await harness.transport.holdReplies(for: .updateContact)
      state.activate()
      state.selectAudience(.contacts, for: .base)
      try await waitUntil("repair holds before remote link loss") {
        await harness.transport.heldReplyCount(for: .updateContact) == 1
      }
      await harness.transport.simulateRemoteLoss()
      try await waitUntil("manager observes remote link loss") { harness.manager.services == nil }
      await harness.transport.releaseReplies(for: .updateContact)
      try await waitUntil("repair stops on non-ready connection") { !state.isSaving }
      #expect(await harness.transport.sentCount(for: .updateContact) == 1)
    }
  }

  @Test(arguments: [false, true])
  func `isSaving resets if connection drops or switches right before repairTelemetryBaseGrants`(
    switchesRadio: Bool
  ) async throws {
    try await withHarness { harness in
      var connectionState: DeviceConnectionState = .ready
      var device = makeDevice(radioID: harness.radioID, base: 2, location: 1, environment: 0)
      let state = TelemetrySettingsState()
      configure(
        state,
        settingsService: { harness.services.settingsService },
        contactService: { harness.services.contactService },
        device: { device },
        connectionState: { connectionState }
      )
      state.activate()

      await harness.transport.holdReplies(for: .setOtherParams)
      state.selectAudience(.contacts, for: .base)
      try await waitUntil("mode write holds before repair") {
        await harness.transport.heldReplyCount(for: .setOtherParams) == 1
      }
      #expect(state.isSaving)

      if switchesRadio {
        device = makeDevice(radioID: UUID(), base: 2, location: 1, environment: 0)
      } else {
        connectionState = .disconnected
      }
      await harness.transport.releaseReplies(for: .setOtherParams)

      try await waitUntil("isSaving resets when repair guard fails") { !state.isSaving }
      #expect(await harness.transport.sentCount(for: .updateContact) == 0)
      #expect(state.errorMessage == nil)
    }
  }

  @Test
  func `configuration invalidates pre-configure readers and tracks live device updates`() async {
    let box = DeviceBox(makeDevice(base: 1, location: 0, environment: 0))
    let state = TelemetrySettingsState()

    await confirmation("Pre-configure reader invalidated") { changed in
      let initialState = withObservationTracking {
        (state.displayedModes, state.showsContactsSection)
      } onChange: {
        changed()
      }
      #expect(initialState.0 == TelemetryModes())
      #expect(!initialState.1)

      configure(state, device: { box.device })
      #expect(state.displayedModes == TelemetryModes(base: 1, location: 0, environment: 0))
      #expect(state.showsContactsSection)
    }

    await confirmation("Live device update invalidated") { changed in
      let trackedAfterConfigure = withObservationTracking {
        state.audience(for: .location)
      } onChange: {
        changed()
      }
      #expect(trackedAfterConfigure == .off)

      box.device = makeDevice(base: 1, location: 1, environment: 0)
      #expect(state.audience(for: .location) == .contacts)
    }
  }

  @Test
  func `clearing presentation item before Share action still writes once and ignores cancel or stale tokens`() async throws {
    try await withHarness { harness in
      let radioA = harness.radioID
      let radioB = UUID()
      var device = makeDevice(radioID: radioA, base: 2, location: 0, environment: 0)

      let state = TelemetrySettingsState()
      configure(
        state,
        settingsService: { harness.services.settingsService },
        contactService: { harness.services.contactService },
        device: { device }
      )
      state.activate()

      state.selectAudience(.everyone, for: .location)
      let shareConfirmation = try #require(state.pendingLocationEveryoneConfirmation)
      state.pendingLocationEveryoneConfirmation = nil
      state.confirmLocationEveryone(shareConfirmation)
      try await waitUntil("location write completes after pre-action dismissal") {
        let count = await harness.transport.appliedOtherParamsIntents.count
        return !state.isSaving && count == 1
      }
      state.confirmLocationEveryone(shareConfirmation)
      await Task.yield()
      #expect(await harness.transport.appliedOtherParamsIntents.count == 1)

      state.selectAudience(.everyone, for: .location)
      let cancelledConfirmation = try #require(state.pendingLocationEveryoneConfirmation)
      state.pendingLocationEveryoneConfirmation = nil
      state.cancelLocationEveryone(cancelledConfirmation)
      state.confirmLocationEveryone(cancelledConfirmation)
      await Task.yield()
      #expect(await harness.transport.appliedOtherParamsIntents.count == 1)

      state.selectAudience(.everyone, for: .location)
      let expiredGenerationConfirmation = try #require(state.pendingLocationEveryoneConfirmation)
      state.deactivate()
      state.activate()
      state.confirmLocationEveryone(expiredGenerationConfirmation)
      await Task.yield()
      #expect(await harness.transport.appliedOtherParamsIntents.count == 1)

      state.selectAudience(.everyone, for: .location)
      let staleRadioConfirmation = try #require(state.pendingLocationEveryoneConfirmation)
      device = makeDevice(radioID: radioB, base: 2, location: 0, environment: 0)
      state.confirmLocationEveryone(staleRadioConfirmation)
      await Task.yield()
      #expect(await harness.transport.appliedOtherParamsIntents.count == 1)
    }
  }

  @Test
  func `reloadContacts excludes virtual local CLI contact while keeping normal chat contacts`() async throws {
    let normalKey = Data(repeating: 0xC2, count: ProtocolLimits.publicKeySize)
    let normal = makeMeshChatContact(keyByte: 0xC2, name: "Alice", flags: [])
    let vKey = try #require(
      VContactIdentity.publicKey(forSelfPublicKey: Data(repeating: 1, count: ProtocolLimits.publicKeySize))
    )
    let vContact = MeshContact(
      id: UUID().uuidString,
      publicKey: vKey,
      type: .chat,
      flags: [],
      outPathLength: 0,
      outPath: Data(),
      advertisedName: "Local CLI",
      lastAdvertisement: Date(timeIntervalSince1970: 0),
      latitude: 0,
      longitude: 0,
      lastModified: Date(timeIntervalSince1970: 0)
    )
    try await withHarness(contacts: [normal, vContact]) { harness in
      let allContacts = try await harness.services.contactService.getContacts(radioID: harness.radioID)
      #expect(allContacts.contains { $0.publicKey == vKey && $0.isVirtualLocalCli })
      #expect(allContacts.contains { $0.publicKey == normalKey && !$0.isVirtualLocalCli })

      let device = makeDevice(radioID: harness.radioID, base: 1, location: 0, environment: 0)
      let state = TelemetrySettingsState()
      configure(
        state,
        settingsService: { harness.services.settingsService },
        contactService: { harness.services.contactService },
        device: { device }
      )
      state.activate()

      await state.reloadContacts()

      #expect(state.contacts.map(\.publicKey) == [normalKey])
    }
  }

  @Test
  func `settingsFooterLines omit sensors off and tailor everyone lines to battery audience`() {
    let contactsLimited = TelemetryModes(base: 1, location: 2, environment: 0)
    #expect(
      TelemetryCategory.settingsFooterLines(for: contactsLimited) == [
        L10n.Settings.Telemetry.Requests.contacts,
        L10n.Settings.Telemetry.Location.everyoneLimited
      ]
    )

    let contactsBothEveryone = TelemetryModes(base: 1, location: 2, environment: 2)
    #expect(
      TelemetryCategory.settingsFooterLines(for: contactsBothEveryone) == [
        L10n.Settings.Telemetry.Requests.contacts,
        L10n.Settings.Telemetry.Location.everyoneLimited,
        L10n.Settings.Telemetry.Sensors.everyoneLimited
      ]
    )

    let openBothEveryone = TelemetryModes(base: 2, location: 2, environment: 2)
    #expect(
      TelemetryCategory.settingsFooterLines(for: openBothEveryone) == [
        L10n.Settings.Telemetry.Requests.everyone,
        L10n.Settings.Telemetry.Location.everyone,
        L10n.Settings.Telemetry.Sensors.everyone
      ]
    )
  }
}
