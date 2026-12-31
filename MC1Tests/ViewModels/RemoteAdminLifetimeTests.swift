import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@MainActor
private final class ReplyGate {
  private(set) var started = false
  private var continuation: CheckedContinuation<String, Error>?

  func wait() async throws -> String {
    started = true
    return try await withCheckedThrowingContinuation { continuation = $0 }
  }

  func succeed(_ value: String) {
    continuation?.resume(returning: value)
    continuation = nil
  }

  func fail(_ error: Error = CancellationError()) {
    continuation?.resume(throwing: error)
    continuation = nil
  }
}

@Suite("Remote admin lifetime")
@MainActor
struct RemoteAdminLifetimeTests {
  @Test
  func `sensor workspaces are scoped to radio and public key`() {
    let registry = RemoteAdminWorkspaces()
    let first = RemoteAdminTargetDTO(radioID: UUID(), publicKey: Data(repeating: 4, count: 32), name: "Sensor", role: .sensor)
    let second = RemoteAdminTargetDTO(radioID: UUID(), publicKey: first.publicKey, name: "Sensor", role: .sensor)
    let a = registry.sensor(for: first)
    let same = registry.sensor(for: first)
    let b = registry.sensor(for: second)
    #expect(a.settings === same.settings)
    #expect(a.cli === same.cli)
    #expect(a.settings !== b.settings)
    #expect(a.cli !== b.cli)
    registry.resetAllOnTerminalDisconnect()
    #expect(registry.sensor(for: first).settings !== a.settings)
  }

  private func session(radioID: UUID = UUID(), publicKey: Data, name: String) -> RemoteAdminTargetDTO {
    RemoteAdminTargetDTO(
      radioID: radioID,
      publicKey: publicKey,
      name: name,
      role: .repeater,
      permissionLevel: .admin
    )
  }

  private func contact(publicKey: Data, name: String) -> ContactDTO {
    ContactDTO(
      id: UUID(),
      radioID: UUID(),
      publicKey: publicKey,
      name: name,
      nodeType: .repeater,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: 0,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0
    )
  }

  @Test
  func `configure does not write the session display name`() async throws {
    let viewModel = RepeaterSettingsViewModel()
    let node = session(publicKey: Data(repeating: 0x11, count: 32), name: "North")
    let services = try ServiceContainer.forTesting(radioID: node.radioID)
    await viewModel.configure(
      remoteNodeService: { services.remoteNodeService },
      session: node
    )
    #expect(viewModel.helper.name == nil)
    #expect(viewModel.helper.originalName == nil)
  }

  @Test
  func `a load reply does not overwrite a name the user changed`() {
    let helper = NodeSettingsViewModel()
    helper.setNodeInfo(firmwareVersion: nil, name: "Radio", ownerInfo: nil)
    #expect(helper.name == "Radio")
    helper.name = "Edited"
    helper.setNodeInfo(firmwareVersion: "1.2", name: "Radio", ownerInfo: "owner")
    #expect(helper.name == "Edited")
    #expect(helper.originalName == "Radio")
  }

  @Test
  func `the same radio and public key share one model`() {
    let store = RemoteAdminWorkspaces()
    let radioID = UUID()
    let key = Data(repeating: 0x22, count: 32)
    let first = store.repeater(for: session(radioID: radioID, publicKey: key, name: "North"))
    first.settings.helper.name = "North"
    let again = store.repeater(for: session(radioID: radioID, publicKey: key, name: "North"))
    let other = store.repeater(for: session(radioID: radioID, publicKey: Data(repeating: 0x33, count: 32), name: "South"))

    #expect(again.settings === first.settings)
    #expect(again.settings.helper.name == "North")
    #expect(other.settings !== first.settings)
    #expect(other.settings.helper.name == nil)
  }

