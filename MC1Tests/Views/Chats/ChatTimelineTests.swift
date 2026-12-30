import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing
import UIKit

/// Interface tests for `ChatTimeline`: the open/paging sequence exercised
/// through the module's own surface, with a real in-memory store: no view
/// model, no provider bundle.
@Suite("ChatTimeline interface")
@MainActor
struct ChatTimelineTests {
  // MARK: - Fixtures

  private func makeStore() throws -> PersistenceStore {
    let container = try PersistenceStore.createContainer(inMemory: true)
    return PersistenceStore(modelContainer: container)
  }

  private func makeContact(
    radioID: UUID,
    id: UUID = UUID(),
    publicKey: Data = Data((0..<ProtocolLimits.publicKeySize).map { _ in UInt8.random(in: 0...255) }),
    unreadCount: Int = 0,
    lastReadWatermark: Int64? = nil,
    hasUnreadReminder: Bool = false
  ) -> ContactDTO {
    ContactDTO(
      id: id,
      radioID: radioID,
      publicKey: publicKey,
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
      unreadCount: unreadCount,
      lastReadWatermark: lastReadWatermark,
      hasUnreadReminder: hasUnreadReminder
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

  /// A bound interactive timeline over a fresh registry coordinator.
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

  // MARK: - Open

  @Test
  func `open on an unbound timeline reports unavailable`() async {
    let timeline = ChatTimeline(role: .interactive)
    let contact = makeContact(radioID: UUID())
    let outcome = await timeline.open(.dm(contact), populateMode: .replace)
    guard case .unavailable = outcome else {
      Issue.record("expected .unavailable, got \(outcome)")
      return
    }
  }

  @Test
  func `open loads the newest page and marks further history available`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    let total = ChatCoordinator.pageSize + 10
    for offset in 0..<total {
      try await dataStore.saveMessage(makeDirectMessage(
        radioID: radioID, contactID: contact.id,
        timestamp: UInt32(1000 + offset), text: "m\(offset)"
      ))
    }

    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contact.id)
    )
    let outcome = await timeline.open(.dm(contact), populateMode: .replace)

