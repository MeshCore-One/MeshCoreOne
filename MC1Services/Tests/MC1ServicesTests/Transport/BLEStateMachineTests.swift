@preconcurrency import CoreBluetooth
import Foundation
@testable import MC1Services
@testable import MC1TestSupport
import ObjectiveC
import os
import Testing

@Suite("BLEStateMachine Tests")
struct BLEStateMachineTests {
  // MARK: - Disconnect Tests

  @Test
  func `disconnect returns immediately when idle`() async {
    let sm = BLEStateMachine()

    await sm.disconnect()

    #expect(await sm.currentPhase.name == "idle")
    #expect(await sm.isConnected == false)
  }

  // MARK: - Connection Error Tests

  @Test
  func `connect throws appropriate error for unknown UUID`() async {
    let sm = BLEStateMachine()
    let unknownID = UUID()

    await sm.activate()

    await #expect(throws: BLEError.self) {
      _ = try await sm.connect(to: unknownID)
    }
  }

  @Test
  func `send throws notConnected when idle`() async {
    let sm = BLEStateMachine()
    let testData = Data([0x01, 0x02, 0x03])

    await #expect(throws: MeshTransportError.notConnected) {
      try await sm.send(testData)
    }
  }

  // MARK: - Idempotency Tests

  @Test
  func `disconnect is idempotent`() async {
    let sm = BLEStateMachine()

    // Multiple disconnects should not crash
    await sm.disconnect()
    await sm.disconnect()
    await sm.disconnect()

    #expect(await sm.currentPhase.name == "idle")
  }

  @Test
  func `activate is idempotent`() async {
    let sm = BLEStateMachine()

    // Multiple activations should not crash or create duplicate managers
    await sm.activate()
    await sm.activate()
    await sm.activate()

    #expect(await sm.currentPhase.name == "idle")
  }

  // MARK: - Connection Generation Tests

  @Test
  func `disconnect callback from previous generation is rejected`() {
    let timestamp: CFAbsoluteTime = 98
    let generationStart: CFAbsoluteTime = 101

    let isStale = BLEStateMachine.isDisconnectCallbackFromPreviousGeneration(
      timestamp: timestamp,
      generationStart: generationStart
    )

    #expect(isStale) // 98 + 1.0 = 99 < 101 → stale
  }

  @Test
  func `disconnect callback at tolerance boundary is accepted`() {
    let generationStart: CFAbsoluteTime = 200
    let timestamp = generationStart - BLEStateMachine.disconnectTimestampTolerance

    let isStale = BLEStateMachine.isDisconnectCallbackFromPreviousGeneration(
      timestamp: timestamp,
      generationStart: generationStart
    )

    #expect(!isStale)
  }

  @Test
  @MainActor
  func `disconnect callback beyond tolerance including 0.3s retry backoff is rejected`() {
    let generationStart: CFAbsoluteTime = 200
    let retryTimestamp = generationStart - 0.25

    let isStale = BLEStateMachine.isDisconnectCallbackFromPreviousGeneration(
      timestamp: retryTimestamp,
      generationStart: generationStart
    )
    let retryDelay = ConnectionManager.connectRetryBaseDelay

    #expect(isStale)
    #expect(BLEStateMachine.disconnectTimestampTolerance < retryDelay)
  }

  // MARK: - Discovery Timeout Extension Tests

  @Test
  func `advancing the connection generation resets the discovery-extension budget`() async {
    let sm = BLEStateMachine()
    await sm.primeDiscoveryExtensions(ReconnectPolicy.maxDiscoveryTimeoutExtensions)
    #expect(await sm.currentDiscoveryTimeoutExtensions == ReconnectPolicy.maxDiscoveryTimeoutExtensions)

    await sm.advanceConnectionGeneration()

    #expect(await sm.currentDiscoveryTimeoutExtensions == 0)
  }

  @Test
  func `disconnect callback is accepted when timestamp is at or after generation start`() {
    let generationStart: CFAbsoluteTime = 500

    let atStart = BLEStateMachine.isDisconnectCallbackFromPreviousGeneration(
      timestamp: generationStart,
      generationStart: generationStart
    )
    let afterStart = BLEStateMachine.isDisconnectCallbackFromPreviousGeneration(
      timestamp: generationStart + 300,
      generationStart: generationStart
    )

    #expect(!atStart)
    #expect(!afterStart)
  }
}

// MARK: - Discovery-timeout watchdog end-to-end coverage

/// A large timeout so a re-armed discovery watchdog cannot fire during the test window.
private let watchdogNonFiringTimeout: TimeInterval = 3600

/// A brief timeout so a re-armed discovery watchdog fires on its own during the test window.
private let watchdogReArmFiringTimeout: TimeInterval = 0.02

/// Bounds the wait for the re-armed watchdog so a dropped re-arm fails fast instead of hanging.
private let watchdogReArmObservationWindow: TimeInterval = 5

/// Retains mock peripherals for the process lifetime. `CBPeripheral` has no
/// public initializer and its `-dealloc` touches internals that a runtime-
/// allocated instance never set up, so releasing one crashes; never freeing
/// them keeps the doubles usable.
private enum WatchdogPeripheralStore {
  nonisolated(unsafe) static var retained: [CBPeripheral] = []
}

/// A `CBPeripheral` double whose `state` is forced to `.connected`.
private final class ConnectedTestPeripheral: CBPeripheral, @unchecked Sendable {
  static let uuid = UUID()
  override var identifier: UUID {
    Self.uuid
  }

  override var state: CBPeripheralState {
    .connected
  }
}

/// A `CBPeripheral` double whose `state` is forced to `.disconnected`.
private final class DisconnectedTestPeripheral: CBPeripheral, @unchecked Sendable {
  static let uuid = UUID()
  override var identifier: UUID {
    Self.uuid
  }