  @Test
  func `a repeat reply applies when a later query is cancelled`() async throws {
    let viewModel = RepeaterSettingsViewModel()
    let node = session(publicKey: Data(repeating: 0x44, count: 32), name: "North")
    let gate = ReplyGate()
    viewModel.helper.configure(
      session: .adminTarget(node),
      sendCommand: { _, command, _ in
        if command == "get repeat" {
          return try await gate.wait()
        }
        throw CancellationError()
      },
      sendRawCommand: { _, _, _ in throw CancellationError() },
      typedOperations: nil
    )
    let fetch = Task { await viewModel.fetchBehaviorSettings() }
    try await waitUntil(timeout: .seconds(1), "behavior fetch should send") { gate.started }
    gate.succeed("on")
    await fetch.value

    #expect(viewModel.repeaterEnabled == true)
    #expect(viewModel.behaviorError == false)
    #expect(!viewModel.isLoadingBehavior)
  }

  @Test
  func `older cancelled behavior fetch does not clear loading state for newer fetch`() async throws {
    let viewModel = RepeaterSettingsViewModel()
    let node = session(publicKey: Data(repeating: 0x45, count: 32), name: "North")
    let firstGate = ReplyGate()
    let secondGate = ReplyGate()

    viewModel.helper.configure(
      session: .adminTarget(node),
      sendCommand: { _, command, _ in
        guard command == "get repeat" else { throw CancellationError() }
        let useFirst = await MainActor.run { !firstGate.started }
        return useFirst ? try await firstGate.wait() : try await secondGate.wait()
      },
      sendRawCommand: { _, _, _ in throw CancellationError() },
      typedOperations: nil
    )

    let first = Task { await viewModel.fetchBehaviorSettings() }
    try await waitUntil(timeout: .seconds(1), "first behavior fetch should send") { firstGate.started }

    let second = Task { await viewModel.fetchBehaviorSettings() }
    try await waitUntil(timeout: .seconds(1), "second behavior fetch should send") { secondGate.started }

    firstGate.fail()
    await first.value
    #expect(viewModel.isLoadingBehavior)

    secondGate.succeed("on")
    await second.value
    #expect(!viewModel.isLoadingBehavior)
  }

  @Test
  func `dismiss during an apply keeps a dirty field and the success alert`() async throws {
    let helper = NodeSettingsViewModel()
    let node = session(publicKey: Data(repeating: 0x55, count: 32), name: "North")
    let gate = ReplyGate()
    helper.configure(
      session: .adminTarget(node),
      sendCommand: { _, _, _ in try await gate.wait() },
      sendRawCommand: { _, _, _ in "ok" },
      typedOperations: nil
    )
    helper.frequency = 910
    helper.bandwidth = 250
    helper.spreadingFactor = 10
    helper.codingRate = 5
    helper.radioSettingsModified = true

    let apply = Task { await helper.applyRadioSettings() }
    try await waitUntil(timeout: .seconds(1), "apply should send") { gate.started }
    helper.frequency = 915
    gate.succeed("OK")
    await apply.value

    #expect(helper.showSuccessAlert)
    #expect(helper.radioSettingsModified)
    #expect(helper.errorMessage == nil)
    try await Task.sleep(for: .milliseconds(50))
    #expect(helper.showSuccessAlert)
    helper.showSuccessAlert = false
    #expect(helper.showSuccessAlert == false)
  }

  @Test
  func `reset drops the workspace and a late apply does not publish`() async throws {
    let store = RemoteAdminWorkspaces()
    let node = session(publicKey: Data(repeating: 0x66, count: 32), name: "North")
    let models = store.repeater(for: node)
    let gate = ReplyGate()
    models.settings.helper.configure(
      session: .adminTarget(node),
      sendCommand: { _, _, _ in try await gate.wait() },
      sendRawCommand: { _, _, _ in "ok" },
      typedOperations: nil
    )
    models.settings.helper.frequency = 910
    models.settings.helper.bandwidth = 250
    models.settings.helper.spreadingFactor = 10
    models.settings.helper.codingRate = 5

    let apply = Task { await models.settings.helper.applyRadioSettings() }
    try await waitUntil(timeout: .seconds(1), "apply should send") { gate.started }
    let stale = models.settings
    store.resetAllOnTerminalDisconnect()
    gate.succeed("OK")
    await apply.value

    #expect(stale.helper.errorMessage == nil)
    #expect(stale.helper.showSuccessAlert == false)
    let replacement = store.repeater(for: node)
    #expect(replacement.settings !== stale)
    #expect(replacement.settings.helper.name == nil)
  }

