#if canImport(UIKit)
  import AccessorySetupKit
#endif
import Foundation
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@MainActor
struct RadioEraseDiskTests {
  private enum PairingFailure: Error {
    case unavailable
  }

  @Test
  func `pending erase survives host reopen and finishes cleanup when pairing resumes`() async throws {
    let directory = FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-radio-erase-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: directory) }

    let publicKey = Data(repeating: 1, count: ProtocolLimits.publicKeySize)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: publicKey)
    let peripheralID = UUID()
    let radio = DeviceDTO.testFixture(
      radioID: radioID,
      publicKey: publicKey,
      nodeName: "Target",
      connectionMethods: [.bluetooth(peripheralUUID: peripheralID, displayName: "Target")]
    )
    let otherKey = Data(repeating: 2, count: ProtocolLimits.publicKeySize)
    let other = try DeviceDTO.testFixture(
      radioID: TestRustSeed.canonicalRadioID(publicKey: otherKey),
      publicKey: otherKey,
      nodeName: "Other",
      pairingState: .paired
    )

    do {
      let suite = "test.radio-erase.1.\(UUID().uuidString)"
      let defaults = try #require(UserDefaults(suiteName: suite))
      defer { defaults.removePersistentDomain(forName: suite) }

      let container = try TestRustSeed.openContainer(rootDirectory: directory, devices: [radio, other])
      defer { container.shutdown(removeDirectory: false) }
      let picker = MockAccessorySetupKitService(requiresActiveSession: false)
      picker.isSessionActive = true
      picker.setPairedAccessories([ASAccessory(bluetoothIdentifier: peripheralID, displayName: "Target")])
      picker.removeAccessoryError = PairingFailure.unavailable

      let manager = ConnectionManager(
        modelContainer: container,
        defaults: defaults,
        stateMachine: MockBLEStateMachine(),
        transport: MockMeshTransport(),
        pairing: picker
      )
      let store = manager.persistenceStore

      await #expect(throws: (any Error).self) {
        _ = try await manager.startRadioErase(radio, context: nil, isFactoryReset: true)
      }
      let pending = try await store.fetchPendingRadioErases()
      #expect(pending.count == 1)
      #expect(pending.first?.radioID == radio.radioID)
      #expect(pending.first?.isFactoryReset == true)
    }

    do {
      let suite = "test.radio-erase.2.\(UUID().uuidString)"
      let defaults = try #require(UserDefaults(suiteName: suite))
      defer { defaults.removePersistentDomain(forName: suite) }

      let container = try TestRustContainer(rootDirectory: directory)
      defer { container.shutdown(removeDirectory: false) }
      let picker = MockAccessorySetupKitService(requiresActiveSession: false)
      picker.isSessionActive = true
      picker.setPairedAccessories([ASAccessory(bluetoothIdentifier: peripheralID, displayName: "Target")])
      picker.removeAccessoryError = nil

      let manager = ConnectionManager(
        modelContainer: container,
        defaults: defaults,
        stateMachine: MockBLEStateMachine(),
        transport: MockMeshTransport(),
        pairing: picker
      )
      let reopened = manager.persistenceStore
      let target = try #require(try await reopened.fetchPendingRadioErases().first)
      #expect(target.radioID == radio.radioID)
      #expect(target.radioName == radio.nodeName)
      #expect(target.isFactoryReset == true)

      await manager.resumePendingRadioErases(pairingReady: true)
      try await waitUntil("pending radio erase should finish on reopen") {
        await (try? reopened.fetchPendingRadioErases().isEmpty) == true
      }

      #expect(try await reopened.fetchPendingRadioErases().isEmpty)
      #expect(try await reopened.fetchDevice(radioID: other.radioID) != nil)
    }
  }
}
