#if canImport(UIKit)
  import AccessorySetupKit
#endif
import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Connection status lifecycle", .serialized)
@MainActor
struct ConnectionStatusLifecycleTests {
  @MainActor
  private final class Harness {
    let clock: TestClock
    let reconnectionClock: TestClock
    let transport: TestRadioTransport
    let manager: ConnectionManager
    let appState: AppState
    let deviceID = UUID()
    private let suiteName = "test.status-lifecycle.\(UUID().uuidString)"

    init() throws {
      clock = TestClock()
      reconnectionClock = TestClock()
      transport = TestRadioTransport(
        publicKey: Data(repeating: 0x31, count: ProtocolLimits.publicKeySize)
      )
      let defaults = try #require(UserDefaults(suiteName: suiteName))
      defaults.removePersistentDomain(forName: suiteName)
      let container = try PersistenceStore.createContainer(inMemory: true)
      #if canImport(UIKit)
        let picker = MockAccessorySetupKitService()
        picker.setPairedAccessories([ASAccessory(bluetoothIdentifier: deviceID, displayName: "Fixture")])
        manager = ConnectionManager(
          modelContainer: container,
          defaults: defaults,
          stateMachine: MockBLEStateMachine(),
          transport: transport,
          pairing: picker,
          reconnectionClock: reconnectionClock
        )
      #else
        manager = ConnectionManager(
          modelContainer: container,
          defaults: defaults,
          stateMachine: MockBLEStateMachine(),
          transport: transport,
          reconnectionClock: reconnectionClock
        )
      #endif
      appState = AppState(
        modelContainer: container,
        isPlaceholder: true,
        defaults: defaults,
        injectedConnectionManager: manager,
        injectedConnectionUI: ConnectionUIState(clock: clock)
      )
    }

    func close() async {
      await transport.releaseAllGates()
      await appState.disconnect(reason: .userInitiated)
      appState.shutdown()
      UserDefaults().removePersistentDomain(forName: suiteName)
    }
  }

  @Test
  func `catch-up label waits for sustained work and Ready waits for usability`() async throws {
    let env = try Harness()
    await env.transport.holdReplies(for: .getMessage)
    let connectTask = Task { try await env.manager.connect(to: env.deviceID) }
    do {
      try await waitUntil("message catch-up phase and timer should park") {
        env.appState.connectionUI.currentSyncPhase == .messages && env.clock.sleeperCount == 1
      }
      #expect(env.appState.statusPillState == .syncing)
      #expect(!env.appState.connectionUI.showReadyToast)

      env.clock.advance(by: .milliseconds(250))
      #expect(env.appState.statusPillState == .syncing)

      env.clock.advance(by: .milliseconds(250))
      try await waitUntil("sustained catch-up should reveal its label") {
        env.appState.connectionUI.showMessageSyncPill
      }
      #expect(env.appState.statusPillState == .syncingMessages)

      await env.transport.releaseReplies(for: .getMessage)
      _ = try await connectTask.value
      try await waitUntil("completed catch-up should clear phase and reach Ready") {
        env.appState.connectionUI.currentSyncPhase == nil && env.appState.connectionState == .ready
      }
      #expect(!env.appState.connectionUI.syncFailedPillVisible)
      #expect(env.appState.statusPillState == .ready)
    } catch {
      await env.transport.releaseAllGates()
      _ = await connectTask.result
      await env.close()
      throw error
    }
    await env.close()
  }

