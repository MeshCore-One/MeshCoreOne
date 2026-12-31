import AccessorySetupKit
import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Pairing recovery ownership", .serialized, .timeLimit(.minutes(1)))
@MainActor
struct PairingRecoveryOwnershipTests {
  @Test(arguments: [false, true])
  func `confirmed removal opens the picker without another foreground event`(hasWiFi: Bool) async throws {
    try await withHarness(hasWiFi: hasWiFi) { env in
      let operation = try #require(env.app.removeFailedPairingAndRetry())
      await operation.value

      #expect(env.picker.showPickerCallCount == 1)
      #expect(!env.app.connectionUI.isBusy)
      #expect(!env.manager.isPairingFlowActive)
      #expect(!env.app.connectionUI.connectionAlert.isPresented)
      let saved = try #require(await env.manager.persistenceStore.fetchDevice(publicKey: env.device.publicKey))
      #expect(saved.radioID == env.device.radioID)
      #expect(saved.connectionMethods == env.device.connectionMethods.filter(\.isWiFi))
    }
  }

  @Test
  func `a system removal error preserves the failure episode and shows the error`() async throws {
    try await withHarness { env in
      let episode = try #require(env.app.connectionUI.connectionAlert.pairingFailure?.episodeID)
      let previous = try #require(env.manager.currentConnection)
      env.picker.removeAccessoryError = NSError(domain: "RemovalFailure", code: 1)
      let operation = try #require(env.app.removeFailedPairingAndRetry())
      await operation.value

      #expect(env.app.connectionUI.connectionAlert.isPresented)
      let failure = try #require(env.app.connectionUI.connectionAlert.pairingFailure)
      #expect(failure.deviceID == env.device.bluetoothPeripheralID)
      #expect(failure.episodeID == episode)
      #expect(env.picker.showPickerCallCount == 0)
      #expect(env.manager.isCurrent(previous))
      #expect(!env.app.isRecoveringPairing)
      #expect(!env.manager.isPairingFlowActive)
    }
  }

  @Test
  func `re-pairing presentation outlives busy work and clears for a live successor`() async throws {
    try await withHarness { env in
      env.picker.setPickerResult(.failure(AccessorySetupKitError.pickerRestricted))
      let operation = try #require(env.app.removeFailedPairingAndRetry())
      await operation.value
      #expect(env.app.shouldCompleteFreshPairingOnForeground)
      #expect(!env.app.connectionUI.isBusy)
      #expect(env.app.isRecoveringPairing)
      #expect(env.manager.isPairingFlowActive)
      env.app.startDeviceScan()
      #expect(env.app.isRecoveringPairing)
      #expect(env.picker.showPickerCallCount == 1)

      let result = try await env.manager.connectViaWiFi(host: "successor.local", port: 4242)
      #expect(env.manager.isCurrent(result))
      await env.app.handleReturnToForeground()
      #expect(!env.app.isRecoveringPairing)
      #expect(!env.manager.isPairingFlowActive)
      #expect(!env.app.connectionUI.isBusy)
      #expect(!env.app.shouldCompleteFreshPairingOnForeground)
      #expect(env.picker.showPickerCallCount == 1)
      #expect(env.manager.isCurrent(result))
    }
  }

  @Test
  func `scan during removal keeps the failure episode and admits one picker`() async throws {
    try await withHarness { env in
      let gate = AsyncStream<Void>.makeStream()
      defer { gate.continuation.finish() }
      env.picker.beforeRemovalResult = {
        for await _ in gate.stream {
          break
        }
      }
      let episode = try #require(env.app.connectionUI.connectionAlert.pairingFailure?.episodeID)
      let operation = try #require(env.app.removeFailedPairingAndRetry())
      try await waitUntil("system removal must own its confirmation") { env.picker.removeAccessoryCallCount == 1 }

      env.app.startDeviceScan()
      let failure = try #require(env.app.connectionUI.connectionAlert.pairingFailure)
      #expect(failure.deviceID == env.device.bluetoothPeripheralID)
      #expect(failure.episodeID == episode)
      #expect(env.picker.showPickerCallCount == 0)
      gate.continuation.finish()
      await operation.value
      #expect(env.picker.showPickerCallCount == 1)
      #expect(!env.app.connectionUI.isBusy)
      #expect(!env.manager.isPairingFlowActive)
    }
  }

