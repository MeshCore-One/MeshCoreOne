import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

/// Exercises the arrival-time refresh of warm chat coordinators. A coordinator
/// prewarmed while its chat is closed must not keep its prime-time tail:
/// reopening would render the stale list on the first frame and the fresh
/// fetch would land as an offset-preserving tail append, leaving the view
/// scrolled above the new messages instead of at the bottom.
@Suite("ClosedChatTailSync", .serialized)
@MainActor
struct ClosedChatTailSyncTests {
  // MARK: - Fixtures

  private func makeStore() throws -> PersistenceStore {
    let container = try PersistenceStore.createContainer(inMemory: true)
    return PersistenceStore(modelContainer: container)
  }

  private func makeViewModelDependencies(dataStore: PersistenceStore) -> ChatViewModel.Dependencies {
    ChatViewModel.Dependencies(
      dataStore: { dataStore },
      messageService: { nil },
      notificationService: { nil },
      channelService: { nil },
      roomServerService: { nil },
      contactService: { nil },
      syncCoordinator: { nil },
      connectionState: { .disconnected },
      connectedDevice: { nil },
      currentRadioID: { nil },
      inlineImageDimensionsStore: { nil },
      prefetchDataStore: { nil }
    )
  }

  private func makePrimerDependencies(
    registry: ChatCoordinatorRegistry,
    dataStore: PersistenceStore
  ) -> ChatFirstFramePrimer.Dependencies {
    ChatFirstFramePrimer.Dependencies(
      registry: { registry },
      dataStore: { dataStore },
      connectedDeviceNodeName: { nil },
      inlineImageDimensionsStore: { nil },
      prefetchDataStore: { nil }
    )
  }

  private func makeHooks(
    registry: ChatCoordinatorRegistry,
    dataStore: PersistenceStore,
    isActive: @escaping @MainActor (ClosedChatTailSync.ConversationKind) -> Bool = { _ in false },
    isInForeground: @escaping @MainActor () -> Bool = { true }
  ) -> ClosedChatTailSync.Hooks {
    ClosedChatTailSync.Hooks(
      registry: { registry },
      dependencies: { [self] in makePrimerDependencies(registry: registry, dataStore: dataStore) },
      envInputs: { _ in .default },
      isConversationActive: isActive,
      isInForeground: isInForeground,
      channel: { _, channelID in
        await (try? dataStore.fetchChannel(id: channelID)) ?? nil
      },
      contact: { _, contactID in
        await (try? dataStore.fetchContact(id: contactID)) ?? nil
      },
      linkPreviewCache: { nil }
    )
  }

  private func makeChannel(radioID: UUID, slotIndex: UInt8 = 0) -> ChannelDTO {
    ChannelDTO(
      id: UUID(),
      radioID: radioID,
      slotIndex: slotIndex,
      name: "TestChannel",
      secret: Data(repeating: slotIndex + 1, count: ProtocolLimits.channelSecretSize),
      isEnabled: true,
      lastMessageDate: Date(),
      unreadCount: 0,
      unreadMentionCount: 0,
      notificationLevel: .all,
      isPinned: false
    )
  }

  private func makeChannelMessage(radioID: UUID, channelID: UUID, timestamp: UInt32, text: String) -> MessageDTO {
    MessageDTO(
      id: UUID(),
      radioID: radioID,
      contactID: nil,
      channelID: channelID,
      text: text,
      timestamp: timestamp,
      createdAt: Date(timeIntervalSince1970: TimeInterval(timestamp)),
      direction: .incoming,
      status: .received,
      textType: .plain,
      ackCode: nil,
      pathLength: 0,
      snr: nil,
      senderKeyPrefix: nil,
      senderNodeName: "Sender",
      replyToID: nil,
      roundTripTime: nil,
      heardRepeats: 0,
      retryAttempt: 0,
      maxRetryAttempts: 0
    )
  }

  private func makeContact(
    radioID: UUID,
    id: UUID = UUID(),
    publicKey: Data? = nil,
    unreadCount: Int = 0
  ) -> ContactDTO {
    ContactDTO(
      id: id,
      radioID: radioID,
      publicKey: publicKey ?? Data((0..<ProtocolLimits.publicKeySize).map { _ in UInt8.random(in: 0...255) }),
      name: "TestContact",
      nodeType: .chat,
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
      unreadCount: unreadCount
    )
  }

  private func makeDirectMessage(radioID: UUID, contactID: UUID, timestamp: UInt32, text: String) -> MessageDTO {
    MessageDTO(
      id: UUID(),
      radioID: radioID,
      contactID: contactID,
      channelID: nil,
      text: text,
      timestamp: timestamp,
      createdAt: Date(timeIntervalSince1970: TimeInterval(timestamp)),
      direction: .incoming,
      status: .received,
      textType: .plain,
      ackCode: nil,
      pathLength: 0,
      snr: nil,
      senderKeyPrefix: nil,
      senderNodeName: nil,
      replyToID: nil,
      roundTripTime: nil,
      heardRepeats: 0,
      retryAttempt: 0,
      maxRetryAttempts: 0
    )
  }

