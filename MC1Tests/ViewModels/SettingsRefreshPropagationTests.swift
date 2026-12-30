import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Settings refresh propagation")
@MainActor
struct SettingsRefreshPropagationTests {
  @Test
  func `an explicit refresh updates the live device and the existing row`() async throws {
    let usa = try #require(RadioPresets.all.first { $0.id == "us-ca" })
    let original = try savedDevice(catalogID: "ca")
    let fixture = try await RefreshFixture.make(device: original)
    defer { fixture.stop() }
    await fixture.radio.configureSelfInfo(
      publicKey: original.publicKey,
      nodeName: "Renamed",
      latitude: 45,
      longitude: -120,
      frequencyKHz: usa.frequencyKHz,
      bandwidthHz: usa.bandwidthHz,
      spreadingFactor: usa.spreadingFactor,
      codingRate: usa.codingRate,
      txPower: 10,
      multiAcks: 3,
      advertLocationPolicy: 1,
      telemetryModeBase: 1,
      telemetryModeLocation: 2,
      telemetryModeEnvironment: 0,
      manualAddContacts: true
    )

    try await fixture.services.settingsService.refreshDeviceInfo()
    try await waitUntil("the refresh should reach the live device") {
      fixture.appState.connectedDevice?.nodeName == "Renamed"
    }

    let live = try #require(fixture.appState.connectedDevice)
    let stored = try #require(try await fixture.store.fetchDevice(radioID: original.radioID))
    for device in [live, stored] {
      #expect(device.publicKey == original.publicKey)
      #expect(device.nodeName == "Renamed")
      #expect(device.latitude == 45)
      #expect(device.longitude == -120)
      #expect(device.frequency == usa.frequencyKHz)
      #expect(device.bandwidth == usa.bandwidthHz)
      #expect(device.spreadingFactor == usa.spreadingFactor)
      #expect(device.codingRate == usa.codingRate)
      #expect(device.txPower == 10)
      #expect(device.manualAddContacts)
      #expect(device.multiAcks == 3)
      #expect(device.telemetryModeBase == 1)
      #expect(device.telemetryModeLoc == 2)
      #expect(device.telemetryModeEnv == 0)
      #expect(device.advertLocationPolicy == 1)
      #expect(device.appliedRadioPresetID == "ca")
      expectPreservedMetadata(device, matches: original)
    }

    let exported = try await fixture.store.backupService().export()
    let decompressed = try (exported.data as NSData).decompressed(using: .zlib) as Data
    let root = try #require(JSONSerialization.jsonObject(with: decompressed) as? [String: Any])
    let devices = try #require(root["devices"] as? [[String: Any]])
    let backedUp = try #require(devices.first {
      ($0["radioID"] as? String).flatMap(UUID.init(uuidString:)) == original.radioID
    })
    let backedUpKey = try #require((backedUp["publicKey"] as? String).flatMap { Data(base64Encoded: $0) })
    let backedUpEndpoints = try #require(backedUp["endpoints"] as? [[String: Any]])
    let backedUpBluetoothUUIDs = backedUpEndpoints.compactMap { entry -> UUID? in
      guard let bluetooth = entry["bluetooth"] as? [String: Any],
            let address = bluetooth["address"] as? [String: Any],
            let raw = address["coreBluetoothUuid"] as? String else { return nil }
      return UUID(uuidString: raw)
    }
    let backedUpWiFi = backedUpEndpoints.compactMap { entry -> (String, Int)? in
      guard let wifi = entry["wifi"] as? [String: Any],
            let host = wifi["host"] as? String,
            let port = wifi["port"] as? Int else { return nil }
      return (host, port)
    }
    #expect(backedUp["id"] == nil)
    #expect(backedUpKey == original.publicKey)
    #expect(backedUpBluetoothUUIDs.isEmpty)
    #expect(backedUpWiFi.count == 1)
    #expect(backedUpWiFi.first?.0 == "10.0.0.8")
    #expect(backedUpWiFi.first?.1 == 5000)
  }

  @Test
  func `a refresh reconciles a catalog id that no longer matches`() async throws {
    let eu = try #require(RadioPresets.all.first { $0.id == "eu-narrow" })
    let original = try savedDevice(catalogID: "hu")
    let fixture = try await RefreshFixture.make(device: original)
    defer { fixture.stop() }
    await fixture.radio.configureSelfInfo(
      frequencyKHz: eu.frequencyKHz,
      bandwidthHz: eu.bandwidthHz,
      spreadingFactor: eu.spreadingFactor,
      codingRate: eu.codingRate
    )

    try await fixture.services.settingsService.refreshDeviceInfo()
    try await waitUntil("the mismatched catalog id should clear") {
      fixture.appState.connectedDevice?.appliedRadioPresetID == nil
        && fixture.appState.connectedDevice?.frequency == eu.frequencyKHz
    }
    let stored = try #require(try await fixture.store.fetchDevice(radioID: original.radioID))
    #expect(stored.appliedRadioPresetID == nil)
    #expect(stored.frequency == eu.frequencyKHz)
    #expect(stored.radioID == original.radioID)
  }

  @Test
  func `connected radio row cannot be deleted while active and refresh updates existing row`() async throws {
    let original = try savedDevice(catalogID: nil)
    let fixture = try await RefreshFixture.make(device: original)
    defer { fixture.stop() }
    await #expect(throws: (any Error).self) {
      try await fixture.store.deleteDevice(radioID: original.radioID)
    }
    #expect(try await fixture.store.fetchDevice(radioID: original.radioID) != nil)

    try await fixture.services.settingsService.refreshDeviceInfo()
    await Task.yield()

    #expect(try await fixture.store.fetchDevices().count == 1)
    #expect(fixture.appState.connectedDevice?.nodeName == original.nodeName)
    #expect(fixture.appState.connectedDevice?.id == original.id)
  }

  @Test
  func `a replaced producer cannot apply a refresh to the successor device`() async throws {
    let original = try savedDevice(catalogID: nil)
    let successorRadioID = UUID()
    let successorKey = Data(repeating: 0x33, count: ProtocolLimits.publicKeySize)
    var successor = DeviceDTO.testFixture(
      radioID: successorRadioID,
      publicKey: successorKey,
      nodeName: "Successor"
    )
    successor.lastContactSync = 7
    let fixture = try await RefreshFixture.make(device: original, extraDevices: [successor])
    defer { fixture.stop() }
    await fixture.radio.configureSelfInfo(
      publicKey: Data(repeating: 0x22, count: ProtocolLimits.publicKeySize),
      nodeName: "Renamed"
    )

    await fixture.radio.holdReplies(for: .appStart)
    let refresh = Task { try await fixture.services.settingsService.refreshDeviceInfo() }
    try await waitUntil("the refresh should be held before its observation") {
      await fixture.radio.heldReplyCount(for: .appStart) >= 1
    }
    await fixture.appState.connectionManager.engineBridge?.disconnectRequested(closePhysical: false)
    await fixture.radio.discardHeldReplies(for: .appStart)
    await fixture.radio.releaseReplies(for: .appStart)
    await #expect(throws: SettingsServiceError.self) {
      try await refresh.value
    }
    _ = await fixture.appState.connectionManager.disconnect(reason: .userInitiated)
    await fixture.radio.configureSelfInfo(
      publicKey: successorKey,
      forDeviceID: successor.id,
      nodeName: "Successor"
    )
    _ = try await fixture.appState.connectionManager.connect(to: successor.id, forceReconnect: true)
    for _ in 0..<5 {
      await Task.yield()
    }

    #expect(fixture.appState.connectedDevice?.id == successor.id)
    #expect(fixture.appState.connectedDevice?.radioID == successorRadioID)
    #expect(fixture.appState.connectedDevice?.nodeName == "Successor")
    #expect(fixture.appState.connectedDevice?.publicKey == successor.publicKey)
    let successorRow = try #require(try await fixture.store.fetchDevice(radioID: successorRadioID))
    #expect(successorRow.nodeName == "Successor")
    #expect(successorRow.publicKey == successor.publicKey)
    let originalRow = try #require(try await fixture.store.fetchDevice(radioID: original.radioID))
    #expect(originalRow.nodeName == original.nodeName)
    #expect(originalRow.publicKey == original.publicKey)
  }

  @Test
  func `importing a key publishes the radio public key without changing Radio ID`() async throws {
    let fixture = try await RefreshFixture.make(device: savedDevice(catalogID: nil))
    defer { fixture.stop() }
    let viewModel = ImportKeyViewModel()
    viewModel.configure { key in
      try await fixture.appState.connectionManager.importIdentity(key)
    }
    let generated = try await KeyGenerationService.generateIdentity(hexPrefix: nil)
    await fixture.radio.setIdentityImportPublicKey(generated.publicKey)
    viewModel.hexInput = generated.expandedPrivateKey.map { String(format: "%02X", $0) }.joined()
    viewModel.validateAndConfirm()
    #expect(viewModel.showingReplaceAlert)
    #expect(viewModel.errorMessage == nil)

    #expect(await viewModel.importKey() == .imported)
    try await waitUntil("the imported public key should reach the live device") {
      fixture.appState.connectedDevice?.publicKey == generated.publicKey
    }
    #expect(viewModel.successTrigger == 1)
    #expect(viewModel.errorMessage == nil)
    let stored = try #require(try await fixture.store.fetchDevice(radioID: fixture.device.radioID))
    #expect(stored.publicKey == generated.publicKey)
    #expect(stored.radioID == fixture.device.radioID)
    #expect(stored.id == fixture.device.id)
  }

  @Test
  func `regenerating an identity publishes the radio public key`() async throws {
    let fixture = try await RefreshFixture.make(device: savedDevice(catalogID: nil))
    defer { fixture.stop() }
    let viewModel = RegenerateIdentityViewModel()
    viewModel.configure { key in
      try await fixture.appState.connectionManager.importIdentity(key)
    }
    viewModel.generateKey()
    try await waitUntil("a replacement key should be generated") {
      viewModel.generatedKey != nil
    }
    let generated = try #require(viewModel.generatedKey)
    let generatedPublicKey = Data(generated.publicKeyHex.split(separator: " ").compactMap { UInt8($0, radix: 16) })
    await fixture.radio.setIdentityImportPublicKey(generatedPublicKey)

    #expect(await viewModel.replaceIdentity() == .imported)
    try await waitUntil("the regenerated public key should reach the live device") {
      fixture.appState.connectedDevice?.publicKey == generatedPublicKey
    }
    #expect(viewModel.successTrigger == 1)
    #expect(viewModel.errorMessage == nil)
    let stored = try #require(try await fixture.store.fetchDevice(radioID: fixture.device.radioID))
    #expect(stored.radioID == fixture.device.radioID)
    #expect(stored.id == fixture.device.id)
  }

  @Test
  func `a failed refresh after key import keeps the existing error and public key`() async throws {
    let clock = TestRustClock()
    let fixture = try await RefreshFixture.make(device: savedDevice(catalogID: nil), clock: clock)
    defer { fixture.stop() }
    await fixture.radio.holdReplies(for: .appStart)
    let viewModel = ImportKeyViewModel()
    viewModel.configure { key in
      try await fixture.appState.connectionManager.importIdentity(key)
    }
    let generated = try await KeyGenerationService.generateIdentity(hexPrefix: nil)
    viewModel.hexInput = generated.expandedPrivateKey.map { String(format: "%02X", $0) }.joined()
    viewModel.validateAndConfirm()

    let importing = Task { await viewModel.importKey() }
    try await waitUntil("the refresh after import should wait on its unanswered appStart") {
      let imported = await fixture.radio.sentCount(for: .importPrivateKey) == 1
      let refreshing = await fixture.radio.heldReplyCount(for: .appStart) >= 1
      return imported && refreshing && clock.sleeperCount > 0
    }
    clock.advance(milliseconds: 60000)
    #expect(await importing.value == .failed)
    #expect(viewModel.errorMessage != nil)
    #expect(viewModel.successTrigger == 0)
    #expect(fixture.appState.connectedDevice == nil)
    let stored = try #require(try await fixture.store.fetchDevice(radioID: fixture.device.radioID))
    #expect(stored.publicKey == fixture.device.publicKey)
  }

  @Test
  func `config import completion publishes name RF and TX without a second reconciliation`() async throws {
    let eu = try #require(RadioPresets.all.first { $0.id == "eu-narrow" })
    let env = try await ConnectionLinkSwitchHarness.make()
    let radio = env.bluetooth
    let viewModel = NodeConfigImportViewModel()
    var bodyError: (any Error)?
    do {
      await radio.setConnectError(nil)
      let generated = try await KeyGenerationService.generateIdentity(hexPrefix: nil)
      let importedKey = generated.publicKey
      await radio.setIdentityImportPublicKey(importedKey)
      await env.appState.wireServicesIfConnected()
      let source = try #require(env.manager.currentConnection)
      viewModel.acceptInput(MeshCoreNodeConfig(
        name: "Imported", privateKey: generated.expandedPrivateKey.hexString,
        radioSettings: .init(
          frequency: eu.frequencyKHz, bandwidth: eu.bandwidthHz,
          spreadingFactor: eu.spreadingFactor, codingRate: eu.codingRate, txPower: 10
        )
      ), source: nil)
      viewModel.configure(
        nodeConfigService: { env.manager.services?.nodeConfigService },
        settingsService: { env.manager.services?.settingsService },
        connectedDevice: { env.manager.connectedDevice }, connectionManager: env.manager
      )
      viewModel.sections.nodeIdentity = true
      viewModel.sections.radioSettings = true
      viewModel.prepareConfirmation()
      await viewModel.previewTask?.value
      try #require(viewModel.showConfirmation && viewModel.errorMessage == nil)
      await radio.holdReplies(for: .setTxPower)
      viewModel.applyConfig()
      try await waitUntil("the imported settings should reach the last selected write") {
        await radio.heldReplyCount(for: .setTxPower) == 1
      }
      let expectedName = "Imported"
      let expectedTxPower: Int8 = 10
      await radio.releaseReplies(for: .setTxPower)
      try await waitUntil("the import refresh should publish name, RF, and TX") {
        !viewModel.isApplying && env.manager.connectedDevice?.nodeName == expectedName
          && env.manager.connectedDevice?.frequency == eu.frequencyKHz
          && env.manager.connectedDevice?.txPower == expectedTxPower
      }
      let live = try #require(env.manager.currentConnection)
      let stored = try #require(try await env.manager.persistenceStore.fetchDevice(radioID: source.device.radioID))
      for device in [live.device, stored] {
        #expect(device.nodeName == expectedName)
        #expect(device.frequency == eu.frequencyKHz)
        #expect(device.bandwidth == eu.bandwidthHz)
        #expect(device.spreadingFactor == eu.spreadingFactor)
        #expect(device.codingRate == eu.codingRate)
        #expect(device.txPower == expectedTxPower)
        #expect(device.publicKey == importedKey)
        #expect(device.radioID == source.device.radioID)
        #expect(device.id == source.device.id)
      }
      #expect(viewModel.errorMessage == nil)
      #expect(viewModel.importComplete)
      #expect(live.generation != source.generation)
      #expect(live.services !== source.services)
      let frames = await radio.sentData
      #expect(frames.filter { $0.first == CommandCode.importPrivateKey.rawValue }.count == 1)
      #expect(frames.filter { $0.first == CommandCode.setName.rawValue } == [PacketBuilder.setName(expectedName)])
      #expect(frames.filter { $0.first == CommandCode.setRadio.rawValue } == [PacketBuilder.setRadio(
        frequency: eu.frequencyMHz, bandwidth: eu.bandwidthKHz,
        spreadingFactor: eu.spreadingFactor, codingRate: eu.codingRate,
        clientRepeat: false
      )])
      #expect(frames.filter { $0.first == CommandCode.setTxPower.rawValue } == [PacketBuilder.setTxPower(expectedTxPower)])
    } catch {
      bodyError = error
    }
    viewModel.cancelImport()
    viewModel.previewTask?.cancel()
    await radio.releaseAllGates()
    await viewModel.importTask?.value
    await viewModel.previewTask?.value
    await env.close()
    if let bodyError { throw bodyError }
  }

  @Test(arguments: [UInt8(0), 1, 2, 3, 4, 255])
  func `full and partial telemetry agree on the wire and the device`(raw: UInt8) async throws {
    let expected = raw & OtherParamsIntent.telemetryModeMask
    var device = try savedDevice(catalogID: nil)
    device.telemetryModeBase = 2
    device.telemetryModeLoc = 1
    device.telemetryModeEnv = 0
    device.multiAcks = 2
    let fixture = try await RefreshFixture.make(device: device)
    defer { fixture.stop() }

    var partial = OtherParamsIntent(telemetryModeBase: 1)
    partial.telemetryModeBase = raw
    try await fixture.services.settingsService.setOtherParamsVerified(
      telemetryModeBase: partial.telemetryModeBase
    )
    try await waitUntil("the partial telemetry write should reach the device") {
      fixture.appState.connectedDevice?.telemetryModeBase == expected
    }
    let partialIntents = await fixture.radio.appliedOtherParamsIntents
    if expected == 2 {
      #expect(partialIntents.isEmpty)
    } else {
      let partialWire = try #require(await fixture.radio.sentData.last { $0.first == CommandCode.setOtherParams.rawValue })
      #expect(partialWire[2] & 0b11 == expected)
      #expect((partialWire[2] >> 2) & 0b11 == 1)
      #expect((partialWire[2] >> 4) & 0b11 == 0)
    }
    let partialRadio = await fixture.radio.selfInfoSnapshot()
    #expect(partialRadio.telemetryModeBase == expected)
    #expect(partialRadio.telemetryModeLocation == 1)
    #expect(partialRadio.telemetryModeEnvironment == 0)
    #expect(partialRadio.multiAcks == 2)
    let partialLive = try #require(fixture.appState.connectedDevice)
    let partialStored = try #require(try await fixture.store.fetchDevice(radioID: device.radioID))
    for current in [partialLive, partialStored] {
      #expect(current.telemetryModeBase == expected)
      #expect(current.telemetryModeLoc == 1)
      #expect(current.telemetryModeEnv == 0)
      #expect(current.multiAcks == 2)
    }

    var modes = TelemetryModes(base: 1, location: 1, environment: 1)
    modes.base = raw
    modes.location = raw
    modes.environment = raw
    try await fixture.services.settingsService.setOtherParamsVerified(
      autoAddContacts: true,
      telemetryModes: modes,
      advertLocationPolicy: .none,
      multiAcks: 2
    )
    try await waitUntil("the full telemetry write should reach the device") {
      fixture.appState.connectedDevice?.telemetryModeLoc == expected
        && fixture.appState.connectedDevice?.telemetryModeEnv == expected
    }
    let packed = expected | (expected << 2) | (expected << 4)
    let fullWire = try #require(await fixture.radio.sentData.last { $0.first == CommandCode.setOtherParams.rawValue })
    #expect(fullWire[2] == packed)
    let fullRadio = await fixture.radio.selfInfoSnapshot()
    #expect(fullRadio.telemetryModeBase == expected)
    #expect(fullRadio.telemetryModeLocation == expected)
    #expect(fullRadio.telemetryModeEnvironment == expected)
    #expect(fullRadio.multiAcks == 2)
    let fullLive = try #require(fixture.appState.connectedDevice)
    let fullStored = try #require(try await fixture.store.fetchDevice(radioID: device.radioID))
    for current in [fullLive, fullStored] {
      #expect(current.telemetryModeBase == expected)
      #expect(current.telemetryModeLoc == expected)
      #expect(current.telemetryModeEnv == expected)
      #expect(current.multiAcks == 2)
      #expect(current.advertLocationPolicy == AdvertLocationPolicy.none.rawValue)
    }
  }

  @Test
  func `empty and failed other-params writes leave the device unchanged`() async throws {
    var device = try savedDevice(catalogID: nil)
    device.telemetryModeBase = 2
    device.multiAcks = 2
    let fixture = try await RefreshFixture.make(device: device)
    defer { fixture.stop() }

    try await fixture.services.settingsService.setOtherParamsVerified()
    await fixture.radio.rejectNext(.setOtherParams, code: ErrorCode.illegalArgument.rawValue)
    await #expect(throws: SettingsServiceError.self) {
      try await fixture.services.settingsService.setOtherParamsVerified(telemetryModeBase: 4)
    }
    try await fixture.services.settingsService.setOtherParamsVerified(multiAcks: 3)
    try await waitUntil("the later multi-acks write should reach the device") {
      fixture.appState.connectedDevice?.multiAcks == 3
    }

    let applied = await fixture.radio.appliedOtherParamsIntents
    #expect(applied.count == 1)
    #expect(applied.first?.telemetryModeBase == 2)
    #expect(await fixture.radio.selfInfoSnapshot().telemetryModeBase == 2)
    #expect(fixture.appState.connectedDevice?.telemetryModeBase == 2)
    let stored = try #require(try await fixture.store.fetchDevice(radioID: device.radioID))
    #expect(stored.telemetryModeBase == 2)
    #expect(stored.multiAcks == 3)
  }

  @Test
  func `an unknown advertisement policy is stored as the raw byte`() async throws {
    var device = try savedDevice(catalogID: nil)
    device.telemetryModeBase = 2
    device.telemetryModeLoc = 1
    let fixture = try await RefreshFixture.make(device: device)
    defer { fixture.stop() }

    try await fixture.services.settingsService.setOtherParamsVerified(advertLocationPolicyRaw: 99)
    try await waitUntil("the policy byte should reach the device") {
      fixture.appState.connectedDevice?.advertLocationPolicy == 99
    }

    let radio = await fixture.radio.selfInfoSnapshot()
    #expect(radio.advertLocationPolicy == 99)
    #expect(radio.telemetryModeBase == 2)
    #expect(radio.telemetryModeLocation == 1)
    let live = try #require(fixture.appState.connectedDevice)
    let stored = try #require(try await fixture.store.fetchDevice(radioID: device.radioID))
    for current in [live, stored] {
      #expect(current.advertLocationPolicy == 99)
      #expect(current.telemetryModeBase == 2)
      #expect(current.telemetryModeLoc == 1)
    }
  }

  @Test
  func `an external config with telemetry mode 4 persists zero`() async throws {
    var device = try savedDevice(catalogID: nil)
    device.telemetryModeBase = 2
    device.telemetryModeLoc = 1
    device.telemetryModeEnv = 0
    device.multiAcks = 2
    let fixture = try await RefreshFixture.make(device: device)
    defer { fixture.stop() }

    let url = FileManager.default.temporaryDirectory
      .appendingPathComponent("telemetry-mode-4-\(UUID().uuidString).json")
    let json = """
    {"other_settings":{"telemetry_mode_base":4,"telemetry_mode_location":4,"telemetry_mode_environment":4}}
    """
    try Data(json.utf8).write(to: url)
    defer { try? FileManager.default.removeItem(at: url) }

    let viewModel = NodeConfigImportViewModel()
    viewModel.parseFile(at: url)
    try await waitUntil("the config should parse") {
      viewModel.importedConfig?.otherSettings?.telemetryModeBase == 4
        && viewModel.sections.otherSettings
        && viewModel.errorMessage == nil
    }
    #expect(viewModel.importedConfig?.otherSettings?.telemetryModeLocation == 4)
    #expect(viewModel.importedConfig?.otherSettings?.telemetryModeEnvironment == 4)

    viewModel.configure(
      nodeConfigService: { fixture.services.nodeConfigService }, settingsService: { fixture.services.settingsService },
      connectedDevice: { fixture.appState.connectedDevice }, connectionManager: fixture.appState.connectionManager
    )
    viewModel.prepareConfirmation()
    try await waitUntil("preview should accept the config") {
      viewModel.showConfirmation || viewModel.errorMessage != nil
    }
    #expect(viewModel.errorMessage == nil)
    #expect(viewModel.showConfirmation)

    viewModel.applyConfig()
    try await waitUntil("imported telemetry mode 4 should persist as 0") {
      fixture.appState.connectedDevice?.telemetryModeBase == 0
        && fixture.appState.connectedDevice?.telemetryModeLoc == 0
        && fixture.appState.connectedDevice?.telemetryModeEnv == 0
    }

    let wire = try #require(await fixture.radio.sentData.last { $0.first == CommandCode.setOtherParams.rawValue })
    #expect(wire[2] & 0b11 == 0)
    #expect((wire[2] >> 2) & 0b11 == 0)
    #expect((wire[2] >> 4) & 0b11 == 0)
    let radio = await fixture.radio.selfInfoSnapshot()
    #expect(radio.telemetryModeBase == 0)
    #expect(radio.telemetryModeLocation == 0)
    #expect(radio.telemetryModeEnvironment == 0)
    #expect(radio.multiAcks == 2)
    let stored = try #require(try await fixture.store.fetchDevice(radioID: device.radioID))
    #expect(stored.telemetryModeBase == 0)
    #expect(stored.telemetryModeLoc == 0)
    #expect(stored.telemetryModeEnv == 0)
    #expect(stored.multiAcks == 2)
  }
}