  override var state: CBPeripheralState {
    .disconnected
  }
}

/// Allocates a mock peripheral without invoking `CBPeripheral`'s unavailable
/// initializer and keeps it alive so it is never deallocated.
private func makeLeakedPeripheral<T: CBPeripheral>(_ type: T.Type) -> T {
  let peripheral = instantiateObjCObject(type)
  WatchdogPeripheralStore.retained.append(peripheral)
  return peripheral
}

/// Carries the discovery-phase continuation across the actor boundary and records
/// how the state machine ultimately resumed it (or that it was left suspended).
private final class WatchdogContinuationBox: @unchecked Sendable {
  private struct State {
    var continuation: CheckedContinuation<Void, Error>?
    var outcome: Result<Void, Error>?
  }

  private let state = OSAllocatedUnfairLock(initialState: State())

  var continuation: CheckedContinuation<Void, Error>? {
    get { state.withLock { $0.continuation } }
    set { state.withLock { $0.continuation = newValue } }
  }

  var outcome: Result<Void, Error>? {
    get { state.withLock { $0.outcome } }
    set { state.withLock { $0.outcome = newValue } }
  }

  var isResumed: Bool {
    state.withLock { $0.outcome != nil }
  }
}

/// Actor-isolated test seams that install the exact state
/// `armServiceDiscoveryTimeout` would produce, then drive the real handler.
extension BLEStateMachine {
  func injectTestCentralManager() {
    centralManager = CBCentralManager(delegate: nil, queue: nil)
  }

  func primeDiscoveryExtensions(_ count: Int) {
    reconnectPolicy.discoveryTimeoutExtensions = count
  }

  fileprivate func primeDiscoveringServices(peripheral: CBPeripheral, box: WatchdogContinuationBox, extensionsUsed: Int) {
    guard let continuation = box.continuation else { return }
    phase = .discoveringServices(peripheral: peripheral, continuation: continuation)
    phaseStartTime = Date()
    reconnectPolicy.discoveryTimeoutExtensions = extensionsUsed
    serviceDiscoveryTimeoutTask = Task {}
  }

  func fireServiceDiscoveryTimeout(for peripheral: CBPeripheral) {
    handleServiceDiscoveryTimeout(for: peripheral)
  }

  func cancelServiceDiscoveryTimeoutForTesting() {
    serviceDiscoveryTimeoutTask?.cancel()
    serviceDiscoveryTimeoutTask = nil
  }
}

@Suite("BLEStateMachine service-discovery watchdog")
struct BLEStateMachineDiscoveryWatchdogTests {
  /// Spins up a suspended `CheckedContinuation` and returns a box holding it plus the
  /// task awaiting it, so the discovery phase can own a live continuation without the
  /// test blocking on it.
  private func suspendedContinuation() async -> (WatchdogContinuationBox, Task<Void, Never>) {
    let box = WatchdogContinuationBox()
    let driver = Task {
      do {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
          box.continuation = continuation
        }
        box.outcome = .success(())
      } catch {
        box.outcome = .failure(error)
      }
    }
    while box.continuation == nil {
      await Task.yield()
    }
    return (box, driver)
  }

  private func isConnectionTimeout(_ outcome: Result<Void, Error>?) -> Bool {
    guard case let .failure(error) = outcome,
          let bleError = error as? BLEError,
          case .connectionTimeout = bleError else { return false }
    return true
  }

  private func isAuthenticationFailed(_ outcome: Result<Void, Error>?) -> Bool {
    guard case let .failure(error) = outcome,
          let bleError = error as? BLEError,
          case .authenticationFailed = bleError else { return false }
    return true
  }

  /// Polls until the discovery continuation is resumed or the window elapses, so a
  /// re-arm that never fired fails the assertion instead of suspending the test.
  private func awaitResumed(_ box: WatchdogContinuationBox, within timeout: TimeInterval) async -> Bool {
    let deadline = Date().addingTimeInterval(timeout)
    while !box.isResumed {
      if Date() > deadline { return false }
      try? await Task.sleep(for: .milliseconds(5))
    }
    return true
  }

  @Test
  func `connected peripheral mid-discovery extends the window instead of tearing down`() async {
    let sm = BLEStateMachine(serviceDiscoveryTimeout: watchdogNonFiringTimeout)
    await sm.injectTestCentralManager()
    let peripheral = makeLeakedPeripheral(ConnectedTestPeripheral.self)
    let (box, driver) = await suspendedContinuation()

    await sm.primeDiscoveringServices(peripheral: peripheral, box: box, extensionsUsed: 0)
    await sm.fireServiceDiscoveryTimeout(for: peripheral)

    // The live link survives: the phase stays in discovery, the extension budget
    // is consumed, and the discovery continuation is not failed.
    let phaseName = await sm.currentPhase.name
    #expect(phaseName == "discoveringServices")
    #expect(await sm.currentDiscoveryTimeoutExtensions == 1)
    #expect(!box.isResumed)

    // Release the still-suspended continuation and the re-armed watchdog. The
    // phase distinguishes the branch taken, so the continuation is resumed
    // exactly once: the extend branch leaves it suspended here, while a
    // teardown branch already resumed it.
    if phaseName == "discoveringServices" {
      box.continuation?.resume()
    }
    await driver.value
    await sm.cancelServiceDiscoveryTimeoutForTesting()
  }

  /// A peripheral still `.connected` after the extension budget is spent never
  /// delivered a discovery callback and no CoreBluetooth error arrived: the
  /// strongest in-app signal of a silently invalidated bond. The teardown
  /// escalates to `authenticationFailed` so it reaches guided re-pair recovery
  /// rather than looping generic timeout retries against the dead bond.
  @Test
  func `connected peripheral with a spent budget escalates to an auth failure`() async {
    let sm = BLEStateMachine(serviceDiscoveryTimeout: watchdogNonFiringTimeout)
    await sm.injectTestCentralManager()
    let peripheral = makeLeakedPeripheral(ConnectedTestPeripheral.self)
    let (box, driver) = await suspendedContinuation()

    await sm.primeDiscoveringServices(
      peripheral: peripheral,
      box: box,
      extensionsUsed: ReconnectPolicy.maxDiscoveryTimeoutExtensions
    )
    await sm.fireServiceDiscoveryTimeout(for: peripheral)
    await driver.value

    #expect(await sm.currentPhase.name == "idle")
    // The extension budget stays bounded: it is never pushed past its ceiling.
    #expect(await sm.currentDiscoveryTimeoutExtensions == ReconnectPolicy.maxDiscoveryTimeoutExtensions)
    #expect(isAuthenticationFailed(box.outcome))
  }

  /// The extend branch must re-arm the watchdog, not merely consume a budget unit.
  /// The manual fire spends the final extension, so the re-armed watchdog is the only
  /// thing that can fire again; when it does, the spent budget forces a teardown.
  /// Dropping the re-arm leaves the continuation suspended, caught here as a missed teardown.
  @Test
  func `extending re-arms the watchdog so a later timeout still tears the link down`() async {
    let sm = BLEStateMachine(serviceDiscoveryTimeout: watchdogReArmFiringTimeout)
    await sm.injectTestCentralManager()
    let peripheral = makeLeakedPeripheral(ConnectedTestPeripheral.self)
    let (box, driver) = await suspendedContinuation()

    await sm.primeDiscoveringServices(
      peripheral: peripheral,
      box: box,
      extensionsUsed: ReconnectPolicy.maxDiscoveryTimeoutExtensions - 1
    )
    await sm.fireServiceDiscoveryTimeout(for: peripheral)

    let tornDown = await awaitResumed(box, within: watchdogReArmObservationWindow)
    #expect(tornDown, "Extending must re-arm the watchdog; without the re-arm the link keeps a spent budget and no live timeout")

    if tornDown {
      #expect(await sm.currentPhase.name == "idle")
      #expect(await sm.currentDiscoveryTimeoutExtensions == ReconnectPolicy.maxDiscoveryTimeoutExtensions)
      #expect(isAuthenticationFailed(box.outcome))
    } else {
      // Release the still-suspended continuation so the driver task can finish.
      box.continuation?.resume()
    }
    await driver.value
    await sm.cancelServiceDiscoveryTimeoutForTesting()
  }

  @Test
  func `disconnected peripheral tears down instead of extending`() async {
    let sm = BLEStateMachine(serviceDiscoveryTimeout: watchdogNonFiringTimeout)
    await sm.injectTestCentralManager()
    let peripheral = makeLeakedPeripheral(DisconnectedTestPeripheral.self)
    let (box, driver) = await suspendedContinuation()

    await sm.primeDiscoveringServices(peripheral: peripheral, box: box, extensionsUsed: 0)
    await sm.fireServiceDiscoveryTimeout(for: peripheral)
    await driver.value

    #expect(await sm.currentPhase.name == "idle")
    #expect(await sm.currentDiscoveryTimeoutExtensions == 0)
    #expect(isConnectionTimeout(box.outcome))
  }
}

