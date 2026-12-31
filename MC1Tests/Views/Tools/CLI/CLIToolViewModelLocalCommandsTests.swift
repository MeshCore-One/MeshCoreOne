import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("CLIToolViewModel local radio commands")
@MainActor
struct CLIToolViewModelLocalCommandsTests {
  @Test
  func `local reads and writes route through SettingsService`() async throws {
    let mock = TestRadioTransport(
      nodeName: "FieldNode",
      txPower: 5,
      radioFrequency: 869.525,
      radioBandwidth: 250,
      radioSpreadingFactor: 11,
      radioCodingRate: 5,
      batteryMillivolts: 3921
    )
    let viewModel = await makeViewModel(mock: mock)

    await run(viewModel, "get name")
    #expect(lastResponse(viewModel) == "> FieldNode")

    await run(viewModel, "get bat")
    #expect(lastResponse(viewModel) == "> 3921 mV")

    await run(viewModel, "set tx 22")
    #expect(await mock.setTxPowerCalls == [22])
    #expect(lastResponse(viewModel) == "OK")

    await run(viewModel, "set name New Name")
    #expect(await mock.setNameCalls == ["New Name"])
    #expect(viewModel.localDeviceName == "New Name")
    #expect(viewModel.promptText.hasPrefix("New Name"))

    await run(viewModel, "set radio 869.525,250,11,5")
    await run(viewModel, "y")
    let call = try #require(await mock.setRadioCalls.first)
    #expect(abs(call.frequency - 869.525) < 0.0001)
    #expect(abs(call.bandwidth - 250) < 0.0001)
    #expect(lastResponse(viewModel) == "OK")
  }

  @Test(arguments: [UInt8(9), UInt8(14)])
  func `set lat with GPS on shuts GPS down before writing coordinates`(
    firmwareVersion: UInt8
  ) async throws {
    let mock = TestRadioTransport(latitude: 10, longitude: -122.4194, customVars: ["gps": "1"])
    let viewModel = await makeViewModel(mock: mock, device: makeDevice(firmwareVersion: firmwareVersion))

    await run(viewModel, "set lat 37.7749")

    #expect(await mock.operationTrace == ["getCustomVars", "setCustomVar(gps,0)", "setCoordinates"])
    let call = try #require(await mock.setCoordinatesCalls.first)
    #expect(abs(call.latitude - 37.7749) < 0.0001)
    #expect(lastResponse(viewModel) == "OK")
  }

  // MARK: - Confirmation flow

  @Test
  func `reboot requires confirmation and executes on yes`() async {
    let mock = TestRadioTransport()
    let viewModel = await makeViewModel(mock: mock)

    await run(viewModel, "reboot")
    #expect(viewModel.pendingConfirmation == .reboot)
    #expect(viewModel.promptText.contains("confirm reboot?"))

    await run(viewModel, "y")

    #expect(await mock.rebootCalled)
    #expect(lastResponse(viewModel) == "OK - rebooting")
    #expect(viewModel.pendingConfirmation == nil)
  }

  @Test
  func `reboot is cancelled on no`() async {
    let mock = TestRadioTransport()
    let viewModel = await makeViewModel(mock: mock)

    await run(viewModel, "reboot")
    await run(viewModel, "no")

    #expect(await mock.rebootCalled == false)
    #expect(viewModel.pendingConfirmation == nil)
    #expect(viewModel.outputLines.contains { $0.text.contains("cancelled") })
  }

  @Test
  func `confirmation answer is not added to history`() async {
    let mock = TestRadioTransport()
    let viewModel = await makeViewModel(mock: mock)

    await run(viewModel, "reboot")
    await run(viewModel, "y")

    #expect(viewModel.commandHistory.contains("reboot"))
    #expect(!viewModel.commandHistory.contains("y"))
  }

  @Test
  func `cancel while pending clears the confirmation`() async {
    let mock = TestRadioTransport()
    let viewModel = await makeViewModel(mock: mock)

    await run(viewModel, "reboot")
    #expect(viewModel.pendingConfirmation == .reboot)

    viewModel.cancelCurrentCommand()

    #expect(viewModel.pendingConfirmation == nil)
    #expect(await mock.rebootCalled == false)
    #expect(viewModel.outputLines.contains { $0.text.contains("cancelled") })
  }

