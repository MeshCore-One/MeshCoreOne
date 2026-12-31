#if canImport(UIKit)
  import AccessorySetupKit
#endif
import Foundation
@testable import MC1Services
@testable import MC1TestSupport
import Testing

#if canImport(UIKit)
  @Suite("Connect Device Delete forgets ASK")
  @MainActor
  struct ConnectionManagerDeleteDeviceTests {
    @Test
    func `deleteDevice removes the ASK accessory then demotes the row`() async throws {
      let deviceID = UUID()
      let publicKey = Data(repeating: 0xA1, count: 32)
      let device = makeDevice(id: deviceID, publicKey: publicKey)
      let env = try makeEnvironment(devices: [device])
      defer { env.cleanup() }

      env.mockASK.setPairedAccessories([
        ASAccessory(bluetoothIdentifier: deviceID, displayName: "Radio")
      ])

      try await env.manager.deleteDevice(radioID: device.radioID)

      #expect(env.mockASK.removeAccessoryCallCount == 1)
      #expect(env.mockASK.lastRemovedDeviceID == deviceID)
      #expect(env.mockASK.accessory(for: deviceID) == nil)
      #expect(try await env.manager.persistenceStore.fetchDevice(bluetoothPeripheralID: deviceID) == nil)
      let ghost = try await env.manager.persistenceStore.fetchDevice(publicKey: publicKey)
      #expect(ghost != nil)
      #expect(ghost?.bluetoothPeripheralID == nil)
      #expect(ghost?.pairingState == .ghost)
      #expect(ghost?.radioID == device.radioID)
      #expect(ghost?.connectionMethods.isEmpty == true)
    }

    @Test
    func `deleteDevice decline keeps the live radio connected`() async throws {
      let deviceID = UUID()
      let device = makeDevice(id: deviceID)
      let env = try makeEnvironment(devices: [device], publicKey: device.publicKey)
      defer { env.cleanup() }

      env.mockASK.setPairedAccessories([
        ASAccessory(bluetoothIdentifier: deviceID, displayName: "Radio")
      ])
      env.mockASK.removeAccessoryError = NSError(
        domain: ASError.errorDomain,
        code: ASError.Code.userCancelled.rawValue
      )
      _ = try await env.manager.connect(to: deviceID)

      try await #expect {
        try await env.manager.deleteDevice(radioID: device.radioID)
      } throws: { error in
        guard let pairingError = error as? DevicePairingError else { return false }
        if case .cancelled = pairingError { return true }
        return false
      }

      #expect(env.mockASK.removeAccessoryCallCount == 1)
      #expect(env.mockASK.accessory(for: deviceID) != nil)
      #expect(try await env.manager.persistenceStore.fetchDevice(bluetoothPeripheralID: deviceID)?.radioID == device.radioID)
      #expect(env.manager.connectionState == .ready)
      #expect(env.manager.connectedDevice?.bluetoothPeripheralID == deviceID)
      #expect(env.manager.connectionIntent.wantsConnection)
    }

    @Test
    func `deleteDevice with no ASK accessory still demotes`() async throws {
      let deviceID = UUID()
      let publicKey = Data(repeating: 0xA2, count: 32)
      let device = makeDevice(id: deviceID, publicKey: publicKey).copy {
        $0.connectionMethods = [.wifi(host: "10.0.0.2", port: 5000, displayName: "Home")]
      }
      let env = try makeEnvironment(devices: [device])
      defer { env.cleanup() }

      try await env.manager.deleteDevice(radioID: device.radioID)

      #expect(env.mockASK.removeAccessoryCallCount == 0)
      #expect(try await env.manager.persistenceStore.fetchDevice(bluetoothPeripheralID: deviceID) == nil)
      let ghost = try await env.manager.persistenceStore.fetchDevice(publicKey: publicKey)
      #expect(ghost?.pairingState == .ghost)
      #expect(ghost?.connectionMethods.isEmpty == true)
    }

    @Test
    func `deleteDevice of the live radio disconnects and clears user intent`() async throws {
      let deviceID = UUID()
      let device = makeDevice(id: deviceID)
      let env = try makeEnvironment(devices: [device], publicKey: device.publicKey)
      defer { env.cleanup() }

      env.mockASK.setPairedAccessories([
        ASAccessory(bluetoothIdentifier: deviceID, displayName: "Radio")
      ])
      _ = try await env.manager.connect(to: deviceID)

      try await env.manager.deleteDevice(radioID: device.radioID)

      #expect(env.manager.connectedDevice == nil)
      #expect(env.manager.connectionIntent.isUserDisconnected)
    }

    @Test
    func `deleteDevice of a sibling radio does not disconnect the live radio`() async throws {
      let liveID = UUID()
      let siblingID = UUID()
      let live = makeDevice(id: liveID, publicKey: Data(repeating: 0xB1, count: 32))
      let sibling = makeDevice(id: siblingID, publicKey: Data(repeating: 0xB2, count: 32))
      let env = try makeEnvironment(devices: [live, sibling], publicKey: live.publicKey)
      defer { env.cleanup() }

      env.mockASK.setPairedAccessories([
        ASAccessory(bluetoothIdentifier: liveID, displayName: "Live"),
        ASAccessory(bluetoothIdentifier: siblingID, displayName: "Sibling")
      ])
      _ = try await env.manager.connect(to: liveID)

      try await env.manager.deleteDevice(radioID: sibling.radioID)

      #expect(env.manager.connectedDevice?.bluetoothPeripheralID == liveID)
      #expect(env.manager.connectionIntent.wantsConnection)
      #expect(env.mockASK.accessory(for: liveID) != nil)
      #expect(env.mockASK.accessory(for: siblingID) == nil)
    }

    @Test
    func `deleteDevice of an in-flight connect tears down the attempt`() async throws {
      let deviceID = UUID()
      let device = makeDevice(id: deviceID)
      let env = try makeEnvironment(devices: [device], publicKey: device.publicKey)
      defer { env.cleanup() }

      env.mockASK.setPairedAccessories([
        ASAccessory(bluetoothIdentifier: deviceID, displayName: "Radio")
      ])
      await env.radio.holdReplies(for: .appStart)
      let connectTask = Task { try? await env.manager.connect(to: deviceID) }
      try await waitUntil("connect should enter connecting") {
        env.manager.connectionState == .connecting && env.manager.activeConnectionAttemptDeviceID == deviceID
      }

      try await env.manager.deleteDevice(radioID: device.radioID)
      await env.radio.releaseAllGates()
      _ = await connectTask.value

      #expect(env.manager.activeConnectionAttemptDeviceID == nil)
      #expect(env.manager.connectionState == .disconnected)
      #expect(env.manager.connectionIntent.isUserDisconnected)
      #expect(env.mockASK.accessory(for: deviceID) == nil)
    }

    private struct Environment {
      let manager: ConnectionManager
      let mockASK: MockAccessorySetupKitService
      let radio: TestRadioTransport
      let cleanup: () -> Void
    }

    private func makeEnvironment(
      devices: [DeviceDTO] = [],
      publicKey: Data = Data(repeating: 0x01, count: 32)
    ) throws -> Environment {
      let container = try TestRustSeed.openContainer(devices: devices)
      let suiteName = "test.\(UUID().uuidString)"
      let defaults = try #require(UserDefaults(suiteName: suiteName))
      defaults.removePersistentDomain(forName: suiteName)
      let mockASK = MockAccessorySetupKitService()
      mockASK.isSessionActive = true
      let radio = TestRadioTransport(publicKey: publicKey)
      let manager = ConnectionManager(
        modelContainer: container,
        defaults: defaults,
        stateMachine: MockBLEStateMachine(),
        transport: radio,
        pairing: mockASK
      )
      return Environment(
        manager: manager,
        mockASK: mockASK,
        radio: radio,
        cleanup: {
          Task { @MainActor in
            await radio.releaseAllGates()
            _ = await manager.disconnect(reason: .userInitiated)
            container.shutdown()
            UserDefaults().removePersistentDomain(forName: suiteName)
          }
        }
      )
    }

    private func makeDevice(
      id: UUID,
      publicKey: Data = Data(repeating: 0x01, count: 32)
    ) -> DeviceDTO {
      let canonicalRadioID = (try? TestRustSeed.canonicalRadioID(publicKey: publicKey)) ?? UUID()
      return DeviceDTO(
        radioID: canonicalRadioID,
        publicKey: publicKey,
        nodeName: "TestDevice",
        firmwareVersion: 9,
        firmwareVersionString: "v1.13.0",
        manufacturerName: "TestMfg",
        buildDate: "01 Jan 2025",
        maxContacts: 100,
        maxChannels: 8,
        frequency: 915_000,
        bandwidth: 250_000,
        spreadingFactor: 10,
        codingRate: 5,
        txPower: 20,
        maxTxPower: 20,
        latitude: 0,
        longitude: 0,
        blePin: 0,
        manualAddContacts: false,
        multiAcks: 2,
        telemetryModeBase: 2,
        telemetryModeLoc: 0,
        telemetryModeEnv: 0,
        advertLocationPolicy: 0,
        lastConnected: Date(),
        lastContactSync: 0,
        pairingState: .paired,
        ocvPreset: nil,
        customOCVArrayString: nil,
        connectionMethods: [.bluetooth(peripheralUUID: id, displayName: "Radio")]
      )
    }
  }
#endif