// MARK: - Background scan pause and resume

@Suite("BLEStateMachine background scan lifecycle")
struct BLEStateMachineBackgroundScanTests {
  @Test
  func `active scan pauses on background entry and resumes on foreground return`() async {
    let central = ScanTrackingCentralManager()
    let sm = BLEStateMachine(centralManager: central)

    await sm.startScanning()
    #expect(await sm.scanState == .scanning)
    #expect(central.scanCallCount == 1)
    #expect(central.stopScanCallCount == 0)

    await sm.appDidEnterBackground()
    #expect(await sm.scanState == .pausedInBackground)
    #expect(central.stopScanCallCount == 1)

    await sm.appDidBecomeActive()
    #expect(await sm.scanState == .scanning)
    #expect(central.scanCallCount == 2)
  }

  @Test
  func `paused scan stays paused across background poweredOff to poweredOn`() async {
    let central = ScanTrackingCentralManager()
    let sm = BLEStateMachine(centralManager: central)

    await sm.startScanning()
    await sm.appDidEnterBackground()
    #expect(await sm.scanState == .pausedInBackground)
    #expect(central.scanCallCount == 1)

    central.forcedState = .poweredOff
    await sm.handleCentralManagerDidUpdateState(.poweredOff)
    central.forcedState = .poweredOn
    await sm.handleCentralManagerDidUpdateState(.poweredOn)

    #expect(await sm.scanState == .pausedInBackground)
    #expect(central.scanCallCount == 1)

    await sm.appDidBecomeActive()
    #expect(await sm.scanState == .scanning)
    #expect(central.scanCallCount == 2)
  }

  @Test
  func `stopScanning while backgrounded prevents resume on foreground return`() async {
    let central = ScanTrackingCentralManager()
    let sm = BLEStateMachine(centralManager: central)

    await sm.startScanning()
    await sm.appDidEnterBackground()
    #expect(await sm.scanState == .pausedInBackground)

    await sm.stopScanning()
    #expect(await sm.scanState == .idle)

    await sm.appDidBecomeActive()
    #expect(await sm.scanState == .idle)
    #expect(central.scanCallCount == 1)
  }

  @Test
  func `appDidEnterBackground skips stopScan when Bluetooth is not powered on`() async {
    let central = ScanTrackingCentralManager()
    let sm = BLEStateMachine(centralManager: central)

    await sm.startScanning()
    central.forcedState = .poweredOff
    await sm.appDidEnterBackground()

    #expect(await sm.scanState == .pausedInBackground)
    #expect(central.stopScanCallCount == 0)
  }

