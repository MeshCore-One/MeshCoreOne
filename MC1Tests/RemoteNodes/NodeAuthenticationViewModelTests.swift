import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Node authentication view model", .serialized, .timeLimit(.minutes(1)))
struct NodeAuthenticationViewModelTests {
  @Test
  @MainActor
  func `failed flood fallback restores direct path, preserves toggle off, and allows retry after window`() async throws {
    let suite = "test.nodeauth.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    defaults.set(true, forKey: AppStorageKey.remoteFloodFallback.rawValue)
    defer { defaults.removePersistentDomain(forName: suite) }

    let clock = TestRustClock()
    let container = try TestRustContainer(clock: clock)
    let transport = TestRadioTransport()
    let repeaterKey = Data(repeating: 0x6A, count: 32)
    let directPath = Data([0x12, 0x34])
    await transport.setContact(MeshContact(
      id: UUID().uuidString,
      publicKey: repeaterKey,
      type: .repeater,
      flags: [],
      outPathLength: 2,
      outPath: directPath,
      advertisedName: "Ridge",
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
      let contact = try #require(
        await services.dataStore.fetchContact(radioID: radioID, publicKey: repeaterKey)
      )
      try #require(contact.outPath == directPath)
      try #require(contact.outPathLength == 2)

      await transport.enqueueResponsePackets(
        for: .sendLogin,
        packets: [makeMessageSentPacket(expectedAck: Data([0x01, 0x02, 0x03, 0x04]), suggestedTimeoutMs: 25000)]
      )
      await transport.enqueueResponsePackets(
        for: .sendLogin,
        packets: [makeMessageSentPacket(expectedAck: Data([0x03, 0x04, 0x05, 0x06]), suggestedTimeoutMs: 25000)]
      )
      await transport.enqueueResponsePackets(
        for: .sendLogin,
        packets: [makeMessageSentPacket(expectedAck: Data([0x05, 0x06, 0x07, 0x08]), suggestedTimeoutMs: 25000)]
      )
      await transport.enqueueResponsePackets(
        for: .sendLogin,
        packets: [makeMessageSentPacket(expectedAck: Data([0x07, 0x08, 0x09, 0x0A]), suggestedTimeoutMs: 25000)]
      )

      let generation = UUID()
      let viewModel = NodeAuthenticationViewModel(contact: contact, role: .repeater, requireAdmin: true)
      viewModel.password = "wrong"
      viewModel.configure(.init(
        roomServerService: { services.roomServerService },
        remoteNodeService: { services.remoteNodeService },
        repeaterAdminService: { services.repeaterAdminService },
        contactService: { services.contactService },
        dataStore: { services.dataStore },
        connectionGeneration: { generation },
        bestAvailableLocation: { nil }
      ))

      var successCount = 0
      #expect(!viewModel.isWaitingForRadio)
      viewModel.authenticate { _ in successCount += 1 }
      #expect(viewModel.isWaitingForRadio)

      try await waitUntil("direct sendLogin sent and timer parked") {
        let count = await transport.sentCount(for: .sendLogin)
        return count == 1 && (clock.maxSleepRemainingMs ?? 0) > 8000
      }
      #expect(viewModel.isWaitingForRadio)
      clock.advance(milliseconds: 45000)

      try await waitUntil("direct sendLogin retry sent and timer parked") {
        let count = await transport.sentCount(for: .sendLogin)
        return count == 2 && (clock.maxSleepRemainingMs ?? 0) > 8000
      }
      #expect(viewModel.isWaitingForRadio)
      #expect(!viewModel.isRetryingViaFlood)
      clock.advance(milliseconds: 45000)

      try await waitUntil("flood sendLogin sent") {
        await transport.sentCount(for: .sendLogin) == 3 && viewModel.isRetryingViaFlood
      }
      #expect(viewModel.isRetryingViaFlood)
      #expect(!viewModel.isWaitingForRadio)
      try await waitUntil("flood login timer parked") { (clock.maxSleepRemainingMs ?? 0) > 8000 }
      clock.advance(milliseconds: 45000)

      try await waitUntil("flood sendLogin retry sent and timer parked") {
        let count = await transport.sentCount(for: .sendLogin)
        return count == 4 && (clock.maxSleepRemainingMs ?? 0) > 8000
      }
      clock.advance(milliseconds: 45000)

      try await waitUntil("auth finishes") { !viewModel.isAuthenticating }
      #expect(!viewModel.isWaitingForRadio)

      #expect(successCount == 0)
      #expect(viewModel.errorMessage == L10n.RemoteNodes.RemoteNodes.Auth.noReply)
      #expect(!viewModel.useFloodRouting)
      #expect(!viewModel.didManualReset)
      #expect(viewModel.currentContact.outPath == directPath)
      #expect(viewModel.currentContact.outPathLength == 2)
      #expect(!viewModel.currentContact.isFloodRouted)

      let footer = signInPathFooter(
        hasStoredRoute: !viewModel.currentContact.isFloodRouted,
        floodRouting: viewModel.useFloodRouting,
        routeCleared: viewModel.didManualReset,
        fallbackEnabled: true,
        isAuthenticating: viewModel.isAuthenticating
      )
      #expect(!footer.showsFloodRoutingOn)
      #expect(footer.canChangeFloodRouting)
      #expect(footer.showsSavedHops)

      await transport.enqueueResponsePackets(
        for: .sendLogin,
        packets: [makeMessageSentPacket(expectedAck: Data([0x11, 0x12, 0x13, 0x14]), suggestedTimeoutMs: 25000)]
      )
      await transport.enqueueResponsePackets(
        for: .sendLogin,
        packets: [makeMessageSentPacket(expectedAck: Data([0x13, 0x14, 0x15, 0x16]), suggestedTimeoutMs: 25000)]
      )
      await transport.enqueueResponsePackets(
        for: .sendLogin,
        packets: [
          makeMessageSentPacket(expectedAck: Data([0x15, 0x16, 0x17, 0x18]), suggestedTimeoutMs: 1000),
          makeLoginSuccessPacket(publicKeyPrefix: Data(repeaterKey.prefix(6)), isAdmin: true)
        ]
      )

      let repairWindowMs = UInt64(RemoteOperationTimeoutPolicy.failedRepairWindow.components.seconds + 1) * 1000
      clock.advance(milliseconds: repairWindowMs)
      viewModel.authenticate { _ in successCount += 1 }

      try await waitUntil("second direct sendLogin sent and timer parked") {
        let count = await transport.sentCount(for: .sendLogin)
        return count == 5 && (clock.maxSleepRemainingMs ?? 0) > 8000
      }
      clock.advance(milliseconds: 45000)

      try await waitUntil("second direct sendLogin retry sent and timer parked") {
        let count = await transport.sentCount(for: .sendLogin)
        return count == 6 && (clock.maxSleepRemainingMs ?? 0) > 8000
      }
      clock.advance(milliseconds: 45000)

      try await waitUntil("second auth succeeds") { successCount == 1 }
      #expect(await transport.sentCount(for: .sendLogin) == 7)
      #expect(!viewModel.isAuthenticating)

      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
    } catch {
      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
      throw error
    }
  }

