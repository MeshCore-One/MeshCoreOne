import Foundation
@testable import MC1
@testable import MC1Services
import os
import Testing

@Suite("AppState power off")
@MainActor
struct AppStatePowerOffTests {
  @Test
  func `a reply leaves the radio connected`() async throws {
    let harness = try await makeHarness()
    defer { harness.cleanup() }
    await harness.radio.setCLIResponse(PacketBuilder.powerOffCommand, response: "")

    do {
      try await harness.appState.powerOffRadio()
      Issue.record("expected powerOffUnsupported")
    } catch let error as SettingsServiceError {
      guard case .powerOffUnsupported = error else {
        Issue.record("expected powerOffUnsupported, got \(error)")
        return
      }
    } catch {
      Issue.record("expected SettingsServiceError, got \(error)")
    }

    #expect(harness.appState.connectionManager.connectionIntent.wantsConnection)
    #expect(harness.appState.connectionState == .ready)
  }

  @Test
  func `silence disconnects as a user power off`() async throws {
    let clock = TestRustClock()
    let harness = try await makeHarness(clock: clock)
    defer { harness.cleanup() }

    try await advancingPowerOffWindow(clock) { try await harness.appState.powerOffRadio() }

    #expect(harness.appState.connectionManager.connectionIntent.isUserDisconnected)
    #expect(harness.appState.connectionState == .disconnected)
  }

  @Test
  func `a replacement connection survives a power off that was already waiting`() async throws {
    let harness = try await makeHarness()
    defer { harness.cleanup() }

    await harness.radio.holdSubmissions(for: .runCliCommand)
    let task = Task { try await harness.appState.powerOffRadio() }
    try await waitUntil("poweroff write should park") {
      await harness.radio.submissionIsHeld(for: .runCliCommand)
    }

    let replacementDevice = DeviceDTO.testFixture(firmwareVersion: 14)
    let replacementServices = ServiceContainer(
      host: harness.container.host,
      dataStore: harness.appState.connectionManager.persistenceStore,
      radioID: replacementDevice.radioID
    )
    harness.appState.connectionManager.setTestState(
      connectionState: .ready,
      services: replacementServices,
      connectedDevice: replacementDevice,
      connectionIntent: .wantsConnection()
    )
    await harness.radio.setSendError(MeshTransportError.notConnected, for: .runCliCommand)
    await harness.radio.releaseSubmissions(for: .runCliCommand)

    await #expect(throws: PowerOffSuperseded.self) { try await task.value }
    #expect(harness.appState.connectionManager.services === replacementServices)
    #expect(harness.appState.connectionManager.connectionIntent.wantsConnection)
    #expect(harness.appState.connectionState == .ready)
    #expect(harness.appState.connectionManager.connectedDevice?.id == replacementDevice.id)
  }

  @Test
  func `replacement during activity teardown leaves the new connection's session state`() async throws {
    let clock = TestRustClock()
    let harness = try await makeHarness(clock: clock)
    defer { harness.cleanup() }

    let probe = CleanupProbe()
    harness.appState.powerOffEndActivityOverride = {
      probe.endActivityStarted = true
      await probe.gate.wait()
    }
    let task = Task {
      do {
        try await harness.appState.powerOffRadio()
        probe.outcome = .success(())
      } catch {
        probe.outcome = .failure(error)
      }
    }

    try await waitUntil("power-off should reach activity teardown") {
      advancePowerOffClockIfParked(clock)
      return probe.endActivityStarted
    }
    let replacement = installReplacementConnection(on: harness.appState, host: harness.container.host)
    defer {
      replacement.eventTask.cancel()
      Task { await replacement.services.tearDown() }
    }
    await probe.gate.open()
    await task.value

    #expect(isPowerOffSuperseded(probe.outcome))
    #expect(replacement.eventTask.isCancelled == false)
    #expect(harness.appState.settingsEventsTask != nil)
    #expect(harness.appState.remoteAdminWorkspaces.repeater(for: replacement.node).settings === replacement.settings)
    #expect(harness.appState.connectionManager.services === replacement.services)
  }

  @Test
  func `a same-radio installation during teardown revokes cleanup before the guard`() async throws {
    let clock = TestRustClock()
    let harness = try await makeHarness(clock: clock)
    let teardownGate = Gate()
    defer {
      Task { await teardownGate.open() }
      harness.cleanup()
    }
    let device = try #require(harness.appState.connectedDevice)

    let probe = CleanupProbe()
    var teardownStarted = false
    harness.appState.connectionManager.testConnectionTeardownHandler = {
      teardownStarted = true
      await teardownGate.wait()
    }
    harness.appState.powerOffEndActivityOverride = {
      probe.endActivityStarted = true
      await probe.gate.wait()
    }
    let task = Task {
      do {
        try await harness.appState.powerOffRadio()
        probe.outcome = .success(())
      } catch {
        probe.outcome = .failure(error)
      }
    }

    try await waitUntil("owned disconnect should park") {
      advancePowerOffClockIfParked(clock)
      return teardownStarted
    }
    let services = ServiceContainer(
      host: harness.container.host,
      dataStore: harness.appState.connectionManager.persistenceStore,
      radioID: device.radioID
    )
    let eventTask = makeOpenEventTask()
    let node = makeRemoteSession(radioID: device.radioID)
    let settings = harness.appState.remoteAdminWorkspaces.repeater(for: node).settings
    harness.appState.settingsEventsTask = eventTask
    harness.appState.connectionManager.setTestState(
      connectionState: .ready,
      services: services,
      connectedDevice: device,
      connectionIntent: .wantsConnection()
    )
    defer {
      eventTask.cancel()
      Task { await services.tearDown() }
    }

    await teardownGate.open()
    try await waitUntil("cleanup should pass the guard or reach activity teardown") {
      probe.endActivityStarted || probe.outcome != nil
    }
    if probe.endActivityStarted, probe.outcome == nil {
      await probe.gate.open()
    }
    await task.value

    #expect(probe.endActivityStarted == false)
    #expect(isPowerOffSuperseded(probe.outcome))
    #expect(eventTask.isCancelled == false)
    #expect(harness.appState.settingsEventsTask != nil)
    #expect(harness.appState.remoteAdminWorkspaces.repeater(for: node).settings === settings)
  }