@MainActor
private struct RefreshFixture {
  let preferences: IsolatedUserDefaults
  let container: TestRustContainer
  let appState: AppState
  let store: PersistenceStore
  let radio: TestRadioTransport
  let services: ServiceContainer
  let device: DeviceDTO

  static func make(
    device: DeviceDTO, extraDevices: [DeviceDTO] = [], clock: TestRustClock? = nil
  ) async throws -> RefreshFixture {
    let preferences = IsolatedUserDefaults()
    let container = try TestRustContainer(clock: clock ?? SystemRustBridgeClock())
    let radio = TestRadioTransport(
      publicKey: device.publicKey,
      maxChannels: device.maxChannels,
      nodeName: device.nodeName,
      txPower: device.txPower,
      latitude: device.latitude,
      longitude: device.longitude,
      manualAddContacts: device.manualAddContacts,
      radioFrequency: Double(device.frequency) / 1000.0,
      radioBandwidth: Double(device.bandwidth) / 1000.0,
      radioSpreadingFactor: device.spreadingFactor,
      radioCodingRate: device.codingRate,
      pathHashMode: device.pathHashMode
    )
    await radio.configureSelfInfo(
      multiAcks: device.multiAcks,
      advertLocationPolicy: device.advertLocationPolicy,
      telemetryModeBase: device.telemetryModeBase,
      telemetryModeLocation: device.telemetryModeLoc,
      telemetryModeEnvironment: device.telemetryModeEnv,
      blePin: device.blePin,
      clientRepeat: device.clientRepeat,
      lastContactSync: device.lastContactSync
    )
    let pairing = MockAccessorySetupKitService(requiresActiveSession: false)
    pairing.isSessionActive = false
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: preferences.defaults,
      stateMachine: MockBLEStateMachine(),
      transport: radio,
      pairing: pairing
    )
    let store = manager.persistenceStore
    try await store.saveDevice(device)
    for extra in extraDevices {
      try await store.saveDevice(extra)
    }
    let appState = AppState(
      modelContainer: container,
      isPlaceholder: true,
      defaults: preferences.defaults,
      injectedConnectionManager: manager
    )
    do {
      _ = try await manager.connect(to: device.bluetoothPeripheralID ?? device.id)
      let services = try #require(manager.services)
      let snapshot = try #require(manager.currentConnection)
      await appState.wireSettingsEventStream(snapshot: snapshot)
      return RefreshFixture(
        preferences: preferences,
        container: container,
        appState: appState,
        store: store,
        radio: radio,
        services: services,
        device: device
      )
    } catch {
      await radio.releaseAllGates()
      _ = await manager.disconnect(reason: .userInitiated)
      appState.shutdown()
      container.shutdown()
      throw error
    }
  }

  func stop() {
    let radio = radio
    let manager = appState.connectionManager
    let container = container
    appState.shutdown()
    Task {
      await radio.releaseAllGates()
      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
    }
  }
}