  @Test
  @MainActor
  func `loadSavedCredentials scopes roomMember separately from remoteAdmin`() async throws {
    let container = try TestRustContainer()
    defer { container.shutdown() }
    let store = PersistenceStore(modelContainer: container)
    let radioID = UUID()
    let services = ServiceContainer(host: container.host, dataStore: store, radioID: radioID)
    let key = Data(repeating: 0x7B, count: 32)
    let contact = ContactDTO(
      id: UUID(),
      radioID: radioID,
      publicKey: key,
      name: "Dual Role",
      typeRawValue: ContactType.room.rawValue,
      flags: 0,
      outPathLength: 0,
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

    try await services.remoteNodeService.storePassword("room-secret", forNodeKey: key, scope: .roomMember)
    try await services.remoteNodeService.storePassword("admin-secret", forNodeKey: key, scope: .remoteAdmin)

    let generation = UUID()
    let roomVM = NodeAuthenticationViewModel(contact: contact, role: .roomServer, requireAdmin: false)
    roomVM.configure(.init(
      roomServerService: { services.roomServerService },
      remoteNodeService: { services.remoteNodeService },
      repeaterAdminService: { services.repeaterAdminService },
      contactService: { services.contactService },
      dataStore: { services.dataStore },
      connectionGeneration: { generation },
      bestAvailableLocation: { nil }
    ))
    await roomVM.loadSavedCredentials()
    #expect(roomVM.secretScope == .roomMember)
    #expect(roomVM.password == "room-secret")

    let adminVM = NodeAuthenticationViewModel(contact: contact, role: .repeater, requireAdmin: true)
    adminVM.configure(.init(
      roomServerService: { services.roomServerService },
      remoteNodeService: { services.remoteNodeService },
      repeaterAdminService: { services.repeaterAdminService },
      contactService: { services.contactService },
      dataStore: { services.dataStore },
      connectionGeneration: { generation },
      bestAvailableLocation: { nil }
    ))
    await adminVM.loadSavedCredentials()
    #expect(adminVM.secretScope == .remoteAdmin)
    #expect(adminVM.password == "admin-secret")
  }
}

private func makeMessageSentPacket(expectedAck: Data, suggestedTimeoutMs: UInt32) -> Data {
  var packet = Data([ResponseCode.messageSent.rawValue, 0])
  packet.append(expectedAck)
  packet.append(contentsOf: withUnsafeBytes(of: suggestedTimeoutMs.littleEndian) { Array($0) })
  return packet
}

private func makeLoginSuccessPacket(publicKeyPrefix: Data, isAdmin: Bool) -> Data {
  var packet = Data([ResponseCode.loginSuccess.rawValue, isAdmin ? 0x01 : 0x00])
  packet.append(publicKeyPrefix)
  packet.append(contentsOf: [0, 0, 0, 0])
  packet.append(0x00)
  packet.append(0x02)
  return packet
}
