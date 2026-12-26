import Foundation
@testable import MC1
@testable import MC1Services
import Testing

@MainActor
private final class AsyncGate<Value: Sendable> {
  private(set) var started = false
  private var continuation: CheckedContinuation<Value, Error>?

  func run(_ body: () async throws -> Value) async throws -> Value {
    started = true
    return try await body()
  }

  func wait() async throws -> Value {
    started = true
    return try await withCheckedThrowingContinuation { continuation = $0 }
  }

  func succeed(_ value: Value) {
    continuation?.resume(returning: value)
    continuation = nil
  }

  func fail(_ error: Error) {
    continuation?.resume(throwing: error)
    continuation = nil
  }
}

@Suite("Node Discovery lifetime")
@MainActor
struct NodeDiscoveryLifetimeTests {
  @Test
  func `reset before add task runs prevents dispatch`() async throws {
    let (model, box) = try makeDisconnectedViewModel()
    defer { box.closeSync() }
    var sends = 0
    model.addContactForTesting = { _ in sends += 1 }
    model.addNode(result(publicKey: Data(repeating: 0xA4, count: 32)))
    model.reset()
    await Task.yield()
    #expect(sends == 0)
    #expect(model.addedPublicKeys.isEmpty)
  }

  @Test
  func `sensor add requires full key and matching modeled type`() async throws {
    let (model, box) = try makeDisconnectedViewModel()
    defer { box.closeSync() }
    var frames: [ContactFrame] = []
    model.addContactForTesting = { frames.append($0) }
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
    #expect(frames.isEmpty)
    model.addNode(sensor())
    model.addNode(sensor())
    try await waitUntil(timeout: .seconds(1), "sensor should be added once") { frames.count == 1 }
    #expect(frames[0].typeRawValue == 4)
    #expect(frames[0].type == .sensor)
  }