  // MARK: - Advert closure

  @Test
  func `advert sends flood and advert.zerohop sends zero-hop`() async {
    let mock = TestRadioTransport()
    let floods = FloodRecorder()
    let viewModel = await makeViewModel(mock: mock, floods: floods)

    await run(viewModel, "advert")
    #expect(floods.recorded == [true])
    #expect(lastResponse(viewModel) == "OK - flood advert sent")

    await run(viewModel, "advert.zerohop")
    #expect(floods.recorded == [true, false])
    #expect(lastResponse(viewModel) == "OK - zero-hop advert sent")
  }

  @Test
  func `floodadv sends flood`() async {
    let mock = TestRadioTransport()
    let floods = FloodRecorder()
    let viewModel = await makeViewModel(mock: mock, floods: floods)

    await run(viewModel, "floodadv")

    #expect(floods.recorded == [true])
    #expect(lastResponse(viewModel) == "OK - flood advert sent")
  }

  // MARK: - Errors

  @Test
  func `verification failure renders an error line`() async {
    let mock = TestRadioTransport(txPower: 5)
    await mock.setSuppressWrites(true)
    let viewModel = await makeViewModel(mock: mock)

    await run(viewModel, "set tx 22")

    #expect(viewModel.outputLines.last?.type == .error)
  }

  @Test
  func `set radio bad arguments prints usage`() async throws {
    let mock = TestRadioTransport()
    let viewModel = await makeViewModel(mock: mock)

    await run(viewModel, "set radio 869.525")

    let last = try #require(viewModel.outputLines.last)
    #expect(last.type == .error)
    #expect(last.text.contains("set radio"))
  }

  @Test
  func `custom vars populate completion keys and flush on disconnect`() async {
    let admin = makeAdminService()
    let mock = TestRadioTransport(customVars: ["gps": "0", "wifi_ssid": "off"])
    let (settings, cleanup) = await connectSettingsService(mock: mock)
    defer { cleanup() }
    let viewModel = CLIToolViewModel()
    viewModel.configure(
      dependencies: CLIToolViewModel.Dependencies(
        repeaterAdminService: { admin },
        remoteNodeService: { nil },
        settingsService: { settings },
        dataStore: { nil },
        radioID: { UUID() },
        connectedDevice: { nil },
        powerOffRadio: {}
      ),
      localDeviceName: "TestDevice",
      sendSelfAdvert: { _ in }
    )
    viewModel.activeSession = .local(deviceName: "TestDevice")

    await viewModel.updateCustomVarKeysForCompletion()
    #expect(Set(viewModel.completionEngine.customVarKeys) == ["gps", "wifi_ssid"])

    viewModel.configure(
      dependencies: CLIToolViewModel.Dependencies(
        repeaterAdminService: { nil },
        remoteNodeService: { nil },
        settingsService: { nil },
        dataStore: { nil },
        radioID: { nil },
        connectedDevice: { nil },
        powerOffRadio: {}
      ),
      localDeviceName: "TestDevice",
      sendSelfAdvert: { _ in }
    )

    #expect(viewModel.completionEngine.customVarKeys.isEmpty)
  }

  // MARK: - Disconnected

  @Test(arguments: [
    "clock", "ver", "board", "get name", "set tx 5", "reboot",
    "get custom", "get gps", "set wifi_ssid x",
  ])
  func `commands report not connected when disconnected`(line: String) async {
    let viewModel = CLIToolViewModel()
    viewModel.configure(
      dependencies: CLIToolViewModel.Dependencies(
        repeaterAdminService: { nil },
        remoteNodeService: { nil },
        settingsService: { nil },
        dataStore: { nil },
        radioID: { nil },
        connectedDevice: { nil },
        powerOffRadio: {}
      ),
      localDeviceName: "TestDevice",
      sendSelfAdvert: { _ in }
    )
    viewModel.activeSession = .local(deviceName: "TestDevice")

    await run(viewModel, line)
    // reboot needs a confirm before it reaches the guard
    if viewModel.pendingConfirmation != nil {
      await run(viewModel, "y")
    }

    #expect(viewModel.outputLines.last?.type == .error)
  }