  /// Models a previously opened conversation: an interactive view model
  /// populates the coordinator, then is discarded so the weak writer owner
  /// frees the slot for a later prime.
  private func warmCoordinator(
    registry: ChatCoordinatorRegistry,
    dataStore: PersistenceStore,
    conversation: ChatConversationType
  ) async {
    let viewModel = ChatViewModel()
    viewModel.configure(
      dependencies: makeViewModelDependencies(dataStore: dataStore),
      onNavigateToMap: nil,
      linkPreviewCache: nil,
      chatCoordinatorRegistry: registry,
      conversation: conversation
    )
    viewModel.applyEnvInputs(.default)
    switch conversation {
    case let .dm(contact):
      await viewModel.primeInitialMessages(for: contact, populateMode: .replace)
    case let .channel(channel):
      await viewModel.primeInitialChannelMessages(for: channel, populateMode: .replace)
    }
  }

  // MARK: - Tests

  @Test
  func `channel arrival re-primes a warm coordinator with the new tail`() async throws {
    let dataStore = try makeStore()
    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let radioID = UUID()
    let channel = makeChannel(radioID: radioID)
    try await dataStore.saveChannel(channel)
    try await dataStore.saveMessage(makeChannelMessage(radioID: radioID, channelID: channel.id, timestamp: 1000, text: "old"))

    await warmCoordinator(registry: registry, dataStore: dataStore, conversation: .channel(channel))
    let id = ChatConversationID.channel(radioID: radioID, channelID: channel.id)
    let coordinator = try #require(registry.existingCoordinator(for: id))
    #expect(coordinator.messages.count == 1)

    // Message arrives while the chat is closed.
    let newMessage = makeChannelMessage(radioID: radioID, channelID: channel.id, timestamp: 2000, text: "new")
    try await dataStore.saveMessage(newMessage)

    let refresher = ClosedChatTailSync(
      hooks: makeHooks(registry: registry, dataStore: dataStore),
      debounce: .zero
    )
    refresher.noteChannelMessage(radioID: radioID, channelID: channel.id)
    // A second arrival in the same window coalesces onto the scheduled refresh.
    refresher.noteChannelMessage(radioID: radioID, channelID: channel.id)
    #expect(refresher.inFlight.count == 1)

    let task = try #require(refresher.inFlight[id])
    await task.value

    #expect(coordinator.messages.count == 2)
    #expect(coordinator.messages.last?.id == newMessage.id)
    await coordinator.buildItemsTask?.value
    #expect(coordinator.renderState.items.contains { $0.id == newMessage.id })
    #expect(refresher.inFlight.isEmpty)
  }

  @Test
  func `direct-message arrival re-primes a warm coordinator with the new tail`() async throws {
    let dataStore = try makeStore()
    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    try await dataStore.saveMessage(makeDirectMessage(radioID: radioID, contactID: contact.id, timestamp: 1000, text: "old"))

    await warmCoordinator(registry: registry, dataStore: dataStore, conversation: .dm(contact))
    let id = ChatConversationID.dm(radioID: radioID, contactID: contact.id)
    let coordinator = try #require(registry.existingCoordinator(for: id))
    #expect(coordinator.messages.count == 1)

    let newMessage = makeDirectMessage(radioID: radioID, contactID: contact.id, timestamp: 2000, text: "new")
    try await dataStore.saveMessage(newMessage)

    let refresher = ClosedChatTailSync(
      hooks: makeHooks(registry: registry, dataStore: dataStore),
      debounce: .zero
    )
    refresher.noteDirectMessage(contact: contact)

    let task = try #require(refresher.inFlight[id])
    await task.value

    #expect(coordinator.messages.count == 2)
    #expect(coordinator.messages.last?.id == newMessage.id)
  }

