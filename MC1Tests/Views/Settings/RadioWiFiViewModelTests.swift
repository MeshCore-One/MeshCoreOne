import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("RadioWiFiViewModel")
@MainActor
struct RadioWiFiViewModelTests {
  @MainActor
  private final class Harness {
    var mock: TestRadioTransport
    var service: SettingsService?
    var connectionState: DeviceConnectionState = .ready
    var device: DeviceDTO?
    var transportType: TransportType?
    let viewModel = RadioWiFiViewModel()
    private var ownedContainers: [TestRustContainer] = []
    private var ownedBridges: [AppleRustEngineBridge] = []

    init(
      mock: TestRadioTransport,
      service: SettingsService,
      device: DeviceDTO,
      container: TestRustContainer,
      bridge: AppleRustEngineBridge,
      transportType: TransportType = .bluetooth
    ) {
      self.mock = mock
      self.service = service
      self.device = device
      self.transportType = transportType
      ownedContainers.append(container)
      ownedBridges.append(bridge)
      viewModel.configure(
        settingsService: { [weak self] in self?.service },
        connectionState: { [weak self] in self?.connectionState ?? .disconnected },
        connectedDevice: { [weak self] in self?.device },
        currentTransportType: { [weak self] in self?.transportType }
      )
    }

    deinit {
      let bridges = ownedBridges
      let containers = ownedContainers
      for bridge in bridges { bridge.close() }
      for container in containers { container.shutdown() }
    }

    func connectService(
      mock: TestRadioTransport,
      radioID: UUID,
      firmwareVersion: UInt8 = 14
    ) async throws -> SettingsService {
      let deviceID = UUID()
      let seeded = Self.makeDevice(radioID: radioID, firmwareVersion: firmwareVersion).copy {
        $0.id = deviceID
        $0.connectionMethods = [.bluetooth(peripheralUUID: deviceID, displayName: nil)]
      }
      let container = try TestRustSeed.openContainer(devices: [seeded], clock: TestRustClock())
      let (bridge, resolvedRadioID) = try await container.connectTestRadio(mock, deviceID: deviceID)
      ownedContainers.append(container)
      ownedBridges.append(bridge)
      return SettingsService(host: container.host, radioID: resolvedRadioID)
    }

    static func make(
      radioID: UUID = UUID(),
      firmwareVersion: UInt8 = 14,
      transportType: TransportType = .bluetooth
    ) async -> Harness {
      let mock = TestRadioTransport(firmwareVersion: firmwareVersion)
      let deviceID = UUID()
      let device = makeDevice(radioID: radioID, firmwareVersion: firmwareVersion).copy {
        $0.id = deviceID
        $0.connectionMethods = [.bluetooth(peripheralUUID: deviceID, displayName: nil)]
      }
      let container: TestRustContainer
      let bridge: AppleRustEngineBridge
      let resolvedRadioID: UUID
      do {
        container = try TestRustSeed.openContainer(devices: [device], clock: TestRustClock())
        (bridge, resolvedRadioID) = try await container.connectTestRadio(mock, deviceID: deviceID)
      } catch {
        preconditionFailure("Failed to connect test radio: \(error)")
      }
      let service = SettingsService(host: container.host, radioID: resolvedRadioID)
      return Harness(
        mock: mock,
        service: service,
        device: device,
        container: container,
        bridge: bridge,
        transportType: transportType
      )
    }

    static func makeDevice(radioID: UUID, firmwareVersion: UInt8) -> DeviceDTO {
      DeviceDTO(
        id: UUID(),
        radioID: radioID,
        publicKey: Data(repeating: 0x01, count: 32),
        nodeName: "TestRadio",
        firmwareVersion: firmwareVersion,
        firmwareVersionString: "1.15.0",
        manufacturerName: "TestBoard",
        buildDate: "2026-01-01",
        maxContacts: 100,
        maxChannels: 8,
        frequency: 869_525,
        bandwidth: 250_000,
        spreadingFactor: 11,
        codingRate: 5,
        txPower: 20,
        maxTxPower: 22,
        latitude: 0,
        longitude: 0,
        blePin: 0,
        clientRepeat: false,
        pathHashMode: 0,
        manualAddContacts: false,
        autoAddConfig: 0,
        autoAddMaxHops: 0,
        multiAcks: 0,
        telemetryModeBase: 0,
        telemetryModeLoc: 0,
        telemetryModeEnv: 0,
        advertLocationPolicy: 0,
        lastConnected: Date(),
        lastContactSync: 0,
        isActive: true,
        ocvPreset: nil,
        customOCVArrayString: nil,
        connectionMethods: []
      )
    }

