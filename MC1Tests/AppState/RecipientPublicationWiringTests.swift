import Foundation
@testable import MC1
@testable import MC1Services
import Testing

@Suite("Shortcut recipient wiring", .serialized, .timeLimit(.minutes(1)))
@MainActor
struct RecipientPublicationWiringTests {
  private let preferences = IsolatedUserDefaults()

  private var defaults: UserDefaults {
    preferences.defaults
  }

  @MainActor
  final class PublishCounter {
    var count = 0
  }

  private static let radioID = UUID(uuidString: "CCCCCCCC-CCCC-CCCC-CCCC-CCCCCCCCCCCC")!
  private static let deviceKey = Data(repeating: 0x11, count: ProtocolLimits.publicKeySize)
  private static let staleContactKey = Data(repeating: 0x22, count: ProtocolLimits.publicKeySize)
  private static let secret = Data(repeating: 0x5A, count: ProtocolLimits.channelSecretSize)
  private static let otherSecret = Data(repeating: 0x5B, count: ProtocolLimits.channelSecretSize)

  @Test func `wireServicesIfConnected does not publish`() async throws {
    let (container, appState) = try makeAppState()
    defer {
      appState.shutdown()
      container.shutdown()
    }
    let counter = installCounter(on: appState)
    let services = ServiceContainer(
      host: container.host,
      dataStore: appState.connectionManager.persistenceStore,
      radioID: Self.radioID
    )
    defer { Task { await services.tearDown() } }
    try await installDevice(store: services.dataStore, appState: appState)
    appState.connectionManager.setTestState(connectionState: .connected, services: services)

    await appState.wireServicesIfConnected()

    #expect(counter.count == 0)
    #expect(appState.servicesVersion == 1)
    #expect(appState.lastPublishedRecipientIDs == nil)
  }

  @Test func `one channel publishes once`() async throws {
    let run = try await prepareRadio()
    defer { run.finish() }
    try await saveChannel(store: run.store, index: 0, name: "Ops", secret: Self.secret)
    let callback = try syncCallback(for: run.appState)

    await callback(true)
    await callback(true)

    #expect(run.counter.count == 1)
    let published = try #require(run.appState.lastPublishedRecipientIDs)
    #expect(published == Set([channelID(secret: Self.secret)]))
  }

  @Test func `an empty read publishes once and records the empty set`() async throws {
    let run = try await prepareRadio()
    defer { run.finish() }
    let callback = try syncCallback(for: run.appState)

    await callback(true)
    await callback(true)

    #expect(run.counter.count == 1)
    #expect(run.appState.lastPublishedRecipientIDs == Set<String>())
  }

  @Test func `an ineligible sync cleans up and does not publish`() async throws {
    let run = try await prepareCleanup(channels: [
      (0, "Old", Self.secret),
      (1, "Copy", Self.secret)
    ])
    defer { run.finish() }
    let callback = try syncCallback(for: run.appState)

    await callback(false)
    let task = try #require(run.appState.staleNodeCleanupTask)
    try await waitForRemoveCommand(on: run.radio)
    #expect(run.counter.count == 0)

    await replyRemoveOK(on: run.radio)
    await task.value

    #expect(try await run.store.fetchContacts(radioID: run.radioID).isEmpty)
    #expect(run.counter.count == 0)
    #expect(run.appState.lastPublishedRecipientIDs == nil)
  }

  @Test func `an eligible sync publishes after cleanup removes the stale contact`() async throws {
    let run = try await prepareCleanup(channels: [(0, "Ops", Self.secret)])
    defer { run.finish() }
    let before = try await offeredIDs(store: run.store, radioID: run.radioID)
    let callback = try syncCallback(for: run.appState)

    await callback(true)
    let task = try #require(run.appState.staleNodeCleanupTask)
    try await waitForRemoveCommand(on: run.radio)
    #expect(run.counter.count == 0)

    await replyRemoveOK(on: run.radio)
    await task.value

    let after = try await offeredIDs(store: run.store, radioID: run.radioID)
    #expect(after != before)
    #expect(after == Set([channelID(radioID: run.radioID, secret: Self.secret)]))
    #expect(run.counter.count == 1)
    #expect(run.appState.lastPublishedRecipientIDs == after)
  }

  @Test func `a cancelled cleanup does not publish`() async throws {
    let run = try await prepareCleanup(channels: [(0, "Ops", Self.secret)])
    defer { run.finish() }
    let callback = try syncCallback(for: run.appState)

    await callback(true)
    let task = try #require(run.appState.staleNodeCleanupTask)
    try await waitForRemoveCommand(on: run.radio)
    task.cancel()
    await replyRemoveOK(on: run.radio)
    await task.value

    #expect(run.counter.count == 0)
    #expect(run.appState.lastPublishedRecipientIDs == nil)
  }

