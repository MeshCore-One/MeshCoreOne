import Foundation
@testable import MC1
@testable import MC1Services
import Testing

@Suite("CLI session selection", .timeLimit(.minutes(1)))
@MainActor
struct CLISessionSelectionTests {
  @Test
  func `minimum integer session number reports an error without changing the active session`() async throws {
    let viewModel = CLIToolViewModel()
    let activeSession = CLISession.local(deviceName: "Test radio")
    viewModel.activeSession = activeSession

    viewModel.executeCommand("session \(Int.min)")
    try await waitUntil("Session command should finish") { !viewModel.isWaitingForResponse }

    #expect(viewModel.activeSession == activeSession)
    let output = try #require(viewModel.outputLines.last)
    #expect(output.type == .error)
    #expect(output.text == "\(L10n.Tools.Tools.Cli.sessionNotFound) \(Int.min)")
  }

  @Test(arguments: [Int.min, Int.min + 1, -1, 0, 4, Int.max], ["session ", "s"])
  func `invalid numeric sessions preserve the active remote session`(number: Int, commandPrefix: String) async throws {
    let viewModel = makeViewModel()
    let activeSession = try #require(viewModel.remoteSessions.last)
    viewModel.activeSession = activeSession

    viewModel.executeCommand("\(commandPrefix)\(number)")
    try await waitUntil("Session command should finish") { !viewModel.isWaitingForResponse }

    #expect(viewModel.activeSession == activeSession)
    let output = try #require(viewModel.outputLines.last)
    #expect(output.type == .error)
    #expect(output.text == "\(L10n.Tools.Tools.Cli.sessionNotFound) \(number)")
  }

  @Test(arguments: [
    ("session 1", "Test radio"), ("s1", "Test radio"),
    ("session 2", "Alpha"), ("s2", "Alpha"),
    ("session 3", "Bravo"), ("s3", "Bravo"),
    ("session local", "Test radio"),
    ("session bravo", "Bravo"), ("session ALPHA", "Alpha")
  ])
  func `valid session selectors keep their existing mapping`(command: String, expectedName: String) async throws {
    let viewModel = makeViewModel()
    viewModel.activeSession = viewModel.remoteSessions.last

    viewModel.executeCommand(command)
    try await waitUntil("Session command should finish") { !viewModel.isWaitingForResponse }

    let activeSession = try #require(viewModel.activeSession)
    #expect(activeSession.name == expectedName)
    if expectedName == viewModel.localDeviceName {
      #expect(activeSession.isLocal)
    } else {
      #expect(activeSession == viewModel.remoteSessions.first { $0.name == expectedName })
    }
    #expect(viewModel.outputLines.last?.type == .success)
  }

  private func makeViewModel() -> CLIToolViewModel {
    let viewModel = CLIToolViewModel()
    viewModel.localDeviceName = "Test radio"
    viewModel.remoteSessions = [
      .remote(id: UUID(), name: "Alpha", pathLength: 1, remoteTarget: .repeater),
      .remote(id: UUID(), name: "Bravo", pathLength: 2, remoteTarget: .room)
    ]
    return viewModel
  }