  @Test
  func `direct-message refresh bakes the divider from the store's fresh unread count`() async throws {
    let dataStore = try makeStore()
    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let radioID = UUID()
    let contactID = UUID()
    // The event-time DTO carries the pre-increment count: fully read at capture.
    let staleContact = makeContact(radioID: radioID, id: contactID, unreadCount: 0)
    let oldMessage = makeDirectMessage(radioID: radioID, contactID: contactID, timestamp: 1000, text: "old")
    try await dataStore.saveMessages([oldMessage], contact: staleContact)

    await warmCoordinator(registry: registry, dataStore: dataStore, conversation: .dm(staleContact))
    let id = ChatConversationID.dm(radioID: radioID, contactID: contactID)
    let coordinator = try #require(registry.existingCoordinator(for: id))
    await coordinator.buildItemsTask?.value
    #expect(coordinator.renderState.items.allSatisfy { !$0.grouping.showNewMessagesDivider })

    // A message arrives while the chat is closed; the store now records one
    // unread for the contact, later than the event-time DTO.
    let newMessage = makeDirectMessage(radioID: radioID, contactID: contactID, timestamp: 2000, text: "new")
    let freshContact = makeContact(radioID: radioID, id: contactID, publicKey: staleContact.publicKey, unreadCount: 1)
    try await dataStore.saveMessages([newMessage], contact: freshContact)

    let refresher = ClosedChatTailSync(
      hooks: makeHooks(registry: registry, dataStore: dataStore),
      debounce: .zero
    )
    // Prime with the stale, pre-increment DTO the dispatcher would carry.
    refresher.noteDirectMessage(contact: staleContact)

    let task = try #require(refresher.inFlight[id])
    await task.value

    await coordinator.buildItemsTask?.value
    #expect(coordinator.messages.count == 2)
    // The divider bakes from the store's fresh count (1), landing on the new
    // message, rather than the event-time DTO's zero which shows no divider.
    let dividerItemID = coordinator.renderState.items.first { $0.grouping.showNewMessagesDivider }?.id
    #expect(dividerItemID == newMessage.id)
  }

  @Test
  func `an open conversation is not refreshed`() async throws {
    let dataStore = try makeStore()
    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let radioID = UUID()
    let channel = makeChannel(radioID: radioID)
    try await dataStore.saveChannel(channel)
    try await dataStore.saveMessage(makeChannelMessage(radioID: radioID, channelID: channel.id, timestamp: 1000, text: "old"))

    await warmCoordinator(registry: registry, dataStore: dataStore, conversation: .channel(channel))
    let id = ChatConversationID.channel(radioID: radioID, channelID: channel.id)
    let coordinator = try #require(registry.existingCoordinator(for: id))

    try await dataStore.saveMessage(makeChannelMessage(radioID: radioID, channelID: channel.id, timestamp: 2000, text: "new"))

    let refresher = ClosedChatTailSync(
      hooks: makeHooks(registry: registry, dataStore: dataStore, isActive: { _ in true }),
      debounce: .zero
    )
    refresher.noteChannelMessage(radioID: radioID, channelID: channel.id)

    #expect(refresher.inFlight.isEmpty)
    #expect(coordinator.messages.count == 1)
  }

  @Test
  func `a cold conversation is ignored and no coordinator is created`() throws {
    let dataStore = try makeStore()
    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let radioID = UUID()
    let channelID = UUID()

    let refresher = ClosedChatTailSync(
      hooks: makeHooks(registry: registry, dataStore: dataStore),
      debounce: .zero
    )
    refresher.noteChannelMessage(radioID: radioID, channelID: channelID)

    #expect(refresher.inFlight.isEmpty)
    #expect(registry.existingCoordinator(for: .channel(radioID: radioID, channelID: channelID)) == nil)
  }

  @Test
  func `background arrival evicts warm closed coordinator and ignores cold chats`() async throws {
    let dataStore = try makeStore()
    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let radioID = UUID()
    let warmChannel = makeChannel(radioID: radioID, slotIndex: 0)
    try await dataStore.saveChannel(warmChannel)
    try await dataStore.saveMessage(makeChannelMessage(radioID: radioID, channelID: warmChannel.id, timestamp: 10, text: "Hello"))
    await warmCoordinator(registry: registry, dataStore: dataStore, conversation: .channel(warmChannel))

    let id = ChatConversationID.channel(radioID: radioID, channelID: warmChannel.id)
    let warmed = try #require(registry.existingCoordinator(for: id))
    #expect(warmed.renderState.phase == .loaded)

    let refresher = ClosedChatTailSync(
      hooks: makeHooks(
        registry: registry,
        dataStore: dataStore,
        isInForeground: { false }
      ),
      debounce: .zero
    )

    refresher.noteChannelMessage(radioID: radioID, channelID: warmChannel.id)
    #expect(registry.existingCoordinator(for: id) == nil)
    #expect(refresher.inFlight.isEmpty)

    let coldChannel = makeChannel(radioID: radioID, slotIndex: 1)
    try await dataStore.saveChannel(coldChannel)
    refresher.noteChannelMessage(radioID: radioID, channelID: coldChannel.id)
    let coldID = ChatConversationID.channel(radioID: radioID, channelID: coldChannel.id)
    #expect(registry.existingCoordinator(for: coldID) == nil)
    #expect(refresher.inFlight.isEmpty)
  }

