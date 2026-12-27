import Foundation
@testable import MC1
@testable import MC1Services
import Testing

@Suite("ChatTimeline search jump")
@MainActor
struct ChatTimelineSearchJumpTests {
  private func makeStore() throws -> PersistenceStore {
    let container = try PersistenceStore.createContainer(inMemory: true)
    return PersistenceStore(modelContainer: container)
  }

  private func makeContact(radioID: UUID, id: UUID = UUID()) -> ContactDTO {
    ContactDTO(
      id: id,
      radioID: radioID,
      publicKey: Data((0..<ProtocolLimits.publicKeySize).map { _ in UInt8.random(in: 0...255) }),
      name: "TestContact",
      typeRawValue: ContactType.chat.rawValue,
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
  }

  private func makeDirectMessage(
    id: UUID = UUID(),
    radioID: UUID,
    contactID: UUID,
    timestamp: UInt32,
    text: String
  ) -> MessageDTO {
    MessageDTO(
      id: id,
      radioID: radioID,
      contactID: contactID,
      channelIndex: nil,
      text: text,
      timestamp: timestamp,
      createdAt: Date(timeIntervalSince1970: TimeInterval(timestamp)),
      direction: .incoming,
      status: .delivered,
      textType: .plain,
      ackCode: nil,
      pathLength: 0,
      snr: nil,
      senderKeyPrefix: nil,
      senderNodeName: nil,
      isRead: false,
      replyToID: nil,
      roundTripTime: nil,
      heardRepeats: 0,
      retryAttempt: 0,
      maxRetryAttempts: 0
    )
  }

  private func makeBoundTimeline(
    dataStore: PersistenceStore,
    conversationID: ChatConversationID
  ) -> ChatTimeline {
    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let timeline = ChatTimeline(role: .interactive)
    timeline.bind(
      registry.coordinator(for: conversationID),
      dataStore: { dataStore },
      senderTables: { .empty },
      postApply: nil
    )
    return timeline
  }

  @Test
  func `cold open with includingSortDate widens initial window past pageSize`() async throws {
    let store = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    try await store.saveContact(contact)

    var oldestTargetID = UUID()
    for index in 1...80 {
      let id = UUID()
      if index == 10 { oldestTargetID = id }
      try await store.saveMessage(makeDirectMessage(
        id: id,
        radioID: radioID,
        contactID: contact.id,
        timestamp: UInt32(index * 10),
        text: "Message \(index)"
      ))
    }

    let conversation = ChatConversationType.dm(contact)
    let timeline = makeBoundTimeline(dataStore: store, conversationID: conversation.coordinatorID)
    let targetDate = Date(timeIntervalSince1970: 100)

    let outcome = await timeline.open(
      conversation,
      populateMode: .refreshWindow,
      includingSortDate: targetDate
    )

    guard case .loaded = outcome else {
      Issue.record("Expected loaded outcome")
      return
    }
    await timeline.coordinator?.buildItemsTask?.value
    #expect(timeline.itemIndexByID[oldestTargetID] != nil)
  }

  @Test
  func `jumpToMessageForSearch loads deep 2500-message target in bounded detached window and supports bidirectional paging`() async throws {
    let store = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    try await store.saveContact(contact)

    let totalMessages = 2500
    var ids: [UUID] = []
    ids.reserveCapacity(totalMessages)
    for index in 1...totalMessages {
      let id = UUID()
      ids.append(id)
      try await store.saveMessage(makeDirectMessage(
        id: id,
        radioID: radioID,
        contactID: contact.id,
        timestamp: UInt32(index * 10),
        text: "Message \(index)"
      ))
    }

    let conversation = ChatConversationType.dm(contact)
    let timeline = makeBoundTimeline(dataStore: store, conversationID: conversation.coordinatorID)
    var replacedWindows: [Set<UUID>] = []
    timeline.onWindowReplaced = { replacedWindows.append($0) }

    _ = await timeline.open(conversation, populateMode: .replace)
    await timeline.coordinator?.buildItemsTask?.value

    let deepTargetID = ids[99]
    #expect(timeline.itemIndexByID[deepTargetID] == nil)

    let staleID = ids[totalMessages - 1]
    timeline.bake.previewStates[staleID] = .loaded

    let outcome = await timeline.jumpToMessageForSearch(id: deepTargetID)
    #expect(outcome == .loaded)
    #expect(timeline.itemIndexByID[deepTargetID] != nil)
    #expect(timeline.renderState.hasNewerMessages)
    #expect(timeline.renderState.hasMoreMessages)
    #expect(timeline.messages.count == (ChatCoordinator.centeredWindowHalfSize * 2) + 1)
    #expect(timeline.bake.previewStates[staleID] == nil)
    #expect(replacedWindows.count == 1)

    let older = try await timeline.loadOlder()
    #expect(!older.isEmpty)
    #expect(timeline.messages.contains { $0.id == ids[0] })

    let newer = try await timeline.loadNewer()
    #expect(!newer.isEmpty)
    #expect(timeline.renderState.hasNewerMessages)

    let tailOutcome = await timeline.returnToLiveTail()
    guard case .loaded = tailOutcome else {
      Issue.record("Expected loaded tail outcome")
      return
    }
    #expect(!timeline.renderState.hasNewerMessages)
    #expect(timeline.itemIndexByID[ids[totalMessages - 1]] != nil)
    #expect(timeline.messages.count == ChatCoordinator.pageSize)
  }

  @Test
  func `jumpToMessageForSearch returns messageNotFound when message does not exist`() async throws {
    let store = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    try await store.saveContact(contact)

    try await store.saveMessage(makeDirectMessage(
      radioID: radioID,
      contactID: contact.id,
      timestamp: 100,
      text: "Present"
    ))

    let conversation = ChatConversationType.dm(contact)
    let timeline = makeBoundTimeline(dataStore: store, conversationID: conversation.coordinatorID)
    _ = await timeline.open(conversation, populateMode: .replace)

    let outcome = await timeline.jumpToMessageForSearch(id: UUID())
    #expect(outcome == .messageNotFound)
  }

  @Test
  func `detached hardReset awaits refetch, prunes off-window caches, and falls back to live tail when anchor deleted`() async throws {
    let store = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    try await store.saveContact(contact)

    var ids: [UUID] = []
    for index in 1...200 {
      let id = UUID()
      ids.append(id)
      try await store.saveMessage(makeDirectMessage(
        id: id,
        radioID: radioID,
        contactID: contact.id,
        timestamp: UInt32(index * 10),
        text: "Message \(index)"
      ))
    }

    let conversation = ChatConversationType.dm(contact)
    let timeline = makeBoundTimeline(dataStore: store, conversationID: conversation.coordinatorID)
    var replacedWindows: [Set<UUID>] = []
    timeline.onWindowReplaced = { replacedWindows.append($0) }
    _ = await timeline.open(conversation, populateMode: .replace)

    let targetID = ids[70]
    #expect(await timeline.jumpToMessageForSearch(id: targetID) == .loaded)
    #expect(timeline.renderState.hasNewerMessages)
    #expect(replacedWindows.count == 1)

    let coordinator = try #require(timeline.coordinator)
    let midpoint = coordinator.messages[coordinator.messages.count / 2]
    let staleOffWindowID = UUID()
    let liveURL = try #require(URL(string: "https://example.com/live"))
    timeline.bake.previewStates[staleOffWindowID] = .idle
    timeline.bake.cachedURLs[midpoint.id] = liveURL

    var updatedMidpoint = midpoint
    updatedMidpoint.text = "Updated midpoint"
    try await store.saveMessage(updatedMidpoint)

    coordinator.hardReset(reason: "test")
    await coordinator.hardResetTask?.value
    await coordinator.buildItemsTask?.value

    #expect(coordinator.renderState.hasNewerMessages)
    #expect(coordinator.messages.count <= (ChatCoordinator.centeredWindowHalfSize * 2) + 1)
    #expect(coordinator.messagesByID[midpoint.id]?.text == "Updated midpoint")
    #expect(coordinator.renderState.oldestCursor != nil)
    #expect(coordinator.renderState.newestCursor != nil)
    #expect(timeline.bake.previewStates[staleOffWindowID] == nil)
    #expect(timeline.bake.cachedURLs[midpoint.id] == liveURL)
    #expect(replacedWindows.count == 2)

    // Deleting the midpoint anchor forces hardReset back onto the live tail.
    let nextMidpoint = coordinator.messages[coordinator.messages.count / 2]
    try await store.deleteMessage(id: nextMidpoint.id)
    timeline.bake.previewStates[targetID] = .idle

    coordinator.hardReset(reason: "test-missing-anchor")
    await coordinator.hardResetTask?.value
    await coordinator.buildItemsTask?.value

    #expect(!coordinator.renderState.hasNewerMessages)
    #expect(coordinator.messagesByID[ids[199]] != nil)
    #expect(timeline.bake.previewStates[targetID] == nil)
    #expect(replacedWindows.count == 3)
  }

  @Test
  func `cancelled jump preserves existing window bake caches`() async throws {
    let store = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    try await store.saveContact(contact)

    var ids: [UUID] = []
    for index in 1...160 {
      let id = UUID()
      ids.append(id)
      try await store.saveMessage(makeDirectMessage(
        id: id,
        radioID: radioID,
        contactID: contact.id,
        timestamp: UInt32(index * 10),
        text: "Message \(index)"
      ))
    }

    let conversation = ChatConversationType.dm(contact)
    let timeline = makeBoundTimeline(dataStore: store, conversationID: conversation.coordinatorID)
    _ = await timeline.open(conversation, populateMode: .replace)

    let coordinator = try #require(timeline.coordinator)
    let visibleID = ids[150]
    let cachedURL = try #require(URL(string: "https://example.com/visible"))
    timeline.bake.cachedURLs[visibleID] = cachedURL

    var jumpTask: Task<TimelineJumpOutcome, Never>?
    coordinator.testPopulateAfterFetchHook = {
      jumpTask?.cancel()
    }
    jumpTask = Task { @MainActor in
      await timeline.jumpToMessageForSearch(id: ids[10])
    }
    let outcome = await jumpTask?.value
    coordinator.testPopulateAfterFetchHook = nil

    #expect(outcome == .cancelled)
    #expect(timeline.bake.cachedURLs[visibleID] == cachedURL)
    #expect(!timeline.renderState.hasNewerMessages)
  }
}
