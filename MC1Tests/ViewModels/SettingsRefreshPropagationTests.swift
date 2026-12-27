import Foundation
@testable import MC1
@testable import MC1Services
import SQLite3
import Testing

@Suite("Settings refresh propagation")
@MainActor
struct SettingsRefreshPropagationTests {
  @Test
  func `an explicit refresh updates the live device and the existing row`() async throws {
    let usa = try #require(RadioPresets.all.first { $0.id == "us-ca" })
    let original = try savedDevice(catalogID: "ca")
    var state = PropagationRadio.State()
    state.publicKey = original.publicKey
    state.nodeName = "Renamed"
    state.latitude = 45
    state.longitude = -120
    state.frequencyKHz = usa.frequencyKHz
    state.bandwidthHz = usa.bandwidthHz
    state.spreadingFactor = usa.spreadingFactor
    state.codingRate = usa.codingRate
    state.txPower = 10
    state.multiAcks = 3
    state.advertLocationPolicy = 1
    state.telemetryModeBase = 1
    state.telemetryModeLocation = 2
    state.telemetryModeEnvironment = 0
    state.manualAddContacts = true
    let fixture = try await RefreshFixture.make(device: original, state: state)
    defer { fixture.stop() }

    try await fixture.services.settingsService.refreshDeviceInfo()
    try await waitUntil("the refresh should reach the live device") {
      fixture.appState.connectedDevice?.nodeName == "Renamed"
    }

    let live = try #require(fixture.appState.connectedDevice)
    let stored = try #require(try await fixture.store.fetchDevice(radioID: original.radioID))
    for device in [live, stored] {
      #expect(device.publicKey == state.publicKey)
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
    let envelope = try parseBackup(data: exported.data)
    let backedUp = try #require(envelope.devices.first { $0.radioID == original.radioID })
    #expect(backedUp.publicKey == state.publicKey)
    #expect(backedUp.radioID == original.radioID)
    #expect(backedUp.id != original.id)
  }

  @Test
  func `a refresh reconciles a catalog id that no longer matches`() async throws {
    let eu = try #require(RadioPresets.all.first { $0.id == "eu-narrow" })
    let original = try savedDevice(catalogID: "hu")
    var state = PropagationRadio.State()
    state.frequencyKHz = eu.frequencyKHz
    state.bandwidthHz = eu.bandwidthHz
    state.spreadingFactor = eu.spreadingFactor
    state.codingRate = eu.codingRate
    let fixture = try await RefreshFixture.make(device: original, state: state)
    defer { fixture.stop() }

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
  func `a refresh does not recreate a missing row`() async throws {
    let original = try savedDevice(catalogID: nil)
    let fixture = try await RefreshFixture.make(device: original, state: PropagationRadio.State())
    defer { fixture.stop() }
    await #expect(throws: (any Error).self) {
      try await fixture.store.deleteDevice(id: original.id)
    }
    #expect(try await fixture.store.fetchDevice(radioID: original.radioID) != nil)
    try deleteDeviceRowOutOfBand(host: fixture.container.host, deviceID: original.id)
    #expect(try await fixture.store.fetchDevice(radioID: original.radioID) == nil)

    try await fixture.services.settingsService.refreshDeviceInfo()
    await Task.yield()

    #expect(try await fixture.store.fetchDevice(radioID: original.radioID) == nil)
    #expect(try await fixture.store.fetchDevices().isEmpty)
    #expect(fixture.appState.connectedDevice?.nodeName == original.nodeName)
    #expect(fixture.appState.connectedDevice?.id == original.id)
  }

  @Test
  func `a replaced producer cannot apply a refresh to the successor device`() async throws {
    let original = try savedDevice(catalogID: nil)
    var state = PropagationRadio.State()
    state.nodeName = "Renamed"
    state.publicKey = Data(repeating: 0x22, count: ProtocolLimits.publicKeySize)
    let fixture = try await RefreshFixture.make(device: original, state: state)
    defer { fixture.stop() }

    let successorRadioID = UUID()
    var successor = DeviceDTO.testFixture(
      radioID: successorRadioID,
      publicKey: Data(repeating: 0x33, count: ProtocolLimits.publicKeySize),
      nodeName: "Successor"
    )
    successor.lastContactSync = 7
    try await fixture.store.saveDevice(successor)
    let successorServices = try ServiceContainer.forTesting(
      dataStore: fixture.store,
      radioID: successorRadioID
    )
    defer {
      Task {
        await successorServices.tearDown()
      }
    }

    await fixture.radio.armHoldNextAppStart()
    let refresh = Task { try await fixture.services.settingsService.refreshDeviceInfo() }
    try await waitUntil("the refresh should be held before its observation") {
      await fixture.radio.isHoldingAppStart
    }
    fixture.appState.connectionManager.setTestState(
      services: successorServices,
      connectedDevice: successor
    )
    await fixture.appState.connectionManager.engineBridge?.disconnectRequested(closePhysical: false)
    await fixture.radio.releaseAppStart()
    await #expect(throws: SettingsServiceError.self) {
      try await refresh.value
    }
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
    #expect(successorRow.lastContactSync == 7)
    let originalRow = try #require(try await fixture.store.fetchDevice(radioID: original.radioID))
    #expect(originalRow.nodeName == original.nodeName)
    #expect(originalRow.publicKey == original.publicKey)
  }