private func savedDevice(catalogID: String?) throws -> DeviceDTO {
  let peripheralID = UUID()
  var device = DeviceDTO.testFixture(
    radioID: UUID(),
    publicKey: Data(repeating: 0x11, count: ProtocolLimits.publicKeySize),
    nodeName: "Old",
    pairingState: .paired,
    connectionMethods: [
      .wifi(host: "10.0.0.8", port: 5000, displayName: nil),
      .bluetooth(peripheralUUID: peripheralID, displayName: nil)
    ]
  )
  device.blePin = 123_456
  device.lastContactSync = 4242
  device.ocvPreset = OCVPreset.liIon.rawValue
  device.knownRegions = ["pdx"]
  device.pathHashMode = 2
  device.defaultFloodScopeName = "local"
  device.clientRepeat = false
  device.appliedRadioPresetID = catalogID
  return device
}

private func expectPreservedMetadata(_ device: DeviceDTO, matches original: DeviceDTO) {
  #expect(device.id == original.id)
  #expect(device.radioID == original.radioID)
  #expect(device.lastContactSync >= original.lastContactSync)
  #expect(device.lastContactSync > 0)
  #expect(device.pairingState == original.pairingState)
  #expect(device.ocvPreset == original.ocvPreset)
  #expect(device.connectionMethods == original.connectionMethods)
  #expect(device.knownRegions == original.knownRegions)
  #expect(device.blePin == original.blePin)
  #expect(device.pathHashMode == original.pathHashMode)
  #expect(device.defaultFloodScopeName == original.defaultFloodScopeName)
  #expect(device.clientRepeat == original.clientRepeat)
}
