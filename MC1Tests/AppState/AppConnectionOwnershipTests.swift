import Foundation
@testable import MC1
@testable import MC1Services
import Testing

@Suite("App connection callback ownership")
@MainActor
struct AppConnectionOwnershipTests {
  @Test
  func `old sync events cannot mutate replacement presentation`() async throws {
    try await withHarness { harness in
      let old = try harness.install()
      await harness.appState.connectionUI.wireCallbacks(snapshot: old, connectionManager: harness.manager)
      harness.appState.wireSyncDataEvents(snapshot: old)
      let oldDataTask = try #require(harness.appState.syncDataEventsTask)
      let next = try harness.install(replacing: old.device)
      await harness.appState.connectionUI.wireCallbacks(snapshot: next, connectionManager: harness.manager)
      harness.appState.wireSyncDataEvents(snapshot: next)
      harness.appState.connectionUI.isNodeStorageFull = true
      let contactsVersion = harness.appState.contactsVersion

      old.services.syncCoordinator.notifyContactsChanged()
      await old.services.syncCoordinator.retire()
      await oldDataTask.value
      #expect(harness.appState.connectionUI.syncActivityCount == 0)
      #expect(harness.appState.contactsVersion == contactsVersion)
      #expect(harness.appState.connectionUI.isNodeStorageFull)

      next.services.syncCoordinator.notifyContactsChanged()
      try await waitUntil("replacement sync coordinator should publish contactsChanged") {
        harness.appState.contactsVersion == contactsVersion + 1
      }
    }
  }

  @Test
  func `retired settings event stream cannot mutate replacement device`() async throws {
    try await withHarness { harness in
      _ = try await harness.manager.connect(to: UUID())
      let old = try #require(harness.manager.currentConnection)
      await harness.appState.wireSettingsEventStream(snapshot: old)
      let oldSettingsTask = try #require(harness.appState.settingsEventsTask)
      await harness.bluetooth.holdReplies(for: .setName)
      let oldWrite = harness.run {
        _ = try? await old.services.settingsService.setNodeNameVerified("StaleOldName")
      }
      try await waitUntil("old setName command should be sent before replacement") {
        await harness.bluetooth.sentCount(for: .setName) > 0
      }

      let result = try await harness.manager.connectViaWiFi(host: "next.local", port: ConnectionMethod.defaultWiFiPort)
      guard case let .operational(next) = result else {
        Issue.record("expected replacement wifi connection")
        return
      }
      await harness.appState.wireSettingsEventStream(snapshot: next)
      await harness.bluetooth.releaseReplies(for: .setName)
      await oldWrite.value
      await oldSettingsTask.value
      #expect(harness.appState.connectionManager.connectedDevice?.nodeName != "StaleOldName")

      _ = try await next.services.settingsService.setNodeNameVerified("FreshNextName")
      try await waitUntil("replacement settings stream should apply node name update") {
        harness.appState.connectionManager.connectedDevice?.nodeName == "FreshNextName"
      }
    }
  }

  @Test
  func `a held battery result cannot publish through a replacement callback`() async throws {
    try await withHarness { harness in
      _ = try await harness.manager.connect(to: UUID())
      let old = try #require(harness.manager.currentConnection)
      await harness.bluetooth.holdReplies(for: .getBattery)
      let read = harness.run {
        await harness.appState.batteryMonitor.fetchDeviceBattery(services: old.services, device: old.device)
      }
      try await waitUntil("old battery read should be submitted") {
        await harness.bluetooth.sentCount(for: .getBattery) > 0
      }

      let result = try await harness.manager.connectViaWiFi(host: "next.local", port: ConnectionMethod.defaultWiFiPort)
      guard case let .operational(next) = result else {
        Issue.record("expected replacement wifi connection")
        return
      }
      let monitor = harness.appState.batteryMonitor
      monitor.deviceBattery = BatteryInfo(level: 4200)
      var publications = 0
      monitor.onBatteryChanged = { _ in publications += 1 }
      await harness.bluetooth.releaseReplies(for: .getBattery)
      await read.value
      #expect(monitor.deviceBattery?.level == 4200)
      #expect(publications == 0)

      await monitor.fetchDeviceBattery(services: next.services, device: next.device)
      #expect(monitor.deviceBattery?.level == 3700)
      #expect(publications == 1)
    }
  }