  // MARK: - Remote passthrough regression

  @Test
  func `local get on a remote session does not touch the settings service`() async {
    let mock = TestRadioTransport(nodeName: "FieldNode")
    let viewModel = await makeViewModel(mock: mock)
    viewModel.activeSession = .remote(id: UUID(), name: "Repeater", pathLength: 1, remoteTarget: .repeater)

    await run(viewModel, "get name")

    #expect(await mock.readCount == 0)
    #expect(!viewModel.outputLines.contains { $0.text == "> FieldNode" })
  }

  @Test
  func `ghost text is suppressed while a confirmation is pending`() async {
    let mock = TestRadioTransport()
    let viewModel = await makeViewModel(mock: mock)

    await run(viewModel, "reboot")
    #expect(viewModel.pendingConfirmation == .reboot)

    viewModel.currentInput = "y"
    viewModel.updateGhostText(cursorAtEnd: true)

    #expect(viewModel.ghostText == "")
  }

  @Test
  func `v14 radio CLI routes through runCliCommand while v13 stays on custom vars`() async {
    let v14Mock = TestRadioTransport()
    let v14ViewModel = await makeViewModel(mock: v14Mock, device: makeDevice(firmwareVersion: 14))
    await run(v14ViewModel, "get cad")
    #expect(await v14Mock.runCliCommandCalls == ["get cad"])
    #expect(await v14Mock.setCustomVarCalls.isEmpty)

    let v13Mock = TestRadioTransport()
    let v13ViewModel = await makeViewModel(mock: v13Mock, device: makeDevice(firmwareVersion: 13))
    await run(v13ViewModel, "get cad")
    #expect(await v13Mock.runCliCommandCalls.isEmpty)
  }

  @Test
  func `v14 poweroff prompts and yes powers off once`() async {
    let probe = PowerOffProbe()
    let viewModel = await makeViewModel(
      mock: TestRadioTransport(),
      device: makeDevice(firmwareVersion: 14),
      powerOff: { probe.record() }
    )

    await run(viewModel, "poweroff")
    #expect(viewModel.pendingConfirmation == .powerOff)
    #expect(probe.count == 0)

    await run(viewModel, "yes")
    #expect(probe.count == 1)
    #expect(lastResponse(viewModel) == LocalCommandOutput.okPoweringOff)
    #expect(viewModel.pendingConfirmation == nil)
  }

  @Test
  func `v14 poweroff prints the unsupported message and not the ok line`() async {
    let viewModel = await makeViewModel(
      mock: TestRadioTransport(),
      device: makeDevice(firmwareVersion: 14),
      powerOff: { throw SettingsServiceError.powerOffUnsupported }
    )

    await run(viewModel, "poweroff")
    await run(viewModel, "yes")

    let texts = viewModel.outputLines.map(\.text)
    #expect(texts.contains(L10n.Localizable.Error.Settings.powerOffUnsupported))
    #expect(!texts.contains(LocalCommandOutput.okPoweringOff))
  }

  @Test
  func `cancel while power-off is active is ignored`() async throws {
    let hold = PowerOffHold()
    let viewModel = await makeViewModel(
      mock: TestRadioTransport(),
      device: makeDevice(firmwareVersion: 14),
      powerOff: { try await hold.park() }
    )

    await run(viewModel, "poweroff")
    viewModel.executeCommand("yes")
    try await waitUntil("power-off should be active") { hold.started && viewModel.powerOffCommandActive }
    viewModel.cancelCurrentCommand()
    #expect(viewModel.isWaitingForResponse)
    #expect(viewModel.powerOffCommandActive)
    hold.resume()
    try await waitUntil("power-off should finish") { !viewModel.isWaitingForResponse }

    let texts = viewModel.outputLines.map(\.text)
    #expect(texts.filter { $0 == LocalCommandOutput.okPoweringOff }.count == 1)
    #expect(!texts.contains(L10n.Tools.Tools.Cli.cancelled))
  }

