import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

// MARK: - CLIToolViewModel Tests

@Suite("CLIToolViewModel Tests")
@MainActor
struct CLIToolViewModelTests {
  // MARK: - Helper

  private func makeDependencies(
    repeaterAdminService: @escaping @MainActor () -> RepeaterAdminService? = { nil },
    remoteNodeService: @escaping @MainActor () -> RemoteNodeService? = { nil },
    settingsService: @escaping @MainActor () -> SettingsService? = { nil },
    dataStore: @escaping @MainActor () -> DataStore? = { nil },
    radioID: @escaping @MainActor () -> UUID? = { nil },
    connectedDevice: @escaping @MainActor () -> DeviceDTO? = { nil },
    powerOffRadio: @escaping @MainActor () async throws -> Void = {}
  ) -> CLIToolViewModel.Dependencies {
    CLIToolViewModel.Dependencies(
      repeaterAdminService: repeaterAdminService,
      remoteNodeService: remoteNodeService,
      settingsService: settingsService,
      dataStore: dataStore,
      radioID: radioID,
      connectedDevice: connectedDevice,
      powerOffRadio: powerOffRadio
    )
  }

  private func createConfiguredViewModel() -> CLIToolViewModel {
    let viewModel = CLIToolViewModel()
    viewModel.configure(
      dependencies: makeDependencies(),
      localDeviceName: "TestDevice",
      sendSelfAdvert: { _ in }
    )
    return viewModel
  }

  // MARK: - Prompt Tests

  @Test
  func `Prompt shows disconnected when no session`() {
    let viewModel = createConfiguredViewModel()
    viewModel.configure(
      dependencies: makeDependencies(),
      localDeviceName: "Test",
      sendSelfAdvert: { _ in }
    )
    #expect(viewModel.promptText.contains("disconnected"))
  }

  @Test
  func `Prompt shows countdown during login`() {
    let viewModel = CLIToolViewModel()
    viewModel.configure(
      dependencies: makeDependencies(),
      localDeviceName: "TestDevice",
      sendSelfAdvert: { _ in }
    )
    #expect(!viewModel.promptText.contains("Logging in"))
  }

  // MARK: - History Tests

  @Test
  func `History navigation up retrieves previous commands`() async throws {
    let viewModel = createConfiguredViewModel()
    viewModel.executeCommand("first")
    try await waitUntil("first command should finish") { !viewModel.isWaitingForResponse }
    viewModel.executeCommand("second")

    viewModel.historyUp()
    #expect(viewModel.currentInput == "second")

    viewModel.historyUp()
    #expect(viewModel.currentInput == "first")
  }

  @Test
  func `History navigation down moves forward through history`() async throws {
    let viewModel = createConfiguredViewModel()
    viewModel.executeCommand("first")
    try await waitUntil("first command should finish") { !viewModel.isWaitingForResponse }
    viewModel.executeCommand("second")

    viewModel.historyUp()
    viewModel.historyUp()
    viewModel.historyDown()

    #expect(viewModel.currentInput == "second")
  }

  @Test
  func `History is limited to 100 entries`() async {
    let viewModel = createConfiguredViewModel()
    for i in 0..<150 {
      viewModel.executeCommand("command\(i)")
      // Let the command task finish and release the busy claim.
      await Task.yield()
    }

    // Navigate to oldest entry
    for _ in 0..<100 {
      viewModel.historyUp()
    }

    // Should be command50 (oldest after trimming), not command0
    #expect(viewModel.currentInput == "command50")
  }

  @Test
  func `Login command stored in history without password`() {
    let viewModel = createConfiguredViewModel()
    viewModel.executeCommand("login MyRepeater")

    viewModel.historyUp()
    #expect(viewModel.currentInput == "login MyRepeater")
  }

  // MARK: - Built-in Commands Tests

  @Test
  func `Clear command removes output`() async throws {
    let viewModel = createConfiguredViewModel()
    viewModel.executeCommand("help")
    try await waitUntil("help output should appear") {
      !viewModel.outputLines.isEmpty
    }

    viewModel.executeCommand("clear")
    try await waitUntil("output should be cleared") {
      viewModel.outputLines.isEmpty
    }
  }

  @Test
  func `Help command shows available commands`() async throws {
    let viewModel = createConfiguredViewModel()
    viewModel.executeCommand("help")
    try await waitUntil("help output should appear") {
      viewModel.outputLines.contains { $0.text.contains("login") }
    }

    let output = viewModel.outputLines.map(\.text).joined(separator: "\n")
    #expect(output.contains("login"))
    #expect(output.contains("logout"))
    #expect(output.contains("session"))
  }

  // MARK: - Output Management Tests