  @Test
  func `definitive auth failure during auto-reconnect escalates immediately`() async {
    let harness = BLETransportHarness()
    let sm = BLEStateMachine(centralManager: harness.central)
    let disconnected = OSAllocatedUnfairLock<[BLEError?]>(initialState: [])
    await sm.setLifecycleEventHandler { event, _ in
      if case let .disconnected(_, error) = event {
        disconnected.withLock { $0.append(error) }
      }
    }
    await sm.appDidBecomeActive()
    await sm.primeAutoReconnectPhase(peripheral: harness.peripheral)

    let definitive = NSError(domain: CBErrorDomain, code: CBError.peerRemovedPairingInformation.rawValue)
    await sm.handleDidFailToConnect(harness.peripheral, error: definitive)

    #expect(await sm.currentPhase.name == "idle")
    guard case .authenticationFailed?? = disconnected.withLock({ $0.first }) else {
      Issue.record("Expected BLEError.authenticationFailed")
      return
    }
    await sm.shutdown()
  }

  @Test(arguments: [true, false])
  func `encryption-timeout budget during auto-reconnect escalates when active and holds when inactive`(appActive: Bool) async {
    let harness = BLETransportHarness()
    let sm = BLEStateMachine(centralManager: harness.central)
    let disconnected = OSAllocatedUnfairLock<[BLEError?]>(initialState: [])
    await sm.setLifecycleEventHandler { event, _ in
      if case let .disconnected(_, error) = event {
        disconnected.withLock { $0.append(error) }
      }
    }
    if appActive {
      await sm.appDidBecomeActive()
    } else {
      await sm.appDidEnterBackground()
    }
    await sm.primeAutoReconnectPhase(peripheral: harness.peripheral)

    let timeout = NSError(domain: CBErrorDomain, code: CBError.encryptionTimedOut.rawValue)
    for _ in 1...ReconnectPolicy.maxAutoReconnectConnectFailures {
      await sm.handleDidFailToConnect(harness.peripheral, error: timeout)
    }

    if appActive {
      #expect(await sm.currentPhase.name == "idle")
      guard case .authenticationFailed?? = disconnected.withLock({ $0.first }) else {
        Issue.record("Expected BLEError.authenticationFailed when active")
        return
      }
    } else {
      #expect(await sm.currentPhase.name == "autoReconnecting")
      #expect(disconnected.withLock { $0.isEmpty })
    }
    await sm.shutdown()
  }

  @Test
  func `wedged connected auto-reconnect discovery escalates to authenticationFailed`() async {
    let harness = BLETransportHarness()
    harness.peripheralState = .connected
    let sm = BLEStateMachine(autoReconnectDiscoveryTimeout: 0.02, centralManager: harness.central)
    let disconnected = OSAllocatedUnfairLock<[BLEError?]>(initialState: [])
    await sm.setLifecycleEventHandler { event, _ in
      if case let .disconnected(_, error) = event {
        disconnected.withLock { $0.append(error) }
      }
    }
    await sm.appDidBecomeActive()
    await sm.primeWedgedAutoReconnect(peripheral: harness.peripheral)

    let notified = await harness.awaitCondition { !disconnected.withLock { $0.isEmpty } }
    #expect(notified)
    #expect(await sm.currentPhase.name == "idle")
    guard case .authenticationFailed?? = disconnected.withLock({ $0.first }) else {
      Issue.record("Expected BLEError.authenticationFailed")
      return
    }
    await sm.shutdown()
  }
}

private extension BLEStateMachine {
  func primeAutoReconnectPhase(peripheral: CBPeripheral) {
    phase = .autoReconnecting(peripheral: peripheral, tx: nil, rx: nil)
    phaseStartTime = Date()
  }

  func primeWedgedAutoReconnect(peripheral: CBPeripheral) {
    phase = .autoReconnecting(peripheral: peripheral, tx: nil, rx: nil)
    phaseStartTime = Date()
    reconnectPolicy.discoveryTimeoutExtensions = ReconnectPolicy.maxDiscoveryTimeoutExtensions
    armAutoReconnectDiscoveryTimeout(for: peripheral, generation: connectionGeneration)
  }
}

private final class ScanTrackingCentralManager: CBCentralManager, @unchecked Sendable {
  private struct State {
    var forcedState: CBManagerState = .poweredOn
    var scanCallCount = 0
    var stopScanCallCount = 0
  }

  private let lockState = OSAllocatedUnfairLock(initialState: State())

  var forcedState: CBManagerState {
    get { lockState.withLock { $0.forcedState } }
    set { lockState.withLock { $0.forcedState = newValue } }
  }

  var scanCallCount: Int {
    lockState.withLock { $0.scanCallCount }
  }

  var stopScanCallCount: Int {
    lockState.withLock { $0.stopScanCallCount }
  }

  override var state: CBManagerState {
    forcedState
  }

  override func scanForPeripherals(withServices serviceUUIDs: [CBUUID]?, options: [String: Any]? = nil) {
    lockState.withLock { $0.scanCallCount += 1 }
  }

  override func stopScan() {
    lockState.withLock { $0.stopScanCallCount += 1 }
  }
}

// MARK: - BLE native ingress diagnostic correlation

@Suite("BLE native ingress diagnostic correlation", .serialized)
@MainActor
struct BLEIngressDiagnosticsTests {
  private static let maxSharedBufferAttempts = 5

  private func runWithOwnedBuffer<T>(
    isComplete: (T) -> Bool,
    _ body: (Fixture) async throws -> T
  ) async throws -> T {
    try await DebugLogGlobalTestLock.withLock {
      var lastResult: T?
      for _ in 0..<Self.maxSharedBufferAttempts {
        let fixture = try await Fixture.make()
        let result: T
        do {
          result = try await body(fixture)
        } catch {
          await fixture.close()
          throw error
        }
        let stillOwned = DebugLogBuffer.shared === fixture.buffer && DebugLogBuffer.isCollectionEnabled
        await fixture.close()
        lastResult = result
        if isComplete(result) || stillOwned {
          return result
        }
      }
      return try #require(lastResult)
    }
  }