  @Test
  func `v13 poweroff is an unknown command`() async {
    let probe = PowerOffProbe()
    let viewModel = await makeViewModel(
      mock: TestRadioTransport(),
      device: makeDevice(firmwareVersion: 13),
      powerOff: { probe.record() }
    )

    await run(viewModel, "poweroff")

    #expect(viewModel.pendingConfirmation == nil)
    #expect(probe.count == 0)
    #expect(viewModel.outputLines.contains { $0.text == "\(L10n.Tools.Tools.Cli.unknownCommand) poweroff" })
  }

  @Test
  func `a completed radio cli command submits without an added argument`() async {
    let mock = TestRadioTransport()
    let viewModel = await makeViewModel(mock: mock, device: makeDevice(firmwareVersion: 14))
    viewModel.currentInput = "get wifi.ss"

    viewModel.tabComplete()
    await run(viewModel, viewModel.currentInput)

    #expect(await mock.runCliCommandCalls == ["get wifi.ssid"])
    #expect(viewModel.commandHistory.last == "get wifi.ssid")
  }

  @Test
  func `a selected radio cli completion submits without an added argument`() async throws {
    let mock = TestRadioTransport()
    let viewModel = await makeViewModel(mock: mock, device: makeDevice(firmwareVersion: 14))
    viewModel.currentInput = "get wifi."
    let suggestions = try #require(viewModel.tabComplete())
    viewModel.tabSelectionIndex = try #require(suggestions.firstIndex(of: "wifi.ssid"))

    #expect(viewModel.applySelectedSuggestion())
    await run(viewModel, viewModel.currentInput)

    #expect(await mock.runCliCommandCalls == ["get wifi.ssid"])
  }

  @Test
  func `completing a radio cli setter preserves the entered value`() async {
    let mock = TestRadioTransport()
    let viewModel = await makeViewModel(mock: mock, device: makeDevice(firmwareVersion: 14))
    viewModel.currentInput = "set wifi.ss"

    viewModel.tabComplete()
    viewModel.currentInput += " my net  "
    await run(viewModel, viewModel.currentInput)

    #expect(await mock.runCliCommandCalls == ["set wifi.ssid  my net  "])
  }

  @Test(arguments: [
    "set wifi.pwd ",
    "set wifi.pwd secret  ",
    "set wifi.ssid  my net  ",
    "set wifi.ssid café"
  ])
  func `radio cli sends echoes and recalls the submitted line`(_ line: String) async {
    let mock = TestRadioTransport()
    let viewModel = await makeViewModel(mock: mock, device: makeDevice(firmwareVersion: 14))

    await run(viewModel, line)
    let echoed = viewModel.outputLines.last { $0.type == .command }
    #expect(echoed.map { viewModel.getResponseBlock(containing: $0) } == line)
    #expect(viewModel.commandHistory.last == line)

    viewModel.historyUp()
    #expect(viewModel.currentInput == line)
    await run(viewModel, viewModel.currentInput)

    #expect(await mock.runCliCommandCalls == [line, line])
  }

  @Test
  func `whitespace and spaced app commands stay local`() async {
    let mock = TestRadioTransport()
    let viewModel = await makeViewModel(mock: mock, device: makeDevice(firmwareVersion: 14))

    await run(viewModel, "   ")
    await run(viewModel, "  help  ")
    await run(viewModel, "reboot")
    await run(viewModel, "  yes  ")

    #expect(await mock.runCliCommandCalls.isEmpty)
    #expect(viewModel.commandHistory == ["help", "reboot"])
    #expect(viewModel.outputLines.contains { $0.text == L10n.Tools.Tools.Cli.helpHeader })
    #expect(lastResponse(viewModel) == LocalCommandOutput.okRebooting)
  }