  @Test
  func `Ready clears catch-up without restarting on duplicate assignments and live messages stay quiet`() async throws {
    let env = try Harness()
    await env.transport.holdReplies(for: .getMessage)
    let connectTask = Task { try await env.manager.connect(to: env.deviceID) }
    do {
      try await waitUntil("message label timer should park") {
        env.appState.connectionUI.currentSyncPhase == .messages && env.clock.sleeperCount == 1
      }
      env.clock.advance(by: .milliseconds(500))
      try await waitUntil("message label should reveal") { env.appState.connectionUI.showMessageSyncPill }

      await env.transport.releaseReplies(for: .getMessage)
      _ = try await connectTask.value
      try await waitUntil("Ready should clear message catch-up and park its timer") {
        env.appState.connectionState == .ready
          && !env.appState.connectionUI.showMessageSyncPill
          && env.clock.sleeperCount == 1
      }
      #expect(env.appState.statusPillState == .ready)
      env.clock.advance(by: .seconds(1))
      await env.appState.wireServicesIfConnected()
      env.clock.advance(by: .seconds(1))
      try await waitUntil("Ready should expire without restarting") { !env.appState.connectionUI.showReadyToast }
      #expect(env.appState.statusPillState == .hidden)

      let services = try #require(env.manager.services)
      services.syncCoordinator.notifyConversationsChanged()
      #expect(env.appState.statusPillState == .hidden)
    } catch {
      await env.transport.releaseAllGates()
      _ = await connectTask.result
      await env.close()
      throw error
    }
    await env.close()
  }

  @Test
  func `Ready remains visible over overlapping activity then activity resumes its pill`() async throws {
    let env = try Harness()
    do {
      _ = try await env.manager.connect(to: env.deviceID)
      try await waitUntil("Ready timer should park") { env.clock.sleeperCount == 1 }
      env.appState.connectionUI.beginSyncActivity()
      env.appState.connectionUI.beginSyncActivity()
      #expect(env.appState.statusPillState == .ready)

      env.clock.advance(by: .seconds(2))
      try await waitUntil("Ready should expire") { !env.appState.connectionUI.showReadyToast }
      #expect(env.appState.statusPillState == .syncing)
      env.appState.connectionUI.endSyncActivity(succeeded: false, connectionState: env.appState.connectionState)
      #expect(env.appState.statusPillState == .syncing)
      env.appState.connectionUI.endSyncActivity(succeeded: true, connectionState: env.appState.connectionState)
      #expect(env.appState.connectionUI.syncActivityCount == 0)
      #expect(env.appState.statusPillState == .ready)
    } catch {
      await env.close()
      throw error
    }
    await env.close()
  }