  @Test
  func `Output lines are limited to prevent memory growth`() async throws {
    let viewModel = createConfiguredViewModel()
    for i in 0..<1100 {
      viewModel.executeCommand("command\(i)")
      // Let the command task finish and release the busy claim.
      await Task.yield()
    }

    try await waitUntil("output should be trimmed after commands") {
      viewModel.outputLines.count <= 1000
    }
  }

  // MARK: - Session Tests

  @Test
  func `Session list shows local`() async throws {
    let viewModel = createConfiguredViewModel()
    viewModel.executeCommand("session list")
    try await waitUntil("session list output should appear") {
      viewModel.outputLines.contains { $0.text.contains("local") }
    }

    let output = viewModel.outputLines.map(\.text).joined(separator: "\n")
    #expect(output.contains("local"))
  }

  // MARK: - Cancellation Tests

  @Test
  func `Cancel command stops waiting`() async throws {
    let viewModel = createConfiguredViewModel()
    viewModel.executeCommand("help")
    try await waitUntil("help output should appear") {
      !viewModel.outputLines.isEmpty
    }

    viewModel.cancelCurrentCommand()

    #expect(!viewModel.isWaitingForResponse)
  }

  @Test
  func `Resumed cancelled command does not clear a newer command's busy flag`() async throws {
    let radio = TestRadioTransport()
    let container = try TestRustContainer()
    defer { container.shutdown() }
    let (bridge, radioID) = try await container.connectTestRadio(radio)
    defer { bridge.close() }
    let settings = SettingsService(host: container.host, radioID: radioID)
    let device = DeviceDTO.testFixture(radioID: radioID)
    let viewModel = CLIToolViewModel()
    viewModel.configure(
      dependencies: makeDependencies(
        settingsService: { settings },
        radioID: { radioID },
        connectedDevice: { device }
      ),
      localDeviceName: "TestDevice",
      sendSelfAdvert: { _ in }
    )
    viewModel.activeSession = .local(deviceName: "TestDevice")
    defer { viewModel.cleanup() }

    await radio.holdReplies(for: .getTime)
    viewModel.executeCommand("clock")
    try await waitUntil("task A should claim the busy flag and park at getTime") {
      let held = await radio.heldReplyCount(for: .getTime)
      return viewModel.isWaitingForResponse && held == 1
    }

    viewModel.cancelCurrentCommand()
    #expect(!viewModel.isWaitingForResponse)

    await radio.holdReplies(for: .getBattery)
    viewModel.executeCommand("get bat")
    try await waitUntil("task B should claim the busy flag") { viewModel.isWaitingForResponse }

    await radio.releaseReplies(for: .getTime)
    try await waitUntil("task B should reach getBattery after A settles") {
      await radio.heldReplyCount(for: .getBattery) == 1
    }
    for _ in 0..<10 {
      await Task.yield()
    }

    #expect(viewModel.isWaitingForResponse)

    await radio.releaseReplies(for: .getBattery)
    try await waitUntil("task B completion should clear the busy flag") {
      !viewModel.isWaitingForResponse
    }
  }

  // MARK: - Empty Input Tests

  @Test
  func `Empty input shows prompt echo`() {
    let viewModel = createConfiguredViewModel()

    let initialCount = viewModel.outputLines.count
    let initialHistoryCount = viewModel.commandHistory.count
    viewModel.currentInput = ""
    viewModel.executeCommand("")

    #expect(viewModel.outputLines.count == initialCount + 1)
    #expect(viewModel.commandHistory.count == initialHistoryCount)
    #expect(viewModel.outputLines.last?.type == .command)
  }

  // MARK: - Ghost Text Tests

  @Test
  func `Ghost text shows suffix for matching command`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "hel"

    viewModel.updateGhostText(cursorAtEnd: true)

