import AppIntents
import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

/// `SendMessageIntent` is the safety-critical send: a message reported as sent
/// that wasn't is a safety lie. These tests pin the routing decision, the
/// durable-queue write, and the fail-safe paths where services are nil. A
/// successful send returns no spoken result, so the only honesty surface left is
/// the durable row and its real status. The send's pure classification seam and
/// the `performSend` durable-write seam are exercised with real assertions; the
/// framework-driven confirmation and foreground handoff are verified on device.
@MainActor
struct SendMessageIntentTests {
  private static let radioPublicKey = Data(repeating: 0x01, count: ProtocolLimits.publicKeySize)
  private static let radioID = (try? TestRustSeed.canonicalRadioID(publicKey: radioPublicKey))!
  private static let sampleV4WithWhitespace =
    #" im4:S[wr7*}F]C)qzB$geYLC[N;DH"~MdZ4^Vt6D=N7y49>]XBco_wR|x(YYqbUgg4B[^yTy3+T|eLd(wioM?ttPFlwJS,<:BIP#671iF,s/H:SK`ICjcEfRTD5I#i|b&>%uXeKNrp8U~$fCAA"#

  // MARK: - Fixtures

  private static func makeContact(
    radioID: UUID = radioID,
    type: ContactType = .chat,
    name: String = "Alice",
    publicKey: Data = Data(repeating: 0xC1, count: 32),
    isVirtualLocalCli: Bool = false
  ) -> ContactDTO {
    ContactDTO(
      id: (try? TestRustSeed.canonicalContactID(radioID: radioID, publicKey: publicKey)) ?? UUID(),
      radioID: radioID, publicKey: publicKey, name: name,
      nodeType: ContactNodeType(contactType: type), flags: 0, outPathLength: 0, outPath: Data(),
      lastAdvertTimestamp: 0, latitude: 0, longitude: 0, lastModified: 0,
      lastHeardTimestamp: nil,
      nickname: nil, isBlocked: false, isMuted: false, isFavorite: false,
      lastMessageDate: nil, unreadCount: 0, isVirtualLocalCli: isVirtualLocalCli
    )
  }

  private static func makeChannel(
    radioID: UUID = radioID,
    slotIndex: UInt8? = 0,
    name: String = "Ops",
    secret: Data = Data(repeating: 0x5A, count: 16)
  ) -> ChannelDTO {
    ChannelDTO(
      id: slotIndex.flatMap {
        try? TestRustSeed.canonicalChannelID(radioID: radioID, slotIndex: $0, name: name, secret: secret)
      } ?? UUID(),
      radioID: radioID, slotIndex: slotIndex, name: name,
      secret: secret, isEnabled: true,
      lastMessageDate: nil, unreadCount: 0
    )
  }

  private static func makeDevice(
    radioID: UUID = radioID,
    name: String = "Base Camp",
    firmwareVersion: UInt8 = 8
  ) -> DeviceDTO {
    DeviceDTO(
      radioID: radioID, publicKey: Data(repeating: 0x01, count: 32),
      nodeName: name, firmwareVersion: firmwareVersion,
      firmwareVersionString: firmwareVersion >= 11 ? "1.15.0" : "1.10",
      manufacturerName: "Test", buildDate: "", maxContacts: 100, maxChannels: 16,
      frequency: 0, bandwidth: 0, spreadingFactor: 0, codingRate: 0, txPower: 0,
      maxTxPower: 0, latitude: 0, longitude: 0, blePin: 0, clientRepeat: false,
      pathHashMode: 0, manualAddContacts: false, autoAddConfig: 0, autoAddMaxHops: 0,
      multiAcks: 0, telemetryModeBase: 0, telemetryModeLoc: 0, telemetryModeEnv: 0,
      advertLocationPolicy: 0, lastConnected: Date(), lastContactSync: 0, pairingState: .paired,
      ocvPreset: nil, customOCVArrayString: nil, connectionMethods: []
    )
  }

  private struct ConnectedHarness {
    let container: TestRustContainer
    let appState: AppState
    let services: ServiceContainer
    let radio: TestRadioTransport
    let device: DeviceDTO
  }