  @Test
  func `a real successor discards a pending foreground picker retry`() async throws {
    try await withHarness(connected: false) { env in
      env.picker.setPickerResult(.failure(AccessorySetupKitError.pickerRestricted))
      env.app.startDeviceScan()
      try await waitUntil("picker rejection must arm its scoped retry") {
        env.app.shouldCompleteFreshPairingOnForeground && !env.app.connectionUI.isBusy
      }
      let result = try await env.manager.connectViaWiFi(host: "successor.local", port: 4242)
      guard case let .operational(successor) = result else {
        Issue.record("the replacement must install a real operational connection")
        return
      }
      await env.app.handleReturnToForeground()
      try await waitUntil("the obsolete foreground flow must settle") {
        !env.app.shouldCompleteFreshPairingOnForeground && !env.app.connectionUI.isBusy
      }

      #expect(env.picker.showPickerCallCount == 1)
      #expect(env.manager.isCurrent(successor))
      #expect(!env.manager.isPairingFlowActive)
      #expect(!env.app.connectionUI.connectionAlert.isPresented)
      #expect(try await env.manager.services?.settingsService.getTime() != nil)
    }
  }

  @Test
  func `a replacement scan joins the previous picker before presenting another`() async throws {
    try await withHarness(connected: false) { env in
      let gate = AsyncStream<Void>.makeStream()
      defer { gate.continuation.finish() }
      env.picker.beforePickerResultAsync = {
        if env.picker.showPickerCallCount == 1 {
          for await _ in gate.stream {
            break
          }
        }
      }
      env.app.startDeviceScan()
      try await waitUntil("the first scan must enter the actual picker") { env.picker.showPickerCallCount == 1 }
      env.app.startDeviceScan()
      gate.continuation.finish()
      try await waitUntil("the new scan must present after the first unwinds") {
        env.picker.showPickerCallCount == 2 && !env.app.connectionUI.isBusy
      }
      #expect(!env.manager.isPairingFlowActive)
      #expect(!env.app.connectionUI.connectionAlert.isPresented)
    }
  }

  @Test
  func `cancelling an explicit switch keeps the previous operational connection`() async throws {
    try await withHarness { env in
      let previous = try #require(env.manager.currentConnection)
      env.app.startDeviceScan()
      try await waitUntil("the cancelled picker must settle") {
        env.picker.showPickerCallCount == 1 && !env.app.connectionUI.isBusy
      }
      #expect(env.manager.isCurrent(previous))
      #expect(env.manager.connectedDevice?.radioID == env.device.radioID)
      #expect(!env.manager.isPairingFlowActive)
      #expect(!env.app.connectionUI.connectionAlert.isPresented)
      #expect(try await env.manager.services?.settingsService.getTime() != nil)
    }
  }

  @Test
  func `an obsolete delayed retry releases its claim without clearing newer busy state`() async throws {
    try await withHarness(connected: false) { env in
      env.picker.setPickerResult(.failure(AccessorySetupKitError.pickerRestricted))
      env.app.startDeviceScan()
      try await waitUntil("the first picker must leave a pending retry") {
        env.app.shouldCompleteFreshPairingOnForeground && !env.app.connectionUI.isBusy
      }
      let next = env.app.connectionUI.beginConnectionAction()
      defer { env.app.connectionUI.finishConnectionAction(next) }
      try await waitUntil("the delayed retry must release the obsolete pairing claim") {
        !env.manager.isPairingFlowActive
      }
      #expect(env.app.connectionUI.isCurrentConnectionAction(next))
      #expect(env.app.connectionUI.isBusy)
      #expect(!env.app.shouldCompleteFreshPairingOnForeground)
      #expect(env.picker.showPickerCallCount == 1)
    }
  }

