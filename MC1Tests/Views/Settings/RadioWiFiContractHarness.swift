import Foundation
@testable import MC1
@testable import MC1Services
import Testing

@MainActor
final class RadioWiFiContractHarness {
  private(set) var transport = RadioWiFiContractTransport()
  let clock = TestRustClock()
  let container: TestRustContainer
  let viewModel = RadioWiFiViewModel()
  var settings: SettingsService?
  var connectionState: DeviceConnectionState = .ready
  var transportType: TransportType? = .bluetooth
  var device: DeviceDTO
  private var bridge: AppleRustEngineBridge?
  private var foreignContainer: TestRustContainer?
  private var foreignBridge: AppleRustEngineBridge?
  private var foreignTransport: RadioWiFiContractTransport?
  private var workers: [Task<Void, Never>] = []
  private var tools: [CLIToolViewModel] = []

  private init() throws {
    container = try TestRustContainer(clock: clock)
    device = DeviceDTO(
      id: UUID(), radioID: UUID(), publicKey: Data(repeating: 0xA1, count: ProtocolLimits.publicKeySize),
      nodeName: "Contract Radio", firmwareVersion: 14, firmwareVersionString: "1.18.0",
      manufacturerName: "Test", buildDate: "2026-10-18", maxContacts: 100, maxChannels: 1,
      frequency: 915_000, bandwidth: 250_000, spreadingFactor: 7, codingRate: 5,
      txPower: 22, maxTxPower: 22, latitude: 0, longitude: 0, blePin: 0, manualAddContacts: false,
      multiAcks: 0, telemetryModeBase: 0, telemetryModeLoc: 0, telemetryModeEnv: 0,
      advertLocationPolicy: 0, lastConnected: Date(), lastContactSync: 0, isActive: true,
      ocvPreset: nil, customOCVArrayString: nil
    )
    viewModel.configure(
      settingsService: { self.settings }, connectionState: { self.connectionState },
      connectedDevice: { self.device }, currentTransportType: { self.transportType }
    )
  }

  private func startInitialRuntime() async throws {
    let (connectedBridge, radioID) = try await container.connectTestRadio(transport, deviceID: device.id)
    bridge = connectedBridge
    device.radioID = radioID
    settings = SettingsService(
      host: container.host,
      radioID: device.radioID,
      radioWiFiState: RadioWiFiState(radioID: device.radioID)
    )
  }

  func start(_ body: @escaping @MainActor () async -> Void) -> Task<Void, Never> {
    let task = Task { await body() }
    workers.append(task)
    return task
  }

  func makeTools() -> CLIToolViewModel {
    let tools = CLIToolViewModel()
    tools.configure(
      dependencies: CLIToolViewModel.Dependencies(
        repeaterAdminService: { nil }, remoteNodeService: { nil }, settingsService: { self.settings },
        dataStore: { nil }, radioID: { self.device.radioID }, connectedDevice: { self.device },
        powerOffRadio: {}, powerOffCancelAvailable: { true }
      ), localDeviceName: "Contract Radio", sendSelfAdvert: { _ in }
    )
    tools.activeSession = .local(deviceName: "Contract Radio")
    self.tools.append(tools)
    return tools
  }

  func makeForeignRadioRuntime() async throws -> (
    host: RustRuntimeHost,
    transport: RadioWiFiContractTransport,
    radioID: UUID
  ) {
    let foreignContainer = try TestRustContainer(clock: clock)
    let foreignTransport = RadioWiFiContractTransport()
    self.foreignContainer = foreignContainer
    self.foreignTransport = foreignTransport
    let (connectedBridge, radioID) = try await foreignContainer.connectTestRadio(
      foreignTransport,
      deviceID: UUID()
    )
    foreignBridge = connectedBridge
    return (foreignContainer.host, foreignTransport, radioID)
  }

  func replaceSettingsRuntime() async throws -> SettingsService {
    await settings?.retireRadioWiFiOperations()
    await bridge?.disconnectRequested()
    bridge?.close()
    bridge = nil
    #expect(await transport.isConnected == false)
    transport = RadioWiFiContractTransport()
    let (connectedBridge, _) = try await container.connectTestRadio(transport, deviceID: device.id)
    bridge = connectedBridge
    let successor = SettingsService(
      host: container.host,
      radioID: device.radioID,
      radioWiFiState: RadioWiFiState(radioID: device.radioID)
    )
    settings = successor
    return successor
  }

  func close() async {
    await foreignTransport?.releaseAll()
    await transport.releaseAll()
    for tool in tools {
      tool.cleanup()
    }
    tools.removeAll()
    await foreignBridge?.disconnectRequested()
    foreignBridge?.close()
    foreignBridge = nil
    await bridge?.disconnectRequested()
    bridge?.close()
    bridge = nil
    for task in workers {
      await task.value
    }
    workers.removeAll()
    await settings?.retireRadioWiFiOperations()
    viewModel.configure(
      settingsService: { nil }, connectionState: { .disconnected },
      connectedDevice: { nil }, currentTransportType: { nil }
    )
    await viewModel.noteSessionReadiness()
    settings = nil
    foreignContainer?.shutdown()
    foreignContainer = nil
    container.shutdown()
    #expect(await transport.isConnected == false)
    if let foreignTransport {
      #expect(await foreignTransport.isConnected == false)
      self.foreignTransport = nil
    }
  }

  static func withHarness(
    _ body: (RadioWiFiContractHarness) async throws -> Void
  ) async throws {
    let harness = try RadioWiFiContractHarness()
    do {
      try await harness.startInitialRuntime()
      try await body(harness)
      await harness.close()
    } catch {
      await harness.close()
      throw error
    }
  }
}