    func seedSupportedStatus(
      enabled: Bool = true,
      ssid: String = "HomeNet",
      connected: Bool = true,
      ip: String = "10.0.0.8"
    ) async {
      await mock.setCLIReplyQueue([
        enabled ? "> 1" : "> 0",
        ssid.isEmpty ? "> (not set)" : "> \(ssid)",
        connected ? "> connected" : "> disconnected",
        ip.isEmpty ? "> (not connected)" : "> \(ip)"
      ])
    }
  }

  @Test
  func `load populates supported WiFi status and hides unsupported or legacy firmware`() async {
    let supported = await Harness.make()
    await supported.seedSupportedStatus()

    await supported.viewModel.load()

    #expect(supported.viewModel.showsSection)
    #expect(supported.viewModel.wifiSettingsSupport == .supported)
    #expect(supported.viewModel.wifiEnabled)
    #expect(supported.viewModel.networkName == "HomeNet")
    #expect(supported.viewModel.networkValue == "HomeNet")
    #expect(supported.viewModel.statusConnected)
    #expect(supported.viewModel.statusValue == L10n.Settings.RadioWiFi.Status.connected)
    #expect(supported.viewModel.ipAddress == "10.0.0.8")
    #expect(supported.viewModel.canClear)
    #expect(!supported.viewModel.rebootPending)
    #expect(supported.viewModel.errorMessage == nil)

    let unsupported = await Harness.make()
    await unsupported.mock.setCLIReply("Unknown command")
    await unsupported.viewModel.load()

    #expect(!unsupported.viewModel.showsSection)
    #expect(unsupported.viewModel.wifiSettingsSupport == .unavailable)
    #expect(unsupported.viewModel.errorMessage == nil)

    let legacy = await Harness.make(firmwareVersion: 13)
    await legacy.viewModel.load()

    #expect(!legacy.viewModel.showsSection)
    #expect(legacy.viewModel.wifiSettingsSupport == .unknown)
    #expect(await legacy.mock.runCliCommandCalls.isEmpty)
  }

  @Test
  func `toggling WiFi enabled writes over BLE and requires confirmation over WiFi`() async {
    let ble = await Harness.make(transportType: .bluetooth)
    await ble.seedSupportedStatus(enabled: true)
    await ble.viewModel.load()
    await ble.mock.setCLIReply("> OK")

    await ble.viewModel.setWiFiEnabled(false)

    #expect(!ble.viewModel.wifiEnabled)
    #expect(ble.viewModel.rebootPending)
    #expect(await ble.mock.runCliCommandCalls.last == "set wifi.enabled 0")

    let wifi = await Harness.make(transportType: .wifi)
    await wifi.seedSupportedStatus(enabled: true)
    await wifi.viewModel.load()
    let callsBeforeDisable = await wifi.mock.runCliCommandCalls.count

    await wifi.viewModel.setWiFiEnabled(false)

    #expect(wifi.viewModel.showingWiFiWarning)
    #expect(wifi.viewModel.wifiEnabled)
    #expect(await wifi.mock.runCliCommandCalls.count == callsBeforeDisable)

    await wifi.mock.setCLIReply("> OK")
    await wifi.viewModel.confirmFromAlert(.wifiWarning).value

    #expect(!wifi.viewModel.showingWiFiWarning)
    #expect(!wifi.viewModel.wifiEnabled)
    #expect(wifi.viewModel.rebootPending)
    #expect(await wifi.mock.runCliCommandCalls.last == "set wifi.enabled 0")
  }

