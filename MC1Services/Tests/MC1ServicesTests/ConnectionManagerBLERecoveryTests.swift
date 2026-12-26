@preconcurrency import CoreBluetooth
import Foundation
@testable import MC1Services
import Synchronization
import Testing

@Suite("ConnectionManager BLE Link-Drop, Recovery & Scanning", .timeLimit(.minutes(1)))
@MainActor
struct ConnectionManagerBLERecoveryTests {
  @MainActor
  private final class StubPairingService: DevicePairingService {
    var delegate: (any DevicePairingDelegate)?
    let hasSystemPairingRegistry: Bool
    let isSessionActive: Bool
    let connectable: Bool

    init(hasSystemPairingRegistry: Bool, isSessionActive: Bool = false, connectable: Bool = true) {
      self.hasSystemPairingRegistry = hasSystemPairingRegistry
      self.isSessionActive = isSessionActive
      self.connectable = connectable
    }

    var registeredDeviceCount: Int {
      0
    }

    var supportsSystemRename: Bool {
      false
    }

    func activate() async throws {}
    func discoverDevice() async throws -> UUID {
      throw CancellationError()
    }

    func isDeviceConnectable(_ id: UUID) -> Bool {
      connectable
    }

    func registeredDeviceInfos() -> [(id: UUID, name: String)] {
      []
    }

    func removeDevice(_ id: UUID) async throws {}
    func renameDevice(_ id: UUID) async throws {}
    func clearStaleRegistrations() async {}
  }

  struct RetryBudgetCase: CustomTestStringConvertible, Sendable {
    let hasSystemPairingRegistry: Bool
    let forceReconnect: Bool
    let expectsBoundedBudget: Bool

    var testDescription: String {
      "registry=\(hasSystemPairingRegistry) force=\(forceReconnect) -> bounded=\(expectsBoundedBudget)"
    }
  }

  @Test
  func `typed BLE link-drop outcomes during handshake map bondLost peerRemoved and transient connectionLost without clobbering`() async throws {
    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager
      await harness.bleTransport.armDropOnFirstSend(error: .authenticationFailed)

      do {
        _ = try await manager.connect(to: harness.peripheralID, forceReconnect: false)
        Issue.record("Expected bondLost handshake drop to fail")
      } catch let failure as ConnectionRequestFailure {
        #expect(manager.isCurrent(failure))
        if case BLEError.authenticationFailed = failure.underlying {} else {
          Issue.record("Expected BLEError.authenticationFailed for bondLost, got \(failure.underlying)")
        }
      }
      #expect(await harness.bleTransport.connectInvocations.count == 1)
      #expect(manager.connectionState == .disconnected)
    }

    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager
      let bridgeBox = Mutex<AppleRustEngineBridge?>(manager.engineBridge)
      harness.bleResponder.setCommandInterceptor { command, _ in
        if command == TestMeshLink.cmdDeviceQuery {
          bridgeBox.withLock { $0 }?.notifyExternalLinkDrop(reason: .peerRemoved)
          return []
        }
        return nil
      }

      var capturedFailure: ConnectionRequestFailure?
      let connectTask = Task { @MainActor in
        do {
          _ = try await manager.connect(to: harness.peripheralID, forceReconnect: true)
        } catch let failure as ConnectionRequestFailure {
          capturedFailure = failure
        }
      }
      try await waitUntilClockAdvances(harness.reconnectionClock, "peerRemoved handshake retries should finish") {
        capturedFailure != nil
      }
      try await connectTask.value