  private func makeCLIReply(prefix: Data, text: String, timestamp: UInt32 = 1_700_000_050) -> Data {
    var frame = Data([ResponseCode.contactMessageReceivedV3.rawValue, 12, 0, 0])
    frame.append(prefix.prefix(ProtocolLimits.publicKeyPrefixSize))
    frame.append(0x01)
    frame.append(TextType.cliData.rawValue)
    frame.append(TestMeshLink.littleEndianBytes(timestamp))
    frame.append(Data(text.utf8))
    return frame
  }

  private func enqueueBehaviorReplies(
    on transport: TestRadioTransport,
    prefix: Data,
    replies: [(tag: [UInt8], text: String)]
  ) async {
    for (index, reply) in replies.enumerated() {
      await transport.enqueueResponsePackets(for: .sendMessage, packets: [
        TestMeshLink.sentFrame(tag: Data(reply.tag), suggestedTimeoutMs: 5000),
        Data([ResponseCode.messagesWaiting.rawValue])
      ])
      await transport.enqueueResponsePackets(for: .getMessage, packets: [
        makeCLIReply(prefix: prefix, text: reply.text, timestamp: UInt32(1_700_000_100 + index))
      ])
      await transport.enqueueResponsePackets(for: .getMessage, packets: [
        Data([ResponseCode.noMoreMessages.rawValue])
      ])
    }
  }

  @Test(.timeLimit(.minutes(1)))
  func `dismissed neighbor discovery keeps its countdown and does not poll`() async throws {
    func withDiscoveryHarness(
      _ body: (ServiceContainer, TestRadioTransport, RemoteAdminTargetDTO, Data) async throws -> Void
    ) async throws {
      let suite = "test.remoteadmin.discovery.\(UUID().uuidString)"
      let defaults = try #require(UserDefaults(suiteName: suite))
      defer { defaults.removePersistentDomain(forName: suite) }

      let container = try TestRustContainer()
      let transport = TestRadioTransport()
      let key = Data(repeating: 0x99, count: 32)
      await transport.setContact(MeshContact(
        id: UUID().uuidString,
        publicKey: key,
        type: .repeater,
        flags: [],
        outPathLength: 0,
        outPath: Data(),
        advertisedName: "North",
        lastAdvertisement: Date(timeIntervalSince1970: 0),
        latitude: 0,
        longitude: 0,
        lastModified: Date(timeIntervalSince1970: 0)
      ))
      let pairing = MockAccessorySetupKitService(requiresActiveSession: false)
      pairing.isSessionActive = false
      let manager = ConnectionManager(
        modelContainer: container,
        defaults: defaults,
        stateMachine: MockBLEStateMachine(),
        transport: transport,
        pairing: pairing
      )
      do {
        _ = try await manager.connect(to: UUID())
        let services = try #require(manager.services)
        let radioID = try #require(manager.connectedDevice?.radioID)
        let repeaterContact = try #require(
          try await services.dataStore.fetchContacts(radioID: radioID).first { $0.publicKey == key }
        )
        await transport.enqueueResponsePackets(for: .sendLogin, packets: [
          TestMeshLink.sentFrame(tag: Data([9, 9, 9, 9]), suggestedTimeoutMs: 5000),
          Data([ResponseCode.loginSuccess.rawValue, 1]) + key.prefix(ProtocolLimits.publicKeyPrefixSize)
        ])
        let node = try await services.remoteNodeService.connectAsAdmin(
          radioID: radioID,
          contact: repeaterContact,
          role: .repeater,
          password: "secret",
          rememberPassword: false
        )
        try await body(services, transport, node, key)
        await transport.releaseAllGates()
        _ = await manager.disconnect(reason: .userInitiated)
        container.shutdown()
      } catch {
        await transport.releaseAllGates()
        _ = await manager.disconnect(reason: .userInitiated)
        container.shutdown()
        throw error
      }
    }