  @Test
  func `background arrival preserves an active open conversation`() async throws {
    let dataStore = try makeStore()
    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let radioID = UUID()
    let channel = makeChannel(radioID: radioID, slotIndex: 0)
    try await dataStore.saveChannel(channel)
    try await dataStore.saveMessage(makeChannelMessage(radioID: radioID, channelID: channel.id, timestamp: 10, text: "Active"))
    await warmCoordinator(registry: registry, dataStore: dataStore, conversation: .channel(channel))

    let id = ChatConversationID.channel(radioID: radioID, channelID: channel.id)
    let original = try #require(registry.existingCoordinator(for: id))

    let refresher = ClosedChatTailSync(
      hooks: makeHooks(
        registry: registry,
        dataStore: dataStore,
        isActive: { _ in true },
        isInForeground: { false }
      ),
      debounce: .zero
    )

    refresher.noteChannelMessage(radioID: radioID, channelID: channel.id)
    #expect(registry.existingCoordinator(for: id) === original)
    #expect(refresher.inFlight.isEmpty)
  }

  @Test
  func `handleEnterBackground cancels in-flight debounce without clobbering a later foreground task`() async throws {
    let dataStore = try makeStore()
    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let radioID = UUID()
    let channel = makeChannel(radioID: radioID, slotIndex: 0)
    try await dataStore.saveChannel(channel)
    try await dataStore.saveMessage(makeChannelMessage(radioID: radioID, channelID: channel.id, timestamp: 10, text: "Old"))
    await warmCoordinator(registry: registry, dataStore: dataStore, conversation: .channel(channel))

    try await dataStore.saveMessage(makeChannelMessage(radioID: radioID, channelID: channel.id, timestamp: 20, text: "FG"))

    let refresher = ClosedChatTailSync(
      hooks: makeHooks(
        registry: registry,
        dataStore: dataStore,
        isInForeground: { true }
      ),
      debounce: .milliseconds(40)
    )

    let id = ChatConversationID.channel(radioID: radioID, channelID: channel.id)
    refresher.noteChannelMessage(radioID: radioID, channelID: channel.id)
    #expect(refresher.inFlight[id] != nil)

    refresher.handleEnterBackground()
    #expect(refresher.inFlight.isEmpty)
    #expect(registry.existingCoordinator(for: id) == nil)

    await warmCoordinator(registry: registry, dataStore: dataStore, conversation: .channel(channel))
    try await dataStore.saveMessage(makeChannelMessage(radioID: radioID, channelID: channel.id, timestamp: 30, text: "FG2"))
    refresher.noteChannelMessage(radioID: radioID, channelID: channel.id)
    let task = try #require(refresher.inFlight[id])
    await task.value

    let coordinator = try #require(registry.existingCoordinator(for: id))
    #expect(coordinator.messages.count == 3)
    #expect(refresher.inFlight.isEmpty)
  }

  @Test
  func `cancellation during contact fetch does not re-insert coordinator`() async throws {
    let dataStore = try makeStore()
    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    try await dataStore.saveContact(contact)
    try await dataStore.saveMessage(makeDirectMessage(radioID: radioID, contactID: contact.id, timestamp: 10, text: "Old"))
    await warmCoordinator(registry: registry, dataStore: dataStore, conversation: .dm(contact))

    let id = ChatConversationID.dm(radioID: radioID, contactID: contact.id)
    var reachedFetchContinuation: CheckedContinuation<Void, Never>?
    var resumeFetchContinuation: CheckedContinuation<Void, Never>?

    let hooks = ClosedChatTailSync.Hooks(
      registry: { registry },
      dependencies: { [self] in makePrimerDependencies(registry: registry, dataStore: dataStore) },
      envInputs: { _ in .default },
      isConversationActive: { _ in false },
      isInForeground: { true },
      channel: { _, channelID in
        await (try? dataStore.fetchChannel(id: channelID)) ?? nil
      },
      contact: { _, contactID in
        reachedFetchContinuation?.resume()
        reachedFetchContinuation = nil
        await withCheckedContinuation { continuation in
          resumeFetchContinuation = continuation
        }
        return await (try? dataStore.fetchContact(id: contactID)) ?? nil
      },
      linkPreviewCache: { nil }
    )

    let refresher = ClosedChatTailSync(hooks: hooks, debounce: .zero)
    refresher.noteDirectMessage(contact: contact)

    await withCheckedContinuation { continuation in
      reachedFetchContinuation = continuation
    }
    refresher.handleEnterBackground()
    resumeFetchContinuation?.resume()
    await Task.yield()
    try await Task.sleep(for: .milliseconds(20))

    #expect(registry.existingCoordinator(for: id) == nil)
    #expect(refresher.inFlight.isEmpty)
  }
}
