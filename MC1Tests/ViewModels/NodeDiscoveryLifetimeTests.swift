import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Node Discovery lifetime")
@MainActor
struct NodeDiscoveryLifetimeTests {
  @Test
  func `reset before add task runs prevents dispatch`() async throws {
    try await withConnectedModel { model, box in
      model.addNode(result(publicKey: Data(repeating: 0xA4, count: 32)))
      model.reset()
      await Task.yield()
      #expect(await box.transport.sentCount(for: .updateContact) == 0)
      #expect(model.addedPublicKeys.isEmpty)
    }
  }

  @Test
  func `sensor add requires full key and matching modeled type`() async throws {
    try await withConnectedModel { model, box in
      let radioID = try #require(box.radioID)
      let store = try #require(box.store)
      func sensor(_ type: UInt8 = 4, size: Int = 32, filter: NodeDiscoveryFilter = .sensors) -> NodeDiscoveryResult {
        NodeDiscoveryResult(
          name: "Sensor",
          publicKey: Data(repeating: 0xAA, count: size),
          nodeType: type,
          snr: 1,
          snrIn: 1,
          rssi: -70,
          scanFilter: filter,
          receivedAt: Date()
        )
      }
      for invalid in [sensor(size: 8), sensor(size: 31), sensor(size: 33), sensor(0x7F), sensor(filter: .repeaters)] {
        #expect(!model.canAdd(invalid))
        model.addNode(invalid)
      }
      #expect(await box.transport.sentCount(for: .updateContact) == 0)
      let valid = sensor()
      model.addNode(valid)
      model.addNode(valid)
      try await waitUntil(timeout: .seconds(2), "sensor should be added once") {
        model.addedPublicKeys.contains(valid.publicKey)
      }
      #expect(await box.transport.sentCount(for: .updateContact) == 1)
      let saved = try #require(
        try await store.fetchContacts(radioID: radioID).first { $0.publicKey == valid.publicKey }
      )
      #expect(saved.nodeType == .sensor)
      #expect(saved.type == .sensor)
    }
  }

  @Test
  func `response before host acceptance is buffered and late response is ignored`() async throws {
    try await withConnectedModel { model, box in
      await box.transport.holdReplies(for: .sendControlData)
      model.scan()
      try await waitUntil(timeout: .seconds(2), "host send should start") {
        await box.transport.heldReplyCount(for: .sendControlData) == 1
      }
      let firstKey = Data(repeating: 0xAA, count: 32)
      await box.injectDiscover(tag: box.discoverTag, publicKey: firstKey)
      #expect(model.results.isEmpty)
      await box.transport.releaseReplies(for: .sendControlData)
      try await waitUntil(timeout: .seconds(2), "early response should be published") { model.results.count == 1 }
      let lateKey = Data(repeating: 0xBB, count: 32)
      let services = try #require(box.services)
      let probeStream = await services.discoverResponses()
      let lateObserved = Task {
        for await response in probeStream where response.publicKey == lateKey {
          return true
        }
        return false
      }
      defer { lateObserved.cancel() }
      box.now = box.now.addingTimeInterval(20)
      model.expireScanIfDeadlinePassed()
      try await waitUntil(timeout: .seconds(1), "scan should stop after deadline expiry") {
        !model.isScanning
      }
      await box.injectDiscover(tag: box.discoverTag, publicKey: lateKey)
      #expect(await lateObserved.value)
      #expect(model.results.map(\.publicKey) == [firstKey])
      #expect(!model.isScanning)
    }
  }

  @Test
  func `early response followed by host failure never publishes`() async throws {
    try await withConnectedModel { model, box in
      await box.transport.holdReplies(for: .sendControlData)
      await box.transport.rejectNext(.sendControlData, count: 1, code: ErrorCode.illegalArgument.rawValue)
      model.scan()
      try await waitUntil(timeout: .seconds(2), "host send should start") {
        await box.transport.heldReplyCount(for: .sendControlData) == 1
      }
      await box.injectDiscover(tag: box.discoverTag, publicKey: Data(repeating: 0xAA, count: 32))
      await box.transport.releaseReplies(for: .sendControlData)
      try await waitUntil(timeout: .seconds(2), "scan should fail") { !model.isScanning }
      #expect(model.results.isEmpty)
      #expect(model.errorMessage != nil)
    }
  }

  @Test
  func `external CancellationError during discover clears isScanning`() async throws {
    try await withConnectedModel { model, box in
      await box.transport.holdReplies(for: .sendControlData)
      model.scan()
      try await waitUntil(timeout: .seconds(2), "host send should start") {
        await box.transport.heldReplyCount(for: .sendControlData) == 1
      }
      #expect(model.isScanning)
      await box.transport.discardHeldReplies(for: .sendControlData)
      await box.disconnect()
      try await waitUntil(timeout: .seconds(2), "scan should finish when transport disconnects") {
        !model.isScanning
      }
    }
  }

  @Test
  func `nil services during sendDiscover finishes scan with notConnected error`() async throws {
    try await withConnectedModel { _, box in
      let model = NodeDiscoveryViewModel(clock: box.clock, now: { box.now }, makeTag: { box.discoverTag })
      var remainingServiceReads = 2
      model.configure(dependencies: NodeDiscoveryViewModel.Dependencies(
        services: {
          guard remainingServiceReads > 0 else { return nil }
          remainingServiceReads -= 1
          return box.services
        },
        dataStore: { box.store },
        radioID: { box.radioID },
        contactService: { box.contactService },
        maxContacts: { nil }
      ))

      model.scan()
      try await waitUntil(timeout: .seconds(2), "scan should fail with notConnected when services become nil") {
        !model.isScanning
      }
      #expect(model.errorMessage == MeshCoreError.notConnected.userFacingMessage)
    }
  }

  private func withConnectedModel(
    _ body: (NodeDiscoveryViewModel, ConnectedBox) async throws -> Void
  ) async throws {
    let box = try await ConnectedBox()
    let viewModel = NodeDiscoveryViewModel(
      clock: box.clock,
      now: { box.now },
      makeTag: { box.discoverTag }
    )
    viewModel.configure(dependencies: NodeDiscoveryViewModel.Dependencies(
      services: { box.services },
      dataStore: { box.store },
      radioID: { box.radioID },
      contactService: { box.contactService },
      maxContacts: { nil }
    ))
    do {
      try await body(viewModel, box)
      viewModel.stopScan()
      await box.close()
    } catch {
      viewModel.stopScan()
      await box.close()
      throw error
    }
  }

  private func result(publicKey: Data) -> NodeDiscoveryResult {
    NodeDiscoveryResult(
      name: "Repeater",
      publicKey: publicKey,
      nodeType: ContactType.repeater.rawValue,
      snr: 6,
      snrIn: 4,
      rssi: -70,
      scanFilter: .repeaters,
      receivedAt: Date()
    )
  }

  @Test
  func `repeater scan prompt includes hidden repeater guidance`() {
    let repeater = NodeDiscoveryFilter.repeaters.scanPromptDescription
    let repeaterPrompt = L10n.Tools.Tools.NodeDiscovery.scanPromptDescription(
      NodeDiscoveryFilter.repeaters.localizedTitle
    )
    #expect(repeater.hasPrefix(repeaterPrompt))
    #expect(repeater.contains(L10n.Tools.Tools.NodeDiscovery.hiddenRepeatersNote))

    let sensors = NodeDiscoveryFilter.sensors.scanPromptDescription
    #expect(sensors == L10n.Tools.Tools.NodeDiscovery.scanPromptDescription(
      L10n.Tools.Tools.NodeDiscovery.sensors
    ))
  }

  @Test
  func `hiding during load, send, and listen still appends the response`() async throws {
    try await withConnectedModel { viewModel, box in
      await box.transport.holdReplies(for: .sendControlData)
      let key = Data(repeating: 0xAB, count: 32)

      viewModel.scan()
      try await waitUntil(timeout: .seconds(2), "send should start") {
        await box.transport.heldReplyCount(for: .sendControlData) == 1
      }
      await box.transport.releaseReplies(for: .sendControlData)

      try await waitUntil(timeout: .seconds(2), "listen should start") { viewModel.scanDeadline != nil }
      await box.injectDiscover(tag: box.discoverTag, publicKey: key)

      try await waitUntil(timeout: .seconds(2), "hidden scan should append") {
        viewModel.results.contains { $0.publicKey == key }
      }
      #expect(viewModel.isScanning)
    }
  }

  @Test
  func `filter change, stop, and a replacement scan ignore the old response`() async throws {
    try await withConnectedModel { viewModel, box in
      let key = Data(repeating: 0x11, count: 32)
      viewModel.scan()
      try await waitUntil(timeout: .seconds(2), "listen should start") { viewModel.scanDeadline != nil }

      viewModel.filter = .sensors
      viewModel.stopScan()
      await box.injectDiscover(tag: box.discoverTag, publicKey: key)
      try await Task.sleep(for: .milliseconds(40))
      #expect(viewModel.results.isEmpty)

      box.discoverTag = 9
      viewModel.filter = .repeaters
      viewModel.scan()
      try await waitUntil(timeout: .seconds(2), "replacement should listen") { viewModel.scanDeadline != nil }
      await box.injectDiscover(tag: 4, publicKey: key)
      try await Task.sleep(for: .milliseconds(40))
      #expect(viewModel.results.isEmpty)
      await box.injectDiscover(tag: 9, publicKey: key)
      try await waitUntil(timeout: .seconds(2), "replacement tag should append") {
        viewModel.results.contains { $0.publicKey == key }
      }
    }
  }

  @Test
  func `an old timeout does not cancel the replacement scan`() async throws {
    try await withConnectedModel { viewModel, box in
      viewModel.scan()
      try await waitUntil(timeout: .seconds(2), "first scan should arm timeout") {
        box.clock.sleeperCount == 1
      }

      await box.clock.advance(by: .seconds(10))
      box.now = box.now.addingTimeInterval(10)
      viewModel.scan()
      try await waitUntil(timeout: .seconds(2), "replacement scan should arm timeout") {
        viewModel.scanDeadline != nil && box.clock.sleeperCount == 1
      }

      await box.clock.advance(by: .seconds(6))
      box.now = box.now.addingTimeInterval(6)
      await Task.yield()
      #expect(viewModel.isScanning)

      await box.clock.advance(by: .seconds(10))
      box.now = box.now.addingTimeInterval(10)
      try await waitUntil(timeout: .seconds(2), "replacement scan should finish after its full window") {
        !viewModel.isScanning
      }
    }
  }

  @Test
  func `reset clears results and a late add does not publish`() async throws {
    try await withConnectedModel { viewModel, box in
      await box.transport.holdReplies(for: .updateContact)
      await box.transport.rejectNext(.updateContact, count: 1, code: ErrorCode.illegalArgument.rawValue)
      let key = Data(repeating: 0x22, count: 32)
      viewModel.results = [
        NodeDiscoveryResult(
          name: "Old",
          publicKey: key,
          nodeType: ContactType.repeater.rawValue,
          snr: 1,
          snrIn: 1,
          rssi: -90,
          scanFilter: .repeaters,
          receivedAt: Date()
        )
      ]
      viewModel.addNode(result(publicKey: key))
      try await waitUntil(timeout: .seconds(2), "add should start") {
        await box.transport.heldReplyCount(for: .updateContact) == 1
      }

      viewModel.reset()
      await box.transport.releaseReplies(for: .updateContact)
      try await Task.sleep(for: .milliseconds(40))

      #expect(viewModel.results.isEmpty)
      #expect(viewModel.addedPublicKeys.isEmpty)
      #expect(viewModel.errorMessage == nil)
    }
  }

  @Test
  func `a scan snapshot keeps a current add and a second add stays current`() async throws {
    try await withConnectedModel { viewModel, box in
      let radioID = try #require(box.radioID)
      let store = try #require(box.store)
      await box.transport.holdReplies(for: .updateContact)
      let keyA = Data(repeating: 0x31, count: 32)
      let keyB = Data(repeating: 0x32, count: 32)
      viewModel.addNode(result(publicKey: keyA))
      try await waitUntil(timeout: .seconds(2), "first add should start") {
        await box.transport.heldReplyCount(for: .updateContact) == 1
      }

      viewModel.scan()
      try await waitUntil(timeout: .seconds(2), "scan snapshot should preserve in-flight first add") {
        viewModel.addedPublicKeys.contains(keyA)
      }

      viewModel.addNode(result(publicKey: keyB))
      viewModel.scan()
      try await waitUntil(timeout: .seconds(2), "replacement scan snapshot should preserve both in-flight adds") {
        viewModel.addedPublicKeys.contains(keyA) && viewModel.addedPublicKeys.contains(keyB)
      }

      await box.transport.releaseReplies(for: .updateContact)
      try await waitUntil(timeout: .seconds(2), "both adds should finish and persist") {
        let contacts = await (try? store.fetchContacts(radioID: radioID)) ?? []
        return viewModel.addingPublicKey == nil
          && contacts.contains { $0.publicKey == keyA }
          && contacts.contains { $0.publicKey == keyB }
      }
      #expect(viewModel.addedPublicKeys.contains(keyA))
      #expect(viewModel.addedPublicKeys.contains(keyB))
    }
  }

  @Test
  func `a passed deadline finishes on foreground return and a future one does not`() async throws {
    try await withConnectedModel { viewModel, box in
      let key = Data(repeating: 0x44, count: 32)
      viewModel.scan()
      try await waitUntil(timeout: .seconds(2), "listen should start") { viewModel.scanDeadline != nil }
      await box.injectDiscover(tag: box.discoverTag, publicKey: key)
      try await waitUntil(timeout: .seconds(2), "response should stay") {
        viewModel.results.contains { $0.publicKey == key }
      }

      viewModel.expireScanIfDeadlinePassed()
      #expect(viewModel.isScanning)

      box.now = box.now.addingTimeInterval(20)
      viewModel.expireScanIfDeadlinePassed()
      #expect(viewModel.isScanning == false)
      #expect(viewModel.results.contains { $0.publicKey == key })
    }
  }

  @Test
  func `stream end aborts the scan and surfaces disconnected state`() async throws {
    try await withConnectedModel { viewModel, box in
      viewModel.scan()
      try await waitUntil(timeout: .seconds(2), "listen should start") { viewModel.scanDeadline != nil }

      await box.disconnect()
      try await waitUntil(timeout: .seconds(2), "stream end should abort scan") {
        !viewModel.isScanning
      }
      #expect(viewModel.errorMessage == MeshCoreError.notConnected.userFacingMessage)
    }
  }

  @Test
  func `reconnect after disconnect does not resume an aborted scan until user scans again`() async throws {
    try await withConnectedModel { viewModel, box in
      let key = Data(repeating: 0x55, count: 32)
      viewModel.scan()
      try await waitUntil(timeout: .seconds(2), "first listen should start") { viewModel.scanDeadline != nil }

      await box.disconnect()
      try await waitUntil(timeout: .seconds(2), "scan should abort on disconnect") {
        !viewModel.isScanning
      }
      #expect(viewModel.errorMessage == MeshCoreError.notConnected.userFacingMessage)

      try await box.reconnect()
      let services = try #require(box.services)
      let probeStream = await services.discoverResponses()
      let observed = Task {
        for await response in probeStream where response.publicKey == key {
          return true
        }
        return false
      }
      defer { observed.cancel() }
      await box.injectDiscover(tag: box.discoverTag, publicKey: key)
      #expect(await observed.value)
      #expect(viewModel.results.isEmpty)
      #expect(!viewModel.isScanning)

      viewModel.scan()
      try await waitUntil(timeout: .seconds(2), "fresh scan after reconnect should listen") {
        viewModel.scanDeadline != nil
      }
      await box.injectDiscover(tag: box.discoverTag, publicKey: key)
      try await waitUntil(timeout: .seconds(2), "fresh scan should append") {
        viewModel.results.contains { $0.publicKey == key }
      }
      #expect(viewModel.errorMessage == nil)
    }
  }

  @Test
  func `a non-discover burst does not wake the listener and a discover response is appended`() async throws {
    try await withConnectedModel { viewModel, box in
      viewModel.scan()
      try await waitUntil(timeout: .seconds(2), "listen should start") { viewModel.scanDeadline != nil }
      let key = Data(repeating: 0x66, count: 32)

      for _ in 0..<120 {
        await box.transport.inject(Data([ResponseCode.noMoreMessages.rawValue]))
      }
      await box.injectDiscover(tag: box.discoverTag, publicKey: key)
      try await waitUntil(timeout: .seconds(2), "discover response should append") {
        viewModel.results.contains { $0.publicKey == key }
      }
      #expect(viewModel.results.count == 1)
    }
  }

  @Test
  func `addNode persists to the active radio partition and refuses a stale radioID`() async throws {
    try await withConnectedModel { viewModel, box in
      let activeRadio = try #require(box.radioID)
      let store = try #require(box.store)
      let contactKey = Data(repeating: 0xAB, count: 32)

      viewModel.addNode(result(publicKey: contactKey))
      try await waitUntil(timeout: .seconds(2), "add should publish") {
        viewModel.addedPublicKeys.contains(contactKey)
      }
      let stored = try await store.fetchContacts(radioID: activeRadio)
      #expect(stored.contains { $0.publicKey == contactKey })

      let otherRadio = UUID()
      let otherKey = Data(repeating: 0xCD, count: 32)
      box.radioIDOverride = otherRadio
      let capturedContactService = try #require(box.contactService)
      let frame = ContactFrame(
        publicKey: otherKey,
        nodeType: .repeater,
        flags: 0,
        outPathLength: ProtocolLimits.floodPathSentinel,
        outPath: Data(),
        name: "Stale",
        lastAdvertTimestamp: 0,
        latitude: 0,
        longitude: 0,
        lastModified: 0
      )
      do {
        try await capturedContactService.addOrUpdateContact(radioID: activeRadio, contact: frame) {
          box.radioID
        }
        Issue.record("expected ContactServiceError.notConnected")
      } catch ContactServiceError.notConnected {}
      #expect(try await !store.fetchContacts(radioID: activeRadio).contains { $0.publicKey == otherKey })
      #expect(try await store.fetchContacts(radioID: otherRadio).isEmpty)

      let vmOtherKey = Data(repeating: 0xCE, count: 32)
      await box.transport.holdReplies(for: .updateContact)
      box.radioIDOverride = nil
      viewModel.addNode(result(publicKey: vmOtherKey))
      try await waitUntil(timeout: .seconds(2), "addNode should submit updateContact before partition switch") {
        await box.transport.heldReplyCount(for: .updateContact) == 1
      }
      box.radioIDOverride = otherRadio
      await box.transport.releaseReplies(for: .updateContact)
      try await waitUntil(timeout: .seconds(2), "addNode across partition switch should settle") {
        viewModel.addingPublicKey != vmOtherKey
      }
      #expect(try await !store.fetchContacts(radioID: otherRadio).contains { $0.publicKey == vmOtherKey })
    }
  }
}