  @Test
  func `response before host acceptance is buffered and late response is ignored`() async throws {
    try await withConnectedModel { model, box in
      let gate = AsyncGate<UInt32>()
      model.sendDiscoverForTesting = { _ in try await gate.wait() }
      model.scanDurationForTesting = 30
      model.scan()
      try await waitUntil(timeout: .seconds(1), "host send should start") { gate.started }
      let firstKey = Data(repeating: 0xAA, count: 32)
      await box.injectDiscover(tag: box.discoverTag, publicKey: firstKey)
      #expect(model.results.isEmpty)
      gate.succeed(box.discoverTag)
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
      model.setScanDeadlineForTesting(Date().addingTimeInterval(-1))
      model.expireScanIfDeadlinePassed()
      try await waitUntil(timeout: .seconds(1), "listener should stop after deadline expiry") {
        !model.isListeningForTesting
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
      let gate = AsyncGate<UInt32>()
      model.sendDiscoverForTesting = { _ in try await gate.wait() }
      model.scan()
      try await waitUntil(timeout: .seconds(1), "host send should start") { gate.started }
      await box.injectDiscover(tag: box.discoverTag, publicKey: Data(repeating: 0xAA, count: 32))
      gate.fail(MeshCoreError.timeout)
      try await waitUntil(timeout: .seconds(1), "scan should fail") { !model.isScanning }
      #expect(model.results.isEmpty)
      #expect(model.errorMessage != nil)
    }
  }

  @Test
  func `external CancellationError during discover clears isScanning`() async throws {
    try await withConnectedModel { model, _ in
      let gate = AsyncGate<UInt32>()
      model.sendDiscoverForTesting = { _ in try await gate.wait() }
      model.scan()
      try await waitUntil(timeout: .seconds(1), "host send should start") { gate.started }
      #expect(model.isScanning)
      gate.fail(CancellationError())
      try await waitUntil(timeout: .seconds(1), "scan should finish on external CancellationError") {
        !model.isScanning
      }
      #expect(model.errorMessage == nil)
    }
  }

  @Test
  func `nil services during sendDiscover finishes scan with notConnected error`() async throws {
    try await withConnectedModel { _, box in
      let model = NodeDiscoveryViewModel()
      var servicesAvailable = true
      model.configure(dependencies: NodeDiscoveryViewModel.Dependencies(
        services: { servicesAvailable ? box.services : nil },
        dataStore: { box.store },
        radioID: { box.radioID },
        contactService: { box.contactService },
        maxContacts: { nil }
      ))
      model.loadNamesForTesting = {
        servicesAvailable = false
      }

      model.scan()
      try await waitUntil(timeout: .seconds(1), "scan should fail with notConnected when services become nil") {
        !model.isScanning
      }
      #expect(model.errorMessage == MeshCoreError.notConnected.userFacingMessage)
    }
  }

  private func makeDisconnectedViewModel() throws -> (NodeDiscoveryViewModel, DisconnectedBox) {
    let box = try DisconnectedBox()
    let viewModel = NodeDiscoveryViewModel()
    viewModel.configure(dependencies: NodeDiscoveryViewModel.Dependencies(
      services: { box.services },
      dataStore: { box.store },
      radioID: { box.radioID },
      contactService: { box.contactService },
      maxContacts: { nil }
    ))
    viewModel.sendDiscoverForTesting = { _ in box.discoverTag }
    return (viewModel, box)
  }

  private func withConnectedModel(
    _ body: (NodeDiscoveryViewModel, ConnectedBox) async throws -> Void
  ) async throws {
    let box = try await ConnectedBox()
    let viewModel = NodeDiscoveryViewModel()
    viewModel.configure(dependencies: NodeDiscoveryViewModel.Dependencies(
      services: { box.services },
      dataStore: { box.store },
      radioID: { box.radioID },
      contactService: { box.contactService },
      maxContacts: { nil }
    ))
    viewModel.sendDiscoverForTesting = { _ in box.discoverTag }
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
      let names = Pause()
      let send = AsyncGate<UInt32>()
      viewModel.loadNamesForTesting = { await names.pause() }
      viewModel.sendDiscoverForTesting = { _ in try await send.wait() }
      viewModel.scanDurationForTesting = 30
      let key = Data(repeating: 0xAB, count: 32)

      viewModel.scan()
      try await waitUntil(timeout: .seconds(1), "name load should start") { names.started }
      viewModel.setWorkspaceVisible(false)
      names.resume()

      try await waitUntil(timeout: .seconds(1), "send should start") { send.started }
      viewModel.setWorkspaceVisible(false)
      send.succeed(box.discoverTag)

      try await waitUntil(timeout: .seconds(1), "listen should start") { viewModel.isListeningForTesting }
      viewModel.setWorkspaceVisible(false)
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
      viewModel.scanDurationForTesting = 30
      let key = Data(repeating: 0x11, count: 32)
      viewModel.scan()
      try await waitUntil(timeout: .seconds(1), "listen should start") { viewModel.isListeningForTesting }

      viewModel.filter = .sensors
      viewModel.stopScan()
      await box.injectDiscover(tag: box.discoverTag, publicKey: key)
      try await Task.sleep(for: .milliseconds(40))
      #expect(viewModel.results.isEmpty)

      box.discoverTag = 9
      viewModel.filter = .repeaters
      viewModel.scan()
      try await waitUntil(timeout: .seconds(1), "replacement should listen") { viewModel.isListeningForTesting }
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
    try await withConnectedModel { viewModel, _ in
      viewModel.scanDurationForTesting = 0.05
      viewModel.scan()
      try await waitUntil(timeout: .seconds(1), "first scan should listen") { viewModel.isListeningForTesting }

      viewModel.scanDurationForTesting = 30
      viewModel.scan()
      try await waitUntil(timeout: .seconds(1), "replacement should listen") { viewModel.isListeningForTesting }
      try await Task.sleep(for: .milliseconds(80))

      #expect(viewModel.isScanning)
    }
  }

  @Test
  func `reset clears results and a late add does not publish`() async throws {
    let (viewModel, box) = try makeDisconnectedViewModel()
    defer { box.closeSync() }
    let gate = AsyncGate<Void>()
    viewModel.addContactForTesting = { _ in _ = try await gate.wait() }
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
    try await waitUntil(timeout: .seconds(1), "add should start") { gate.started }

    viewModel.reset()
    gate.fail(MeshCoreError.timeout)
    try await Task.sleep(for: .milliseconds(40))

    #expect(viewModel.results.isEmpty)
    #expect(viewModel.addedPublicKeys.isEmpty)
    #expect(viewModel.errorMessage == nil)
  }

  @Test
  func `a scan snapshot keeps a current add and a second add stays current`() async throws {
    try await withConnectedModel { viewModel, _ in
      let first = AsyncGate<Void>()
      let second = AsyncGate<Void>()
      var adds = 0
      viewModel.addContactForTesting = { _ in
        adds += 1
        if adds == 1 {
          _ = try await first.wait()
        } else {
          _ = try await second.wait()
        }
      }
      let keyA = Data(repeating: 0x31, count: 32)
      let keyB = Data(repeating: 0x32, count: 32)
      viewModel.addNode(result(publicKey: keyA))
      try await waitUntil(timeout: .seconds(1), "first add should start") { first.started }

      viewModel.scanDurationForTesting = 30
      viewModel.scan()
      try await waitUntil(timeout: .seconds(1), "scan should pass the snapshot") {
        viewModel.isListeningForTesting
      }
      #expect(viewModel.addedPublicKeys.contains(keyA))

      viewModel.addNode(result(publicKey: keyB))
      try await waitUntil(timeout: .seconds(1), "second add should start") { second.started }
      viewModel.scan()
      try await waitUntil(timeout: .seconds(1), "replacement scan should listen") {
        viewModel.isListeningForTesting
      }
      second.succeed(())
      try await waitUntil(timeout: .seconds(1), "second add should publish") {
        viewModel.addedPublicKeys.contains(keyB)
      }
      #expect(viewModel.addedPublicKeys.contains(keyA))
    }
  }

  @Test
  func `a passed deadline finishes on foreground return and a future one does not`() async throws {
    try await withConnectedModel { viewModel, box in
      viewModel.scanDurationForTesting = 30
      let key = Data(repeating: 0x44, count: 32)
      viewModel.scan()
      try await waitUntil(timeout: .seconds(1), "listen should start") { viewModel.isListeningForTesting }
      await box.injectDiscover(tag: box.discoverTag, publicKey: key)
      try await waitUntil(timeout: .seconds(2), "response should stay") {
        viewModel.results.contains { $0.publicKey == key }
      }

      viewModel.expireScanIfDeadlinePassed()
      #expect(viewModel.isScanning)

      viewModel.setScanDeadlineForTesting(Date().addingTimeInterval(-1))
      viewModel.expireScanIfDeadlinePassed()
      #expect(viewModel.isScanning == false)
      #expect(viewModel.results.contains { $0.publicKey == key })
    }
  }

  @Test
  func `stream end does not finish the scan`() async throws {
    try await withConnectedModel { viewModel, box in
      viewModel.scanDurationForTesting = 30
      viewModel.scan()
      try await waitUntil(timeout: .seconds(1), "listen should start") { viewModel.isListeningForTesting }

      await box.disconnect()
      try await waitUntil(timeout: .seconds(2), "stream end should wait") {
        viewModel.isWaitingForSessionForTesting
      }
      #expect(viewModel.isScanning)
      #expect(viewModel.errorMessage == nil)
    }
  }

  @Test
  func `same-device ready reattaches and a loss reset does not`() async throws {
    try await withConnectedModel { viewModel, box in
      viewModel.scanDurationForTesting = 30
      let key = Data(repeating: 0x55, count: 32)
      viewModel.scan()
      try await waitUntil(timeout: .seconds(1), "first listen should start") { viewModel.isListeningForTesting }

      await box.disconnect()
      try await waitUntil(timeout: .seconds(2), "scan should wait for reconnect") {
        viewModel.isWaitingForSessionForTesting
      }
      try await box.reconnect()
      viewModel.reattachIfWaiting()
      try await waitUntil(timeout: .seconds(2), "replacement session should be listening") {
        viewModel.isListeningForTesting
      }
      await box.injectDiscover(tag: box.discoverTag, publicKey: key)
      try await waitUntil(timeout: .seconds(2), "reattached scan should append") {
        viewModel.results.contains { $0.publicKey == key }
      }

      viewModel.reset()
      await box.disconnect()
      try await box.reconnect()
      viewModel.reattachIfWaiting()
      await box.injectDiscover(tag: box.discoverTag, publicKey: key)
      try await Task.sleep(for: .milliseconds(40))
      #expect(viewModel.results.isEmpty)
      #expect(viewModel.isScanning == false)
      #expect(viewModel.errorMessage == nil)
    }
  }

  @Test
  func `a non-discover burst does not resume the scan and a discover response is appended`() async throws {
    try await withConnectedModel { viewModel, box in
      viewModel.scanDurationForTesting = 30
      viewModel.scan()
      try await waitUntil(timeout: .seconds(1), "listen should start") { viewModel.isListeningForTesting }

      await box.disconnect()
      try await waitUntil(timeout: .seconds(2), "scan should wait for reconnect") {
        viewModel.isWaitingForSessionForTesting
      }
      try await box.reconnect()
      viewModel.reattachIfWaiting()
      try await waitUntil(timeout: .seconds(2), "filtered listen should start") {
        viewModel.isListeningForTesting
      }
      let before = viewModel.listenLoopIterationsForTesting
      let key = Data(repeating: 0x66, count: 32)

      for _ in 0..<120 {
        await box.transport.inject(Data([ResponseCode.noMoreMessages.rawValue]))
      }
      await box.injectDiscover(tag: box.discoverTag, publicKey: key)
      try await waitUntil(timeout: .seconds(2), "discover response should append") {
        viewModel.results.contains { $0.publicKey == key }
      }
      #expect(viewModel.listenLoopIterationsForTesting == before + 1)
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
        type: .repeater,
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
private final class Pause {
  private(set) var started = false
  private var continuation: CheckedContinuation<Void, Never>?

  func pause() async {
    started = true
    await withCheckedContinuation { continuation = $0 }
  }

  func resume() {
    continuation?.resume()
    continuation = nil
  }
}

@MainActor
private final class DisconnectedBox {
  let container: TestRustContainer
  let store: PersistenceStore
  var services: ServiceContainer?
  var radioID: UUID?
  var contactService: ContactService?
  var discoverTag: UInt32 = 4

  init() throws {
    container = try TestRustContainer()
    store = PersistenceStore(modelContainer: container)
    radioID = UUID()
  }

  func closeSync() {
    container.shutdown()
  }
}

@MainActor
private final class ConnectedBox {
  let container: TestRustContainer
  let manager: ConnectionManager
  let transport: ConnectionTestRadioTransport
  let deviceID = UUID()
  let defaults: UserDefaults
  let suiteName: String
  var discoverTag: UInt32 = 4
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
    transport = ConnectionTestRadioTransport()
    let pairing = MockAccessorySetupKitService()
    pairing.isSessionActive = false
    manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      transport: transport,
      pairing: AccessorySetupPairingService(accessorySetupKit: pairing, requiresActiveSession: false)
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