  @Test
  func `a replacement connects while retired app wiring is held`() async throws {
    try await withHarness { harness in
      let gate = harness.makeGate()
      var heldGeneration: UUID?
      var oldWiringResumed = false
      harness.appState.connectionWiringAfterCallbacks = { snapshot in
        guard heldGeneration == nil else { return }
        heldGeneration = snapshot.generation
        await gate.wait()
        oldWiringResumed = true
      }
      harness.run {
        do {
          _ = try await harness.manager.connect(to: UUID())
        } catch {
          Issue.record(error)
        }
      }
      try await waitUntil("the old app wiring should reach the held await") { heldGeneration != nil }
      let old = try #require(harness.manager.currentConnection)
      let versionBeforeReplacement = harness.appState.servicesVersion
      var replacement: ConnectionSnapshot?
      harness.run {
        do {
          let result = try await harness.appState.connectViaWiFi(host: "next.local", port: ConnectionMethod.defaultWiFiPort)
          if case let .operational(snapshot) = result { replacement = snapshot }
        } catch { Issue.record(error) }
      }
      try await waitUntil("replacement should become usable before old native wiring resumes") { replacement != nil }
      let next = try #require(replacement)
      #expect(!oldWiringResumed)
      #expect(harness.manager.isCurrent(next))
      #expect(!harness.manager.isCurrent(old))
      #expect(harness.appState.servicesVersion == versionBeforeReplacement + 1)

      gate.release()
      try await waitUntil("the retired app wiring should finish after its hold is released") { oldWiringResumed }
      #expect(harness.manager.isCurrent(next))
      #expect(harness.appState.servicesVersion == versionBeforeReplacement + 1)
      #expect(harness.appState.syncCoordinator === next.services.syncCoordinator)
    }
  }

  @Test
  func `cancelling a wiring waiter leaves another caller joined to the shared job`() async throws {
    try await withHarness { harness in
      let gate = harness.makeGate()
      var operationStarted = false
      var operationFinished = false
      var cancelledWaiterFinished = false
      var joinedWaiterFinished = false
      let job = AppConnectionWiringJob(id: UUID(), generation: UUID()) {
        operationStarted = true
        await gate.wait()
        operationFinished = true
      }
      let cancelled = harness.run {
        await job.wait()
        cancelledWaiterFinished = true
      }
      let joined = harness.run {
        await job.wait()
        joinedWaiterFinished = true
      }
      try await waitUntil("both callers should join the shared wiring operation") {
        operationStarted && job.waitingCallerCount == 2
      }
      cancelled.cancel()
      try await waitUntil("the cancelled waiter should be released") { cancelledWaiterFinished }
      #expect(!operationFinished)
      #expect(!joinedWaiterFinished)
      gate.release()
      await joined.value
      #expect(operationFinished)
      #expect(joinedWaiterFinished)
    }
  }

  @Test
  func `finishing an older presentation job cannot clear a newer busy state`() {
    let state = ConnectionUIState()
    let old = state.beginConnectionAction()
    let next = state.beginConnectionAction()
    #expect(!state.finishConnectionAction(old))
    #expect(state.isBusy)
    #expect(state.isCurrentConnectionAction(next))
    #expect(state.finishConnectionAction(next))
    #expect(!state.isBusy)
  }

  @Test
  func `the same radio can open a new failure episode`() {
    let state = ConnectionUIState()
    let deviceID = UUID()
    state.presentPairingFailure(.connectionFailed(deviceID: deviceID, underlying: BLEError.authenticationFailed))
    let first = state.pairingFailureEpisodeID
    state.presentPairingFailure(.connectionFailed(deviceID: deviceID, underlying: BLEError.authenticationFailed))
    #expect(state.failedPairingDeviceID == deviceID)
    #expect(state.pairingFailureEpisodeID != first)
  }