  @Test
  func `cancelling an admitted pairing lets the next scan start`() async throws {
    try await withHarness(connected: false) { env in
      let deviceID = UUID()
      env.picker.setPickerResult(.success(deviceID))
      await env.ble.holdConnect()
      env.app.startDeviceScan()
      try await waitUntil("pairing must reach the held connect") {
        env.manager.isPairingInProgress && env.manager.connectionState == .connecting
          && env.manager.admittedPairingRequestID != nil
      }
      try await waitUntil("the transport connect must be held") { await env.ble.connectIsHeld }

      env.app.cancelDeviceScanAttempt()
      try await waitUntil("cancel must disconnect the admitted pairing") {
        env.manager.connectionIntent == .userDisconnected
      }
      await env.ble.releaseConnect()
      try await waitUntil("the cancelled pairing must leave the in-progress latch") {
        !env.manager.isPairingInProgress && !env.app.connectionUI.isBusy
          && env.manager.connectionState == .disconnected
          && !env.app.connectionUI.connectionAlert.isPresented
      }

      env.picker.setPickerResult(.failure(AccessorySetupKitError.pickerDismissed))
      env.app.startDeviceScan()
      try await waitUntil("the next scan must present instead of reporting pairing in progress") {
        env.picker.showPickerCallCount == 2 && !env.app.connectionUI.isBusy
          && !env.manager.isPairingInProgress && !env.app.connectionUI.connectionAlert.isPresented
      }
    }
  }

  private func withHarness(
    connected: Bool = true,
    hasWiFi: Bool = false,
    _ body: @MainActor (Harness) async throws -> Void
  ) async throws {
    let env = try await Harness(connected: connected, hasWiFi: hasWiFi)
    do {
      try await body(env)
    } catch {
      await env.close()
      throw error
    }
    await env.close()
  }

  @MainActor
  private final class Harness {
    let app: AppState
    let manager: ConnectionManager
    let picker = MockAccessorySetupKitService(requiresActiveSession: false)
    let ble = TestRadioTransport(publicKey: Data(repeating: 0xA1, count: ProtocolLimits.publicKeySize))
    let wifi = TestRadioTransport(publicKey: Data(repeating: 0xB2, count: ProtocolLimits.publicKeySize))
    let device: DeviceDTO
    private let suite = "test.pairing-recovery.\(UUID())"

    init(connected: Bool, hasWiFi: Bool) async throws {
      let defaults = try #require(UserDefaults(suiteName: suite))
      defaults.set(false, forKey: AppStorageKey.hasCompletedOnboarding.rawValue)
      let deviceID = UUID()
      var methods: [ConnectionMethod] = [.bluetooth(peripheralUUID: deviceID, displayName: "Radio")]
      if hasWiFi { methods.append(.wifi(host: "radio.local", port: 4242, displayName: nil)) }
      device = try DeviceDTO.testFixture(
        radioID: TestRustSeed.canonicalRadioID(publicKey: ble.publicKey),
        publicKey: ble.publicKey,
        nodeName: "Radio",
        connectionMethods: methods
      )
      let container = if connected {
        try TestRustSeed.openContainer(devices: [device])
      } else {
        try PersistenceStore.createContainer(inMemory: true)
      }
      if connected {
        picker.setPairedAccessories([ASAccessory(bluetoothIdentifier: deviceID, displayName: "Radio")])
      }
      picker.isSessionActive = false
      picker.setPickerResult(.failure(AccessorySetupKitError.pickerDismissed))
      let wifi = wifi
      manager = ConnectionManager(
        modelContainer: container, defaults: defaults, stateMachine: MockBLEStateMachine(), transport: ble,
        pairing: picker,
        makeWiFiTransport: { wifi }
      )
      app = AppState(modelContainer: container, isPlaceholder: true, defaults: defaults, injectedConnectionManager: manager)
      if connected {
        let result = try await manager.connect(to: deviceID)
        #expect(manager.isCurrent(result))
        app.connectionUI.presentPairingFailure(
          .connectionFailed(deviceID: deviceID, underlying: BLEError.authenticationFailed)
        )
      }
    }

    func close() async {
      picker.beforePickerResultAsync = nil
      picker.beforeRemovalResult = nil
      await ble.releaseAllGates()
      await wifi.releaseAllGates()
      _ = await app.disconnect(reason: .userInitiated)
      app.tearDownAppStateSessionState()
      app.shutdown()
      await manager.retirementTask?.value
      UserDefaults().removePersistentDomain(forName: suite)
    }
  }
}