    #expect(viewModel.ghostText == "p")
  }

  @Test
  func `Ghost text empty when no match`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "xyz"

    viewModel.updateGhostText(cursorAtEnd: true)

    #expect(viewModel.ghostText == "")
  }

  @Test
  func `Ghost text empty for empty input`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = ""

    viewModel.updateGhostText(cursorAtEnd: true)

    #expect(viewModel.ghostText == "")
  }

  @Test
  func `Ghost text empty when cursor not at end`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "hel"

    viewModel.updateGhostText(cursorAtEnd: false)

    #expect(viewModel.ghostText == "")
  }

  @Test
  func `Accept ghost text appends to input`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "hel"
    viewModel.updateGhostText(cursorAtEnd: true)

    viewModel.acceptGhostText()

    #expect(viewModel.currentInput == "help")
    #expect(viewModel.ghostText == "")
  }

  @Test
  func `Accept ghost text does nothing when empty`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "xyz"
    viewModel.updateGhostText(cursorAtEnd: true)

    viewModel.acceptGhostText()

    #expect(viewModel.currentInput == "xyz")
  }

  // MARK: - Tab Completion Tests

  @Test
  func `Tab completion single match auto-completes`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "hel"

    viewModel.tabComplete()

    #expect(viewModel.currentInput == "help ")
  }

  @Test
  func `Tab completion multiple matches returns suggestions`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "lo"

    let suggestions = viewModel.tabComplete()

    #expect(suggestions != nil)
    #expect(suggestions?.contains("login") == true)
    #expect(suggestions?.contains("logout") == true)
  }

  @Test
  func `Tab completion no match returns nil`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "xyz"

    let suggestions = viewModel.tabComplete()

    #expect(suggestions == nil)
  }

  @Test
  func `Ghost text shows argument completion after space`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "session l"

    viewModel.updateGhostText(cursorAtEnd: true)

    #expect(viewModel.ghostText == "ist" || viewModel.ghostText == "ocal")
  }

  // MARK: - Interactive Tab Completion Tests

  @Test
  func `First tab shows suggestions without selection`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "lo"

    let suggestions = viewModel.tabComplete()

    #expect(suggestions != nil)
    #expect(viewModel.tabSuggestions != nil)
    #expect(viewModel.tabSelectionIndex == nil)
  }

  @Test
  func `Second tab enters selection mode`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "lo"

    _ = viewModel.tabComplete()
    _ = viewModel.tabComplete()

    #expect(viewModel.tabSelectionIndex == 0)
  }

  @Test
  func `Third tab cycles to next suggestion`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "lo"

    _ = viewModel.tabComplete()
    _ = viewModel.tabComplete()
    _ = viewModel.tabComplete()

    #expect(viewModel.tabSelectionIndex == 1)
  }

  @Test
  func `Tab cycles wrap around`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "lo"

    _ = viewModel.tabComplete()
    let count = viewModel.tabSuggestions?.count ?? 0

    // Cycle through all suggestions plus one more
    for _ in 0..<(count + 1) {
      _ = viewModel.tabComplete()
    }

    #expect(viewModel.tabSelectionIndex == 0)
  }

  @Test
  func `Apply selected suggestion returns true when in selection mode`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "lo"

    _ = viewModel.tabComplete()
    _ = viewModel.tabComplete()

    let applied = viewModel.applySelectedSuggestion()

    #expect(applied == true)
    #expect(viewModel.currentInput == "login ")
    #expect(viewModel.tabSuggestions == nil)
    #expect(viewModel.tabSelectionIndex == nil)
  }

  @Test
  func `Apply selected suggestion returns false when not in selection mode`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "lo"

    _ = viewModel.tabComplete()

    let applied = viewModel.applySelectedSuggestion()

    #expect(applied == false)
  }

  @Test
  func `Clear tab state clears suggestions and selection`() {
    let viewModel = createConfiguredViewModel()
    viewModel.currentInput = "lo"

    _ = viewModel.tabComplete()
    _ = viewModel.tabComplete()

    viewModel.clearTabState()

    #expect(viewModel.tabSuggestions == nil)
    #expect(viewModel.tabSelectionIndex == nil)
  }

  @Test
  func `Sensor contacts are listed by nodes and accepted by login`() async throws {
    let container = try TestRustContainer()
    defer { container.shutdown() }
    let sensorKey = Data(repeating: 0x77, count: ProtocolLimits.publicKeySize)
    let radio = TestRadioTransport()
    await radio.setContact(MeshContact(
      id: sensorKey.hexString,
      publicKey: sensorKey,
      type: .sensor,
      flags: [],
      outPathLength: 0,
      outPath: Data(),
      advertisedName: "WeatherSensor",
      lastAdvertisement: Date(timeIntervalSince1970: 0),
      latitude: 0,
      longitude: 0,
      lastModified: Date(timeIntervalSince1970: 0)
    ))
    let (bridge, radioID) = try await container.connectTestRadio(radio)
    defer { bridge.close() }
    let store = PersistenceStore(modelContainer: container)
    let services = ServiceContainer.forTesting(host: container.host, radioID: radioID, dataStore: store)
    defer { Task { await services.tearDown() } }

    let sensor = try #require(try await store.fetchContact(radioID: radioID, publicKey: sensorKey))

    let viewModel = CLIToolViewModel()
    viewModel.configure(
      dependencies: makeDependencies(
        remoteNodeService: { services.remoteNodeService },
        dataStore: { store },
        radioID: { radioID }
      ),
      localDeviceName: "TestDevice",
      sendSelfAdvert: { _ in }
    )
    viewModel.activeSession = .local(deviceName: "TestDevice")
    defer { viewModel.cleanup() }

    await viewModel.handleNodesCommand()
    let nodesOutput = viewModel.outputLines.map(\.text).joined(separator: "\n")
    #expect(nodesOutput.contains("WeatherSensor"))
    #expect(nodesOutput.contains(L10n.Contacts.Contacts.NodeKind.sensor))

    await viewModel.handleLogin("WeatherSensor")
    #expect(viewModel.pendingLoginContact?.id == sensor.id)
  }

  @Test(arguments: [
    (ContactType.repeater, CLIRemoteTarget.repeater, true),
    (ContactType.sensor, CLIRemoteTarget.sensor, false)
  ])
  func `remote reboot timeout reports sent for repeater and timeout error for sensor`(
    contactType: ContactType,
    target: CLIRemoteTarget,
    expectSent: Bool
  ) async throws {
    let clock = TestRustClock()
    let radio = TestRadioTransport()
    let peerKey = Data(repeating: 0x5A, count: ProtocolLimits.publicKeySize)
    await radio.setContact(MeshContact(
      id: UUID().uuidString,
      publicKey: peerKey,
      type: contactType,
      flags: [],
      outPathLength: 0,
      outPath: Data(),
      advertisedName: "Peer",
      lastAdvertisement: Date(timeIntervalSince1970: 0),
      latitude: 0,
      longitude: 0,
      lastModified: Date(timeIntervalSince1970: 0)
    ))
    let deviceID = UUID()
    let snapshot = await radio.selfInfoSnapshot()
    let seededRadioID = try TestRustSeed.canonicalRadioID(publicKey: snapshot.publicKey)
    let seededDevice = DeviceDTO.testFixture(
      radioID: seededRadioID,
      publicKey: snapshot.publicKey,
      nodeName: snapshot.nodeName,
      firmwareVersion: radio.firmwareVersion,
      maxChannels: radio.maxChannels,
      connectionMethods: [.bluetooth(peripheralUUID: deviceID, displayName: nil)]
    )
    let container = try TestRustSeed.openContainer(devices: [seededDevice], clock: clock)
    defer { container.shutdown() }
    let store = PersistenceStore(modelContainer: container)
    let role: RemoteNodeRole = contactType == .sensor ? .sensor : .repeater
    let seededSession = RemoteAdminTargetDTO(
      radioID: seededRadioID,
      publicKey: peerKey,
      name: "Peer",
      role: role,
      isConnected: true,
      permissionLevel: .admin
    )
    try await store.saveRemoteAdminTargetDTO(seededSession)

    let (bridge, radioID) = try await container.connectTestRadio(radio, deviceID: deviceID)
    defer { bridge.close() }
    let services = ServiceContainer.forTesting(host: container.host, radioID: radioID, dataStore: store)
    defer { Task { await services.tearDown() } }
    let session = try #require(try await store.fetchRemoteAdminTarget(radioID: radioID, publicKey: peerKey))

    let viewModel = CLIToolViewModel()
    viewModel.configure(
      dependencies: makeDependencies(
        repeaterAdminService: { services.repeaterAdminService },
        remoteNodeService: { services.remoteNodeService },
        dataStore: { store },
        radioID: { radioID }
      ),
      localDeviceName: "TestDevice",
      sendSelfAdvert: { _ in }
    )
    viewModel.activeSession = .remote(
      id: session.id,
      name: "Peer",
      pathLength: 0,
      remoteTarget: target
    )
    defer { viewModel.cleanup() }

    await radio.holdReplies(for: .sendMessage)
    let sentBefore = await radio.sentData.count
    let commandTask = Task { await viewModel.sendRemoteCommand("reboot") }
    try await waitUntil(timeout: .seconds(2), "reboot command should transmit") {
      let sentCount = await radio.sentData.count
      let heldCount = await radio.heldReplyCount(for: .sendMessage)
      return sentCount > sentBefore && heldCount == 1
    }
    let commandTimeoutMs: UInt64 = 8000
    try await waitUntil(timeout: .seconds(2), "reboot send-ack timeout timer should arm") {
      (clock.maxSleepRemainingMs ?? 0) >= commandTimeoutMs
    }
    clock.advance(milliseconds: commandTimeoutMs)
    await commandTask.value
    await radio.discardHeldReplies(for: .sendMessage)

    let lastLine = try #require(viewModel.outputLines.last)
    if expectSent {
      #expect(lastLine.type == .success)
      #expect(lastLine.text == L10n.Tools.Tools.Cli.rebootSent)
    } else {
      #expect(lastLine.type == .error)
      #expect(lastLine.text == L10n.Tools.Tools.Cli.commandTimeout)
    }
  }
}