  @Test
  func `stream totals track stream sequence across native renewal`() async throws {
    struct Outcome {
      let received: [Data]
      let connectCount: Int
      let messages: [String]

      var isComplete: Bool {
        messages.contains { $0.contains("Ingress finished") && $0.contains("stream=2 ") }
      }
    }

    let outcome = try await runWithOwnedBuffer(isComplete: \.isComplete) { fixture in
      let firstStream = await fixture.machine.receivedData
      fixture.native.rx.value = Data([1])
      for _ in 0..<514 {
        fixture.bridge.peripheral(fixture.native.peripheral, didUpdateValueFor: fixture.native.rx, error: nil)
      }
      let consumer = Task { for await _ in firstStream {} }
      consumer.cancel()
      await consumer.value
      fixture.bridge.peripheral(fixture.native.peripheral, didUpdateValueFor: fixture.native.rx, error: nil)

      await fixture.machine.refreshDataStream()
      let nextStream = await fixture.machine.receivedData
      let stale = BLETransportHarness(deviceID: fixture.native.deviceID)
      stale.rx.value = Data([9])
      fixture.bridge.peripheral(stale.peripheral, didUpdateValueFor: stale.rx, error: nil)
      fixture.native.rx.value = Data([2])
      fixture.bridge.peripheral(fixture.native.peripheral, didUpdateValueFor: fixture.native.rx, error: nil)
      await fixture.machine.shutdown()
      var received: [Data] = []
      for await frame in nextStream {
        received.append(frame)
      }
      let messages = try await fixture.records { records in
        records.contains { $0.contains("Ingress finished") && $0.contains("stream=2 ") }
      }
      return Outcome(
        received: received,
        connectCount: fixture.native.connectCount,
        messages: messages
      )
    }

    #expect(outcome.received == [Data([2])])
    #expect(outcome.connectCount == 1)
    let first = outcome.messages.first { $0.contains("Ingress finished") && $0.contains("stream=1 ") }
    let next = outcome.messages.first { $0.contains("Ingress finished") && $0.contains("stream=2 ") }
    #expect(first?.contains("accepted=512 dropped=2 rejected=0 terminated=1") == true)
    #expect(next?.contains("accepted=1 dropped=0 rejected=1 terminated=0") == true)
    #expect(outcome.messages.contains { $0.contains("reason=buffer-full") && $0.contains("dropped=1") })
    #expect(outcome.messages.contains { $0.contains("reason=stream-terminated") && $0.contains("terminated=1") })
    #expect(outcome.messages.contains { $0.contains("Ingress rejected origin") && $0.contains("rejected=1") })
    for message in outcome.messages where message.contains("[BLE] Ingress") {
      for field in ["payload=", "pin=", "password=", "host=", "secret="] {
        #expect(!message.localizedCaseInsensitiveContains(field))
      }
    }
  }

  @MainActor
  private struct Fixture {
    let native: BLETransportHarness
    let machine: BLEStateMachine
    let bridge: BLEDelegateHandler
    let runtime: TestRustRuntime
    let store: RustDataStore
    let buffer: DebugLogBuffer
    let previousBuffer: DebugLogBuffer?
    let capturedPreference: Any?

    static func make(power: CBManagerState = .poweredOn) async throws -> Self {
      let native = BLETransportHarness()
      native.power = power
      let machine = BLEStateMachine(centralManager: native.central)
      let bridge = await machine.delegateHandler
      native.enableAutomaticCallbacks(bridge, onWrite: { _ in [] })
      await machine.setDeviceID(native.deviceID)
      let runtime = try TestRustRuntime()
      let store = RustDataStore(host: runtime.host)
      let buffer = DebugLogBuffer(dataStore: store)
      let previous = DebugLogBuffer.shared
      let captured = UserDefaults.standard.object(forKey: AppStorageKey.collectDebugLogs.rawValue)
      DebugLogBuffer.enableCollection()
      DebugLogBuffer.shared = buffer
      do {
        try await machine.connect()
        return Self(
          native: native, machine: machine, bridge: bridge,
          runtime: runtime, store: store, buffer: buffer, previousBuffer: previous, capturedPreference: captured
        )
      } catch {
        await machine.shutdown()
        await buffer.shutdown()
        runtime.shutdown()
        if DebugLogBuffer.shared === buffer { DebugLogBuffer.shared = previous }
        restorePreference(captured)
        throw error
      }
    }

    func records(until isComplete: ([String]) -> Bool) async throws -> [String] {
      let deadline = ContinuousClock.now.advanced(by: .seconds(2))
      var messages: [String] = []
      repeat {
        await buffer.flush()
        messages = try await store.fetchDebugLogEntries(since: .distantPast, limit: 2000).map(\.message)
        if isComplete(messages) { return messages }
        if DebugLogBuffer.shared !== buffer || !DebugLogBuffer.isCollectionEnabled {
          return messages
        }
        await Task.yield()
      } while ContinuousClock.now < deadline
      return messages
    }

    private static func restorePreference(_ value: Any?) {
      if let value {
        UserDefaults.standard.set(value, forKey: AppStorageKey.collectDebugLogs.rawValue)
      } else {
        UserDefaults.standard.removeObject(forKey: AppStorageKey.collectDebugLogs.rawValue)
      }
    }

    func close() async {
      await machine.shutdown()
      await buffer.shutdown()
      runtime.shutdown()
      if DebugLogBuffer.shared === buffer { DebugLogBuffer.shared = previousBuffer }
      Self.restorePreference(capturedPreference)
    }
  }
}

// MARK: - BLEStateMachine empty-GATT failure