  @Test
  func `editor loads credentials, validates input, and saves changes`() async {
    let harness = await Harness.make(transportType: .bluetooth)
    await harness.seedSupportedStatus(ssid: "OldNet")
    await harness.viewModel.load()

    harness.viewModel.openEditor()
    #expect(harness.viewModel.editorOpen)
    #expect(harness.viewModel.needsEditorRead)

    await harness.mock.setCLIReplyQueue(["> OldNet", "> oldpass"])
    await harness.viewModel.loadEditor()

    #expect(!harness.viewModel.needsEditorRead)
    #expect(harness.viewModel.ssidField == "OldNet")
    #expect(harness.viewModel.passwordField == "oldpass")
    #expect(!harness.viewModel.canSave)

    harness.viewModel.ssidField = ""
    #expect(!harness.viewModel.canSave)
    #expect(harness.viewModel.editorFooter == L10n.Settings.RadioWiFi.Editor.emptyName)

    harness.viewModel.ssidField = String(repeating: "a", count: 33)
    #expect(!harness.viewModel.canSave)
    #expect(harness.viewModel.editorFooter == L10n.Settings.RadioWiFi.Editor.nameLength)

    harness.viewModel.ssidField = "NewNet"
    harness.viewModel.passwordField = String(repeating: "p", count: 64)
    #expect(!harness.viewModel.canSave)
    #expect(harness.viewModel.editorFooter == L10n.Settings.RadioWiFi.Editor.passwordLength)

    harness.viewModel.passwordField = "bad\0pass"
    #expect(!harness.viewModel.canSave)
    #expect(harness.viewModel.editorFooter == L10n.Settings.RadioWiFi.Editor.unsupportedCharacter)

    harness.viewModel.passwordField = "newpass"
    #expect(harness.viewModel.canSave)
    #expect(harness.viewModel.editorFooter == L10n.Settings.RadioWiFi.Editor.footer)

    await harness.mock.setCLIReplyQueue(["> OK", "> OK"])
    await harness.viewModel.requestSave()

    #expect(!harness.viewModel.editorOpen)
    #expect(harness.viewModel.networkName == "NewNet")
    #expect(harness.viewModel.rebootPending)
    #expect(await harness.mock.runCliCommandCalls.suffix(2) == [
      "set wifi.ssid NewNet",
      "set wifi.pwd newpass"
    ])
  }

  @Test
  func `clear resets network details and marks reboot pending`() async {
    let harness = await Harness.make()
    await harness.seedSupportedStatus(ssid: "Office", connected: true, ip: "192.168.1.9")
    await harness.viewModel.load()

    harness.viewModel.requestClear()
    #expect(harness.viewModel.showingClearConfirm)

    await harness.mock.setCLIReplyQueue([
      "> OK",
      "> 1",
      "> (not set)",
      "> disconnected",
      "> (not connected)"
    ])
    await harness.viewModel.confirmFromAlert(.clear).value

    #expect(!harness.viewModel.showingClearConfirm)
    #expect(harness.viewModel.networkName == nil)
    #expect(harness.viewModel.networkValue == L10n.Settings.RadioWiFi.Network.notSet)
    #expect(!harness.viewModel.statusConnected)
    #expect(harness.viewModel.ipAddress == nil)
    #expect(!harness.viewModel.canClear)
    #expect(harness.viewModel.rebootPending)
  }

  @Test
  func `reboot pending is isolated per radio ID and cleared after reboot`() async throws {
    let radioA = UUID()
    let radioB = UUID()
    let harness = await Harness.make(radioID: radioA)
    await harness.seedSupportedStatus()
    await harness.viewModel.load()
    await harness.mock.setCLIReply("> OK")

    await harness.viewModel.setWiFiEnabled(false)
    #expect(harness.viewModel.rebootPending)

    let serviceA = try #require(harness.service)
    let mockB = TestRadioTransport(firmwareVersion: 14)
    let serviceB = try await harness.connectService(mock: mockB, radioID: radioB)
    await mockB.setCLIReplyQueue(["> 1", "> OtherNet", "> connected", "> 10.0.0.9"])
    harness.device = Harness.makeDevice(radioID: radioB, firmwareVersion: 14)
    harness.service = serviceB
    await harness.viewModel.load()

    #expect(harness.viewModel.networkName == "OtherNet")
    #expect(!harness.viewModel.rebootPending)

    await harness.seedSupportedStatus(enabled: false)
    harness.device = Harness.makeDevice(radioID: radioA, firmwareVersion: 14)
    harness.service = serviceA
    await harness.viewModel.load()

    #expect(harness.viewModel.rebootPending)

    harness.viewModel.requestReboot()
    #expect(harness.viewModel.showingRebootConfirm)
    await harness.viewModel.confirmFromAlert(.reboot).value

    #expect(await harness.mock.rebootCalled)
    #expect(harness.viewModel.errorMessage == nil)
    #expect(harness.viewModel.rebootPending)

    await serviceA.host.applyRadioWiFiChanged(radioID: radioA, rebootPending: false)
    try await waitUntil("push event should clear reboot pending") {
      !harness.viewModel.rebootPending
    }
  }

  @Test
  func `errors surface on the active recovery surface without flipping state`() async {
    let harness = await Harness.make()
    await harness.mock.setCLIReply("Error: failed")
    await harness.viewModel.load()

    #expect(harness.viewModel.errorMessage != nil)
    #expect(harness.viewModel.recoverySurface(wifiPageVisible: false) == .connection)
    #expect(harness.viewModel.recoverySurface(wifiPageVisible: true) == .wifiPage)

    await harness.seedSupportedStatus(enabled: true)
    await harness.viewModel.load()
    #expect(harness.viewModel.errorMessage == nil)

    await harness.mock.setCLIReply("Error: rejected")
    await harness.viewModel.setWiFiEnabled(false)

    #expect(harness.viewModel.errorMessage != nil)
    #expect(harness.viewModel.wifiEnabled)
    #expect(!harness.viewModel.rebootPending)

    harness.viewModel.errorMessage = nil
    harness.viewModel.openEditor()
    await harness.mock.setCLIReply("Error: unreadable")
    await harness.viewModel.loadEditor()

    #expect(harness.viewModel.errorMessage != nil)
    #expect(harness.viewModel.needsEditorRead)
    #expect(harness.viewModel.recoverySurface(wifiPageVisible: true) == .editor)
  }
}