  @Test func `replaced services do not publish after cleanup`() async throws {
    let run = try await prepareCleanup(channels: [(0, "Ops", Self.secret)])
    defer { run.finish() }
    let callback = try syncCallback(for: run.appState)

    await callback(true)
    let task = try #require(run.appState.staleNodeCleanupTask)
    try await waitForRemoveCommand(on: run.radio)
    let replacement = attachIdleServices(appState: run.appState, host: run.container.host, store: run.store, radioID: run.radioID)
    defer { Task { await replacement.tearDown() } }
    #expect(run.counter.count == 0)

    await replyRemoveOK(on: run.radio)
    await task.value

    #expect(run.counter.count == 0)
    #expect(run.appState.lastPublishedRecipientIDs == nil)
  }

  @Test func `a second callback publishes once after the same cleanup`() async throws {
    let run = try await prepareCleanup(channels: [(0, "Ops", Self.secret)])
    defer { run.finish() }
    let callback = try syncCallback(for: run.appState)

    await callback(true)
    let task = try #require(run.appState.staleNodeCleanupTask)
    try await waitForRemoveCommand(on: run.radio)
    var joinedCleanup = false
    var secondCompleted = false
    run.appState.beforeShortcutRecipientCleanupAwaitForTesting = { joinedCleanup = true }
    let second = Task {
      await callback(true)
      secondCompleted = true
    }
    defer { second.cancel() }
    try await waitUntil("second sync callback should join the pending cleanup") { joinedCleanup }
    #expect(!secondCompleted)
    #expect(run.counter.count == 0)

    await replyRemoveOK(on: run.radio)
    await second.value
    await task.value

    #expect(run.counter.count == 1)
    #expect(run.appState.lastPublishedRecipientIDs == Set([channelID(radioID: run.radioID, secret: Self.secret)]))
  }

  @Test func `notifyDataRestored publishes only when the set changes`() async throws {
    let run = try await prepareRadio()
    defer { run.finish() }
    try await saveChannel(store: run.store, index: 0, name: "Ops", secret: Self.secret)
    let callback = try syncCallback(for: run.appState)
    await callback(true)
    #expect(run.counter.count == 1)
    let device = try #require(run.appState.connectedDevice)
    run.appState.connectionManager.persistConnection(
      deviceID: device.id, radioID: device.radioID, deviceName: device.nodeName
    )
    await run.appState.disconnect(reason: .userInitiated)

    await run.appState.notifyDataRestored().value
    #expect(run.counter.count == 1)

    try await saveChannel(store: run.store, index: 1, name: "Extra", secret: Self.otherSecret)
    await run.appState.notifyDataRestored().value

    #expect(run.counter.count == 2)
    #expect(run.appState.lastPublishedRecipientIDs == Set([
      channelID(secret: Self.secret),
      channelID(secret: Self.otherSecret)
    ]))
  }

  @Test func `a radio cleared after capturing the reread scope does not publish`() async throws {
    let run = try await prepareRadio()
    defer { run.finish() }
    try await saveChannel(store: run.store, index: 0, name: "Ops", secret: Self.secret)
    run.appState.beforeShortcutRecipientRereadForTesting = { [weak appState = run.appState] in
      appState?.connectionManager.setTestState(connectedDevice: .some(nil))
    }
    let callback = try syncCallback(for: run.appState)

    await callback(true)

    #expect(run.counter.count == 0)
    #expect(run.appState.lastPublishedRecipientIDs == nil)
  }

  @Test(arguments: [false, true])
  func `retired cleanup cannot publish after cancellation or services replacement`(replaceServices: Bool) async throws {
    let run = try await prepareCleanup(channels: [(0, "Ops", Self.secret)])
    defer { run.finish() }
    let replacement = ServiceContainer(
      host: run.container.host,
      dataStore: run.store,
      radioID: run.radioID
    )
    defer { Task { await replacement.tearDown() } }
    run.appState.beforeShortcutRecipientRereadForTesting = { [weak appState = run.appState] in
      guard let appState else { return }
      if replaceServices {
        appState.connectionManager.setTestState(services: replacement)
      } else {
        appState.cancelStaleNodeCleanup()
      }
    }
    let callback = try syncCallback(for: run.appState)
    await callback(true)
    let task = try #require(run.appState.staleNodeCleanupTask)
    try await waitForRemoveCommand(on: run.radio)
    await replyRemoveOK(on: run.radio)
    await task.value
    #expect(run.appState.currentRadioID == run.radioID)
    #expect(run.counter.count == 0)
    #expect(run.appState.lastPublishedRecipientIDs == nil)
  }
}

extension RecipientPublicationWiringTests {
  fileprivate struct RadioRun {
    let container: TestRustContainer
    let appState: AppState
    let store: PersistenceStore
    let counter: PublishCounter

    @MainActor
    func finish() {
      appState.shutdown()
      container.shutdown()
    }
  }

  fileprivate struct CleanupRun {
    let container: TestRustContainer
    let appState: AppState
    let store: PersistenceStore
    let radio: ConnectionTestRadioTransport
    let services: ServiceContainer
    let radioID: UUID
    let counter: PublishCounter

    @MainActor
    func finish() {
      appState.shutdown()
      let manager = appState.connectionManager
      let radio = radio
      let container = container
      Task { @MainActor in
        await radio.releaseAllGates()
        _ = await manager.disconnect(reason: .userInitiated)
        container.shutdown()
      }
    }
  }