@Suite("BLEStateMachine empty-GATT failure", .serialized)
struct BLEStateMachineEmptyGATTHoldTests {
  private func makeMachine() async -> (BLEStateMachine, HoldTestCentralManager, HoldTestPeripheral, HoldDisconnectionRecorder) {
    HoldTestPeripheral.reset()
    let sm = BLEStateMachine()
    let central = HoldTestCentralManager(delegate: nil, queue: nil)
    await sm.injectCentralManager(central)
    let peripheral = makeLeakedHoldPeripheral()
    let recorder = HoldDisconnectionRecorder()
    await sm.setLifecycleEventHandler { event, _ in
      guard case let .disconnected(origin, error) = event else { return }
      recorder.append(deviceID: origin.deviceID, error: error)
    }
    await sm.primeAutoReconnectingPhase(peripheral: peripheral)
    return (sm, central, peripheral, recorder)
  }

  private func nordicService(characteristics: [CBCharacteristic]?) -> CBMutableService {
    let service = CBMutableService(type: CBUUID(string: BLEServiceUUID.nordicUART), primary: true)
    service.characteristics = characteristics
    return service
  }

  private func assertBoundedRetriesThenTeardown(
    sm: BLEStateMachine,
    central: HoldTestCentralManager,
    peripheral: HoldTestPeripheral,
    recorder: HoldDisconnectionRecorder,
    trigger: () async -> Void
  ) async {
    for attempt in 1...2 {
      await trigger()
      #expect(await sm.currentPhase.name == "autoReconnecting")
      #expect(central.cancelledPeripherals.isEmpty)
      #expect(recorder.events.isEmpty)
      #expect(HoldTestPeripheral.discoverServicesCallCount == attempt)
    }
    await trigger()
    #expect(await sm.currentPhase.name == "idle")
    #expect(central.cancelledPeripherals == [peripheral.identifier])
    #expect(recorder.events.count == 1)
  }

  // MARK: - Bounded retries on empty/partial GATT

  @Test
  func `empty service discovery retries twice before tearing down to idle`() async {
    let (sm, central, peripheral, recorder) = await makeMachine()
    HoldTestPeripheral.storedServices = []

    await assertBoundedRetriesThenTeardown(sm: sm, central: central, peripheral: peripheral, recorder: recorder) {
      await sm.handleDidDiscoverServices(peripheral, error: nil)
    }
    guard case .characteristicNotFound = recorder.events.first?.error as? BLEError else {
      Issue.record("Expected .characteristicNotFound, got \(String(describing: recorder.events.first?.error))")
      return
    }
  }

  @Test
  func `missing characteristics with nil error retries twice before tearing down to idle`() async {
    let (sm, central, peripheral, recorder) = await makeMachine()

    await assertBoundedRetriesThenTeardown(sm: sm, central: central, peripheral: peripheral, recorder: recorder) {
      await sm.handleDidDiscoverCharacteristics(peripheral, service: nordicService(characteristics: []), error: nil)
    }
    guard case .characteristicNotFound = recorder.events.first?.error as? BLEError else {
      Issue.record("Expected .characteristicNotFound, got \(String(describing: recorder.events.first?.error))")
      return
    }
  }

  @Test
  func `notification subscription not notifying with nil error retries twice before tearing down to idle`() async {
    let (sm, central, peripheral, recorder) = await makeMachine()

    await assertBoundedRetriesThenTeardown(sm: sm, central: central, peripheral: peripheral, recorder: recorder) {
      let rx = CBMutableCharacteristic(
        type: CBUUID(string: BLEServiceUUID.rxCharacteristic),
        properties: [.notify],
        value: nil,
        permissions: [.readable]
      )
      await sm.handleDidUpdateNotificationState(peripheral, characteristic: rx, error: nil)
    }
    guard case .connectionFailed = recorder.events.first?.error as? BLEError else {
      Issue.record("Expected .connectionFailed, got \(String(describing: recorder.events.first?.error))")
      return
    }
  }

  @Test
  func `notifying subscription with tx-rx missing from phase retries twice before tearing down to idle`() async {
    let (sm, central, peripheral, recorder) = await makeMachine()
    let rx = NotifyingHoldCharacteristic.makeLeaked()

    await assertBoundedRetriesThenTeardown(sm: sm, central: central, peripheral: peripheral, recorder: recorder) {
      await sm.handleDidUpdateNotificationState(peripheral, characteristic: rx, error: nil)
    }
    guard case .characteristicNotFound = recorder.events.first?.error as? BLEError else {
      Issue.record("Expected .characteristicNotFound, got \(String(describing: recorder.events.first?.error))")
      return
    }
  }

  // MARK: - Error mapping and explicit disconnect

  @Test
  func `service discovery with a CB error still tears down through the error mapping`() async {
    let (sm, central, peripheral, recorder) = await makeMachine()
    _ = central

    HoldTestPeripheral.storedServices = []
    let attError = NSError(domain: CBATTErrorDomain, code: CBATTError.insufficientEncryption.rawValue)
    await sm.handleDidDiscoverServices(peripheral, error: attError)

    #expect(await sm.currentPhase.name == "idle")
    #expect(recorder.events.count == 1)
    guard case .authenticationFailed = recorder.events.first?.error as? BLEError else {
      Issue.record("Expected .authenticationFailed, got \(String(describing: recorder.events.first?.error))")
      return
    }
  }

  @Test
  func `characteristic discovery with a CB error still tears down through the error mapping`() async {
    let (sm, _, peripheral, recorder) = await makeMachine()

    let genericError = NSError(domain: CBErrorDomain, code: CBError.connectionTimeout.rawValue)
    await sm.handleDidDiscoverCharacteristics(peripheral, service: nordicService(characteristics: nil), error: genericError)

    #expect(await sm.currentPhase.name == "idle")
    #expect(recorder.events.count == 1)
    guard case .connectionFailed = recorder.events.first?.error as? BLEError else {
      Issue.record("Expected .connectionFailed, got \(String(describing: recorder.events.first?.error))")
      return
    }
  }