  @MainActor
  private final class Harness {
    let container: TestRustContainer
    let appState: AppState
    let suiteName: String
    let bluetooth: ConnectionTestRadioTransport
    let wifi: ConnectionTestRadioTransport
    var services: [ServiceContainer] = []
    var radios: [ConnectionTestRadioTransport] = []
    private var jobs: [Task<Void, Never>] = []
    private var gates: [Gate] = []
    var manager: ConnectionManager {
      appState.connectionManager
    }

    init() throws {
      suiteName = "test.app-connection-ownership.\(UUID())"
      let defaults = try #require(UserDefaults(suiteName: suiteName))
      container = try PersistenceStore.createContainer(inMemory: true)
      bluetooth = ConnectionTestRadioTransport(publicKey: Data(repeating: 0xA1, count: ProtocolLimits.publicKeySize))
      wifi = ConnectionTestRadioTransport(publicKey: Data(repeating: 0xB1, count: ProtocolLimits.publicKeySize))
      let pairing = MockAccessorySetupKitService()
      pairing.isSessionActive = false
      let wifiRef = wifi
      let manager = ConnectionManager(
        modelContainer: container, defaults: defaults, stateMachine: MockBLEStateMachine(), transport: bluetooth,
        pairing: AccessorySetupPairingService(accessorySetupKit: pairing, requiresActiveSession: false),
        makeWiFiTransport: { wifiRef }
      )
      radios = [bluetooth, wifi]
      appState = AppState(modelContainer: container, isPlaceholder: true, defaults: defaults, injectedConnectionManager: manager)
    }

    func install(replacing old: DeviceDTO? = nil) throws -> ConnectionSnapshot {
      let device = old ?? DeviceDTO.testFixture(
        radioID: UUID(), publicKey: Data(repeating: 0xA1, count: ProtocolLimits.publicKeySize), nodeName: "Fixture"
      )
      let serviceContainer = ServiceContainer(
        host: container.host,
        dataStore: manager.persistenceStore,
        radioID: device.radioID
      )
      services.append(serviceContainer)
      manager.setTestState(
        connectionState: .connected,
        services: serviceContainer,
        connectedDevice: device,
        currentTransportType: .bluetooth,
        connectionIntent: .wantsConnection()
      )
      return try #require(manager.currentConnection)
    }

    @discardableResult
    func run(_ work: @escaping @MainActor () async -> Void) -> Task<Void, Never> {
      let task = Task { await work() }
      jobs.append(task)
      return task
    }

    func makeGate() -> Gate {
      let gate = Gate()
      gates.append(gate)
      return gate
    }

    func cleanup() async {
      gates.forEach { $0.release() }
      for radio in radios {
        await radio.releaseAllGates()
      }
      jobs.forEach { $0.cancel() }
      for job in jobs {
        await job.value
      }
      _ = await manager.disconnect(reason: .userInitiated)
      let events = appState.settingsEventsTask
      let sync = appState.syncDataEventsTask
      appState.tearDownAppStateSessionState()
      await events?.value
      await sync?.value
      appState.shutdown()
      for serviceContainer in services {
        await serviceContainer.tearDown()
      }
      container.shutdown()
      UserDefaults().removePersistentDomain(forName: suiteName)
    }

    @MainActor
    final class Gate {
      private var continuation: CheckedContinuation<Void, Never>?
      private var released = false

      func wait() async {
        guard !released else { return }
        await withCheckedContinuation { continuation = $0 }
      }

      func release() {
        released = true
        continuation?.resume()
        continuation = nil
      }
    }
  }

  private func withHarness(_ body: @MainActor (Harness) async throws -> Void) async throws {
    let harness = try Harness()
    do {
      try await body(harness)
    } catch {
      await harness.cleanup()
      throw error
    }
    await harness.cleanup()
  }
}