    try await withDiscoveryHarness { services, transport, node, key in
      var now = Date(timeIntervalSince1970: 1_700_000_000)
      let clock = TestClock()
      let viewModel = RepeaterStatusViewModel(clock: clock, now: { now })
      viewModel.configure(
        remoteNodeService: { services.remoteNodeService },
        contactService: { nil },
        dataStore: { nil },
        deviceHashSize: { nil }
      )
      await transport.enqueueResponsePackets(for: .sendMessage, packets: [
        TestMeshLink.sentFrame(tag: Data([1, 2, 3, 4]), suggestedTimeoutMs: 5000),
        Data([ResponseCode.messagesWaiting.rawValue])
      ])
      await transport.enqueueResponsePackets(for: .getMessage, packets: [makeCLIReply(prefix: key, text: "OK")])
      await transport.holdReplies(for: .binaryRequest)

      viewModel.startDiscovery(for: node)
      try await waitUntil(timeout: .seconds(2), "first discovery should park on tick clock") {
        clock.sleeperCount >= 1
      }
      #expect(await transport.sentCount(for: .sendMessage) == 1)

      for _ in 0..<5 {
        now = now.addingTimeInterval(1)
        await clock.advance(by: .seconds(1))
        try await waitUntil(timeout: .seconds(2), "first tick should re-park") {
          clock.sleeperCount >= 1
        }
      }
      try await waitUntil(timeout: .seconds(2), "first neighbor poll should send binaryRequest") {
        await transport.sentCount(for: .binaryRequest) == 1
      }
      #expect(viewModel.discoverySecondsRemaining > 0)

      viewModel.stopPollingOnViewDismissKeepingCountdown()
      await transport.releaseReplies(for: .binaryRequest)
      for _ in 0..<10 {
        now = now.addingTimeInterval(1)
        await clock.advance(by: .seconds(1))
        try await waitUntil(timeout: .seconds(2), "dismissed discovery should keep ticking") {
          clock.sleeperCount >= 1
        }
      }
      #expect(viewModel.discoverySecondsRemaining > 0)
      #expect(await transport.sentCount(for: .binaryRequest) == 1)

      viewModel.stopDiscovery()
      #expect(viewModel.discoverySecondsRemaining == 0)
    }