  @Test
  func `importing a key publishes the radio public key without changing Radio ID`() async throws {
    let fixture = try await RefreshFixture.make(device: savedDevice(catalogID: nil), state: .init())
    defer { fixture.stop() }
    let viewModel = ImportKeyViewModel()
    viewModel.configure { key in
      try await fixture.appState.connectionManager.importIdentity(key)
    }
    let generated = try await KeyGenerationService.generateIdentity(hexPrefix: nil)
    await fixture.radio.setPublicKeyAfterImport(generated.publicKey)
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
    let fixture = try await RefreshFixture.make(device: savedDevice(catalogID: nil), state: .init())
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
    await fixture.radio.setPublicKeyAfterImport(generatedPublicKey)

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
    let fixture = try await RefreshFixture.make(device: savedDevice(catalogID: nil), state: .init(), clock: clock)
    defer { fixture.stop() }
    await fixture.radio.armFailSecondAppStartAfterImport()
    let viewModel = ImportKeyViewModel()
    viewModel.configure { key in
      try await fixture.appState.connectionManager.importIdentity(key)
    }
    let generated = try await KeyGenerationService.generateIdentity(hexPrefix: nil)
    viewModel.hexInput = generated.expandedPrivateKey.map { String(format: "%02X", $0) }.joined()
    viewModel.validateAndConfirm()

    let importing = Task { await viewModel.importKey() }
    try await waitUntil("the refresh after import should wait on its unanswered appStart") {
      let imported = await fixture.radio.importCount == 1
      let refreshing = await fixture.radio.appStartsSinceImport >= 1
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
      var finalState = PropagationRadio.State()
      finalState.publicKey = importedKey
      finalState.nodeName = "Imported"
      finalState.frequencyKHz = eu.frequencyKHz
      finalState.bandwidthHz = eu.bandwidthHz
      finalState.spreadingFactor = eu.spreadingFactor
      finalState.codingRate = eu.codingRate
      finalState.txPower = 10
      await radio.releaseReplies(for: .setTxPower)
      try await waitUntil("the import refresh should publish name, RF, and TX") {
        !viewModel.isApplying && env.manager.connectedDevice?.nodeName == finalState.nodeName
          && env.manager.connectedDevice?.frequency == eu.frequencyKHz
          && env.manager.connectedDevice?.txPower == finalState.txPower
      }
      let live = try #require(env.manager.currentConnection)
      let stored = try #require(try await env.manager.persistenceStore.fetchDevice(id: source.device.id))
      for device in [live.device, stored] {
        #expect(device.nodeName == finalState.nodeName)
        #expect(device.frequency == eu.frequencyKHz)
        #expect(device.bandwidth == eu.bandwidthHz)
        #expect(device.spreadingFactor == eu.spreadingFactor)
        #expect(device.codingRate == eu.codingRate)
        #expect(device.txPower == finalState.txPower)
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
      #expect(frames.filter { $0.first == CommandCode.setName.rawValue } == [PacketBuilder.setName(finalState.nodeName)])
      #expect(frames.filter { $0.first == CommandCode.setRadio.rawValue } == [PacketBuilder.setRadio(
        frequency: eu.frequencyMHz, bandwidth: eu.bandwidthKHz,
        spreadingFactor: eu.spreadingFactor, codingRate: eu.codingRate,
        clientRepeat: false
      )])
      #expect(frames.filter { $0.first == CommandCode.setTxPower.rawValue } == [PacketBuilder.setTxPower(finalState.txPower)])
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
    var state = PropagationRadio.State()
    state.telemetryModeBase = 2
    state.telemetryModeLocation = 1
    state.telemetryModeEnvironment = 0
    state.multiAcks = 2
    let fixture = try await RefreshFixture.make(device: device, state: state)
    defer { fixture.stop() }

