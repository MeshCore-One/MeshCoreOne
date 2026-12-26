@testable import MC1
@testable import MC1Services
import SwiftUI
import Testing

@Suite("LocationSettingsSection", .serialized, .timeLimit(.minutes(1)))
@MainActor
struct LocationSettingsSectionTests {
  private struct HostView: View {
    let appState: AppState
    @State var showingLocationPicker = false

    var body: some View {
      Form {
        LocationSettingsSection(showingLocationPicker: $showingLocationPicker)
      }
      .environment(\.appState, appState)
    }
  }

  @Test
  func `opening LocationSettingsSection on hardware GPS radio with share policy sends no BLE writes`() async throws {
    let suite = "LocationSettingsSectionTests.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let container = try PersistenceStore.createContainer(inMemory: true)
    defer { container.shutdown() }

    let deviceID = UUID()
    let radioID = UUID()
    let publicKey = Data(repeating: 0x31, count: ProtocolLimits.publicKeySize)
    let radio = ConnectionTestRadioTransport(publicKey: publicKey)
    await radio.setAdvertLocationPolicy(AdvertLocationPolicy.share.rawValue)
    await radio.setResponsePackets(
      for: .getCustomVars,
      packets: [makeCustomVarsPacket("gps:1")]
    )
    let pairing = MockAccessorySetupKitService()
    pairing.isSessionActive = false
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      transport: radio,
      pairing: AccessorySetupPairingService(accessorySetupKit: pairing, requiresActiveSession: false)
    )
    let device = DeviceDTO.testFixture(
      id: deviceID,
      radioID: radioID,
      publicKey: publicKey,
      nodeName: "FieldGPS",
      advertLocationPolicy: AdvertLocationPolicy.share.rawValue,
      connectionMethods: [.bluetooth(peripheralUUID: deviceID, displayName: nil)]
    )
    try await manager.persistenceStore.saveDevice(device)
    let preferenceStore = DevicePreferenceStore(userDefaults: defaults)
    preferenceStore.setAutoUpdateLocationEnabled(true, radioID: device.radioID)
    preferenceStore.setGPSSource(.device, radioID: device.radioID)

    let appState = AppState(
      modelContainer: container,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: manager
    )
    defer { appState.shutdown() }
    _ = try await manager.connect(to: deviceID)

    let host = try HostedWindow(
      frame: CGRect(x: 0, y: 0, width: 390, height: 844),
      root: HostView(appState: appState)
    )
    defer { host.close() }
    host.layout()

    try await waitUntil("LocationSettingsSection should read custom vars on appear") {
      await radio.sentData.contains { $0.first == CommandCode.getCustomVars.rawValue }
    }
    try await Task.sleep(for: .milliseconds(100))

    let sent = await radio.sentData
    #expect(!sent.contains { $0.first == CommandCode.setOtherParams.rawValue })
    #expect(!sent.contains { $0.first == CommandCode.setCustomVar.rawValue })
    #expect(appState.connectedDevice?.advertLocationPolicyMode == .share)
  }

  private func makeCustomVarsPacket(_ pairs: String) -> Data {
    Data([ResponseCode.customVars.rawValue]) + Data(pairs.utf8)
  }
}