  @Test
  func `a pending login masks the password and leaves it out of history`() async {
    let viewModel = await makeViewModel(mock: TestRadioTransport(), device: makeDevice(firmwareVersion: 14))
    viewModel.pendingLoginContact = ContactDTO(
      id: UUID(),
      radioID: UUID(),
      publicKey: Data(repeating: 0x11, count: 32),
      name: "Peer",
      nodeType: .repeater,
      flags: 0,
      outPathLength: 0xFF,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: nil,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0
    )

    await run(viewModel, "  secret  ")

    let echoed = viewModel.outputLines.last { $0.type == .command }
    #expect(echoed?.text == "\(L10n.Tools.Tools.Cli.passwordPrompt) ****")
    #expect(!viewModel.commandHistory.contains { $0.contains("secret") })
    #expect(!viewModel.outputLines.contains { $0.text.contains("secret") })
  }

  @Test
  func `a remote session still forwards the trimmed line`() async {
    let mock = TestRadioTransport()
    let viewModel = await makeViewModel(mock: mock, device: makeDevice(firmwareVersion: 14))
    viewModel.activeSession = .remote(id: UUID(), name: "Repeater", pathLength: 1, remoteTarget: .repeater)

    await run(viewModel, "set wifi.pwd ")
    await run(viewModel, "  reboot now  ")

    #expect(await mock.runCliCommandCalls.isEmpty)
    #expect(viewModel.commandHistory == ["set wifi.pwd", "reboot now"])
    let echoed = viewModel.outputLines.filter { $0.type == .command }.map { viewModel.getResponseBlock(containing: $0) }
    #expect(echoed == ["set wifi.pwd", "reboot now"])
  }

  @Test
  func `v14 logout does not call runCliCommand`() async {
    let mock = TestRadioTransport()
    let viewModel = await makeViewModel(mock: mock, device: makeDevice(firmwareVersion: 14))
    await run(viewModel, "logout")
    #expect(await mock.runCliCommandCalls.isEmpty)
  }

  @Test(arguments: [
    ("set wifi.ssid terminal", "set wifi.ssid terminal", false),
    ("   set wifi.ssid terminal", "set wifi.ssid terminal", false),
    ("01|set wifi.ssid terminal", "01|set wifi.ssid terminal", true),
    ("02|set wifi.pwd ", "02|set wifi.pwd ", true)
  ])
  func `local WiFi passthrough forwards command to runCliCommand`(
    _ command: String,
    expectedWire: String,
    preservesPrefix: Bool
  ) async {
    let mock = TestRadioTransport(preservesRawCLICommands: preservesPrefix)
    await mock.setCLIReply("> OK")
    let tools = await makeViewModel(mock: mock, device: makeDevice(firmwareVersion: 14))

    await run(tools, command)

    #expect(!tools.isWaitingForResponse)
    #expect(await mock.runCliCommandCalls.last == expectedWire)
    tools.cleanup()
  }

  // MARK: - Helpers

  private func connectSettingsService(
    mock: TestRadioTransport,
    radioID: UUID = UUID()
  ) async -> (SettingsService, @Sendable () -> Void) {
    let deviceID = UUID()
    let snapshot = await mock.selfInfoSnapshot()
    let seeded = DeviceDTO.testFixture(
      radioID: radioID,
      publicKey: snapshot.publicKey,
      nodeName: snapshot.nodeName,
      firmwareVersion: mock.firmwareVersion,
      maxChannels: mock.maxChannels,
      connectionMethods: [.bluetooth(peripheralUUID: deviceID, displayName: nil)]
    )
    let container: TestRustContainer
    let bridge: AppleRustEngineBridge
    let resolvedRadioID: UUID
    do {
      container = try TestRustSeed.openContainer(devices: [seeded], clock: TestRustClock())
      (bridge, resolvedRadioID) = try await container.connectTestRadio(mock, deviceID: deviceID)
    } catch {
      preconditionFailure("Failed to connect test radio: \(error)")
    }
    await mock.resetRecordedCounters()
    let service = SettingsService(host: container.host, radioID: resolvedRadioID)
    return (service, {
      bridge.close()
      container.shutdown()
    })
  }