  private func makeAppState() throws -> (TestRustContainer, AppState) {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let appState = AppState(modelContainer: container, isPlaceholder: true, defaults: defaults)
    return (container, appState)
  }

  private func installCounter(on appState: AppState) -> PublishCounter {
    let counter = PublishCounter()
    appState.updateShortcutParametersForTesting = { counter.count += 1 }
    return counter
  }

  private func prepareRadio() async throws -> RadioRun {
    defaults.set(0, forKey: AppStorageKey.autoDeleteStaleNodesDays.rawValue)
    let (container, appState) = try makeAppState()
    let store = appState.connectionManager.persistenceStore
    try await installDevice(store: store, appState: appState)
    _ = attachIdleServices(appState: appState, host: container.host, store: store, radioID: Self.radioID)
    let counter = installCounter(on: appState)
    return RadioRun(container: container, appState: appState, store: store, counter: counter)
  }

  private func prepareCleanup(
    channels: [(index: UInt8, name: String, secret: Data)]
  ) async throws -> CleanupRun {
    defaults.set(7, forKey: AppStorageKey.autoDeleteStaleNodesDays.rawValue)
    defaults.removeObject(forKey: AppStorageKey.lastStaleCleanupDate.rawValue)
    let container = try PersistenceStore.createContainer(inMemory: true)
    let radio = ConnectionTestRadioTransport(publicKey: Self.deviceKey, maxChannels: 4)
    let picker = MockAccessorySetupKitService()
    picker.isSessionActive = false
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      transport: radio,
      pairing: AccessorySetupPairingService(accessorySetupKit: picker, requiresActiveSession: false)
    )
    let appState = AppState(
      modelContainer: container,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: manager
    )
    let store = manager.persistenceStore
    _ = try await manager.connect(to: UUID())
    await appState.staleNodeCleanupTask?.value
    defaults.removeObject(forKey: AppStorageKey.lastStaleCleanupDate.rawValue)
    appState.lastPublishedRecipientIDs = nil
    let services = try #require(manager.services)
    let radioID = try #require(manager.connectedDevice?.radioID)
    try await store.saveContact(radioID: radioID, from: ContactFrame(
      publicKey: Self.staleContactKey,
      type: .chat,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      name: "Stale",
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0
    ))
    for channel in channels {
      try await saveChannel(store: store, radioID: radioID, index: channel.index, name: channel.name, secret: channel.secret)
    }
    await radio.holdReplies(for: .removeContact)
    let counter = installCounter(on: appState)
    return CleanupRun(
      container: container,
      appState: appState,
      store: store,
      radio: radio,
      services: services,
      radioID: radioID,
      counter: counter
    )
  }

  private func installDevice(store: PersistenceStore, appState: AppState) async throws {
    try await store.saveDevice(DeviceDTO.testFixture(
      radioID: Self.radioID,
      publicKey: Self.deviceKey,
      nodeName: "Radio"
    ))
    let device = try #require(try await store.fetchDevice(radioID: Self.radioID))
    appState.connectionManager.setTestState(connectionState: .ready, connectedDevice: device)
  }

  private func syncCallback(for appState: AppState) throws -> (Bool) async -> Void {
    let callback = try #require(appState.connectionManager.onDeviceSynced)
    let snapshot = try #require(appState.connectionManager.currentConnection)
    return { eligible in await callback(snapshot, eligible) }
  }

  private func saveChannel(
    store: PersistenceStore,
    radioID: UUID = radioID,
    index: UInt8,
    name: String,
    secret: Data
  ) async throws {
    try await store.saveChannel(ChannelDTO(
      id: UUID(),
      radioID: radioID,
      index: index,
      name: name,
      secret: secret,
      isEnabled: true,
      lastMessageDate: nil,
      unreadCount: 0
    ))
  }

  private func channelID(radioID: UUID = radioID, secret: Data) -> String {
    formatCompositeID(
      radioID: radioID,
      kind: .channel,
      keyHex: channelSecretDigestHex(radioID: radioID, secret: secret)
    )
  }

  private func offeredIDs(store: PersistenceStore, radioID: UUID = radioID) async throws -> Set<String> {
    let contacts = try await store.fetchContacts(radioID: radioID)
    let channels = try await store.fetchChannels(radioID: radioID)
    return offeredRecipientIDs(contacts: contacts, channels: channels)
  }

  private func attachIdleServices(
    appState: AppState,
    host: RustRuntimeHost,
    store: PersistenceStore,
    radioID: UUID
  ) -> ServiceContainer {
    let services = ServiceContainer(host: host, dataStore: store, radioID: radioID)
    appState.connectionManager.setTestState(connectionState: .ready, services: services)
    return services
  }

  private func waitForRemoveCommand(on radio: ConnectionTestRadioTransport) async throws {
    try await waitUntil(timeout: .seconds(5), "Remove contact command did not arrive") {
      await radio.sentCount(for: .removeContact) >= 1
    }
  }

  private func replyRemoveOK(on radio: ConnectionTestRadioTransport) async {
    await radio.discardHeldReplies(for: .removeContact)
    await radio.inject(Data([ResponseCode.ok.rawValue]))
  }
}