    var partial = OtherParamsIntent(telemetryModeBase: 1)
    partial.telemetryModeBase = raw
    try await fixture.services.settingsService.setOtherParamsVerified(
      telemetryModeBase: partial.telemetryModeBase
    )
    try await waitUntil("the partial telemetry write should reach the device") {
      fixture.appState.connectedDevice?.telemetryModeBase == expected
    }
    if expected == 2 {
      #expect(await fixture.radio.otherParamsTelemetry.isEmpty)
    } else {
      let partialWire = try #require(await fixture.radio.otherParamsTelemetry.last)
      #expect(partialWire & 0b11 == expected)
      #expect((partialWire >> 2) & 0b11 == 1)
      #expect((partialWire >> 4) & 0b11 == 0)
    }
    let partialRadio = await fixture.radio.snapshot()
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
    _ = try await fixture.services.settingsService.setOtherParamsVerified(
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
    let fullWire = try #require(await fixture.radio.otherParamsTelemetry.last)
    #expect(fullWire == packed)
    let fullRadio = await fixture.radio.snapshot()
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
    var state = PropagationRadio.State()
    state.telemetryModeBase = 2
    state.multiAcks = 2
    let fixture = try await RefreshFixture.make(device: device, state: state)
    defer { fixture.stop() }

    try await fixture.services.settingsService.setOtherParamsVerified()
    await fixture.radio.armFailNextOtherParams()
    await #expect(throws: SettingsServiceError.self) {
      try await fixture.services.settingsService.setOtherParamsVerified(telemetryModeBase: 4)
    }
    try await fixture.services.settingsService.setOtherParamsVerified(multiAcks: 3)
    try await waitUntil("the later multi-acks write should reach the device") {
      fixture.appState.connectedDevice?.multiAcks == 3
    }

    #expect(await fixture.radio.otherParamsTelemetry.count == 1)
    let wire = try #require(await fixture.radio.otherParamsTelemetry.first)
    #expect(wire & 0b11 == 2)
    #expect(await fixture.radio.snapshot().telemetryModeBase == 2)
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
    var state = PropagationRadio.State()
    state.telemetryModeBase = 2
    state.telemetryModeLocation = 1
    let fixture = try await RefreshFixture.make(device: device, state: state)
    defer { fixture.stop() }

    try await fixture.services.settingsService.setOtherParamsVerified(advertLocationPolicyRaw: 99)
    try await waitUntil("the policy byte should reach the device") {
      fixture.appState.connectedDevice?.advertLocationPolicy == 99
    }

    let radio = await fixture.radio.snapshot()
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
    var state = PropagationRadio.State()
    state.telemetryModeBase = 2
    state.telemetryModeLocation = 1
    state.telemetryModeEnvironment = 0
    state.multiAcks = 2
    let fixture = try await RefreshFixture.make(device: device, state: state)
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

    let wire = try #require(await fixture.radio.otherParamsTelemetry.last)
    #expect(wire & 0b11 == 0)
    #expect((wire >> 2) & 0b11 == 0)
    #expect((wire >> 4) & 0b11 == 0)
    let radio = await fixture.radio.snapshot()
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
  let radio: PropagationRadio
  let services: ServiceContainer
  let device: DeviceDTO

