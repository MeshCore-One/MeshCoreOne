#if canImport(UIKit)
  import AccessorySetupKit
#endif
import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

#if canImport(UIKit)
  @Suite("DangerZone Forget cancellation")
  @MainActor
  struct DangerZoneViewModelForgetTests {
    @Test
    func `declining Remove Accessory does not set errorMessage`() async throws {
      let container = try PersistenceStore.createContainer(inMemory: true)
      let suiteName = "test.\(UUID().uuidString)"
      let defaults = try #require(UserDefaults(suiteName: suiteName))
      defer { UserDefaults().removePersistentDomain(forName: suiteName) }

      let deviceID = UUID()
      let radio = TestRadioTransport(publicKey: Data(repeating: 0x01, count: 32), nodeName: "TestDevice")
      let mockASK = MockAccessorySetupKitService()
      mockASK.isSessionActive = true
      mockASK.setPairedAccessories([
        ASAccessory(bluetoothIdentifier: deviceID, displayName: "Radio")
      ])
      mockASK.removeAccessoryError = NSError(
        domain: ASError.errorDomain,
        code: ASError.Code.userCancelled.rawValue
      )

      let manager = ConnectionManager(
        modelContainer: container,
        defaults: defaults,
        stateMachine: MockBLEStateMachine(),
        transport: radio,
        pairing: mockASK
      )
      defer {
        Task { @MainActor in
          _ = await manager.disconnect(reason: .userInitiated)
          container.shutdown()
        }
      }
      _ = try await manager.connect(to: deviceID)
      let device = try #require(manager.connectedDevice)

      let viewModel = DangerZoneViewModel()
      viewModel.configure(
        settingsService: { nil },
        connectedDevice: { device },
        connectionManager: manager
      )

      let dismissed = await viewModel.forgetDevice(deleteData: false)

      #expect(dismissed == false)
      #expect(viewModel.errorMessage == nil)
      #expect(manager.connectionState == .ready)
      #expect(manager.connectedDevice?.bluetoothPeripheralID == deviceID)
      #expect(manager.connectionIntent.wantsConnection)
    }
  }
#endif
