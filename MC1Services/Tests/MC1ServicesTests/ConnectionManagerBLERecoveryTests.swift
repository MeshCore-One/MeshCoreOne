@preconcurrency import CoreBluetooth
import Foundation
@testable import MC1Services
@testable import MC1TestSupport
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

    @discardableResult
    func removeDevice(_ id: UUID) async throws -> DevicePairingRemovalOutcome { .notFound }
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
      await manager.attemptOpportunisticReconnect(deviceID: harness.peripheralID, reason: "watchdog retry")
      #expect(surfacedAuthIDs == [harness.peripheralID])

      manager.clearSurfacedAuthenticationFailure()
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
          && manager.activeBLERecovery != nil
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
        manager.connectionState == .ready && manager.activeBLERecovery == nil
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
      #expect(manager.activeBLERecovery != nil)
      #expect(await harness.bleTransport.disconnectInvocations == 0)

      let request = try #require(manager.desiredRequest)
      for failureIndex in 1...ConnectionManager.maxRebuildFailuresPreservingLink {
        let recovery = manager.beginBLERecovery(deviceID: harness.peripheralID, requestID: request.id)
        await manager.finishBLERecoveryFailure(recovery)
        #expect(manager.consecutiveRebuildFailures == failureIndex)
        #expect(await harness.bleTransport.disconnectInvocations == 0)
      }

      await harness.bleTransport.primePhysicalLink(deviceID: harness.peripheralID, generation: 9, recovering: true)
      let exhaustingRecovery = manager.beginBLERecovery(deviceID: harness.peripheralID, requestID: request.id)
      await manager.finishBLERecoveryFailure(exhaustingRecovery)
      #expect((manager.lastDisconnectDiagnostic ?? "").localizedStandardContains("source=ble.preserveBudgetExhausted"))
      #expect(await harness.bleTransport.disconnectInvocations == 1)

      _ = try await harness.connectBLE()
      #expect(manager.consecutiveRebuildFailures == 0)
    }
  }

  @Test
  func `system-connected peripheral classifies link state and proceeds to connect instead of throwing deviceConnectedToOtherApp`() async throws {
    let registeredPairing = StubPairingService(hasSystemPairingRegistry: true, isSessionActive: true, connectable: true)
    try await ConnectionManagerTestHarness.withHarness(pairingService: registeredPairing) { harness in
      let manager = harness.manager
      await manager.activateForBluetoothRestoration()
      #expect(await harness.stateMachine.activateCallCount >= 1)

      #expect(await manager.classifySystemPeripheralLink(harness.peripheralID) == .notConnectedToSystem)

      await harness.stateMachine.setStubbedIsDeviceConnectedToSystem(true)
      #expect(await manager.classifySystemPeripheralLink(harness.peripheralID) == .potentiallyHeldByOtherAppHint)

      await harness.stateMachine.setStubbedIsAutoReconnecting(true)
      #expect(await manager.classifySystemPeripheralLink(harness.peripheralID) == .ownedByThisProcessOrAccessoryDaemon)
      await harness.stateMachine.setStubbedIsAutoReconnecting(false)

      let result = try await manager.connect(to: harness.peripheralID, forceReconnect: false)
      guard case .operational = result else {
        Issue.record("Expected system-connected peripheral to proceed to connect and become operational, got \(result)")
        return
      }
      #expect(await harness.bleTransport.connectInvocations.count == 1)

      let forcedResult = try await manager.connect(to: harness.peripheralID, forceReconnect: true)
      guard case .operational = forcedResult else {
        Issue.record("Expected forced reconnect against system-connected peripheral to succeed, got \(forcedResult)")
        return
      }
      #expect(await harness.bleTransport.connectInvocations.count == 2)
    }

    try await ConnectionManagerTestHarness.withHarness(requiresActivePairingSession: true) { harness in
      let manager = harness.manager
      let ask = harness.accessorySetupKit
      ask.setPairedAccessories([.init(bluetoothIdentifier: harness.peripheralID, displayName: "SystemConnectedRadio")])
      ask.setPickerResult(.success(harness.peripheralID))
      await harness.stateMachine.setStubbedIsDeviceConnectedToSystem(true)

      let pairResult = try await manager.pairNewDevice()
      guard case .operational = pairResult else {
        Issue.record("Expected pairNewDevice against system-connected peripheral to succeed, got \(pairResult)")
        return
      }
      #expect(await harness.bleTransport.connectInvocations.count == 1)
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
  func `immediate retry after failure foreground watchdog and BLE scanning stream isolation uphold lifecycle contracts`() async throws {
    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager

      await harness.bleTransport.setConnectError(ConnectionError.connectionFailed("Transient radio timeout"))
      var firstFailure: ConnectionRequestFailure?
      let failingConnect = Task { @MainActor in
        do {
          _ = try await manager.connect(to: harness.peripheralID, forceReconnect: false)
        } catch let failure as ConnectionRequestFailure {
          firstFailure = failure
        }
      }
      try await waitUntilClockAdvances(harness.reconnectionClock, "failing BLE connect should exhaust retries") {
        firstFailure != nil
      }
      try await failingConnect.value
      #expect(firstFailure != nil)

      await harness.bleTransport.setConnectError(nil)
      let immediateRetry = try await manager.connect(to: harness.peripheralID, forceReconnect: false)
      guard case .operational = immediateRetry else {
        Issue.record("Expected immediate reconnect after prior failure without circuit-breaker cooldown")
        return
      }
      _ = await manager.disconnect(reason: .userInitiated)

      await harness.stateMachine.simulateBluetoothStateChange(.poweredOff)
      try await waitUntil("Bluetooth availability should reflect poweredOff") {
        manager.bluetoothAvailability == .poweredOff
      }
      await harness.stateMachine.simulateBluetoothStateChange(.poweredOn)
      try await waitUntil("Bluetooth availability should reflect ready") {
        manager.bluetoothAvailability == .ready
      }

      await harness.bleTransport.setConnectError(BLEError.bluetoothUnavailable)
      let reconnectAttempt = Task { @MainActor in
        _ = try? await manager.connect(to: harness.peripheralID, forceReconnect: false)
      }
      try await waitUntilClockAdvances(harness.reconnectionClock, "unavailable connect should settle disconnected") {
        manager.connectionState == .disconnected && manager.connectionIntent.wantsConnection
      }
      await reconnectAttempt.value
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

  @Test
  func `unintended BLE disconnect matches bluetoothPeripheralID and ignores mismatched radioID when they differ`() async throws {
    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager
      var lostReceipts: [ConnectionLossReceipt] = []
      manager.onConnectionLost = { lostReceipts.append($0) }

      _ = try await harness.connectBLE()
      let device = try #require(manager.connectedDevice)
      let request = try #require(manager.desiredRequest)
      let peripheralID = try #require(device.bluetoothPeripheralID)
      #expect(peripheralID == harness.peripheralID)
      #expect(peripheralID != device.radioID)

      let wrongOrigin = BLELifecycleOrigin(
        deviceID: device.radioID,
        generation: 1,
        eventTime: request.admittedAt
      )
      await manager.handleBLELifecycleEvent(.disconnected(wrongOrigin, error: nil))
      #expect(manager.connectionState == .ready)
      #expect(manager.services != nil)
      #expect(lostReceipts.isEmpty)

      let matchingOrigin = BLELifecycleOrigin(
        deviceID: peripheralID,
        generation: 1,
        eventTime: request.admittedAt
      )
      await manager.handleBLELifecycleEvent(.disconnected(matchingOrigin, error: nil))
      #expect(manager.connectionState == .disconnected)
      #expect(manager.services == nil)
      #expect(lostReceipts.count == 1)
    }
  }
}
