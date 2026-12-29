@preconcurrency import CoreBluetooth
import Foundation
@testable import MC1Services

public actor MockBLEStateMachine: BLEStateMachineProtocol {
  public var stubbedIsConnected: Bool = false
  public var stubbedIsAutoReconnecting: Bool = false
  public var stubbedConnectedDeviceID: UUID?
  public var stubbedLinkDiagnostics = BLELinkDiagnostics(
    centralState: "poweredOn", phase: .idle, peripheralState: nil
  )
  public var stubbedIsBluetoothPoweredOff: Bool = false
  public var stubbedIsDeviceConnectedToSystem: Bool = false
  public var isDeviceConnectedToSystemHandler: (@Sendable (UUID) -> Bool)?
  private var releasesOwnershipAfterNextConnectedIDRead = false

  public var isConnected: Bool {
    stubbedIsConnected
  }

  public var isAutoReconnecting: Bool {
    stubbedIsAutoReconnecting
  }

  public var connectedDeviceID: UUID? {
    let identifier = stubbedConnectedDeviceID
    if releasesOwnershipAfterNextConnectedIDRead {
      releasesOwnershipAfterNextConnectedIDRead = false
      stubbedConnectedDeviceID = nil
      stubbedIsAutoReconnecting = false
      stubbedIsConnected = false
      stubbedLinkDiagnostics = BLELinkDiagnostics(
        centralState: stubbedLinkDiagnostics.centralState,
        phase: .idle,
        peripheralState: nil
      )
    }
    return identifier
  }

  public var linkDiagnostics: BLELinkDiagnostics {
    stubbedLinkDiagnostics
  }

  public var isBluetoothPoweredOff: Bool {
    stubbedIsBluetoothPoweredOff
  }

  public private(set) var activateCallCount = 0
  public private(set) var isDeviceConnectedToSystemCalls: [UUID] = []
  public private(set) var startScanningCallCount = 0
  public private(set) var stopScanningCallCount = 0
  public private(set) var isScanning = false

  private var bluetoothPoweredOnHandler: (@Sendable () -> Void)?
  private var bluetoothStateChangeHandler: (@Sendable (CBManagerState) -> Void)?
  private var deviceDiscoveredHandler: (@Sendable (UUID, String?, Int) -> Void)?

  public init() {}

  public func isDeviceConnectedToSystem(_ deviceID: UUID) -> Bool {
    isDeviceConnectedToSystemCalls.append(deviceID)
    if let handler = isDeviceConnectedToSystemHandler {
      return handler(deviceID)
    }
    return stubbedIsDeviceConnectedToSystem
  }

  public func systemConnectedPeripheralIDs() -> [UUID] {
    []
  }

  public func activate() {
    activateCallCount += 1
  }

  public func setBluetoothPoweredOnHandler(_ handler: @escaping @Sendable () -> Void) {
    bluetoothPoweredOnHandler = handler
  }

  public func setBluetoothStateChangeHandler(_ handler: @escaping @Sendable (CBManagerState) -> Void) {
    bluetoothStateChangeHandler = handler
  }

  public func setDeviceDiscoveredHandler(_ handler: @escaping @Sendable (UUID, String?, Int) -> Void) {
    deviceDiscoveredHandler = handler
  }

  public func startScanning() {
    startScanningCallCount += 1
    isScanning = true
  }

  public func stopScanning() {
    stopScanningCallCount += 1
    isScanning = false
  }

  public private(set) var shutdownCallCount = 0
  public private(set) var appDidEnterBackgroundCallCount = 0
  public private(set) var appDidBecomeActiveCallCount = 0
  private var onEnterBackground: (@Sendable () async -> Void)?
  private var onBecomeActive: (@Sendable () async -> Void)?

  public func shutdown() {
    shutdownCallCount += 1
  }

  public func setLifecycleHandlers(
    enterBackground: (@Sendable () async -> Void)? = nil,
    becomeActive: (@Sendable () async -> Void)? = nil
  ) {
    onEnterBackground = enterBackground
    onBecomeActive = becomeActive
  }

  public func appDidEnterBackground() async {
    appDidEnterBackgroundCallCount += 1
    await onEnterBackground?()
  }

  public func appDidBecomeActive() async {
    appDidBecomeActiveCallCount += 1
    await onBecomeActive?()
  }

  public func reset() {
    stubbedIsConnected = false
    stubbedIsAutoReconnecting = false
    stubbedConnectedDeviceID = nil
    stubbedLinkDiagnostics = BLELinkDiagnostics(
      centralState: "poweredOn", phase: .idle, peripheralState: nil
    )
    stubbedIsBluetoothPoweredOff = false
    stubbedIsDeviceConnectedToSystem = false
    isDeviceConnectedToSystemHandler = nil
    releasesOwnershipAfterNextConnectedIDRead = false
    activateCallCount = 0
    isDeviceConnectedToSystemCalls = []
    startScanningCallCount = 0
    stopScanningCallCount = 0
    isScanning = false
    appDidEnterBackgroundCallCount = 0
    appDidBecomeActiveCallCount = 0
    onEnterBackground = nil
    onBecomeActive = nil
    bluetoothPoweredOnHandler = nil
    bluetoothStateChangeHandler = nil
    deviceDiscoveredHandler = nil
  }

  public func simulateBluetoothPoweredOn() {
    bluetoothPoweredOnHandler?()
  }

  public func simulateBluetoothStateChange(_ state: CBManagerState) {
    bluetoothStateChangeHandler?(state)
  }

  public func simulateDiscoveredDevice(id: UUID, name: String? = nil, rssi: Int) {
    deviceDiscoveredHandler?(id, name, rssi)
  }
}

public extension MockBLEStateMachine {
  func setStubbedIsConnected(_ value: Bool) {
    stubbedIsConnected = value
  }

  func setStubbedIsAutoReconnecting(_ value: Bool) {
    stubbedIsAutoReconnecting = value
  }

  func setStubbedIsDeviceConnectedToSystem(_ value: Bool) {
    stubbedIsDeviceConnectedToSystem = value
  }

  func setIsDeviceConnectedToSystemHandler(_ handler: sending (@Sendable (UUID) -> Bool)?) {
    isDeviceConnectedToSystemHandler = handler
  }

  func setStubbedIsBluetoothPoweredOff(_ value: Bool) {
    stubbedIsBluetoothPoweredOff = value
  }

  func releaseOwnershipAfterNextConnectedDeviceIDRead() {
    releasesOwnershipAfterNextConnectedIDRead = true
  }

  func setStubbedPhase(_ value: BLEPhaseKind) {
    stubbedLinkDiagnostics = BLELinkDiagnostics(
      centralState: stubbedLinkDiagnostics.centralState,
      phase: value,
      peripheralState: stubbedLinkDiagnostics.peripheralState
    )
  }

  func setStubbedConnectedDeviceID(_ value: UUID?) {
    stubbedConnectedDeviceID = value
  }
}
