#if canImport(UIKit)
  import AccessorySetupKit
#endif
import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

#if canImport(UIKit)
  @Suite("AppState Remove and Retry")
  @MainActor
  struct RemoveFailedPairingTests {
    @Test(arguments: [false, true])
    func `declining removal preserves the current radio and failure episode`(hasWiFi: Bool) async throws {
      try await withHarness(hasWiFi: hasWiFi) { harness in
        harness.pairing.removeAccessoryError = NSError(
          domain: ASError.errorDomain,
          code: ASError.Code.userCancelled.rawValue
        )

        let operation = try #require(harness.appState.removeFailedPairingAndRetry())
        await operation.value

        let peripheralID = try #require(harness.device.bluetoothPeripheralID)
        #expect(harness.pairing.removeAccessoryCallCount == 1)
        #expect(harness.pairing.accessory(for: peripheralID) != nil)
        #expect(await harness.transport.disconnectCount == 0)
        let saved = try #require(await harness.manager.persistenceStore.fetchDevice(bluetoothPeripheralID: peripheralID))
        #expect(saved.radioID == harness.device.radioID)
        #expect(saved.connectionMethods == harness.device.connectionMethods)
        #expect(harness.manager.connectedDevice?.radioID == harness.device.radioID)
        #expect(harness.manager.connectedDevice?.connectionMethods == harness.device.connectionMethods)
        #expect(harness.manager.lastConnectedDeviceID == peripheralID)
        #expect(harness.manager.lastConnectedRadioID == harness.device.radioID)
        #expect(harness.manager.connectionIntent.wantsConnection)
        #expect(harness.appState.connectionUI.connectionAlert.pairingFailure?.deviceID == peripheralID)
        #expect(!harness.appState.isRecoveringPairing)
        #expect(harness.pairing.showPickerCallCount == 0)
      }
    }

    @Test(arguments: [false, true])
    func `confirmed removal preserves the radio partition and opens the picker`(hasWiFi: Bool) async throws {
      try await withHarness(hasWiFi: hasWiFi) { harness in
        let peripheralID = try #require(harness.device.bluetoothPeripheralID)
        harness.pairing.setPickerResult(.failure(AccessorySetupKitError.pickerDismissed))
        let operation = try #require(harness.appState.removeFailedPairingAndRetry())
        await operation.value

        #expect(harness.pairing.removeAccessoryCallCount == 1)
        #expect(harness.pairing.accessory(for: peripheralID) == nil)
        #expect(await harness.transport.disconnectCount == 1)
        let saved = try #require(await harness.manager.persistenceStore.fetchDevice(publicKey: harness.device.publicKey))
        #expect(saved.radioID == harness.device.radioID)
        if hasWiFi {
          #expect(saved.radioID == harness.device.radioID)
          #expect(saved.connectionMethods == harness.device.connectionMethods.filter(\.isWiFi))
        } else {
          #expect(saved.pairingState == .ghost)
          #expect(saved.bluetoothPeripheralID == nil)
          #expect(saved.connectionMethods.isEmpty)
          #expect(harness.manager.lastConnectedDeviceID == nil)
        }
        #expect(harness.appState.connectionUI.connectionAlert.pairingFailure == nil)
        #expect(!harness.appState.isRecoveringPairing)
        #expect(harness.pairing.showPickerCallCount == 1)
      }
    }

    @Test
    func `a new same-device failure episode survives an older successful removal`() async throws {
      try await withHarness(hasWiFi: false) { harness in
        let gate = AsyncStream<Void>.makeStream()
        defer { gate.continuation.finish() }
        harness.pairing.beforeRemovalResult = {
          for await _ in gate.stream {
            break
          }
        }
        let operation = try #require(harness.appState.removeFailedPairingAndRetry())
        do {
          try await waitUntil("removal confirmation should be pending") {
            harness.pairing.removeAccessoryCallCount == 1
          }
        } catch {
          gate.continuation.finish()
          await operation.value
          throw error
        }
        harness.appState.connectionUI.presentPairingFailure(
          .connectionFailed(deviceID: harness.device.id, underlying: BLEError.authenticationFailed)
        )
        let episodeID = try #require(harness.appState.connectionUI.connectionAlert.pairingFailure?.episodeID)
        gate.continuation.finish()
        await operation.value
        let failure = try #require(harness.appState.connectionUI.connectionAlert.pairingFailure)
        #expect(failure.episodeID == episodeID)
        #expect(failure.deviceID == harness.device.id)
        #expect(!harness.appState.isRecoveringPairing)
        #expect(harness.pairing.showPickerCallCount == 0)
      }
    }

    @MainActor
    private struct Harness {
      let appState: AppState
      let device: DeviceDTO
      let transport: TestRadioTransport
      let pairing: MockAccessorySetupKitService
      let suiteName: String

      var manager: ConnectionManager {
        appState.connectionManager
      }

      func cleanup() async {
        await appState.disconnect(reason: .userInitiated)
        appState.shutdown()
        UserDefaults().removePersistentDomain(forName: suiteName)
      }
    }

    private func withHarness(hasWiFi: Bool, _ body: @MainActor (Harness) async throws -> Void) async throws {
      let harness = try await makeHarness(hasWiFi: hasWiFi)
      do {
        try await body(harness)
      } catch {
        await harness.cleanup()
        throw error
      }
      await harness.cleanup()
    }

    private func makeHarness(hasWiFi: Bool) async throws -> Harness {
      let suiteName = "test.remove-retry.\(UUID().uuidString)"
      let defaults = try #require(UserDefaults(suiteName: suiteName))
      let deviceID = UUID()
      var methods: [ConnectionMethod] = [.bluetooth(peripheralUUID: deviceID, displayName: "Radio")]
      if hasWiFi {
        methods.append(.wifi(host: "radio.test", port: 5678, displayName: "Radio"))
      }
      let publicKey = Data(repeating: 0xA1, count: ProtocolLimits.publicKeySize)
      let device = try DeviceDTO.testFixture(
        radioID: TestRustSeed.canonicalRadioID(publicKey: publicKey),
        publicKey: publicKey,
        nodeName: "Radio",
        pairingState: .paired,
        connectionMethods: methods
      )
      let container = try TestRustSeed.openContainer(devices: [device])
      let pairing = MockAccessorySetupKitService()
      let transport = TestRadioTransport(publicKey: device.publicKey)
      let manager = ConnectionManager(
        modelContainer: container,
        defaults: defaults,
        stateMachine: MockBLEStateMachine(),
        transport: transport,
        pairing: pairing
      )
      pairing.setPairedAccessories([ASAccessory(bluetoothIdentifier: deviceID, displayName: device.nodeName)])
      let appState = AppState(
        modelContainer: container,
        isPlaceholder: true,
        defaults: defaults,
        injectedConnectionManager: manager
      )
      do {
        _ = try await manager.connect(to: deviceID)
        let connected = try #require(manager.connectedDevice)
        #expect(connected.radioID == device.radioID)
        appState.connectionUI.presentPairingFailure(
          .connectionFailed(deviceID: deviceID, underlying: BLEError.authenticationFailed)
        )
        return Harness(appState: appState, device: connected, transport: transport, pairing: pairing, suiteName: suiteName)
      } catch {
        await appState.disconnect(reason: .userInitiated)
        appState.shutdown()
        defaults.removePersistentDomain(forName: suiteName)
        throw error
      }
    }
  }
#endif