  static func make(
    device: DeviceDTO, state: PropagationRadio.State, clock: TestRustClock? = nil
  ) async throws -> RefreshFixture {
    let preferences = IsolatedUserDefaults()
    let container = try TestRustContainer(clock: clock ?? SystemRustBridgeClock())
    var initialState = PropagationRadio.State()
    initialState.publicKey = device.publicKey
    initialState.publicKeyAfterImport = state.publicKeyAfterImport
    initialState.nodeName = device.nodeName
    initialState.latitude = device.latitude
    initialState.longitude = device.longitude
    initialState.frequencyKHz = device.frequency
    initialState.bandwidthHz = device.bandwidth
    initialState.spreadingFactor = device.spreadingFactor
    initialState.codingRate = device.codingRate
    initialState.txPower = device.txPower
    initialState.multiAcks = device.multiAcks
    initialState.advertLocationPolicy = device.advertLocationPolicy
    initialState.telemetryModeBase = device.telemetryModeBase
    initialState.telemetryModeLocation = device.telemetryModeLoc
    initialState.telemetryModeEnvironment = device.telemetryModeEnv
    initialState.manualAddContacts = device.manualAddContacts
    initialState.blePin = device.blePin
    initialState.clientRepeat = device.clientRepeat
    initialState.pathHashMode = device.pathHashMode
    initialState.lastContactSync = device.lastContactSync
    let radio = PropagationRadio(state: initialState)
    let pairing = MockAccessorySetupKitService()
    pairing.isSessionActive = false
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: preferences.defaults,
      stateMachine: MockBLEStateMachine(),
      transport: radio,
      pairing: AccessorySetupPairingService(accessorySetupKit: pairing, requiresActiveSession: false)
    )
    let store = manager.persistenceStore
    try await store.saveDevice(device)
    let appState = AppState(
      modelContainer: container,
      isPlaceholder: true,
      defaults: preferences.defaults,
      injectedConnectionManager: manager
    )
    do {
      _ = try await manager.connect(to: device.id)
      await radio.setState(state)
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
      await radio.releaseAppStart()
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
      await radio.releaseAppStart()
      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
    }
  }
}