    guard case .loaded = outcome else {
      Issue.record("expected .loaded, got \(outcome)")
      return
    }
    #expect(timeline.messages.count == ChatCoordinator.pageSize)
    #expect(timeline.messages.first?.text == "m10")
    #expect(timeline.renderState.hasMoreMessages == true)
  }

  @Test
  func `open of exactly one page reports no further history`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    for offset in 0..<ChatCoordinator.pageSize {
      try await dataStore.saveMessage(makeDirectMessage(
        radioID: radioID, contactID: contact.id,
        timestamp: UInt32(1000 + offset), text: "m\(offset)"
      ))
    }

    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contact.id)
    )
    let outcome = await timeline.open(.dm(contact), populateMode: .replace)

    guard case .loaded = outcome else {
      Issue.record("expected .loaded, got \(outcome)")
      return
    }
    #expect(timeline.messages.count == ChatCoordinator.pageSize)
    #expect(timeline.renderState.totalFetchedCount == ChatCoordinator.pageSize)
    #expect(!timeline.renderState.hasMoreMessages)
  }

  // MARK: - Paging

  @Test
  func `removing an unbaked message adjusts the raw offset only once`() throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    let message = makeDirectMessage(radioID: radioID, contactID: contact.id, timestamp: 1000, text: "Loaded")
    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contact.id)
    )
    let coordinator = try #require(timeline.coordinator)
    let rawRowCount = 3
    coordinator.replaceAll([message], owner: timeline)
    timeline.updateRenderState { $0.with(totalFetchedCount: rawRowCount) }
    try #require(timeline.items.isEmpty)

    timeline.removeMessage(message.id)

    #expect(timeline.messages.isEmpty)
    #expect(timeline.renderState.totalFetchedCount == rawRowCount - 1)

    timeline.removeMessage(message.id)
    timeline.removeMessage(UUID())

    #expect(timeline.renderState.totalFetchedCount == rawRowCount - 1)
  }

  @Test
  func `loadOlder prepends the older page in order and ends history on a short page`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    let total = ChatCoordinator.pageSize + 10
    for offset in 0..<total {
      try await dataStore.saveMessage(makeDirectMessage(
        radioID: radioID, contactID: contact.id,
        timestamp: UInt32(1000 + offset), text: "m\(offset)"
      ))
    }

    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contact.id)
    )
    _ = await timeline.open(.dm(contact), populateMode: .replace)

    let older = try await timeline.loadOlder()

    #expect(older.count == 10)
    #expect(timeline.messages.count == total)
    #expect(timeline.messages.first?.text == "m0")
    let timestamps = timeline.messages.map(\.timestamp)
    #expect(timestamps == timestamps.sorted())
    #expect(!timeline.renderState.hasMoreMessages)
    #expect(!timeline.renderState.isLoadingOlder)
  }

  @Test
  func `loadOlder retires the spinner and bakes the prepended rows`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    let total = ChatCoordinator.pageSize + 3
    for offset in 0..<total {
      try await dataStore.saveMessage(makeDirectMessage(
        radioID: radioID, contactID: contact.id,
        timestamp: UInt32(1000 + offset), text: "m\(offset)"
      ))
    }

    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contact.id)
    )
    _ = await timeline.open(.dm(contact), populateMode: .replace)
    _ = try await timeline.loadOlder()

    #expect(!timeline.renderState.isLoadingOlder)
    await timeline.coordinator?.buildItemsTask?.value
    #expect(timeline.items.count == total)
    #expect(timeline.items.first?.id == timeline.messages.first?.id)
  }

  @Test
  func `loadOlder drops rows an in-flight admission already landed`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    let total = ChatCoordinator.pageSize + 5
    var seeded: [MessageDTO] = []
    for offset in 0..<total {
      let message = makeDirectMessage(
        radioID: radioID, contactID: contact.id,
        timestamp: UInt32(1000 + offset), text: "m\(offset)"
      )
      seeded.append(message)
      try await dataStore.saveMessage(message)
    }

    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contact.id)
    )
    _ = await timeline.open(.dm(contact), populateMode: .replace)

    // A row from the older page lands via the live event path first.
    let raced = seeded[2]
    timeline.coordinator?.append(raced, owner: timeline)

    let older = try await timeline.loadOlder()

    #expect(!older.contains { $0.id == raced.id })
    #expect(timeline.messages.count(where: { $0.id == raced.id }) == 1)
  }

  @Test
  func `loadOlder is a no-op at end of history`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    for offset in 0..<3 {
      try await dataStore.saveMessage(makeDirectMessage(
        radioID: radioID, contactID: contact.id,
        timestamp: UInt32(1000 + offset), text: "m\(offset)"
      ))
    }

    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contact.id)
    )
    _ = await timeline.open(.dm(contact), populateMode: .replace)
    #expect(!timeline.renderState.hasMoreMessages)

    let older = try await timeline.loadOlder()
    #expect(older.isEmpty)
    #expect(timeline.messages.count == 3)
  }

  // MARK: - Admission

  @Test
  func `admit appends the message and its baked row in one call frame`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contact.id)
    )
    _ = await timeline.open(.dm(contact), populateMode: .replace)

    let message = makeDirectMessage(radioID: radioID, contactID: contact.id, timestamp: 2000, text: "hello")
    #expect(timeline.admit(message).inserted)

    #expect(timeline.messages.last?.id == message.id)
    #expect(timeline.items.last?.id == message.id)
  }

  @Test
  func `admit dedupes a message already in the loaded window`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    let seeded = makeDirectMessage(radioID: radioID, contactID: contact.id, timestamp: 1000, text: "seed")
    try await dataStore.saveMessage(seeded)

    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contact.id)
    )
    _ = await timeline.open(.dm(contact), populateMode: .replace)
    #expect(timeline.messages.count == 1)

    #expect(timeline.admit(seeded).inserted == false)
    #expect(timeline.messages.count == 1)
  }

  @Test
  func `admit no-ops on an unbound timeline`() {
    let timeline = ChatTimeline(role: .interactive)
    let message = makeDirectMessage(radioID: UUID(), contactID: UUID(), timestamp: 1000, text: "x")
    #expect(timeline.admit(message).inserted == false)
    #expect(timeline.messages.isEmpty)
  }

  // MARK: - Open anchor

  @Test
  func `a staged open with no unread presents at the bottom immediately`() {
    let timeline = ChatTimeline(role: .interactive)
    let contact = makeContact(radioID: UUID(), unreadCount: 0)
    timeline.stageOpen(.dm(contact))
    #expect(timeline.firstSnapshot == .present(target: nil))
  }

  @Test
  func `a reopened warm timeline withholds until this session's divider resolves, then anchors on it`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contactID = UUID()
    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let coordinator = registry.coordinator(for: .dm(radioID: radioID, contactID: contactID))

    var savedMessages: [MessageDTO] = []
    for offset in 0..<5 {
      let message = makeDirectMessage(
        radioID: radioID, contactID: contactID,
        timestamp: UInt32(1000 + offset), text: "m\(offset)"
      )
      savedMessages.append(message)
    }
    let unread = savedMessages[4]

    // First session: messages 0...3 are read; open, position, close.
    let readContact = makeContact(radioID: radioID, id: contactID, unreadCount: 0)
    try await dataStore.saveMessages(Array(savedMessages.prefix(4)), contact: readContact)
    let firstSession = ChatTimeline(role: .interactive)
    firstSession.stageOpen(.dm(readContact))
    firstSession.bind(coordinator, dataStore: { dataStore }, senderTables: { .empty }, postApply: nil)
    _ = await firstSession.open(.dm(readContact), populateMode: .replace)
    await coordinator.buildItemsTask?.value
    firstSession.releaseOwnership()
    #expect(!coordinator.renderState.items.isEmpty)

    // Message 4 arrives unread while the chat is closed, keeping the watermark at message 3.
    let unreadHeader = makeContact(
      radioID: radioID,
      id: contactID,
      publicKey: readContact.publicKey,
      unreadCount: 1
    )
    try await dataStore.saveMessages([unread], contact: unreadHeader)
    let unreadContact = try #require(try await dataStore.fetchContact(id: contactID))
    #expect(unreadContact.unreadCount == 1)

    // Second session over the same warm coordinator: items are already on
    // screen, but the anchor must wait for this session's divider.
    let secondSession = ChatTimeline(role: .interactive)
    secondSession.stageOpen(.dm(unreadContact))
    #expect(secondSession.firstSnapshot == .withhold)

    secondSession.bind(coordinator, dataStore: { dataStore }, senderTables: { .empty }, postApply: nil)
    #expect(secondSession.firstSnapshot == .withhold)

    _ = await secondSession.open(.dm(unreadContact), populateMode: .replace)
    await coordinator.buildItemsTask?.value
    let unreadID = unread.id
    #expect(secondSession.firstSnapshot == .present(target: unreadID))

    secondSession.consumeAnchor()
    #expect(secondSession.firstSnapshot == .present(target: nil))
  }

  @Test
  func `an open that bakes no divider settles instead of withholding forever`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contactID = UUID()
    try await dataStore.saveMessage(makeDirectMessage(
      radioID: radioID, contactID: contactID, timestamp: 1000, text: "m0"
    ))
    // The store's truth: nothing unread; the pushed DTO is stale.
    try await dataStore.saveContact(makeContact(radioID: radioID, id: contactID, unreadCount: 0))
    let staleContact = makeContact(radioID: radioID, id: contactID, unreadCount: 2)

    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contactID)
    )
    timeline.stageOpen(.dm(staleContact))
    #expect(timeline.firstSnapshot == .withhold)

    _ = await timeline.open(.dm(staleContact), populateMode: .replace)
    #expect(timeline.firstSnapshot == .present(target: nil))
  }

  @Test
  func `an open staged with no unread backlog never bakes a late divider`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contactID = UUID()
    for offset in 0..<5 {
      try await dataStore.saveMessage(makeDirectMessage(
        radioID: radioID, contactID: contactID,
        timestamp: UInt32(1000 + offset), text: "m\(offset)"
      ))
    }
    // Store reports three unread; pushed DTO reads zero, so the gate presents
    // at the bottom before populate runs.
    try await dataStore.saveContact(makeContact(radioID: radioID, id: contactID, unreadCount: 3))
    let staleContact = makeContact(radioID: radioID, id: contactID, unreadCount: 0)

    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contactID)
    )
    timeline.stageOpen(.dm(staleContact))
    #expect(timeline.firstSnapshot == .present(target: nil))

    _ = await timeline.open(.dm(staleContact), populateMode: .replace)
    await timeline.coordinator?.buildItemsTask?.value

    // A late divider from the store's fresher count would only grow a row
    // already presented, so this open stays divider-free.
    #expect(timeline.bake.newMessagesDividerMessageID == nil)
    #expect(!timeline.items.contains { $0.grouping.showNewMessagesDivider })
    #expect(timeline.firstSnapshot == .present(target: nil))
  }

  @Test
  func `cold open with more than 200 unread rows caps at 200 and anchors at oldest loaded row`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contactID = UUID()
    let total = ChatCoordinator.maxInitialPageSize + 40
    let unread = ChatCoordinator.maxInitialPageSize + 25
    let channel = ChannelDTO(
      id: UUID(),
      radioID: radioID,
      slotIndex: 0,
      name: "Backlog",
      secret: Data(repeating: 0x11, count: 16),
      isEnabled: true,
      lastMessageDate: Date(),
      unreadCount: unread,
      unreadMentionCount: 0,
      notificationLevel: .all,
      isPinned: false
    )
    try await dataStore.saveChannel(channel)

    var idsOldestFirst: [UUID] = []
    for offset in 0..<total {
      let message = MessageDTO(
        id: UUID(),
        radioID: radioID,
        contactID: nil,
        channelID: channel.id,
        text: "m\(offset)",
        timestamp: UInt32(1000 + offset),
        createdAt: Date(timeIntervalSince1970: TimeInterval(1000 + offset)),
        direction: .incoming,
        status: .received,
        textType: .plain,
        ackCode: nil,
        pathLength: 0,
        snr: nil,
        senderKeyPrefix: nil,
        senderNodeName: "Sender\(offset % 3)",
        replyToID: nil,
        roundTripTime: nil,
        heardRepeats: 0,
        retryAttempt: 0,
        maxRetryAttempts: 0
      )
      idsOldestFirst.append(message.id)
      try await dataStore.saveMessage(message)
    }
    let storedChannel = try #require(try await dataStore.fetchChannel(id: channel.id))
    let expectedOldestLoadedID = idsOldestFirst[total - ChatCoordinator.maxInitialPageSize]
    let trueFirstUnreadID = idsOldestFirst[total - unread]
    #expect(contactID != channel.id)

    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .channel(radioID: radioID, channelID: channel.id)
    )
    timeline.stageOpen(.channel(storedChannel))
    let outcome = await timeline.open(.channel(storedChannel), populateMode: .replace)
    guard case .loaded = outcome else {
      Issue.record("expected .loaded, got \(outcome)")
      return
    }
    await timeline.coordinator?.buildItemsTask?.value

    #expect(timeline.messages.count == ChatCoordinator.maxInitialPageSize)
    #expect(!timeline.messages.contains { $0.id == trueFirstUnreadID })
    #expect(timeline.messages.first?.id == expectedOldestLoadedID)
    #expect(timeline.bake.newMessagesDividerMessageID == expectedOldestLoadedID)
    #expect(timeline.firstSnapshot == .present(target: expectedOldestLoadedID))
    #expect(timeline.renderState.hasMoreMessages)
  }

  // MARK: - Bake updates

  @Test
  func `resetOrphanedLoading returns only a loading row to idle`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    let message = makeDirectMessage(
      radioID: radioID, contactID: contact.id,
      timestamp: 1000, text: "see https://example.com/page"
    )
    try await dataStore.saveMessage(message)

    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contact.id)
    )
    _ = await timeline.open(.dm(contact), populateMode: .replace)

    timeline.apply(.previewState(messageID: message.id, state: .loading))
    timeline.apply(.resetOrphanedLoading(messageID: message.id))
    #expect(timeline.bake.previewStates[message.id] == .idle)

    timeline.apply(.previewState(messageID: message.id, state: .noPreview))
    timeline.apply(.resetOrphanedLoading(messageID: message.id))
    #expect(timeline.bake.previewStates[message.id] == .noPreview)
  }

  @Test
  func `urlServesPage reroutes loading twins sharing the URL`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    let url = try #require(URL(string: "https://example.com/shot.png"))
    let first = makeDirectMessage(
      radioID: radioID, contactID: contact.id, timestamp: 1000, text: url.absoluteString
    )
    let twin = makeDirectMessage(
      radioID: radioID, contactID: contact.id, timestamp: 1001, text: url.absoluteString
    )
    try await dataStore.saveMessage(first)
    try await dataStore.saveMessage(twin)

    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contact.id)
    )
    _ = await timeline.open(.dm(contact), populateMode: .replace)

    timeline.apply(.previewState(messageID: first.id, state: .loading))
    timeline.apply(.previewState(messageID: twin.id, state: .loading))
    timeline.apply(.urlServesPage(messageID: first.id, url: url, reroute: .idle))

    #expect(timeline.bake.previewStates[first.id] == .idle)
    #expect(timeline.bake.previewStates[twin.id] == .idle)
    #expect(timeline.bake.imageURLsServingPages.contains(url.absoluteString))
  }

  @Test
  func `clearBakeState drops per-message bake state`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    let message = makeDirectMessage(
      radioID: radioID, contactID: contact.id,
      timestamp: 1000, text: "https://example.com/article"
    )
    try await dataStore.saveMessage(message)

    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contact.id)
    )
    _ = await timeline.open(.dm(contact), populateMode: .replace)
    timeline.apply(.previewState(messageID: message.id, state: .loading))
    #expect(!timeline.bake.cachedURLs.isEmpty)
    timeline.bake.detectedLanguages[message.id] = .identified(languageCode: "de")
    timeline.bake.translationPhases[message.id] = .offer
    timeline.bake.translationCache[message.id] = ["en": "Hello"]

    timeline.clearBakeState()

    #expect(timeline.bake.previewStates.isEmpty)
    #expect(timeline.bake.cachedURLs.isEmpty)
    #expect(timeline.bake.loadedPreviews.isEmpty)
    #expect(timeline.bake.detectedLanguages.isEmpty)
    #expect(timeline.bake.translationPhases.isEmpty)
    #expect(timeline.bake.translationCache.isEmpty)
  }

  @Test
  func `removeBakeState drops one message translation maps and leaves others`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contact = makeContact(radioID: radioID)
    let message = makeDirectMessage(
      radioID: radioID, contactID: contact.id,
      timestamp: 1000, text: "https://example.com/article"
    )
    try await dataStore.saveMessage(message)

    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contact.id)
    )
    _ = await timeline.open(.dm(contact), populateMode: .replace)

    let otherID = UUID()
    timeline.bake.detectedLanguages[message.id] = .identified(languageCode: "de")
    timeline.bake.detectedLanguages[otherID] = .identified(languageCode: "fr")
    timeline.bake.translationPhases[message.id] = .offer
    timeline.bake.translationPhases[otherID] = .inProgress
    timeline.bake.translationCache[message.id] = ["en": "Hello"]
    timeline.bake.translationCache[otherID] = ["en": "Bonjour"]

    timeline.removeBakeState(for: message.id)

    #expect(timeline.bake.detectedLanguages[message.id] == nil)
    #expect(timeline.bake.detectedLanguages[otherID] == .identified(languageCode: "fr"))
    #expect(timeline.bake.translationPhases[message.id] == nil)
    #expect(timeline.bake.translationPhases[otherID] == .inProgress)
    #expect(timeline.bake.translationCache[message.id] == nil)
    #expect(timeline.bake.translationCache[otherID]?["en"] == "Bonjour")
  }

  @Test
  func `prime to interactive handoff reuses shared bake caches while isolating unread divider anchor`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contactID = UUID()
    let first = makeDirectMessage(
      radioID: radioID, contactID: contactID,
      timestamp: 1000, text: "read https://example.com/a"
    )
    let unread = makeDirectMessage(
      radioID: radioID, contactID: contactID,
      timestamp: 2000, text: "unread https://example.com/b"
    )
    let contactHeader = makeContact(radioID: radioID, id: contactID, unreadCount: 1)
    try await dataStore.saveMessages([first, unread], contact: contactHeader)
    let contact = try #require(try await dataStore.fetchContact(id: contactID))

    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let coordinator = registry.coordinator(for: .dm(radioID: radioID, contactID: contactID))

    let prime = ChatTimeline(role: .prime)
    let primeBound = prime.bind(
      coordinator,
      dataStore: { dataStore },
      senderTables: { .empty },
      postApply: nil
    )
    #expect(primeBound)
    let primeOutcome = await prime.open(.dm(contact), populateMode: .replace)
    guard case .loaded = primeOutcome else {
      Issue.record("expected .loaded from prime, got \(primeOutcome)")
      return
    }
    await coordinator.buildItemsTask?.value
    #expect(prime.bake.formattedTextCache[first.id] != nil)
    #expect(prime.bake.cachedURLs[first.id] != nil)

    let interactive = ChatTimeline(role: .interactive)
    interactive.stageOpen(.dm(contact))
    let interactiveBound = interactive.bind(
      coordinator,
      dataStore: { dataStore },
      senderTables: { .empty },
      postApply: nil
    )
    #expect(interactiveBound)
    #expect(!prime.isOwner)
    #expect(interactive.isOwner)
    #expect(interactive.bake === prime.bake)
    #expect(interactive.bake.formattedTextCache[first.id] != nil)
    #expect(interactive.firstSnapshot == .withhold)

    let openOutcome = await interactive.open(.dm(contact), populateMode: .refreshWindow)
    guard case .loaded = openOutcome else {
      Issue.record("expected .loaded from interactive open, got \(openOutcome)")
      return
    }
    await coordinator.buildItemsTask?.value
    #expect(interactive.bake.newMessagesDividerMessageID == unread.id)
    #expect(interactive.firstSnapshot == .present(target: unread.id))
  }

  @Test
  func `transient attach and stageOpen during parent rerender preserves live owner divider`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contactID = UUID()
    let readMessage = makeDirectMessage(
      radioID: radioID, contactID: contactID,
      timestamp: 1000, text: "earlier"
    )
    let unreadMessage = makeDirectMessage(
      radioID: radioID, contactID: contactID,
      timestamp: 2000, text: "unread"
    )
    let contactHeader = makeContact(radioID: radioID, id: contactID, unreadCount: 1)
    try await dataStore.saveMessages([readMessage, unreadMessage], contact: contactHeader)
    let contact = try #require(try await dataStore.fetchContact(id: contactID))

    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let coordinator = registry.coordinator(for: .dm(radioID: radioID, contactID: contactID))

    let activeViewModel = ChatViewModel()
    activeViewModel.configure(
      dependencies: ChatViewModel.Dependencies(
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
      ),
      onNavigateToMap: nil,
      linkPreviewCache: nil,
      chatCoordinatorRegistry: registry,
      conversation: .dm(contact)
    )
    activeViewModel.timeline.stageOpen(.dm(contact))
    let loaded = await activeViewModel.primeInitialMessages(for: contact, populateMode: .replace)
    #expect(loaded)
    await coordinator.buildItemsTask?.value
    #expect(activeViewModel.bake.newMessagesDividerMessageID == unreadMessage.id)
    #expect(activeViewModel.bake.dividerComputed)

    // Simulate ChatConversationView.init running on a parent SwiftUI re-render
    // while the live view model retains ownership.
    let transientViewModel = ChatViewModel()
    transientViewModel.attachCoordinator(coordinator)
    transientViewModel.timeline.stageOpen(.dm(contact))

    #expect(activeViewModel.timeline.isOwner)
    #expect(!transientViewModel.timeline.isOwner)
    #expect(activeViewModel.bake.newMessagesDividerMessageID == unreadMessage.id)
    #expect(activeViewModel.bake.dividerComputed)

    activeViewModel.timeline.rebakeAll()
    await coordinator.buildItemsTask?.value
    #expect(activeViewModel.bake.newMessagesDividerMessageID == unreadMessage.id)
    #expect(activeViewModel.bake.dividerComputed)
    let dividerItemID = coordinator.renderState.items.first { $0.grouping.showNewMessagesDivider }?.id
    #expect(dividerItemID == unreadMessage.id)
  }

  @Test
  func `rebake rehydrates cached preview and inline image when cachedURLs already holds the URL`() async throws {
    let dataStore = try makeStore()
    let radioID = UUID()
    let contactID = UUID()
    let pageURLString = "https://example.com/\(UUID().uuidString)"
    let pageURL = try #require(URL(string: pageURLString))
    let imageURLString = "https://example.com/\(UUID().uuidString).png"
    let imageURL = try #require(URL(string: imageURLString))
    let pageMessage = makeDirectMessage(radioID: radioID, contactID: contactID, timestamp: 1000, text: pageURLString)
    let imageMessage = makeDirectMessage(radioID: radioID, contactID: contactID, timestamp: 1001, text: imageURLString)
    try await dataStore.saveMessage(pageMessage)
    try await dataStore.saveMessage(imageMessage)

    let previewsOn = EnvInputs(
      autoPlayGIFs: EnvInputs.default.autoPlayGIFs,
      showIncomingPath: EnvInputs.default.showIncomingPath,
      showIncomingHopCount: EnvInputs.default.showIncomingHopCount,
      showIncomingRegion: EnvInputs.default.showIncomingRegion,
      showIncomingHeardCount: EnvInputs.default.showIncomingHeardCount,
      showIncomingSendTime: EnvInputs.default.showIncomingSendTime,
      previewsEnabled: true,
      isHighContrast: EnvInputs.default.isHighContrast,
      isDark: EnvInputs.default.isDark,
      mapBasemapIsDark: EnvInputs.default.mapBasemapIsDark,
      showMapPreviews: EnvInputs.default.showMapPreviews,
      isOffline: EnvInputs.default.isOffline,
      currentUserName: EnvInputs.default.currentUserName,
      themeID: EnvInputs.default.themeID,
      contentSizeCategory: EnvInputs.default.contentSizeCategory,
      preferredLanguageCode: EnvInputs.default.preferredLanguageCode
    )

    let timeline = makeBoundTimeline(
      dataStore: dataStore,
      conversationID: .dm(radioID: radioID, contactID: contactID)
    )
    timeline.applyEnvInputs(previewsOn)
    let coordinator = try #require(timeline.coordinator)
    let outcome = await timeline.open(.dm(makeContact(radioID: radioID, id: contactID)), populateMode: .replace)
    guard case .loaded = outcome else {
      Issue.record("expected .loaded, got \(outcome)")
      return
    }
    await coordinator.buildItemsTask?.value

    #expect(timeline.bake.cachedURLs[pageMessage.id] == .some(pageURL))
    #expect(timeline.bake.cachedURLs[imageMessage.id] == .some(imageURL))
    #expect(timeline.bake.previewStates[pageMessage.id] == nil)
    #expect(timeline.bake.previewStates[imageMessage.id] == nil)

    let cachedHero = try #require(UIImage(systemName: "globe"))
    let cachedInline = try #require(UIImage(systemName: "photo"))
    DecodedPreviewCache.shared.store(
      CachedDecodedPreview(
        dto: LinkPreviewDataDTO(url: pageURLString, title: "Cached Title"),
        hero: cachedHero,
        icon: nil
      ),
      for: pageURL
    )
    InlineImageCache.shared.storeDecoded(
      CachedDecodedImage(image: cachedInline, isGIF: false, data: nil),
      for: imageURL
    )

    timeline.rebakeAll()
    await coordinator.buildItemsTask?.value

    #expect(timeline.bake.previewStates[pageMessage.id] == .loaded)
    #expect(timeline.bake.loadedPreviews[pageMessage.id]?.title == "Cached Title")
    #expect(timeline.bake.previewStates[imageMessage.id] == .loaded)
    #expect(timeline.bake.decodedImages[imageMessage.id] === cachedInline)

    timeline.bake.previewStates[pageMessage.id] = nil
    timeline.bake.loadedPreviews[pageMessage.id] = nil
    let inputs = timeline.bake.makeBuildInputs(
      for: pageMessage,
      previous: nil,
      next: imageMessage,
      envInputs: previewsOn,
      senderTables: .empty
    )
    #expect(inputs.previewState == .loaded)
    #expect(inputs.loadedPreview?.title == "Cached Title")
  }
}
