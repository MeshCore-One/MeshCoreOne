import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Synchronization
import Testing

@Suite("ChatViewModel reaction sends")
@MainActor
struct ChatViewModelReactionSendTests {
  @Test
  func `reaction still sends after an earlier request times out`() async throws {
    let radio = TestRadioTransport()
    let clock = TestRustClock()
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radio.publicKey)
    let deviceID = UUID()
    let seededDevice = DeviceDTO.testFixture(
      radioID: radioID,
      publicKey: radio.publicKey,
      nodeName: "Test Radio",
      connectionMethods: [.bluetooth(peripheralUUID: deviceID, displayName: nil)]
    )
    let container = try TestRustSeed.openContainer(devices: [seededDevice], clock: clock)
    defer { container.shutdown() }
    let store = PersistenceStore(modelContainer: container)
    let environment = try await makeEnvironment(isChannel: true, store: store, radioID: radioID)
    await radio.setChannel(index: 0, name: "test", secret: Data(repeating: 1, count: 16))
    let (bridge, liveRadioID) = try await container.connectTestRadio(radio, deviceID: deviceID)
    defer { bridge.close() }
    let channel = try #require(environment.viewModel.currentChannel)
    let device = try #require(try await store.fetchDevice(radioID: liveRadioID))
    let services = ServiceContainer.forTesting(host: container.host, radioID: liveRadioID, dataStore: store)
    defer { Task { await services.tearDown() } }
    let viewModel = environment.viewModel
    viewModel.configureForTesting(dependencies: .testDefaults(
      dataStore: { environment.store },
      messageService: { services.messageService },
      channelService: { services.channelService },
      connectionState: { .ready },
      connectedDevice: { device },
      currentRadioID: { channel.radioID }
    ))

    do {
      await radio.holdReplies(for: .getBattery)
      let battery = Task { try await services.settingsService.getBattery() }
      try await waitUntil("battery query should be awaiting its reply") {
        await radio.heldReplyCount(for: .getBattery) == 1 && clock.sleeperCount > 0
      }
      clock.advance(by: .seconds(31))
      await #expect { try await battery.value } throws: { error in
        if case SettingsServiceError.sessionError(.timeout) = error { return true }
        return false
      }

      await viewModel.sendReaction(emoji: "👀", to: environment.target)
      try await waitUntil("reaction should send on the session that survived the battery timeout") {
        let sent = await radio.sentData.contains { $0.first == CommandCode.sendChannelMessage.rawValue }
        let reactions = await (try? environment.store.fetchReactions(for: environment.target.id)) ?? []
        return sent && reactions.contains { $0.emoji == "👀" && $0.status == .outgoingSent }
      }
      #expect(viewModel.errorMessage == nil)
      #expect(viewModel.sendErrorMessage == nil)
      let savedMessages = try await environment.store.fetchMessages(radioID: channel.radioID, channelID: channel.id)
      #expect(savedMessages.count == 1)