  @Test
  func `failure wins over catch-up and unusable connections cannot display a stale Ready toast`() async throws {
    let env = try Harness()
    await env.transport.holdReplies(for: .getContacts)
    let connectTask = Task { try await env.manager.connect(to: env.deviceID) }
    do {
      try await waitUntil("sync activity should start") {
        env.appState.connectionUI.syncActivityCount >= 1
      }
      env.appState.connectionUI.showReadyToastBriefly()
      await env.transport.holdReplies(for: .getMessage)
      await env.transport.releaseReplies(for: .getContacts)
      try await waitUntil("Ready and message label timers should park") {
        env.appState.connectionUI.currentSyncPhase == .messages && env.clock.sleeperCount == 2
      }
      env.clock.advance(by: .milliseconds(500))
      try await waitUntil("message label should reveal") { env.appState.connectionUI.showMessageSyncPill }
      #expect(env.appState.statusPillState == .syncingMessages)
      try env.manager.onResyncFailed?(#require(env.manager.currentConnection))
      #expect(!env.appState.connectionUI.showMessageSyncPill)
      #expect(env.appState.statusPillState == .failed(message: L10n.Localizable.StatusPill.syncFailed))
      env.appState.connectionUI.hideSyncFailedPill()

      await env.transport.releaseReplies(for: .getMessage)
      _ = await connectTask.result
      try await waitUntil("initial connect sync activity should clear") {
        env.appState.connectionUI.syncActivityCount == 0
      }
      env.appState.connectionUI.hideReadyToast()
      await env.manager.wireTransportHandlers()
      await env.transport.simulateAutoReconnecting(deviceID: env.deviceID)
      try await waitUntil("auto-reconnecting should enter connecting") {
        env.manager.connectionState == .connecting && env.manager.activeBLERecovery != nil
      }
      #expect(env.appState.statusPillState == .reconnecting)
      await env.transport.setConnectError(BLEError.bluetoothUnavailable)
      let failTask = Task { try? await env.manager.connect(to: env.deviceID, forceReconnect: true) }
      try await waitUntilClockAdvances(env.reconnectionClock, "failed reconnect should settle disconnected while still wanting connection") {
        env.manager.connectionState == .disconnected && env.manager.connectionIntent.wantsConnection
      }
      _ = await failTask.value
      #expect(env.appState.statusPillState == .waitingToReconnect)
    } catch {
      await env.transport.releaseAllGates()
      _ = await connectTask.result
      await env.close()
      throw error
    }
    await env.transport.releaseAllGates()
    _ = await connectTask.result
    await env.close()
  }

  @Test
  func `replacement resets sync UI and fences callbacks from the previous coordinator`() async throws {
    let env = try Harness()
    await env.transport.holdReplies(for: .getContacts)
    let connectTask = Task { try await env.manager.connect(to: env.deviceID) }
    do {
      try await waitUntil("old sync activity should start") {
        env.appState.connectionUI.syncActivityCount >= 1
      }
      env.appState.connectionUI.showReadyToastBriefly()
      await env.transport.holdReplies(for: .getMessage)
      await env.transport.releaseReplies(for: .getContacts)
      try await waitUntil("old Ready and message label timers should park") {
        env.appState.connectionUI.currentSyncPhase == .messages && env.clock.sleeperCount == 2
      }

      let oldCoordinator = try #require(env.appState.syncCoordinator)
      await env.transport.releaseReplies(for: .getMessage)
      let replacement = try await env.manager.connect(to: env.deviceID, forceReconnect: true)
      guard case let .operational(snapshot) = replacement else {
        Issue.record("Expected replacement connect to become operational")
        return
      }
      _ = await connectTask.result
      #expect(env.appState.syncCoordinator === snapshot.services.syncCoordinator)
      #expect(env.appState.syncCoordinator !== oldCoordinator)
      #expect(env.appState.connectionUI.syncActivityCount == 0)
      #expect(env.appState.connectionUI.currentSyncPhase == nil)
      #expect(!env.appState.connectionUI.showMessageSyncPill)
      try await waitUntil("new Ready timer should replace the old one") { env.clock.sleeperCount == 1 }
      env.clock.advance(by: .seconds(1))
      await env.appState.wireServicesIfConnected()
      #expect(env.appState.statusPillState == .ready)
      env.clock.advance(by: .seconds(1))
      try await waitUntil("same coordinator wiring must not restart Ready") { !env.appState.connectionUI.showReadyToast }
    } catch {
      await env.transport.releaseAllGates()
      _ = await connectTask.result
      await env.close()
      throw error
    }
    await env.close()
  }

  @Test
  func `disconnect clears catch-up and ignores late phase callbacks`() async throws {
    let env = try Harness()
    await env.transport.holdReplies(for: .getMessage)
    let connectTask = Task { try await env.manager.connect(to: env.deviceID) }
    do {
      try await waitUntil("message label timer should park") {
        env.appState.connectionUI.currentSyncPhase == .messages && env.clock.sleeperCount == 1
      }
      await env.appState.disconnect()
      await env.transport.releaseReplies(for: .getMessage)
      _ = await connectTask.result
      #expect(env.appState.connectionUI.syncActivityCount == 0)
      #expect(env.appState.connectionUI.currentSyncPhase == nil)
      #expect(!env.appState.connectionUI.showReadyToast)
      try await waitUntil("disconnect should cancel its label timer") { env.clock.sleeperCount == 0 }
      env.clock.advance(by: .seconds(1))
      #expect(!env.appState.connectionUI.showMessageSyncPill)
      #expect(env.appState.statusPillState != .ready)
      #expect(env.appState.statusPillState != .syncingMessages)
    } catch {
      await env.transport.releaseAllGates()
      _ = await connectTask.result
      await env.close()
      throw error
    }
    await env.close()
  }
}