  @Test
  func `owned cleanup still clears session resources`() async throws {
    let clock = TestRustClock()
    let harness = try await makeHarness(clock: clock)
    defer { harness.cleanup() }

    let eventTask = makeOpenEventTask()
    defer { eventTask.cancel() }
    let node = makeRemoteSession()
    let settings = harness.appState.remoteAdminWorkspaces.repeater(for: node).settings
    harness.appState.settingsEventsTask = eventTask
    harness.appState.powerOffEndActivityOverride = {}

    try await advancingPowerOffWindow(clock) { try await harness.appState.powerOffRadio() }

    #expect(harness.appState.settingsEventsTask == nil)
    #expect(eventTask.isCancelled)
    #expect(harness.appState.remoteAdminWorkspaces.repeater(for: node).settings !== settings)
    #expect(harness.appState.connectionManager.connectionIntent.isUserDisconnected)
  }

  private struct Harness {
    let container: TestRustContainer
    let appState: AppState
    let radio: ConnectionTestRadioTransport
    let suite: String

    @MainActor
    func cleanup() {
      appState.shutdown()
      let manager = appState.connectionManager
      let radio = radio
      let container = container
      let suite = suite
      Task { @MainActor in
        await radio.releaseAllGates()
        _ = await manager.disconnect(reason: .userInitiated)
        container.shutdown()
        UserDefaults().removePersistentDomain(forName: suite)
      }
    }
  }

  private func makeHarness(clock: any RustBridgeClock = SystemRustBridgeClock()) async throws -> Harness {
    let suite = "test.poweroff.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    defaults.removePersistentDomain(forName: suite)
    let container = try PersistenceStore.createContainer(inMemory: true, clock: clock)
    let radio = ConnectionTestRadioTransport(firmwareVersion: 14)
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
    _ = try await manager.connect(to: UUID())
    return Harness(container: container, appState: appState, radio: radio, suite: suite)
  }
}

@MainActor
private final class CleanupProbe {
  var endActivityStarted = false
  var outcome: Result<Void, Error>?
  let gate = Gate()
}

private struct ReplacementConnection {
  let services: ServiceContainer
  let eventTask: Task<Void, Never>
  let node: RemoteNodeSessionDTO
  let settings: RepeaterSettingsViewModel
}

@MainActor
private func installReplacementConnection(
  on appState: AppState,
  host: RustRuntimeHost
) -> ReplacementConnection {
  let device = DeviceDTO.testFixture(firmwareVersion: 14)
  let services = ServiceContainer(
    host: host,
    dataStore: appState.connectionManager.persistenceStore,
    radioID: device.radioID
  )
  let eventTask = makeOpenEventTask()
  let node = makeRemoteSession(radioID: device.radioID)
  let settings = appState.remoteAdminWorkspaces.repeater(for: node).settings
  appState.settingsEventsTask = eventTask
  appState.connectionManager.setTestState(
    connectionState: .ready,
    services: services,
    connectedDevice: device,
    connectionIntent: .wantsConnection()
  )
  return ReplacementConnection(
    services: services,
    eventTask: eventTask,
    node: node,
    settings: settings
  )
}

private func makeRemoteSession(radioID: UUID = UUID()) -> RemoteNodeSessionDTO {
  RemoteNodeSessionDTO(
    radioID: radioID,
    publicKey: Data(repeating: 0xAB, count: 32),
    name: "Repeater",
    role: .repeater
  )
}

private func makeOpenEventTask() -> Task<Void, Never> {
  Task {
    while !Task.isCancelled {
      try? await Task.sleep(for: .seconds(60))
    }
  }
}

private func isPowerOffSuperseded(_ result: Result<Void, Error>?) -> Bool {
  guard case let .failure(error) = result else { return false }
  return error is PowerOffSuperseded
}

private actor Gate {
  private var waiter: CheckedContinuation<Void, Never>?
  private var isOpen = false

  func wait() async {
    if isOpen { return }
    await withCheckedContinuation { waiter = $0 }
  }

  func open() {
    isOpen = true
    waiter?.resume()
    waiter = nil
  }
}

private func advancePowerOffClockIfParked(_ clock: TestRustClock) {
  if clock.sleeperCount > 0 {
    clock.advance(milliseconds: 5000)
  }
}

@MainActor
private func advancingPowerOffWindow(
  _ clock: TestRustClock,
  _ work: @escaping @MainActor @Sendable () async throws -> Void
) async throws {
  let outcome = OSAllocatedUnfairLock<Result<Void, any Error>?>(initialState: nil)
  let task = Task { @MainActor in
    let result: Result<Void, any Error>
    do { result = try await .success(work()) } catch { result = .failure(error) }
    outcome.withLock { $0 = result }
  }
  try await waitUntil("power off should finish once its reply window elapses") {
    advancePowerOffClockIfParked(clock)
    return outcome.withLock { $0 != nil }
  }
  await task.value
  try outcome.withLock { $0 }?.get()
}