      viewModel.timeline.releaseOwnership()
      await radio.releaseAllGates()
    } catch {
      await radio.releaseAllGates()
      throw error
    }
  }

  @Test(arguments: [false, true])
  func `missing queue surfaces a send error that a reload preserves`(isChannel: Bool) async throws {
    let environment = try await makeEnvironment(isChannel: isChannel)
    let viewModel = environment.viewModel

    await viewModel.sendReaction(emoji: "👀", to: environment.target)
    #expect(viewModel.sendErrorMessage == L10n.Chats.Chats.Alert.UnableToSend.message)
    await reload(viewModel)

    #expect(viewModel.errorMessage == nil)
    #expect(viewModel.sendErrorMessage == L10n.Chats.Chats.Alert.UnableToSend.message)
    let saved = if isChannel {
      try await environment.store.fetchMessages(radioID: environment.target.radioID, channelID: #require(environment.target.channelID))
    } else {
      try await environment.store.fetchMessages(radioID: environment.target.radioID, contactID: #require(environment.target.contactID))
    }
    #expect(saved.count == 1)
    #expect(try await environment.store.fetchActiveOutgoingReactions(radioID: environment.target.radioID).isEmpty)
  }

  @Test
  func `failed outgoing reaction surfaces on ChatViewModel, retries to sent summary, and deletes cleanly`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let store = RustDataStore(host: fixture.host)
    let peerKey = Data(repeating: 0x74, count: TestMeshLink.publicKeyLength)
    let link = TestMeshLink(nodeName: "ReactionRadio", firmwareVersion: 11)
    let (generation, radioID) = try await fixture.connectLink(link)

    let services = ServiceContainer.forTesting(
      host: fixture.host,
      radioID: radioID,
      connectionGeneration: generation,
      dataStore: store
    )
    defer { Task { await services.tearDown() } }

    let peerFrame = ContactFrame(
      publicKey: peerKey,
      nodeType: .chat,
      flags: 0,
      outPathLength: 1,
      outPath: Data([0x11]),
      name: "Peer",
      lastAdvertTimestamp: TestMeshLink.defaultUnixSeconds,
      latitude: 0,
      longitude: 0,
      lastModified: TestMeshLink.defaultUnixSeconds
    )
    try await services.contactService.addOrUpdateContact(radioID: radioID, contact: peerFrame)
    let peer = try #require(try await store.fetchContact(radioID: radioID, publicKey: peerKey))
    let device = try #require(try await store.fetchDevice(radioID: radioID))

    let dmAckCode = Data([0x01, 0x02, 0x03, 0x04])
    let sendCount = Mutex<Int>(0)
    link.setCommandInterceptor { command, _ in
      guard command == CommandCode.sendMessage.rawValue else { return nil }
      let call = sendCount.withLock { count -> Int in
        count += 1
        return count
      }
      switch call {
      case 1:
        return [
          TestMeshLink.sentFrame(tag: dmAckCode, suggestedTimeoutMs: 5000),
          Data([0x82]) + dmAckCode
        ]
      case 2:
        return [Data([TestMeshLink.respErr, 0x04])]
      case 3:
        return [TestMeshLink.sentFrame(tag: Data([0xAA, 0xBB, 0xCC, 0xDD]), suggestedTimeoutMs: 5000)]
      default:
        return [Data([TestMeshLink.respErr, 0x04])]
      }
    }

    let target = try await services.messageService.enqueueDirectMessage(text: "Hello peer", to: peer)
    try await waitUntil("target DM should reach delivered") {
      try await store.fetchMessage(id: target.id)?.status == .dmOutgoing(.delivered)
    }

    let viewModel = ChatViewModel()
    viewModel.configureForTesting(dependencies: .testDefaults(
      dataStore: { store },
      messageService: { services.messageService },
      connectionState: { .ready },
      connectedDevice: { device },
      currentRadioID: { radioID }
    ))
    viewModel.currentContact = peer
    viewModel.bindTestCoordinator(ChatCoordinator(
      conversationID: .dm(radioID: radioID, contactID: peer.id),
      dataStore: store
    ))
    await viewModel.loadMessages(for: peer, populateMode: .replace)
    #expect(viewModel.messages.map(\.id) == [target.id])

    let statusStream = services.messageService.statusEvents()
    let relayTask = Task { @MainActor in
      for await event in statusStream {
        await viewModel.handle(MessageEventDispatcher.mapMessageStatusEvent(event))
      }
    }
    defer { relayTask.cancel() }
    for _ in 0..<5 { await Task.yield() }

    await viewModel.sendReaction(emoji: "🔥", to: target)

    try await waitUntil("failed reaction should surface on ChatViewModel") {
      viewModel.failedOutgoingReactions.count == 1
        && viewModel.sendErrorMessage == L10n.Chats.Chats.Alert.UnableToSend.message
    }
    let failedFirst = try #require(viewModel.failedOutgoingReactions.first)
    #expect(failedFirst.emoji == "🔥")
    #expect(failedFirst.messageID == target.id)
    #expect(viewModel.activeOutgoingReactions(forMessageID: target.id).map(\.id) == [failedFirst.id])
    #expect(viewModel.messages.map(\.id) == [target.id])
    #expect(viewModel.messagesByID[target.id]?.reactionSummaryItems.isEmpty == true)

    await viewModel.retryReaction(failedFirst)

    try await waitUntil("retried reaction should resolve to sent and update summary") {
      viewModel.failedOutgoingReactions.isEmpty
        && viewModel.activeOutgoingReactions.isEmpty
        && viewModel.messagesByID[target.id]?.reactionSummaryItems == [ReactionSummaryItem(emoji: "🔥", count: 1)]
    }
    await viewModel.coordinator?.buildItemsTask?.value
    let targetItem = try #require(viewModel.items.first { $0.id == target.id })
    #expect(targetItem.content.contains(.reactionSummary([ReactionSummaryItem(emoji: "🔥", count: 1)])))

    viewModel.sendErrorMessage = nil
    await viewModel.sendReaction(emoji: "👀", to: target)
    try await waitUntil("second failed reaction should surface on ChatViewModel") {
      viewModel.failedOutgoingReactions.count == 1
    }
    let failedSecond = try #require(viewModel.failedOutgoingReactions.first)
    #expect(failedSecond.emoji == "👀")

    await viewModel.deleteReaction(failedSecond)

    try await waitUntil("deleted reaction should clear from failedOutgoingReactions and SQLite") {
      let active = try await store.fetchActiveOutgoingReactions(radioID: radioID)
      return viewModel.failedOutgoingReactions.isEmpty
        && viewModel.activeOutgoingReactions.isEmpty
        && active.isEmpty
    }
    #expect(viewModel.messagesByID[target.id]?.reactionSummaryItems == [ReactionSummaryItem(emoji: "🔥", count: 1)])
  }

  @Test(arguments: [false, true])
  func `another conversation's reaction failure does not enter the open conversation`(isChannel: Bool) async throws {
    let environment = try await makeEnvironment(isChannel: isChannel)
    let foreignContactID = isChannel ? nil : UUID()
    let foreignChannelID = isChannel ? UUID() : nil

    await environment.viewModel.handle(.reactionStatusResolved(
      reactionID: UUID(),
      messageID: UUID(),
      status: .outgoingFailed,
      summary: [],
      contactID: foreignContactID,
      channelID: foreignChannelID
    ))

    #expect(environment.viewModel.failedOutgoingReactions.isEmpty)
    #expect(environment.viewModel.activeOutgoingReactions.isEmpty)
    #expect(environment.viewModel.sendErrorMessage == nil)
  }

  @Test(arguments: [false, true])
  func `a dismissed conversation ignores a reaction failure`(isChannel: Bool) async throws {
    let environment = try await makeEnvironment(isChannel: isChannel)
    environment.viewModel.timeline.releaseOwnership()

    await environment.viewModel.handle(.reactionStatusResolved(
      reactionID: UUID(),
      messageID: environment.target.id,
      status: .outgoingFailed,
      summary: [],
      contactID: environment.target.contactID,
      channelID: environment.target.channelID
    ))

    #expect(environment.viewModel.failedOutgoingReactions.isEmpty)
    #expect(environment.viewModel.sendErrorMessage == nil)
  }

  private func makeEnvironment(
    isChannel: Bool,
    store providedStore: PersistenceStore? = nil,
    radioID providedRadioID: UUID? = nil
  ) async throws -> (viewModel: ChatViewModel, store: PersistenceStore, target: MessageDTO) {
    let store = try providedStore ?? PersistenceStore(modelContainer: PersistenceStore.createContainer(inMemory: true))
    let radioID = providedRadioID ?? UUID()
    let viewModel = ChatViewModel()
    viewModel.configureForTesting(dependencies: .testDefaults(dataStore: { store }, currentRadioID: { radioID }))
    let target: MessageDTO
    let conversationID: ChatConversationID
    if isChannel {
      let channel = ChannelDTO(
        id: UUID(), radioID: radioID, slotIndex: 0, name: "test",
        secret: Data(repeating: 1, count: 16), isEnabled: true,
        lastMessageDate: nil, unreadCount: 0
      )
      try await store.saveChannel(channel)
      viewModel.currentChannel = channel
      conversationID = .channel(radioID: radioID, channelID: channel.id)
      target = MessageDTO.testFixture(
        radioID: radioID, channelID: channel.id, text: "1 hop to STP",
        timestamp: 1_700_000_000,
        createdAt: Date(timeIntervalSince1970: 1_700_000_000),
        direction: .incoming,
        status: .received, senderNodeName: "Melody"
      )
    } else {
      let contact = ContactDTO(
        id: UUID(), radioID: radioID, publicKey: Data(repeating: 2, count: 32),
        name: "Melody", nodeType: .chat, flags: 0,
        outPathLength: 0, outPath: Data(), lastAdvertTimestamp: 0,
        latitude: 0, longitude: 0, lastModified: 0, lastHeardTimestamp: nil,
        nickname: nil, isBlocked: false, isMuted: false, isFavorite: false,
        lastMessageDate: nil, unreadCount: 0
      )
      try await store.saveContact(contact)
      viewModel.currentContact = contact
      conversationID = .dm(radioID: radioID, contactID: contact.id)
      target = MessageDTO.testFixture(
        radioID: radioID, contactID: contact.id, text: "1 hop to STP",
        timestamp: 1_700_000_000,
        createdAt: Date(timeIntervalSince1970: 1_700_000_000),
        direction: .incoming,
        status: .received
      )
    }
    try await store.saveMessage(target)
    viewModel.bindTestCoordinator(ChatCoordinator(conversationID: conversationID, dataStore: store))
    await reload(viewModel)
    return (viewModel, store, target)
  }

  private func reload(_ viewModel: ChatViewModel) async {
    if let channel = viewModel.currentChannel {
      await viewModel.loadChannelMessages(for: channel, populateMode: .refreshWindow)
    } else if let contact = viewModel.currentContact {
      await viewModel.loadMessages(for: contact, populateMode: .refreshWindow)
    }
  }
}