  private func makeViewModel(
    mock: TestRadioTransport,
    device: DeviceDTO? = nil,
    floods: FloodRecorder? = nil,
    powerOff: @escaping @MainActor () async throws -> Void = {},
    settings: SettingsService? = nil
  ) async -> CLIToolViewModel {
    let radioID = settings?.radioID ?? device?.radioID ?? UUID()
    let service: SettingsService
    let cleanup: (@Sendable () -> Void)?
    if let settings {
      service = settings
      cleanup = nil
    } else {
      let connected = await connectSettingsService(mock: mock, radioID: radioID)
      service = connected.0
      cleanup = connected.1
    }
    let currentDevice = device?.copy { $0.radioID = radioID }
    let viewModel = CLIToolViewModel()
    viewModel.configure(
      dependencies: CLIToolViewModel.Dependencies(
        repeaterAdminService: { nil },
        remoteNodeService: { nil },
        settingsService: { service },
        dataStore: { nil },
        radioID: { currentDevice?.radioID },
        connectedDevice: { currentDevice },
        powerOffRadio: powerOff
      ),
      localDeviceName: "TestDevice",
      sendSelfAdvert: { [mock] flood in
        _ = mock
        _ = cleanup
        floods?.record(flood)
      }
    )
    viewModel.activeSession = .local(deviceName: "TestDevice")
    return viewModel
  }

  /// A live `RepeaterAdminService` whose collaborators are never driven; the
  /// disconnect test only compares its identity across two `configure` calls.
  private func makeAdminService() -> RepeaterAdminService {
    guard let services = try? ServiceContainer.forTesting() else {
      preconditionFailure("Failed to construct ServiceContainer for testing")
    }
    return services.repeaterAdminService
  }

  private func run(_ viewModel: CLIToolViewModel, _ line: String) async {
    viewModel.executeCommand(line)
    let deadline = ContinuousClock.now + .seconds(1)
    while viewModel.isWaitingForResponse, ContinuousClock.now < deadline {
      try? await Task.sleep(for: .milliseconds(1))
    }
  }

  private func lastResponse(_ viewModel: CLIToolViewModel) -> String? {
    viewModel.outputLines.last { $0.type == .response }?.text
  }

  private func makeDevice(
    firmwareVersion: UInt8 = 9,
    manualAddContacts: Bool = false,
    multiAcks: UInt8 = 0
  ) -> DeviceDTO {
    DeviceDTO(
      radioID: UUID(),
      publicKey: Data(repeating: 0x01, count: 32),
      nodeName: "TestDevice",
      firmwareVersion: firmwareVersion,
      firmwareVersionString: "1.13.0",
      manufacturerName: "Test",
      buildDate: "",
      maxContacts: 100,
      maxChannels: 16,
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
      manualAddContacts: manualAddContacts,
      autoAddConfig: 0,
      autoAddMaxHops: 0,
      multiAcks: multiAcks,
      telemetryModeBase: 0,
      telemetryModeLoc: 0,
      telemetryModeEnv: 0,
      advertLocationPolicy: 0,
      lastConnected: Date(),
      lastContactSync: 0,
      pairingState: .paired,
      ocvPreset: nil,
      customOCVArrayString: nil,
      connectionMethods: []
    )
  }
}

// MARK: - Power Off Probe

@MainActor
final class PowerOffProbe {
  private(set) var count = 0

  func record() {
    count += 1
  }
}

@MainActor
final class PowerOffHold {
  private(set) var started = false
  private var continuation: CheckedContinuation<Void, Error>?

  func park() async throws {
    started = true
    try await withCheckedThrowingContinuation { continuation = $0 }
  }

  func resume(throwing error: Error? = nil) {
    let continuation = continuation
    self.continuation = nil
    if let error {
      continuation?.resume(throwing: error)
    } else {
      continuation?.resume()
    }
  }
}

// MARK: - Flood Recorder

@MainActor
final class FloodRecorder {
  private(set) var recorded: [Bool] = []
  func record(_ flood: Bool) {
    recorded.append(flood)
  }
}