    try await withDiscoveryHarness { services, transport, node, key in
      var now = Date(timeIntervalSince1970: 1_700_000_000)
      let clock = TestClock()
      let viewModel = RepeaterStatusViewModel(clock: clock, now: { now })
      viewModel.configure(
        remoteNodeService: { services.remoteNodeService },
        contactService: { nil },
        dataStore: { nil },
        deviceHashSize: { nil }
      )
      await transport.enqueueResponsePackets(for: .sendMessage, packets: [
        TestMeshLink.sentFrame(tag: Data([5, 6, 7, 8]), suggestedTimeoutMs: 5000),
        Data([ResponseCode.messagesWaiting.rawValue])
      ])
      await transport.enqueueResponsePackets(for: .getMessage, packets: [makeCLIReply(prefix: key, text: "OK")])

      viewModel.startDiscovery(for: node)
      viewModel.stopPollingOnViewDismissKeepingCountdown()
      try await waitUntil(timeout: .seconds(2), "second discovery should park on tick clock") {
        clock.sleeperCount >= 1
      }
      for _ in 0..<10 {
        now = now.addingTimeInterval(1)
        await clock.advance(by: .seconds(1))
        try await waitUntil(timeout: .seconds(2), "second discovery should keep ticking") {
          clock.sleeperCount >= 1
        }
      }
      #expect(viewModel.discoverySecondsRemaining > 0)
      #expect(await transport.sentCount(for: .binaryRequest) == 0)

      viewModel.stopDiscovery()
      #expect(viewModel.discoverySecondsRemaining == 0)
    }
  }

  @Test(.timeLimit(.minutes(1)))
  func `session stop does not publish a timeout and the replacement reply applies`() async throws {
    let suite = "test.remoteadmin.stop.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }

    let clock = TestRustClock()
    let container = try TestRustContainer(clock: clock)
    let transport = TestRadioTransport()
    let key = Data(repeating: 0xAB, count: 32)
    await transport.setContact(MeshContact(
      id: UUID().uuidString,
      publicKey: key,
      type: .repeater,
      flags: [],
      outPathLength: 0,
      outPath: Data(),
      advertisedName: "North",
      lastAdvertisement: Date(timeIntervalSince1970: 0),
      latitude: 0,
      longitude: 0,
      lastModified: Date(timeIntervalSince1970: 0)
    ))
    let pairing = MockAccessorySetupKitService(requiresActiveSession: false)
    pairing.isSessionActive = false
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      transport: transport,
      pairing: pairing
    )
    do {
      _ = try await manager.connect(to: UUID())
      let services = try #require(manager.services)
      let radioID = try #require(manager.connectedDevice?.radioID)
      let repeaterContact = try #require(
        try await services.dataStore.fetchContacts(radioID: radioID).first { $0.publicKey == key }
      )
      await transport.enqueueResponsePackets(for: .sendLogin, packets: [
        TestMeshLink.sentFrame(tag: Data([9, 9, 9, 9]), suggestedTimeoutMs: 5000),
        Data([ResponseCode.loginSuccess.rawValue, 1]) + key.prefix(ProtocolLimits.publicKeyPrefixSize)
      ])
      let node = try await services.remoteNodeService.connectAsAdmin(
        radioID: radioID,
        contact: repeaterContact,
        role: .repeater,
        password: "secret",
        rememberPassword: false
      )

      let settings = RepeaterSettingsViewModel()
      let status = RepeaterStatusViewModel()
      await settings.configure(
        remoteNodeService: { services.remoteNodeService },
        session: node
      )
      status.configure(
        remoteNodeService: { services.remoteNodeService },
        contactService: { nil },
        dataStore: { nil },
        deviceHashSize: { nil }
      )
      status.helper.session = .adminTarget(node)

      await transport.holdReplies(for: .sendMessage)
      await transport.holdReplies(for: .binaryRequest)
      let sentBefore = await transport.sentData.count
      let behavior = Task { await settings.fetchBehaviorSettings() }
      let statusTask = Task { await status.requestStatus(for: node) }
      try await waitUntil(timeout: .seconds(2), "exchange should send") {
        await transport.sentData.count > sentBefore
      }
      await transport.discardHeldReplies(for: .sendMessage)
      await transport.discardHeldReplies(for: .binaryRequest)
      _ = await manager.disconnect(reason: .userInitiated)
      await behavior.value
      await statusTask.value
      #expect(!settings.isLoadingBehavior)
      #expect(settings.behaviorError == false)
      #expect(settings.helper.errorMessage == nil)
      #expect(status.helper.statusSectionError == nil)

      let replacementClock = TestRustClock()
      let replacementContainer = try TestRustContainer(clock: replacementClock)
      let replacementTransport = TestRadioTransport()
      await replacementTransport.setContact(MeshContact(
        id: UUID().uuidString,
        publicKey: key,
        type: .repeater,
        flags: [],
        outPathLength: 0,
        outPath: Data(),
        advertisedName: "North",
        lastAdvertisement: Date(timeIntervalSince1970: 0),
        latitude: 0,
        longitude: 0,
        lastModified: Date(timeIntervalSince1970: 0)
      ))
      let replacementPairing = MockAccessorySetupKitService(requiresActiveSession: false)
      replacementPairing.isSessionActive = false
      let replacementManager = ConnectionManager(
        modelContainer: replacementContainer,
        defaults: defaults,
        stateMachine: MockBLEStateMachine(),
        transport: replacementTransport,
        pairing: replacementPairing
      )
      do {
        _ = try await replacementManager.connect(to: UUID())
        let replacement = try #require(replacementManager.services)
        let replacementRadioID = try #require(replacementManager.connectedDevice?.radioID)
        let replacementContact = try #require(
          try await replacement.dataStore.fetchContacts(radioID: replacementRadioID).first { $0.publicKey == key }
        )
        await replacementTransport.enqueueResponsePackets(for: .sendLogin, packets: [
          TestMeshLink.sentFrame(tag: Data([8, 8, 8, 8]), suggestedTimeoutMs: 5000),
          Data([ResponseCode.loginSuccess.rawValue, 1]) + key.prefix(ProtocolLimits.publicKeyPrefixSize)
        ])
        let replacementNode = try await replacement.remoteNodeService.connectAsAdmin(
          radioID: replacementRadioID,
          contact: replacementContact,
          role: .repeater,
          password: "secret",
          rememberPassword: false
        )

        await settings.configure(
          remoteNodeService: { replacement.remoteNodeService },
          session: replacementNode
        )
        status.configure(
          remoteNodeService: { replacement.remoteNodeService },
          contactService: { nil },
          dataStore: { nil },
          deviceHashSize: { nil }
        )
        status.helper.session = .adminTarget(replacementNode)
        #expect(settings.remoteNodeService === replacement.remoteNodeService)
        #expect(status.remoteNodeService === replacement.remoteNodeService)

        await enqueueBehaviorReplies(on: replacementTransport, prefix: key, replies: [
          ([10, 10, 10, 10], "on"),
          ([11, 11, 11, 11], "120"),
          ([12, 12, 12, 12], "24"),
          ([13, 13, 13, 13], "8")
        ])
        await settings.fetchBehaviorSettings()
        #expect(settings.repeaterEnabled == true)
        #expect(settings.advertIntervalMinutes == 120)
        #expect(settings.floodAdvertIntervalHours == 24)
        #expect(settings.floodMaxHops == 8)
        #expect(!settings.isLoadingBehavior)
        #expect(settings.behaviorError == false)
        #expect(settings.helper.errorMessage == nil)

        var statusFrame = Data([ResponseCode.statusResponse.rawValue, 0x00])
        statusFrame.append(key.prefix(ProtocolLimits.publicKeyPrefixSize))
        func appendLE(_ value: some FixedWidthInteger) {
          withUnsafeBytes(of: value.littleEndian) { statusFrame.append(contentsOf: $0) }
        }
        appendLE(UInt16(3910))
        appendLE(UInt16(0))
        appendLE(Int16(-120))
        appendLE(Int16(-87))
        appendLE(UInt32(1000))
        appendLE(UInt32(500))
        appendLE(UInt32(100))
        appendLE(UInt32(3600))
        appendLE(UInt32(0))
        appendLE(UInt32(0))
        appendLE(UInt32(0))
        appendLE(UInt32(0))
        appendLE(UInt16(0))
        appendLE(Int16(34))
        appendLE(UInt16(0))
        appendLE(UInt16(0))
        appendLE(UInt32(100))
        appendLE(UInt32(0))
        await replacementTransport.enqueueResponsePackets(for: .sendStatusRequest, packets: [
          TestMeshLink.sentFrame(tag: Data([7, 7, 7, 7]), suggestedTimeoutMs: 5000),
          statusFrame
        ])
        await status.requestStatus(for: replacementNode)

        #expect(status.helper.statusLoaded)
        #expect(status.helper.statusSectionError == nil)
        #expect(status.helper.status?.battery == 3910)

        await replacementTransport.releaseAllGates()
        _ = await replacementManager.disconnect(reason: .userInitiated)
        replacementContainer.shutdown()
      } catch {
        await replacementTransport.releaseAllGates()
        _ = await replacementManager.disconnect(reason: .userInitiated)
        replacementContainer.shutdown()
        throw error
      }

      container.shutdown()
    } catch {
      await transport.releaseAllGates()
      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
      throw error
    }
  }
}