private func savedDevice(catalogID: String?) throws -> DeviceDTO {
  let peripheralID = UUID()
  var device = DeviceDTO.testFixture(
    id: peripheralID,
    radioID: UUID(),
    publicKey: Data(repeating: 0x11, count: ProtocolLimits.publicKeySize),
    nodeName: "Old",
    isActive: true,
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
  #expect(device.isActive == original.isActive)
  #expect(device.ocvPreset == original.ocvPreset)
  #expect(device.connectionMethods == original.connectionMethods)
  #expect(device.knownRegions == original.knownRegions)
  #expect(device.blePin == original.blePin)
  #expect(device.pathHashMode == original.pathHashMode)
  #expect(device.defaultFloodScopeName == original.defaultFloodScopeName)
  #expect(device.clientRepeat == original.clientRepeat)
}

private actor PropagationRadio: iOSMeshTransport {
  struct State: Sendable {
    var publicKey = Data(repeating: 0x11, count: 32)
    var publicKeyAfterImport = Data(repeating: 0x22, count: 32)
    var nodeName = "Old"
    var latitude: Double = 0
    var longitude: Double = 0
    var frequencyKHz: UInt32 = 915_000
    var bandwidthHz: UInt32 = 250_000
    var spreadingFactor: UInt8 = 10
    var codingRate: UInt8 = 5
    var txPower: Int8 = 20
    var multiAcks: UInt8 = 0
    var advertLocationPolicy: UInt8 = 0
    var telemetryModeBase: UInt8 = 0
    var telemetryModeLocation: UInt8 = 0
    var telemetryModeEnvironment: UInt8 = 0
    var manualAddContacts = false
    var blePin: UInt32 = 0
    var clientRepeat = false
    var pathHashMode: UInt8 = 0
    var lastContactSync: UInt32 = 0
  }

  private var state: State
  private var stream: AsyncStream<Data>
  private var continuation: AsyncStream<Data>.Continuation
  private var streamNeedsRenewal = false
  private var binding: SessionTransportBinding?
  private var deviceID: UUID?
  private var generation: UInt64 = 0
  private var originTime = CFAbsoluteTimeGetCurrent()
  private var lifecycleHandler: (@Sendable (BLELifecycleEvent) -> Void)?
  private(set) var isConnected = false
  private var holdNextAppStart = false
  private var holdContinuation: CheckedContinuation<Void, Never>?
  private var failSecondAppStartAfterImport = false
  private var failNextOtherParams = false
  private(set) var appStartsSinceImport = 0
  private(set) var importCount = 0
  private(set) var isHoldingAppStart = false
  private(set) var otherParamsTelemetry: [UInt8] = []

  init(state: State) {
    self.state = state
    (stream, continuation) = AsyncStream.makeStream(of: Data.self)
  }

  var receivedData: AsyncStream<Data> { stream }
  var lifecycleOrigin: BLELifecycleOrigin? {
    guard let deviceID, isConnected else { return nil }
    return BLELifecycleOrigin(deviceID: deviceID, generation: generation, eventTime: originTime)
  }

  func setState(_ newState: State) {
    state = newState
  }

  func setPublicKeyAfterImport(_ publicKey: Data) {
    state.publicKeyAfterImport = publicKey
  }

  func armHoldNextAppStart() {
    holdNextAppStart = true
  }

  func releaseAppStart() {
    isHoldingAppStart = false
    holdContinuation?.resume()
    holdContinuation = nil
  }

  func armFailSecondAppStartAfterImport() {
    failSecondAppStartAfterImport = true
  }

  func armFailNextOtherParams() {
    failNextOtherParams = true
  }

  func snapshot() -> State {
    state
  }

  func setLifecycleHandler(_ handler: @escaping @Sendable (BLELifecycleEvent) -> Void) {
    lifecycleHandler = handler
  }

  func makeSessionTransport(deviceID: UUID, binding: SessionTransportBinding) -> SessionBoundTransport {
    try? binding.performIfActive {
      if self.binding !== binding { self.binding?.revoke() }
      self.deviceID = deviceID
      self.binding = binding
    }
    return SessionBoundTransport(transport: self, binding: binding)
  }

  func connect(sessionBinding: SessionTransportBinding?) async throws {
    if let sessionBinding {
      try sessionBinding.performIfActive {
        if binding !== sessionBinding { binding?.revoke(); binding = sessionBinding }
      }
    }
    if streamNeedsRenewal { refreshDataStream(sessionBinding: nil) }
    isConnected = true
    generation += 1
    originTime = CFAbsoluteTimeGetCurrent()
  }

  func disconnect(sessionBinding: SessionTransportBinding?) async {
    if let sessionBinding {
      guard binding === sessionBinding else { return }
    }
    isConnected = false
    continuation.finish()
    streamNeedsRenewal = true
  }

  func cancelPendingEstablishment(sessionBinding _: SessionTransportBinding) {}
  func cancelUnsubmittedWrites(sessionBinding _: SessionTransportBinding) {}

  func refreshDataStream(sessionBinding: SessionTransportBinding?) {
    if let sessionBinding {
      guard binding === sessionBinding, sessionBinding.isActive else { return }
    }
    continuation.finish()
    (stream, continuation) = AsyncStream.makeStream(of: Data.self)
    streamNeedsRenewal = false
  }

  func receivedData(sessionBinding: SessionTransportBinding?) -> AsyncStream<Data> {
    if let sessionBinding {
      guard binding === sessionBinding, sessionBinding.isActive else { return AsyncStream { $0.finish() } }
    }
    return stream
  }

  func send(
    _ data: Data,
    sessionBinding: SessionTransportBinding?,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws {
    try sessionBinding?.checkActive()
    notifyingSubmitted?()
    try await handleSend(data)
  }

  func sendWithoutResponse(
    _ data: Data,
    sessionBinding: SessionTransportBinding?,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws {
    try sessionBinding?.checkActive()
    notifyingSubmitted?()
    try await handleSend(data)
  }

  private func handleSend(_ data: Data) async throws {
    guard isConnected else { throw MeshTransportError.notConnected }
    switch data.first.flatMap(CommandCode.init(rawValue:)) {
    case .appStart:
      appStartsSinceImport += 1
      if failSecondAppStartAfterImport, importCount > 0 {
        failSecondAppStartAfterImport = false
        return
      }
      if holdNextAppStart {
        holdNextAppStart = false
        isHoldingAppStart = true
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
          holdContinuation = continuation
        }
      }
      continuation.yield(selfInfoPacket())
    case .deviceQuery:
      var payload = Data(count: 81)
      payload[0] = 14
      payload[1] = 50
      payload[2] = 8
      payload.replaceSubrange(3..<7, with: uint32Bytes(state.blePin))
      payload[79] = state.clientRepeat ? 1 : 0
      payload[80] = state.pathHashMode
      continuation.yield(Data([ResponseCode.deviceInfo.rawValue]) + payload)
    case .getContacts:
      continuation.yield(Data([ResponseCode.contactStart.rawValue, 0, 0, 0, 0]))
      continuation.yield(Data([ResponseCode.contactEnd.rawValue]) + Data(uint32Bytes(max(1, state.lastContactSync))))
    case .exportPrivateKey:
      continuation.yield(Data([ResponseCode.disabled.rawValue]))
    case .runCliCommand:
      let command = String(decoding: data.dropFirst(), as: UTF8.self)
      let prefix = command.count >= 4 && command.dropFirst(2).hasPrefix("|") ? String(command.prefix(3)) : ""
      let body = command.dropFirst(prefix.count).hasPrefix("get ") ? "> 0" : "OK"
      continuation.yield(Data([ResponseCode.cliReply.rawValue]) + Data((prefix + body).utf8))
    case .getChannel:
      let index = data.count > 1 ? data[1] : 0
      continuation.yield(Data([ResponseCode.channelInfo.rawValue, index]) + Data(repeating: 0, count: 48))
    case .getMessage:
      continuation.yield(Data([ResponseCode.noMoreMessages.rawValue]))
    case .getAutoAddConfig:
      continuation.yield(Data([ResponseCode.autoAddConfig.rawValue, 0]))
    case .getDefaultFloodScope:
      continuation.yield(Data([ResponseCode.defaultFloodScope.rawValue]))
    case .getBattery:
      continuation.yield(Data([ResponseCode.battery.rawValue, 0x74, 0x0E]))
    case .getTime:
      var reply = Data([ResponseCode.currentTime.rawValue])
      reply.append(contentsOf: uint32Bytes(UInt32(max(0, Date().timeIntervalSince1970))))
      continuation.yield(reply)
    case .setTime:
      continuation.yield(Data([ResponseCode.ok.rawValue]))
    case .setRadio:
      if data.count >= 11 {
        state.frequencyKHz = uint32(data, at: 1)
        state.bandwidthHz = uint32(data, at: 5)
        state.spreadingFactor = data[9]
        state.codingRate = data[10]
      }
      continuation.yield(Data([ResponseCode.ok.rawValue]))
    case .setTxPower:
      if data.count > 1 {
        state.txPower = Int8(bitPattern: data[1])
      }
      continuation.yield(Data([ResponseCode.ok.rawValue]))
    case .setName:
      state.nodeName = String(data: data.dropFirst(), encoding: .utf8) ?? state.nodeName
      continuation.yield(Data([ResponseCode.ok.rawValue]))
    case .importPrivateKey:
      appStartsSinceImport = 0
      importCount += 1
      state.publicKey = state.publicKeyAfterImport
      continuation.yield(Data([ResponseCode.ok.rawValue]))
    case .setPathHashMode:
      continuation.yield(Data([ResponseCode.ok.rawValue]))
    case .setOtherParams:
      if failNextOtherParams {
        failNextOtherParams = false
        continuation.yield(Data([ResponseCode.error.rawValue, ErrorCode.illegalArgument.rawValue]))
        return
      }
      if data.count >= 4 {
        state.manualAddContacts = data[1] != 0
        let telemetry = data[2]
        otherParamsTelemetry.append(telemetry)
        state.telemetryModeBase = telemetry & 0b11
        state.telemetryModeLocation = (telemetry >> 2) & 0b11
        state.telemetryModeEnvironment = (telemetry >> 4) & 0b11
        state.advertLocationPolicy = data[3]
        if data.count >= 5 {
          state.multiAcks = data[4]
        }
      }
      continuation.yield(Data([ResponseCode.ok.rawValue]))
    default:
      continuation.yield(Data([ResponseCode.ok.rawValue]))
    }
  }

  private func selfInfoPacket() -> Data {
    let telemetry = (state.telemetryModeBase & 0b11)
      | ((state.telemetryModeLocation & 0b11) << 2)
      | ((state.telemetryModeEnvironment & 0b11) << 4)
    var payload = Data()
    payload.append(1)
    payload.append(UInt8(bitPattern: state.txPower))
    payload.append(22)
    payload.append(state.publicKey)
    payload.append(contentsOf: int32Bytes(Int32((state.latitude * 1_000_000).rounded())))
    payload.append(contentsOf: int32Bytes(Int32((state.longitude * 1_000_000).rounded())))
    payload.append(state.multiAcks)
    payload.append(state.advertLocationPolicy)
    payload.append(telemetry)
    payload.append(state.manualAddContacts ? 1 : 0)
    payload.append(contentsOf: uint32Bytes(state.frequencyKHz))
    payload.append(contentsOf: uint32Bytes(state.bandwidthHz))
    payload.append(state.spreadingFactor)
    payload.append(state.codingRate)
    payload.append(contentsOf: state.nodeName.utf8)
    return Data([ResponseCode.selfInfo.rawValue]) + payload
  }
}

private func uint32(_ data: Data, at offset: Int) -> UInt32 {
  UInt32(data[offset])
    | UInt32(data[offset + 1]) << 8
    | UInt32(data[offset + 2]) << 16
    | UInt32(data[offset + 3]) << 24
}

private func uint32Bytes(_ value: UInt32) -> [UInt8] {
  [
    UInt8(value & 0xFF),
    UInt8((value >> 8) & 0xFF),
    UInt8((value >> 16) & 0xFF),
    UInt8((value >> 24) & 0xFF),
  ]
}

private func int32Bytes(_ value: Int32) -> [UInt8] {
  uint32Bytes(UInt32(bitPattern: value))
}

private func deleteDeviceRowOutOfBand(host: RustRuntimeHost, deviceID: UUID) throws {
  let path = host.paths.dbDirectory.appendingPathComponent(RustRuntimeHost.sqliteFilePrefix).path
  TestSQLiteSentinelRegistry.ensureOpen(for: host, path: path)
  var db: OpaquePointer?
  let openCode = sqlite3_open_v2(path, &db, SQLITE_OPEN_READWRITE | SQLITE_OPEN_FULLMUTEX, nil)
  guard openCode == SQLITE_OK, let db else {
    if let db { sqlite3_close(db) }
    Issue.record("Failed to open test SQLite database (\(openCode))")
    throw CancellationError()
  }
  defer { sqlite3_close(db) }
  sqlite3_busy_timeout(db, 5000)
  guard sqlite3_exec(db, "PRAGMA foreign_keys = ON;", nil, nil, nil) == SQLITE_OK else {
    Issue.record("Failed to enable SQLite foreign keys")
    throw CancellationError()
  }
  var stmt: OpaquePointer?
  guard sqlite3_prepare_v2(db, "DELETE FROM radios WHERE device_id = ?1;", -1, &stmt, nil) == SQLITE_OK,
        let stmt else {
    Issue.record("Failed to prepare out-of-band delete statement")
    throw CancellationError()
  }
  defer { sqlite3_finalize(stmt) }
  let sqliteTransient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
  let rawID = deviceID.ffiBytes
  rawID.withUnsafeBytes { raw in
    let ptr = raw.baseAddress ?? UnsafeRawPointer(bitPattern: 1)
    sqlite3_bind_blob(stmt, 1, ptr, Int32(rawID.count), sqliteTransient)
  }
  #expect(sqlite3_step(stmt) == SQLITE_DONE)
  #expect(sqlite3_changes(db) == 1)
}