  @Test
  func `re-logging in updates the existing session slot without duplicating it`() async throws {
    let transport = ConnectionTestRadioTransport()
    let container = try TestRustContainer()
    defer { container.shutdown() }
    let (bridge, radioID) = try await container.connectTestRadio(transport)
    defer { bridge.close() }
    let store = PersistenceStore(modelContainer: container)
    let services = ServiceContainer.forTesting(host: container.host, radioID: radioID, dataStore: store)
    defer { Task { await services.tearDown() } }

    let alphaKey = Data((0..<32).map { _ in UInt8.random(in: 0...255) })
    var bravoKey = Data((0..<32).map { _ in UInt8.random(in: 0...255) })
    if bravoKey == alphaKey {
      bravoKey[0] &+= 1
    }

    let alpha = makeRepeaterContact(radioID: radioID, publicKey: alphaKey, name: "Alpha", outPathLength: 1)
    let bravo = makeRepeaterContact(radioID: radioID, publicKey: bravoKey, name: "Bravo", outPathLength: 2)
    let alphaRenamed = makeRepeaterContact(
      id: alpha.id,
      radioID: radioID,
      publicKey: alphaKey,
      name: "Alpha Renamed",
      outPathLength: 3
    )
    try await store.saveContact(alpha)
    try await store.saveContact(bravo)
    await transport.setContact(MeshContact(
      id: alphaKey.hexString, publicKey: alphaKey, type: .repeater, flags: [],
      outPathLength: 1, outPath: Data([0x10]), advertisedName: "Alpha",
      lastAdvertisement: Date(timeIntervalSince1970: 0), latitude: 0, longitude: 0, lastModified: Date(timeIntervalSince1970: 0)
    ))
    await transport.setContact(MeshContact(
      id: bravoKey.hexString, publicKey: bravoKey, type: .repeater, flags: [],
      outPathLength: 2, outPath: Data([0x10, 0x10]), advertisedName: "Bravo",
      lastAdvertisement: Date(timeIntervalSince1970: 0), latitude: 0, longitude: 0, lastModified: Date(timeIntervalSince1970: 0)
    ))
    defer {
      Task {
        try? await services.remoteNodeService.deletePassword(forContact: alpha)
        try? await services.remoteNodeService.deletePassword(forContact: bravo)
      }
    }

    let viewModel = CLIToolViewModel()
    viewModel.configure(
      dependencies: CLIToolViewModel.Dependencies(
        repeaterAdminService: { services.repeaterAdminService },
        remoteNodeService: { services.remoteNodeService },
        settingsService: { nil },
        dataStore: { store },
        radioID: { radioID },
        connectedDevice: { nil },
        powerOffRadio: {},
        powerOffCancelAvailable: { false }
      ),
      localDeviceName: "Test radio",
      sendSelfAdvert: { _ in }
    )
    defer { viewModel.cleanup() }

    await viewModel.completeLogin(contact: alpha, password: "secret")
    let originalAlphaID = try #require(viewModel.remoteSessions.first?.id)
    viewModel.switchToLocal()

    await viewModel.completeLogin(contact: bravo, password: "secret")
    viewModel.switchToLocal()

    await viewModel.completeLogin(contact: alphaRenamed, password: "secret")

    #expect(viewModel.remoteSessions.count == 2)
    #expect(viewModel.remoteSessions[0].id == originalAlphaID)
    #expect(viewModel.remoteSessions[0].name == "Alpha Renamed")
    #expect(viewModel.remoteSessions[0].pathLength == 3)
    #expect(viewModel.remoteSessions[1].name == "Bravo")
    #expect(viewModel.activeSession == viewModel.remoteSessions[0])

    let outputStart = viewModel.outputLines.count
    viewModel.showSessionList()
    let listLines = viewModel.outputLines.dropFirst(outputStart).map(\.text)
    #expect(listLines.filter { $0.contains("@Alpha Renamed") }.count == 1)
    #expect(listLines.contains { $0.contains("* 2. @Alpha Renamed") })
    #expect(listLines.contains { $0.contains("  3. @Bravo") })
  }

  private func makeRepeaterContact(
    id: UUID = UUID(),
    radioID: UUID,
    publicKey: Data,
    name: String,
    outPathLength: UInt8
  ) -> ContactDTO {
    ContactDTO.testFixture(
      id: id,
      radioID: radioID,
      publicKey: publicKey,
      name: name,
      typeRawValue: ContactType.repeater.rawValue,
      outPathLength: outPathLength,
      outPath: Data(repeating: 0x10, count: Int(outPathLength)),
      lastHeardTimestamp: 0
    )
  }
}
