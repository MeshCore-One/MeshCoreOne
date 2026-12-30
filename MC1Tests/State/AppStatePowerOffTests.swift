import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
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
    let originalServices = try #require(harness.appState.connectionManager.services)

    await harness.radio.holdSubmissions(for: .runCliCommand)
    let task = Task { try await harness.appState.powerOffRadio() }
    try await waitUntil("poweroff write should park") {
      await harness.radio.submissionIsHeld(for: .runCliCommand)
    }

    let replacementID = UUID()
    await harness.radio.setSendError(MeshTransportError.notConnected, for: .runCliCommand)
    await harness.radio.releaseSubmissions(for: .runCliCommand)
    _ = try await harness.appState.connectViaBluetooth(peripheralID: replacementID)

    await #expect(throws: CancellationError.self) { try await task.value }
    let replacementServices = try #require(harness.appState.connectionManager.services)
    #expect(replacementServices !== originalServices)
    #expect(harness.appState.connectionManager.connectionIntent.wantsConnection)
    #expect(harness.appState.connectionState == .ready)
    #expect(harness.appState.connectionManager.connectedDevice?.bluetoothPeripheralID == replacementID)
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

    try await advancingPowerOffWindow(clock) { try await harness.appState.powerOffRadio() }

    #expect(harness.appState.settingsEventsTask == nil)
    #expect(eventTask.isCancelled)
    #expect(harness.appState.remoteAdminWorkspaces.repeater(for: node).settings !== settings)
    #expect(harness.appState.connectionManager.connectionIntent.isUserDisconnected)
  }

  private struct Harness {
    let container: TestRustContainer
    let appState: AppState
    let radio: TestRadioTransport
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
    let radio = TestRadioTransport(firmwareVersion: 14)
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
    _ = try await manager.connect(to: UUID())
    return Harness(container: container, appState: appState, radio: radio, suite: suite)
  }
}

private func makeRemoteSession(radioID: UUID = UUID()) -> RemoteAdminTargetDTO {
  RemoteAdminTargetDTO(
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