      let failure = try #require(capturedFailure)
      if case ConnectionError.deviceNotFound = failure.underlying {} else {
        Issue.record("Expected ConnectionError.deviceNotFound for peerRemoved, got \(failure.underlying)")
      }
      #expect(manager.connectionState == .disconnected)
    }

    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager
      await harness.bleTransport.armDropOnFirstSend(error: nil)

      var establishedResult: ConnectionResult?
      let connectTask = Task { @MainActor in
        establishedResult = try await manager.connect(to: harness.peripheralID, forceReconnect: false)
      }
      try await waitUntilClockAdvances(harness.reconnectionClock, "transient connectionLost should retry to ready") {
        establishedResult != nil
      }
      try await connectTask.value

      guard case .operational = establishedResult else {
        Issue.record("Expected transient connectionLost to recover on retry")
        return
      }
      #expect(await harness.bleTransport.connectInvocations.count == 2)
      #expect(manager.connectionState == .ready)
    }
  }

  @Test
  func `live bondLost latches authentication failure once per episode until reset or ready promotion`() async throws {
    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager
      var surfacedAuthIDs: [UUID] = []
      var lostReceipts: [ConnectionLossReceipt] = []
      manager.onAuthenticationFailure = { surfacedAuthIDs.append($0) }
      manager.onConnectionLost = { lostReceipts.append($0) }

      _ = try await harness.connectBLE()
      #expect(manager.connectionState == .ready)

      await harness.bleTransport.simulateDisconnection(deviceID: harness.peripheralID, error: .authenticationFailed)
      try await waitUntil("bondLost live drop should disconnect and surface auth failure") {
        manager.connectionState == .disconnected && surfacedAuthIDs.count == 1
      }
      #expect(surfacedAuthIDs == [harness.peripheralID])
      #expect(lostReceipts.count == 1)
      #expect(manager.isReconnectionWatchdogRunning)

      manager.stopReconnectionWatchdog()
      await harness.bleTransport.setConnectError(BLEError.authenticationFailed)
      manager.setCircuitBreakerOpenForTesting(since: Date().addingTimeInterval(-60))
      await manager.attemptOpportunisticReconnect(deviceID: harness.peripheralID, reason: "watchdog retry")
      #expect(surfacedAuthIDs == [harness.peripheralID])

      manager.clearSurfacedAuthenticationFailure()
      manager.setCircuitBreakerOpenForTesting(since: Date().addingTimeInterval(-60))
      await manager.attemptOpportunisticReconnect(deviceID: harness.peripheralID, reason: "foreground retry")
      #expect(surfacedAuthIDs == [harness.peripheralID, harness.peripheralID])

      await harness.bleTransport.setConnectError(nil)
      _ = try await harness.connectBLE()
      #expect(manager.connectionState == .ready)

      await harness.bleTransport.simulateDisconnection(deviceID: harness.peripheralID, error: .authenticationFailed)
      try await waitUntil("post-ready bondLost should open a new auth failure episode") {
        manager.connectionState == .disconnected && surfacedAuthIDs.count == 3
      }
      #expect(surfacedAuthIDs == [harness.peripheralID, harness.peripheralID, harness.peripheralID])

      _ = await manager.disconnect(reason: .userInitiated)
      #expect(manager.surfacedAuthFailureDeviceID == nil)
    }
  }

  @Test
  func `CoreBluetooth auto-reconnect preserves physical link rebuilds to ready expires presentation window and enforces preserve budget`() async throws {
    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager
      var autoReconnectReceipts: [ConnectionLossReceipt] = []
      var lostReceipts: [ConnectionLossReceipt] = []
      manager.onAutoReconnectStarted = { autoReconnectReceipts.append($0) }
      manager.onConnectionLost = { lostReceipts.append($0) }

      _ = try await harness.connectBLE()
      let firstGen = try #require(manager.currentConnection?.generation)
      #expect(await harness.bleTransport.disconnectInvocations == 0)

      await harness.stateMachine.setStubbedIsAutoReconnecting(true)
      await harness.bleTransport.simulateAutoReconnecting(
        deviceID: harness.peripheralID,
        errorInfo: "code=6 supervision timeout"
      )

      try await waitUntil("autoReconnecting should enter recovery and arm presentation timer") {
        manager.connectionState == .connecting
          && manager.reconnectionCoordinator.currentCycle != nil
          && harness.reconnectionClock.sleeperCount == 1
      }
      #expect(autoReconnectReceipts.count == 1)
      #expect(lostReceipts.isEmpty)
      #expect(manager.connectionActivity?.phase == .reconnecting)
      #expect(await harness.bleTransport.disconnectInvocations == 0)
      #expect((manager.lastDisconnectDiagnostic ?? "").localizedStandardContains("source=ble.autoReconnecting"))
      #expect((manager.lastDisconnectDiagnostic ?? "").localizedStandardContains("code=6"))

      await harness.stateMachine.setStubbedIsAutoReconnecting(false)
      await harness.stateMachine.setStubbedIsConnected(true)
      await harness.bleTransport.simulateReconnected(deviceID: harness.peripheralID)

      try await waitUntil("reconnected signal should rebuild session to ready") {
        manager.connectionState == .ready && manager.reconnectionCoordinator.currentCycle == nil
      }
      let rebuiltGen = try #require(manager.currentConnection?.generation)
      #expect(rebuiltGen != firstGen)
      #expect(lostReceipts.isEmpty)
      #expect(await harness.bleTransport.disconnectInvocations == 0)

      await harness.stateMachine.setStubbedIsAutoReconnecting(true)
      await harness.stateMachine.setStubbedIsConnected(false)
      await harness.bleTransport.simulateAutoReconnecting(deviceID: harness.peripheralID)
      try await waitUntil("second recovery cycle should park presentation timer") {
        harness.reconnectionClock.sleeperCount == 1
      }

      for window in 0..<4 {
        try await waitUntil("presentation timer window \(window) should sleep") {
          harness.reconnectionClock.sleeperCount == 1
        }
        harness.reconnectionClock.advance(by: .seconds(15))
        if window < 3 {
          try await waitUntil("autoReconnecting should re-arm next presentation window") {
            harness.reconnectionClock.sleeperCount == 1
          }
        }
      }
      try await waitUntil("expired presentation window should publish disconnected while preserving cycle") {
        manager.connectionState == .disconnected && lostReceipts.count == 1
      }
      #expect(manager.connectionActivity?.phase == .waitingToReconnect)
      #expect(manager.reconnectionCoordinator.currentCycle != nil)
      #expect(await harness.bleTransport.disconnectInvocations == 0)

      let request = try #require(manager.desiredRequest)
      for failureIndex in 1...ConnectionManager.maxRebuildFailuresPreservingLink {
        let cycle = manager.reconnectionCoordinator.begin(deviceID: harness.peripheralID, requestID: request.id)
        await manager.finishBLERecoveryFailure(cycle)
        #expect(manager.consecutiveRebuildFailures == failureIndex)
        #expect(await harness.bleTransport.disconnectInvocations == 0)
      }

      await harness.bleTransport.primePhysicalLink(deviceID: harness.peripheralID, generation: 9, recovering: true)
      let exhaustingCycle = manager.reconnectionCoordinator.begin(deviceID: harness.peripheralID, requestID: request.id)
      await manager.finishBLERecoveryFailure(exhaustingCycle)
      #expect((manager.lastDisconnectDiagnostic ?? "").localizedStandardContains("source=ble.preserveBudgetExhausted"))
      #expect(await harness.bleTransport.disconnectInvocations == 1)

      manager.recordConnectionSuccess()
      #expect(manager.consecutiveRebuildFailures == 0)
    }
  }

  @Test
  func `BLE restoration activation system-connected adoption and other-app rejection preserve peripheral ownership`() async throws {
    let unownedPairing = StubPairingService(hasSystemPairingRegistry: true, isSessionActive: false, connectable: false)
    try await ConnectionManagerTestHarness.withHarness(pairingService: unownedPairing) { harness in
      let manager = harness.manager
      await manager.activateForBluetoothRestoration()
      #expect(await harness.stateMachine.activateCallCount >= 1)

      let foreignDeviceID = UUID()
      await harness.stateMachine.setStubbedIsDeviceConnectedToSystem(true)
      do {
        _ = try await manager.connect(to: foreignDeviceID, forceReconnect: false)
        Issue.record("Expected foreign system-connected peripheral to throw deviceConnectedToOtherApp")
      } catch let failure as ConnectionRequestFailure {
        if case BLEError.deviceConnectedToOtherApp = failure.underlying {} else {
          Issue.record("Expected BLEError.deviceConnectedToOtherApp, got \(failure.underlying)")
        }
      }
      #expect((manager.lastDisconnectDiagnostic ?? "").localizedStandardContains("source=ble.otherAppConnected"))
      #expect(await harness.bleTransport.connectInvocations.isEmpty)

      manager.testLastConnectedDeviceID = harness.peripheralID
      await harness.stateMachine.setStubbedDidStartAdoptingSystemConnectedPeripheral(true)
      let adoptResult = try await manager.connect(to: harness.peripheralID, forceFullSync: true, forceReconnect: true)
      guard case .handoff = adoptResult else {
        Issue.record("Expected owned system-connected peripheral to enter adoption handoff")
        return
      }
      #expect(await harness.stateMachine.startAdoptingSystemConnectedPeripheralCalls == [harness.peripheralID])
      #expect(manager.connectionState == .connecting)
      #expect((manager.lastDisconnectDiagnostic ?? "").localizedStandardContains("source=ble.adoptSystemConnectedPeripheral"))
      _ = await manager.disconnect(reason: .userInitiated)
    }

    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager
      manager.testLastConnectedDeviceID = harness.peripheralID
      await harness.stateMachine.setStubbedIsDeviceConnectedToSystem(true)
      await harness.stateMachine.claimRestorationOnNextAdoption()
      await harness.bleTransport.primePhysicalLink(deviceID: harness.peripheralID, generation: 1, recovering: true)

      let handoffResult = try await manager.requestConnection(
        targets: [.bluetooth(harness.peripheralID)],
        origin: .launch,
        forceFullSync: false,
        forceReconnect: false
      )
      guard case .handoff = handoffResult else {
        Issue.record("Expected restoration claiming peripheral during adoption to hand off")
        return
      }
      #expect(manager.connectionState == .connecting)
      #expect(manager.reconnectionCoordinator.currentCycle?.deviceID == harness.peripheralID)
      #expect(await harness.bleTransport.connectInvocations.isEmpty)
      #expect(await harness.bleTransport.disconnectInvocations == 0)
    }
  }

  @Test(arguments: [
    RetryBudgetCase(
      hasSystemPairingRegistry: false,
      forceReconnect: true,
      expectsBoundedBudget: true
    ),
    RetryBudgetCase(
      hasSystemPairingRegistry: false,
      forceReconnect: false,
      expectsBoundedBudget: false
    ),
    RetryBudgetCase(
      hasSystemPairingRegistry: true,
      forceReconnect: true,
      expectsBoundedBudget: false
    )
  ])
  func `platform BLE retry budget bounds only unverified user taps and rejects unconnectable registry peripherals upfront`(
    testCase: RetryBudgetCase
  ) async throws {
    let pairing = StubPairingService(hasSystemPairingRegistry: testCase.hasSystemPairingRegistry)
    try await ConnectionManagerTestHarness.withHarness(pairingService: pairing) { harness in
      await harness.bleTransport.setConnectError(ConnectionError.connectionFailed("Unreachable radio"))
      var didFail = false
      let task = Task { @MainActor in
        do {
          _ = try await harness.manager.connect(to: harness.peripheralID, forceReconnect: testCase.forceReconnect)
        } catch {
          didFail = true
        }
      }
      try await waitUntilClockAdvances(harness.reconnectionClock, "retry budget should exhaust") { didFail }
      await task.value
      #expect(didFail)
      let expectedAttempts = testCase.expectsBoundedBudget
        ? ConnectionManager.unverifiedConnectAttempts
        : ConnectionManager.defaultConnectAttempts
      #expect(await harness.bleTransport.connectInvocations.count == expectedAttempts)
    }

    let unconnectableRegistry = StubPairingService(
      hasSystemPairingRegistry: true,
      isSessionActive: true,
      connectable: false
    )
    try await ConnectionManagerTestHarness.withHarness(pairingService: unconnectableRegistry) { harness in
      do {
        _ = try await harness.manager.connect(to: harness.peripheralID)
        Issue.record("Expected ConnectionError.deviceNotFound for unconnectable peripheral")
      } catch ConnectionError.deviceNotFound {
      } catch {
        Issue.record("Expected ConnectionError.deviceNotFound, got \(error)")
      }
      #expect(await harness.bleTransport.connectInvocations.isEmpty)
    }
  }

  @Test
  func `circuit breaker foreground watchdog and BLE scanning stream isolation uphold lifecycle contracts`() async throws {
    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager

      #expect(manager.shouldAllowConnection(force: false))
      manager.recordConnectionFailure()
      #expect(!manager.shouldAllowConnection(force: false))
      #expect(manager.shouldAllowConnection(force: true))

      var breakerFailure: ConnectionRequestFailure?
      let blockedConnect = Task { @MainActor in
        do {
          _ = try await manager.connect(to: harness.peripheralID, forceReconnect: false)
        } catch let failure as ConnectionRequestFailure {
          breakerFailure = failure
        }
      }
      try await waitUntilClockAdvances(harness.reconnectionClock, "open circuit breaker retries should finish") {
        breakerFailure != nil
      }
      try await blockedConnect.value
      if case BLEError.connectionFailed? = breakerFailure?.underlying {} else {
        Issue.record("Expected BLEError.connectionFailed when circuit breaker is open")
      }

      manager.setCircuitBreakerOpenForTesting(since: Date().addingTimeInterval(-60))
      #expect(manager.shouldAllowConnection(force: false))
      manager.recordConnectionFailure()
      #expect(!manager.shouldAllowConnection(force: false))
      manager.recordConnectionSuccess()
      #expect(manager.shouldAllowConnection(force: false))

      await harness.stateMachine.simulateBluetoothStateChange(.poweredOff)
      try await waitUntil("Bluetooth availability should reflect poweredOff") {
        manager.bluetoothAvailability == .poweredOff
      }
      await harness.stateMachine.simulateBluetoothStateChange(.poweredOn)
      try await waitUntil("Bluetooth availability should reflect ready") {
        manager.bluetoothAvailability == .ready
      }

      await harness.bleTransport.setConnectError(BLEError.bluetoothUnavailable)
      manager.setTestState(connectionState: .disconnected, connectionIntent: .wantsConnection())
      await manager.appDidBecomeActive()
      #expect(await harness.stateMachine.appDidBecomeActiveCallCount == 1)
      #expect(manager.isReconnectionWatchdogRunning)

      await manager.appDidEnterBackground()
      #expect(await harness.stateMachine.appDidEnterBackgroundCallCount == 1)
      #expect(!manager.isReconnectionWatchdogRunning)

      let consumer1 = Task { @MainActor in
        for await _ in manager.startBLEScanning() {}
      }
      try await waitUntil("first scan stream should start scanning") {
        await harness.stateMachine.isScanning
      }

      let discoveredBox = Mutex<DiscoveredDevice?>(nil)
      let consumer2 = Task { @MainActor in
        for await item in manager.startBLEScanning() {
          discoveredBox.withLock { $0 = item }
        }
      }
      try await waitUntil("second scan stream should increment startScanningCallCount") {
        await harness.stateMachine.startScanningCallCount == 2
      }

      consumer1.cancel()
      _ = await consumer1.result
      await Task.yield()
      #expect(await harness.stateMachine.isScanning)

      let scannedID = UUID()
      await harness.stateMachine.simulateDiscoveredDevice(id: scannedID, name: "MC1-Node", rssi: -62)
      try await waitUntil("active scan stream forwards discovery") {
        discoveredBox.withLock { $0 } != nil
      }
      #expect(discoveredBox.withLock { $0 } == DiscoveredDevice(id: scannedID, name: "MC1-Node", rssi: -62))

      consumer2.cancel()
      _ = await consumer2.result
      try await waitUntil("terminating active scan stream stops scanning") {
        await !harness.stateMachine.isScanning
      }
    }
  }
}