  @Test
  func `explicit disconnect during auto-reconnect still cleans up fully without notifying loss`() async {
    let (sm, central, peripheral, recorder) = await makeMachine()

    await sm.disconnect()

    #expect(await sm.currentPhase.name == "idle")
    #expect(recorder.events.isEmpty, "Explicit disconnect must never emit a disconnected event")
    #expect(central.cancelledPeripherals.contains(peripheral.identifier),
            "Explicit disconnect must cancel the standing auto-reconnect")
  }
}

private final class HoldDisconnectionRecorder: @unchecked Sendable {
  private(set) var events: [(deviceID: UUID, error: Error?)] = []

  func append(deviceID: UUID, error: Error?) {
    events.append((deviceID, error))
  }
}

private final class HoldTestCentralManager: CBCentralManager, @unchecked Sendable {
  private(set) nonisolated(unsafe) var cancelledPeripherals: [UUID] = []

  override func connect(_ peripheral: CBPeripheral, options: [String: Any]? = nil) {}

  override func cancelPeripheralConnection(_ peripheral: CBPeripheral) {
    cancelledPeripherals.append(peripheral.identifier)
  }
}

private enum HoldPeripheralStore {
  nonisolated(unsafe) static var retained: [AnyObject] = []
}

private final class HoldTestPeripheral: CBPeripheral, @unchecked Sendable {
  static let uuid = UUID()
  nonisolated(unsafe) static var storedServices: [CBService]?
  nonisolated(unsafe) static var discoverServicesCallCount = 0

  static func reset() {
    storedServices = nil
    discoverServicesCallCount = 0
  }

  override var identifier: UUID {
    Self.uuid
  }

  override var state: CBPeripheralState {
    .connected
  }

  override var services: [CBService]? {
    Self.storedServices
  }

  override var delegate: CBPeripheralDelegate? {
    get { nil }
    set {}
  }

  override func discoverServices(_ serviceUUIDs: [CBUUID]?) {
    Self.discoverServicesCallCount += 1
  }

  override func discoverCharacteristics(_ characteristicUUIDs: [CBUUID]?, for service: CBService) {}

  override func setNotifyValue(_ enabled: Bool, for characteristic: CBCharacteristic) {}
}

private final class NotifyingHoldCharacteristic: CBCharacteristic, @unchecked Sendable {
  override var uuid: CBUUID {
    CBUUID(string: BLEServiceUUID.rxCharacteristic)
  }

  override var isNotifying: Bool {
    true
  }

  static func makeLeaked() -> NotifyingHoldCharacteristic {
    let characteristic = instantiateObjCObject(NotifyingHoldCharacteristic.self)
    HoldPeripheralStore.retained.append(characteristic)
    return characteristic
  }
}

private func makeLeakedHoldPeripheral() -> HoldTestPeripheral {
  let peripheral = instantiateObjCObject(HoldTestPeripheral.self)
  HoldPeripheralStore.retained.append(peripheral)
  return peripheral
}

private extension BLEStateMachine {
  func injectCentralManager(_ manager: CBCentralManager) {
    centralManager = manager
  }

  func primeAutoReconnectingPhase(peripheral: CBPeripheral) {
    phase = .autoReconnecting(peripheral: peripheral, tx: nil, rx: nil)
    phaseStartTime = Date()
  }
}

// MARK: - BLE delegate callback origin admission

@Suite("BLE delegate callback origin admission")
struct BLEStateMachineCallbackAdmissionTests {
  @Test
  func `data from replaced peripheral and characteristic does not enter current stream`() async throws {
    let active = BLETransportHarness()
    let old = BLETransportHarness(deviceID: active.deviceID)
    let machine = BLEStateMachine(centralManager: active.central)
    let stream = try await active.connect(machine)
    let bridge = await machine.delegateHandler
    old.rx.value = Data([1])
    active.tx.value = Data([2])
    active.rx.value = Data([3])

    bridge.peripheral(old.peripheral, didUpdateValueFor: old.rx, error: nil)
    bridge.peripheral(active.peripheral, didUpdateValueFor: active.tx, error: nil)
    bridge.peripheral(active.peripheral, didUpdateValueFor: old.rx, error: nil)
    bridge.peripheral(active.peripheral, didUpdateValueFor: active.rx, error: nil)
    await machine.shutdown()
    var received: [Data] = []
    for await frame in stream {
      received.append(frame)
    }
    #expect(received == [Data([3])])
  }

  @Test(arguments: [false, true], [false, true])
  func `wrong-origin ACK cannot consume the current write sequence`(oldFails: Bool, wrongCharacteristic: Bool) async throws {
    let active = BLETransportHarness()
    let old = BLETransportHarness(deviceID: active.deviceID)
    let machine = BLEStateMachine(centralManager: active.central)
    _ = try await active.connect(machine)
    let sender = Task { () -> Bool in
      do { try await machine.send(Data([1])); return true } catch { return false }
    }
    try #require(await active.awaitCondition { active.writePayloads.count == 1 })
    let bridge = await machine.delegateHandler
    let failure = NSError(domain: CBErrorDomain, code: CBError.connectionFailed.rawValue)
    bridge.peripheral(
      wrongCharacteristic ? active.peripheral : old.peripheral,
      didWriteValueFor: wrongCharacteristic ? old.tx : active.tx, error: oldFails ? failure : nil
    )
    bridge.peripheral(active.peripheral, didWriteValueFor: active.tx, error: oldFails ? nil : failure)
    #expect(await sender.value == oldFails)
    await machine.shutdown()
  }