@MainActor
private final class ConnectedBox {
  let container: TestRustContainer
  let manager: ConnectionManager
  let transport: TestRadioTransport
  let clock = TestClock()
  let deviceID = UUID()
  let defaults: UserDefaults
  let suiteName: String
  var discoverTag: UInt32 = 4
  var now = Date(timeIntervalSince1970: 1_700_000_000)
  var radioIDOverride: UUID?

  var services: ServiceContainer? { manager.services }
  var store: PersistenceStore? { manager.persistenceStore }
  var radioID: UUID? { radioIDOverride ?? manager.connectedDevice?.radioID }
  var contactService: ContactService? { manager.services?.contactService }

  init() async throws {
    suiteName = "test.nodediscovery.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suiteName))
    defaults.removePersistentDomain(forName: suiteName)
    self.defaults = defaults
    container = try TestRustContainer()
    transport = TestRadioTransport()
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
      _ = try await manager.connect(to: deviceID)
    } catch {
      await transport.releaseAllGates()
      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
      defaults.removePersistentDomain(forName: suiteName)
      throw error
    }
  }

  func disconnect() async {
    _ = await manager.disconnect(reason: .userInitiated)
  }

  func reconnect() async throws {
    _ = try await manager.connect(to: deviceID)
  }

  func injectDiscover(tag: UInt32, publicKey: Data) async {
    var frame = Data([
      ResponseCode.controlData.rawValue,
      24,
      UInt8(bitPattern: Int8(-70)),
      0,
      0x90 | ContactType.repeater.rawValue,
      16,
    ])
    frame.append(contentsOf: withUnsafeBytes(of: tag.littleEndian) { Array($0) })
    frame.append(publicKey)
    await transport.inject(frame)
  }

  func close() async {
    await transport.releaseAllGates()
    _ = await manager.disconnect(reason: .userInitiated)
    container.shutdown()
    defaults.removePersistentDomain(forName: suiteName)
  }
}