  private func makeConnectedHarness(
    state: DeviceConnectionState = .ready,
    firmwareVersion: UInt8 = 11,
    nodeName: String = "Base Camp",
    contacts: [ContactDTO] = [],
    channels: [ChannelDTO] = []
  ) async throws -> ConnectedHarness {
    let suite = "test.send-intent.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    let publicKey = Data(repeating: 0x01, count: ProtocolLimits.publicKeySize)
    let deviceID = UUID()
    let seeded = Self.makeDevice(radioID: Self.radioID, name: nodeName, firmwareVersion: firmwareVersion).copy {
      $0.publicKey = publicKey
      $0.connectionMethods = [.bluetooth(peripheralUUID: deviceID, displayName: nodeName)]
    }
    let container = try TestRustSeed.openContainer(
      devices: [seeded],
      contacts: contacts,
      channels: channels
    )
    let radio = TestRadioTransport(
      publicKey: publicKey,
      firmwareVersion: firmwareVersion,
      maxChannels: 4,
      nodeName: nodeName
    )
    for channel in channels {
      if let slotIndex = channel.slotIndex {
        await radio.setChannel(index: slotIndex, name: channel.name, secret: channel.secret)
      }
    }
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
      modelContainer: container,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: manager
    )
    await radio.holdReplies(for: .sendMessage)
    await radio.holdReplies(for: .sendChannelMessage)
    await radio.holdReplies(for: .sendChannelData)
    if state == .syncing {
      await radio.holdReplies(for: .getContacts)
      Task { _ = try? await manager.connect(to: deviceID) }
      try await waitUntil("connection should reach syncing") {
        manager.connectionState == .syncing && manager.services != nil && manager.connectedDevice != nil
      }
    } else {
      _ = try await manager.connect(to: deviceID)
    }
    let services = try #require(manager.services)
    let connected = try #require(manager.connectedDevice)
    return ConnectedHarness(
      container: container,
      appState: appState,
      services: services,
      radio: radio,
      device: connected
    )
  }

  // MARK: - Routing (pure)

  @Test func `ready routes to headless queue`() {
    #expect(SendMessageIntent.route(for: .ready) == .headlessQueue)
  }

  @Test func `syncing routes to queue after sync`() {
    #expect(SendMessageIntent.route(for: .syncing) == .queueAfterSync)
  }

  @Test(arguments: [DeviceConnectionState.connected, .connecting])
  func `transient routes to foreground escalation`(_ state: DeviceConnectionState) {
    #expect(SendMessageIntent.route(for: state) == .foregroundEscalate)
  }

  @Test func `disconnected routes to not connected`() {
    #expect(SendMessageIntent.route(for: .disconnected) == .notConnected)
  }

  @Test func `restorable radio foreground escalates never throws`() {
    // A last-connected radio is restorable, so the send hands off to the
    // foregrounded app rather than failing.
    #expect(SendMessageIntent.disconnectedRoute(hasRestorableRadio: true) == .foregroundEscalate)
  }

  @Test func `never connected surfaces not connected`() {
    // No prior radio: retrying alone cannot help, so the send throws.
    #expect(SendMessageIntent.disconnectedRoute(hasRestorableRadio: false) == .notConnected)
  }

  // MARK: - Validation

  @Test func `repeater DM rejected`() throws {
    let repeater = Self.makeContact(type: .repeater)
    let thrown = #expect(throws: IntentError.self) {
      try SendMessageIntent.validate(message: "hi", for: .contact(repeater), nodeNameByteCount: 0)
    }
    #expect(try isCase(#require(thrown), .invalidRecipient))
  }

  @Test func `room DM rejected`() throws {
    let room = Self.makeContact(type: .room)
    let thrown = #expect(throws: IntentError.self) {
      try SendMessageIntent.validate(message: "hi", for: .contact(room), nodeNameByteCount: 0)
    }
    #expect(try isCase(#require(thrown), .invalidRecipient))
  }

  @Test func `chat DM accepted`() throws {
    try SendMessageIntent.validate(message: "hi", for: .contact(Self.makeContact()), nodeNameByteCount: 0)
  }

  @Test func `unslotted channel rejected by validation while slotted channel passes`() throws {
    let slotted = Self.makeChannel(slotIndex: 1, name: "SlottedOps", secret: Data(repeating: 0x5A, count: 16))
    let unslotted = Self.makeChannel(slotIndex: nil, name: "ArchivedOps", secret: Data(repeating: 0x5B, count: 16))

    try SendMessageIntent.validate(message: "radio check", for: .channel(slotted), nodeNameByteCount: 0)

    let thrown = #expect(throws: IntentError.self) {
      try SendMessageIntent.validate(message: "radio check", for: .channel(unslotted), nodeNameByteCount: 0)
    }
    #expect(try isCase(#require(thrown), .invalidRecipient))
  }

  @Test func `ready performSend rejects unslotted channel without writing pending send`() async throws {
    let slotted = Self.makeChannel(slotIndex: 1, name: "SlottedOps", secret: Data(repeating: 0x5A, count: 16))
    let unslotted = Self.makeChannel(slotIndex: nil, name: "ArchivedOps", secret: Data(repeating: 0x5B, count: 16))
    let run = try await makeConnectedHarness(channels: [slotted, unslotted])
    defer {
      run.appState.shutdown()
      run.container.shutdown()
    }

    let slottedOutcome = try await SendMessageIntent.performSend(
      message: "slotted ok", recipient: .channel(slotted), in: run.appState
    )
    #expect(slottedOutcome == .queued)

    let thrown = await #expect(throws: IntentError.self) {
      try await SendMessageIntent.performSend(
        message: "unslotted blocked", recipient: .channel(unslotted), in: run.appState
      )
    }
    #expect(try isCase(#require(thrown), .invalidRecipient))
    #expect(try await run.services.dataStore.fetchMessages(radioID: Self.radioID, channelID: unslotted.id).isEmpty)
  }

  @Test func `overlong channel message rejected`() throws {
    let maxBytes = ProtocolLimits.maxChannelMessageLength(nodeNameByteCount: 0)
    let tooLong = String(repeating: "x", count: maxBytes + 1)
    let thrown = #expect(throws: IntentError.self) {
      try SendMessageIntent.validate(message: tooLong, for: .channel(Self.makeChannel()), nodeNameByteCount: 0)
    }
    #expect(try isCase(#require(thrown), .messageTooLong))
  }

  @Test func `channel message at limit accepted`() throws {
    let maxBytes = ProtocolLimits.maxChannelMessageLength(nodeNameByteCount: 0)
    let atLimit = String(repeating: "x", count: maxBytes)
    try SendMessageIntent.validate(message: atLimit, for: .channel(Self.makeChannel()), nodeNameByteCount: 0)
  }

  @Test func `channel message fitting total but exceeding node name budget rejected`() throws {
    // Firmware prepends `"name: "`, so user text must fit the name-adjusted cap
    // even when it still fits `maxChannelMessageTotalLength`.
    let nodeName = "Base Camp"
    let nodeNameByteCount = nodeName.utf8.count
    let adjustedMax = ProtocolLimits.maxChannelMessageLength(nodeNameByteCount: nodeNameByteCount)
    let message = String(repeating: "x", count: adjustedMax + 1)
    #expect(message.utf8.count <= ProtocolLimits.maxChannelMessageTotalLength)

    let thrown = #expect(throws: IntentError.self) {
      try SendMessageIntent.validate(
        message: message, for: .channel(Self.makeChannel()), nodeNameByteCount: nodeNameByteCount
      )
    }
    #expect(try isCase(#require(thrown), .messageTooLong))
  }

  @Test func `valid over-text-limit v4 MCOimg channel message passes when channel data supported`() throws {
    try SendMessageIntent.validate(
      message: Self.sampleV4WithWhitespace,
      for: .channel(Self.makeChannel()),
      nodeNameByteCount: 8,
      supportsChannelData: true
    )

    let unsupportedFirmware = #expect(throws: IntentError.self) {
      try SendMessageIntent.validate(
        message: Self.sampleV4WithWhitespace,
        for: .channel(Self.makeChannel()),
        nodeNameByteCount: 8,
        supportsChannelData: false
      )
    }
    #expect(try isCase(#require(unsupportedFirmware), .sendFailed))

    let oversized = "im4:" + String(repeating: "A", count: 300)
    let tooLong = #expect(throws: IntentError.self) {
      try SendMessageIntent.validate(
        message: oversized,
        for: .channel(Self.makeChannel()),
        nodeNameByteCount: 8,
        supportsChannelData: true
      )
    }
    #expect(try isCase(#require(tooLong), .messageTooLong))

    let damaged = #expect(throws: IntentError.self) {
      try SendMessageIntent.validate(
        message: "im4:!",
        for: .channel(Self.makeChannel()),
        nodeNameByteCount: 8,
        supportsChannelData: true
      )
    }
    #expect(try isCase(#require(damaged), .sendFailed))
  }

  @Test func `meshseq channel validation enforces firmware and byte limits`() throws {
    let validSmall = " sq1:#fKAyc7W0pXd1Em&+\"uJPY\" "
    try SendMessageIntent.validate(
      message: validSmall,
      for: .channel(Self.makeChannel()),
      nodeNameByteCount: 8,
      supportsChannelData: true
    )
    try SendMessageIntent.validate(
      message: validSmall,
      for: .channel(Self.makeChannel()),
      nodeNameByteCount: 8,
      supportsChannelData: false
    )

    let largeValidPayload = Data([0x44, 0x50, 0x01, 60, 4, 118]) + Data(repeating: 0x0B, count: 118)
    let largeValid = MeshSeqCodec.text(fromPayload: largeValidPayload)
    let legacyRejected = #expect(throws: IntentError.self) {
      try SendMessageIntent.validate(
        message: largeValid,
        for: .channel(Self.makeChannel()),
        nodeNameByteCount: 5,
        supportsChannelData: false
      )
    }
    #expect(try isCase(#require(legacyRejected), .sendFailed))

    let oversized = "sq1:" + String(repeating: "A", count: 300)
    let tooLong = #expect(throws: IntentError.self) {
      try SendMessageIntent.validate(
        message: oversized,
        for: .channel(Self.makeChannel()),
        nodeNameByteCount: 8,
        supportsChannelData: true
      )
    }
    #expect(try isCase(#require(tooLong), .messageTooLong))

    try SendMessageIntent.validate(
      message: "sq1:invalid\\",
      for: .channel(Self.makeChannel()),
      nodeNameByteCount: 8,
      supportsChannelData: true
    )
    try SendMessageIntent.validate(
      message: "sq1:invalid!",
      for: .channel(Self.makeChannel()),
      nodeNameByteCount: 8,
      supportsChannelData: true
    )

    let damagedSong = MeshSeqCodec.text(fromPayload: Data([0x44, 0x50, 0x80]))
    try SendMessageIntent.validate(
      message: damagedSong,
      for: .channel(Self.makeChannel()),
      nodeNameByteCount: 8,
      supportsChannelData: true
    )

    let unsupportedSong = MeshSeqCodec.text(fromPayload: Data([0x54, 0x50, 0x01, 60, 4, 1, 0x08]))
    try SendMessageIntent.validate(
      message: unsupportedSong,
      for: .channel(Self.makeChannel()),
      nodeNameByteCount: 8,
      supportsChannelData: true
    )

    try SendMessageIntent.validate(
      message: "sq1:hello",
      for: .channel(Self.makeChannel()),
      nodeNameByteCount: 8,
      supportsChannelData: true
    )

    let lengthBytes = [UInt8(128 | (141 & 0x7F)), UInt8(141 >> 7)]
    let overDatagramBody = Data([0x44, 0x50, 0x11, 60, 81, 1, 0x08, 0x07]) + lengthBytes + Data(repeating: 0x78, count: 141)
    let overDatagram = MeshSeqCodec.text(fromPayload: overDatagramBody)
    let overTooLong = #expect(throws: IntentError.self) {
      try SendMessageIntent.validate(
        message: overDatagram,
        for: .channel(Self.makeChannel()),
        nodeNameByteCount: 3,
        supportsChannelData: true,
        senderName: "救援隊"
      )
    }
    #expect(try isCase(#require(overTooLong), .messageTooLong))
  }

  @Test func `ready channel enqueues MeshSeq on v11 and falls back to groupText on legacy firmware`() async throws {
    let song = " sq1:#fKAyc7W0pXd1Em&+\"uJPY\" "
    let canonical = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""

    let v11Channel = Self.makeChannel(name: "Ops")
    let v11 = try await makeConnectedHarness(firmwareVersion: 11, channels: [v11Channel])
    defer {
      v11.appState.shutdown()
      v11.container.shutdown()
    }
    let v11Outcome = try await SendMessageIntent.performSend(
      message: song, recipient: .channel(v11Channel), in: v11.appState
    )
    #expect(v11Outcome == .queued)
    let v11Saved = try #require(try await v11.services.dataStore.fetchMessages(radioID: Self.radioID, channelID: v11Channel.id).first)
    #expect(v11Saved.text.isEmpty)
    #expect(v11Saved.payloadKind == .meshSeq)
    #expect(v11Saved.meshSeq != nil)
    #expect(v11Saved.senderNodeName == v11.device.nodeName)
    #expect(try await Self.messageTransportRawValue(dataStore: v11.services.dataStore, messageID: v11Saved.id) == 2)

    let legacyChannel = Self.makeChannel(name: "Ops")
    let legacy = try await makeConnectedHarness(firmwareVersion: 10, channels: [legacyChannel])
    defer {
      legacy.appState.shutdown()
      legacy.container.shutdown()
    }
    let legacyOutcome = try await SendMessageIntent.performSend(
      message: song, recipient: .channel(legacyChannel), in: legacy.appState
    )
    #expect(legacyOutcome == .queued)
    let legacySaved = try #require(try await legacy.services.dataStore.fetchMessages(radioID: Self.radioID, channelID: legacyChannel.id).first)
    #expect(legacySaved.text == canonical)
    #expect(legacySaved.senderNodeName == legacy.device.nodeName)
    #expect(try await Self.messageTransportRawValue(dataStore: legacy.services.dataStore, messageID: legacySaved.id) == 0)
  }

  private static func messageTransportRawValue(dataStore: PersistenceStore, messageID: UUID) async throws -> Int64 {
    struct ExportMessage: Decodable {
      let id: UUID
      let transportRawValue: Int64?
    }
    struct ExportEnvelope: Decodable {
      let messages: [ExportMessage]
    }
    let json = try await dataStore.exportBackupJSON()
    let decoded = try JSONDecoder().decode(ExportEnvelope.self, from: json)
    let match = try #require(decoded.messages.first { $0.id == messageID })
    return match.transportRawValue ?? 0
  }

  // MARK: - Error rewrap

  /// `IntentError` is not Equatable (`MeshCoreError` isn't); match cases
  /// structurally and pin the localized `errorDescription`.
  private func isCase(_ error: IntentError, _ expected: IntentError) -> Bool {
    switch (error, expected) {
    case (.notConnected, .notConnected),
         (.invalidRecipient, .invalidRecipient), (.messageTooLong, .messageTooLong),
         (.sendFailed, .sendFailed), (.advertFailed, .advertFailed),
         (.sessionError, .sessionError):
      true
    default:
      false
    }
  }

  @Test func `service errors rewrap to localized intent error`() {
    #expect(isCase(SendMessageIntent.mapToIntentError(MessageServiceError.notConnected), .notConnected))
    #expect(isCase(SendMessageIntent.mapToIntentError(MessageServiceError.messageTooLong), .messageTooLong))
    #expect(isCase(SendMessageIntent.mapToIntentError(MessageServiceError.invalidRecipient), .invalidRecipient))
    #expect(isCase(SendMessageIntent.mapToIntentError(MessageServiceError.channelNotSlotted), .invalidRecipient))
    #expect(isCase(SendMessageIntent.mapToIntentError(MessageServiceError.channelDataUnsupported), .sendFailed))
    #expect(isCase(SendMessageIntent.mapToIntentError(MCOImageCodecError.damaged), .sendFailed))
    #expect(isCase(SendMessageIntent.mapToIntentError(MeshSeqCodecError.damaged), .sendFailed))
    #expect(isCase(SendMessageIntent.mapToIntentError(MeshSeqCodecError.unsupported), .sendFailed))
    #expect(isCase(SendMessageIntent.mapToIntentError(ChannelServiceError.channelNotFound), .invalidRecipient))

    // A wrapped session error preserves its underlying MeshCoreError, and the
    // surfaced description routes through L10n (never a raw service string).
    let wrapped = SendMessageIntent.mapToIntentError(MessageServiceError.sessionError(.timeout))
    #expect(isCase(wrapped, .sessionError(.timeout)))
    #expect(wrapped.errorDescription == L10n.Localizable.Error.MeshCore.timeout)
  }

  /// Pins the full `ChannelServiceError` bucketing in `mapToIntentError`: a
  /// bad index reads as an invalid recipient, every local-failure case reads as
  /// a send failure (never a disconnect), and a wrapped session error preserves
  /// its underlying `MeshCoreError`.
  @Test func `channel service errors bucket into intent errors`() {
    #expect(isCase(SendMessageIntent.mapToIntentError(ChannelServiceError.notConnected), .notConnected))
    #expect(isCase(SendMessageIntent.mapToIntentError(ChannelServiceError.invalidChannelIndex), .invalidRecipient))
    #expect(isCase(SendMessageIntent.mapToIntentError(ChannelServiceError.channelNotSlotted), .invalidRecipient))

    #expect(isCase(SendMessageIntent.mapToIntentError(ChannelServiceError.secretHashingFailed), .sendFailed))
    #expect(isCase(SendMessageIntent.mapToIntentError(ChannelServiceError.sendFailed("io")), .sendFailed))

    let wrapped = SendMessageIntent.mapToIntentError(ChannelServiceError.sessionError(.timeout))
    #expect(isCase(wrapped, .sessionError(.timeout)))
    #expect(wrapped.errorDescription == L10n.Localizable.Error.MeshCore.timeout)
  }

  @Test func `send write failures map to send failed not not connected`() {
    let persistError = MessageServiceError.persistenceError(PersistenceStoreError.saveFailed("io"))
    #expect(isCase(SendMessageIntent.mapToIntentError(persistError), .sendFailed))
    #expect(isCase(SendMessageIntent.mapToIntentError(MessageServiceError.sendFailed("io")), .sendFailed))
    #expect(isCase(SendMessageIntent.mapToIntentError(ChannelServiceError.saveFailed("io")), .sendFailed))

    #expect(
      SendMessageIntent.mapToIntentError(persistError).errorDescription
        == L10n.Localizable.Error.Intent.sendFailed
    )

    #expect(isCase(SendMessageIntent.mapToIntentError(MessageServiceError.notConnected), .notConnected))

    let unknown = NSError(domain: "test", code: 1)
    #expect(isCase(SendMessageIntent.mapToIntentError(unknown), .sendFailed))
  }

  // MARK: - .ready DM enqueue (durable write)

  @Test func `ready DM enqueues pending send`() async throws {
    let contact = Self.makeContact(name: "Alice")
    let run = try await makeConnectedHarness(contacts: [contact])
    defer {
      run.appState.shutdown()
      run.container.shutdown()
    }

    let outcome = try await SendMessageIntent.performSend(
      message: "on my way", recipient: .contact(contact), in: run.appState
    )
    #expect(outcome == .queued)

    let saved = try #require(try await run.services.dataStore.fetchMessages(radioID: Self.radioID, contactID: contact.id).first)
    #expect(try await run.services.dataStore.hasPendingSend(messageID: saved.id))
  }

  // MARK: - Conversation list refresh

  @Test func `ready send bumps conversations version so the list refreshes`() async throws {
    let contact = Self.makeContact(name: "Alice")
    let run = try await makeConnectedHarness(contacts: [contact])
    defer {
      run.appState.shutdown()
      run.container.shutdown()
    }
    let before = run.appState.conversationsVersion

    let outcome = try await SendMessageIntent.performSend(
      message: "on my way", recipient: .contact(contact), in: run.appState
    )

    #expect(outcome == .queued)
    #expect(run.appState.conversationsVersion > before)
  }

  @Test func `must foreground does not bump conversations version`() async throws {
    let appState = AppState()
    let before = appState.conversationsVersion

    let outcome = try await SendMessageIntent.performSend(
      message: "on my way", recipient: .contact(Self.makeContact()), in: appState
    )

    #expect(outcome == .mustForeground)
    #expect(appState.conversationsVersion == before)
  }

  // MARK: - .ready channel enqueue (durable write)

  @Test func `ready channel enqueues pending send`() async throws {
    let channel = Self.makeChannel(name: "Ops")
    let run = try await makeConnectedHarness(channels: [channel])
    defer {
      run.appState.shutdown()
      run.container.shutdown()
    }

    let outcome = try await SendMessageIntent.performSend(
      message: "radio check", recipient: .channel(channel), in: run.appState
    )
    #expect(outcome == .queued)

    let saved = try #require(try await run.services.dataStore.fetchMessages(radioID: Self.radioID, channelID: channel.id).first)
    #expect(try await run.services.dataStore.hasPendingSend(messageID: saved.id))
  }

  @Test func `ready channel enqueues over-text-limit v4 MCOimg when firmware supports channel data`() async throws {
    let channel = Self.makeChannel(name: "Ops")
    let run = try await makeConnectedHarness(firmwareVersion: 11, channels: [channel])
    defer {
      run.appState.shutdown()
      run.container.shutdown()
    }

    let trimmed = Self.sampleV4WithWhitespace.trimmingCharacters(in: .whitespacesAndNewlines)
    #expect(trimmed.utf8.count > ProtocolLimits.maxChannelMessageLength(nodeNameByteCount: run.device.nodeName.utf8.count))

    let outcome = try await SendMessageIntent.performSend(
      message: Self.sampleV4WithWhitespace, recipient: .channel(channel), in: run.appState
    )
    #expect(outcome == .queued)

    let messages = try await run.services.dataStore.fetchMessages(radioID: Self.radioID, channelID: channel.id)
    #expect(messages.count == 1)
    let saved = try #require(messages.first)
    #expect(try await run.services.dataStore.hasPendingSend(messageID: saved.id))
    #expect(saved.text.isEmpty)
    #expect(saved.payloadKind == .mcoImage)
    #expect(saved.mcoImage != nil)
    #expect(saved.senderNodeName == run.device.nodeName)
  }

  @Test func `ready channel rejects v4 MCOimg on legacy firmware without writing pending send`() async throws {
    let channel = Self.makeChannel(name: "Ops")
    let run = try await makeConnectedHarness(firmwareVersion: 10, channels: [channel])
    defer {
      run.appState.shutdown()
      run.container.shutdown()
    }

    let thrown = await #expect(throws: IntentError.self) {
      try await SendMessageIntent.performSend(
        message: Self.sampleV4WithWhitespace, recipient: .channel(channel), in: run.appState
      )
    }
    #expect(try isCase(#require(thrown), .sendFailed))
    #expect(try await run.services.dataStore.fetchMessages(radioID: Self.radioID, channelID: channel.id).isEmpty)
  }

  // MARK: - channel length re-validated against the live node name at send time

  @Test func `channel message revalidated against live node name at send time`() async throws {
    let channel = Self.makeChannel(name: "Ops")
    let run = try await makeConnectedHarness(channels: [channel])
    defer {
      run.appState.shutdown()
      run.container.shutdown()
    }

    let overBudget = String(repeating: "x", count: ProtocolLimits.maxChannelMessageLength(nodeNameByteCount: 0))

    let thrown = await #expect(throws: IntentError.self) {
      try await SendMessageIntent.performSend(
        message: overBudget, recipient: .channel(channel), in: run.appState
      )
    }
    #expect(try isCase(#require(thrown), .messageTooLong))

    #expect(try await run.services.dataStore.fetchMessages(radioID: Self.radioID, channelID: channel.id).isEmpty)
  }

  // MARK: - .syncing takes the queue

  @Test func `syncing enqueues pending send`() async throws {
    let contact = Self.makeContact(name: "Bravo")
    let run = try await makeConnectedHarness(state: .syncing, contacts: [contact])
    defer {
      run.appState.shutdown()
      run.container.shutdown()
    }

    #expect(SendMessageIntent.route(for: .syncing) == .queueAfterSync)
    let outcome = try await SendMessageIntent.performSend(
      message: "staging", recipient: .contact(contact), in: run.appState
    )
    #expect(outcome == .queued)

    let saved = try #require(try await run.services.dataStore.fetchMessages(radioID: Self.radioID, contactID: contact.id).first)
    #expect(try await run.services.dataStore.hasPendingSend(messageID: saved.id))
  }

  // MARK: - services-nil during confirmation re-routes to foreground (no fabricated queued)

  @Test func `services nil after classify routes to foreground not A silent enqueue`() async throws {
    let run = try await makeConnectedHarness()
    defer {
      run.appState.shutdown()
      run.container.shutdown()
    }
    let contact = Self.makeContact()
    _ = await run.appState.connectionManager.disconnect(reason: .userInitiated)

    let outcome = try await SendMessageIntent.performSend(
      message: "dropped", recipient: .contact(contact), in: run.appState
    )
    #expect(outcome == .mustForeground)
  }

  // MARK: - radio switch during confirmation re-routes to foreground (no cross-radio enqueue)

  @Test func `recipient from another radio routes to foreground not A cross radio enqueue`() async throws {
    let run = try await makeConnectedHarness()
    defer {
      run.appState.shutdown()
      run.container.shutdown()
    }
    let otherRadioID = try #require(UUID(uuidString: "55555555-5555-5555-5555-555555555555"))
    let contact = Self.makeContact(radioID: otherRadioID)

    let outcome = try await SendMessageIntent.performSend(
      message: "switched radios", recipient: .contact(contact), in: run.appState
    )
    #expect(outcome == .mustForeground)

    #expect(try await run.services.dataStore.fetchMessages(radioID: Self.radioID, contactID: contact.id).isEmpty)
  }

  // MARK: - bare .connected with no services never silently enqueues

  @Test func `connected without services never enqueues`() async throws {
    let appState = AppState(isPlaceholder: true)
    defer { appState.shutdown() }
    #expect(SendMessageIntent.route(for: .connected) == .foregroundEscalate)
    #expect(appState.services == nil)

    let outcome = try await SendMessageIntent.performSend(
      message: "nope", recipient: .contact(Self.makeContact()), in: appState
    )
    #expect(outcome == .mustForeground)
  }

  // MARK: - Virtual local CLI contact excluded from Shortcuts

  @Test func `virtual local CLI contact is excluded from shortcut resolution and send validation`() throws {
    let normal = Self.makeContact(name: "Alice", publicKey: Data(repeating: 0xC1, count: 32))
    let vContact = Self.makeContact(
      name: "Local CLI",
      publicKey: Data(repeating: 0xD2, count: 32),
      isVirtualLocalCli: true
    )
    let normalEntity = MessageTargetEntity(dto: normal)
    let vEntity = MessageTargetEntity(dto: vContact)

    #expect(chatContacts([normal, vContact]).map(\.id) == [normal.id])
    #expect(offeredRecipientIDs(contacts: [normal, vContact], channels: []) == [normalEntity.id])
    #expect(buildMessageTargets(contacts: [normal, vContact], channels: []).map(\.id) == [normalEntity.id])
    #expect(
      resolveMessageTargets(
        matching: [normalEntity.id, vEntity.id],
        contacts: [normal, vContact],
        channels: []
      ).map(\.id) == [normalEntity.id]
    )

    try SendMessageIntent.validate(message: "hello", for: .contact(normal), nodeNameByteCount: 0)
    #expect(throws: IntentError.self) {
      try SendMessageIntent.validate(message: "hello", for: .contact(vContact), nodeNameByteCount: 0)
    }
  }

  // MARK: - Execution modes (iOS 26)

  @Test func `supported modes is background and dynamic foreground`() {
    if #available(iOS 26, *) {
      #expect(SendMessageIntent.supportedModes == [.background, .foreground(.dynamic)])
    }
  }
}