  @Test(arguments: [false, true], [false, true])
  func `restoration stands down after normal setup owns the machine`(discovering: Bool, sameRadio: Bool) async throws {
    let active = BLETransportHarness()
    let restored = BLETransportHarness(deviceID: sameRadio ? active.deviceID : UUID())
    let machine = BLEStateMachine(centralManager: active.central)
    let pending = Task { try await machine.connect(to: active.deviceID) }
    try #require(await active.awaitCondition { active.connectCount == 1 })
    let bridge = await machine.delegateHandler
    if discovering {
      bridge.centralManager(active.central, didConnect: active.peripheral)
      try #require(await active.awaitCondition { active.serviceDiscoveryCount == 1 })
    }
    let before = await machine.currentPhase
    let continuation: CheckedContinuation<Void, Error>
    switch before {
    case let .connecting(_, pending, _), let .discoveringServices(_, pending): continuation = pending
    default:
      await machine.shutdown()
      _ = await pending.result
      Issue.record("Expected active production setup")
      return
    }
    let generation = await machine.currentConnectionGeneration
    let delivery = try #require(bridge.restoreState(from: restored.peripheral))
    await delivery.value
    let after = await machine.currentPhase
    #expect(after.kind == before.kind)
    #expect(after.peripheral === active.peripheral)
    #expect(await machine.currentConnectionGeneration == generation)
    #expect(active.cancellationCount == (sameRadio ? 0 : 1))
    // A displaced setup continuation still needs completion during failing-test cleanup.
    if after.kind != before.kind { continuation.resume(throwing: CancellationError()) }
    await machine.shutdown()
    _ = await pending.result
  }
}

// MARK: - BLE write submission

@Suite("BLE write submission")
struct BLEStateMachineWriteSubmissionTests {
  @Test
  func `a disconnected slot throws before writeValue and a dropped link resumes the pending write`() async throws {
    let harness = BLETransportHarness()
    let machine = BLEStateMachine(centralManager: harness.central)
    _ = try await harness.connect(machine)
    defer { Task { await machine.shutdown() } }

    harness.peripheralState = .disconnected
    await #expect(throws: MeshTransportError.notConnected) {
      try await machine.send(Data([0x01]))
    }
    #expect(harness.writePayloads.isEmpty)

    harness.peripheralState = .connected
    let pending = Task {
      try await machine.send(Data([0x02]))
    }
    let wrote = await harness.awaitCondition { harness.writePayloads == [Data([0x02])] }
    try #require(wrote)
    await machine.disconnect()

    let error = await #expect(throws: BLEError.self) {
      try await pending.value
    }
    guard case .notConnected? = error else {
      Issue.record("Expected the pending write to resume notConnected, got \(String(describing: error))")
      return
    }
  }

  @Test
  func `notifyingSubmitted waits for write queue and skips if cancelled before writeValue`() async throws {
    let harness = BLETransportHarness()
    let clock = BLETestOperationClock()
    let machine = BLEStateMachine(
      centralManager: harness.central,
      operationClock: clock.clock
    )
    _ = try await harness.connect(machine)

    let first = Task { try await machine.send(Data([0x01])) }
    try #require(await harness.awaitCondition { harness.writePayloads == [Data([0x01])] })

    let queuedNotified = OSAllocatedUnfairLock(initialState: false)
    let queued = Task {
      try await machine.send(Data([0x02])) {
        queuedNotified.withLock { $0 = true }
      }
    }
    try #require(await harness.awaitCondition { await machine.queuedWriteCount == 1 })
    #expect(!queuedNotified.withLock { $0 })

    let cancelledNotified = OSAllocatedUnfairLock(initialState: false)
    let cancelledQueued = Task {
      try await machine.send(Data([0x03])) {
        cancelledNotified.withLock { $0 = true }
      }
    }
    try #require(await harness.awaitCondition { await machine.queuedWriteCount == 2 })
    cancelledQueued.cancel()
    await #expect(throws: CancellationError.self) {
      try await cancelledQueued.value
    }
    #expect(!cancelledNotified.withLock { $0 })

    await harness.acknowledge(machine)
    try await first.value

    try #require(await harness.awaitCondition { harness.writePayloads == [Data([0x01]), Data([0x02])] })
    #expect(queuedNotified.withLock { $0 })

    await harness.acknowledge(machine)
    try await queued.value
    #expect(harness.writePayloads == [Data([0x01]), Data([0x02])])
    await machine.shutdown()
  }

  @Test
  func `cancelUnsubmittedWrites fails queued withResponse waiters while keeping in-flight write intact`() async throws {
    let harness = BLETransportHarness()
    let machine = BLEStateMachine(centralManager: harness.central)
    _ = try await harness.connect(machine)

    let submitted = Task { try await machine.send(Data([0x10])) }
    try #require(await harness.awaitCondition { harness.writePayloads == [Data([0x10])] })

    let queuedNotified = OSAllocatedUnfairLock(initialState: false)
    let queuedFirst = Task {
      try await machine.send(Data([0x20])) {
        queuedNotified.withLock { $0 = true }
      }
    }
    try #require(await harness.awaitCondition { await machine.queuedWriteCount == 1 })

    let queuedSecond = Task { try await machine.send(Data([0x30])) }
    try #require(await harness.awaitCondition { await machine.queuedWriteCount == 2 })

    await machine.cancelUnsubmittedWrites()

    await #expect(throws: MeshTransportError.cancelledBeforeSubmission) {
      try await queuedFirst.value
    }
    await #expect(throws: MeshTransportError.cancelledBeforeSubmission) {
      try await queuedSecond.value
    }
    #expect(!queuedNotified.withLock { $0 })
    #expect(await machine.queuedWriteCount == 0)
    #expect(harness.writePayloads == [Data([0x10])])

    await harness.acknowledge(machine)
    try await submitted.value
    await machine.shutdown()
  }
}
