import Foundation
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("ChatCoordinator")
@MainActor
struct ChatCoordinatorTests {
  @Test
  func `initialPageSize scales with unread backlog and clamps at the cap`() {
    let underFit = ChatCoordinator.pageSize - ChatCoordinator.dividerReadContext - 1
    let midBacklog = ChatCoordinator.pageSize + 70
    let hugeBacklog = ChatCoordinator.maxInitialPageSize * 10

    #expect(ChatCoordinator.initialPageSize(unreadCount: 0) == ChatCoordinator.pageSize)
    #expect(ChatCoordinator.initialPageSize(unreadCount: 10) == ChatCoordinator.pageSize)
    #expect(ChatCoordinator.initialPageSize(unreadCount: underFit) == ChatCoordinator.pageSize)
    #expect(ChatCoordinator.initialPageSize(unreadCount: midBacklog) == midBacklog + ChatCoordinator.dividerReadContext)
    #expect(ChatCoordinator.initialPageSize(unreadCount: hugeBacklog) == ChatCoordinator.maxInitialPageSize)
  }

  @Test
  func `append adds a new message and bumps renderStateID`() {
    let coordinator = ChatCoordinator.makeTestFixture()
    let radioID = UUID()
    let contactID = UUID()
    let message = MessageDTO.testDirectMessage(radioID: radioID, contactID: contactID)

    let before = coordinator.renderStateID
    let inserted = coordinator.append(message)

    #expect(inserted)
    #expect(coordinator.messages.count == 1)
    #expect(coordinator.messagesByID[message.id] == message)
    #expect(coordinator.renderStateID == before &+ 1)
  }

  @Test
  func `append is idempotent on duplicate id`() {
    let coordinator = ChatCoordinator.makeTestFixture()
    let message = MessageDTO.testDirectMessage()
    _ = coordinator.append(message)

    let countBefore = coordinator.messages.count
    let renderIDBefore = coordinator.renderStateID
    let inserted = coordinator.append(message)

    #expect(!inserted)
    #expect(coordinator.messages.count == countBefore)
    #expect(coordinator.renderStateID == renderIDBefore)
  }

  @Test
  func `update no-ops on missing id`() {
    let coordinator = ChatCoordinator.makeTestFixture()
    let renderIDBefore = coordinator.renderStateID

    coordinator.update(messageID: UUID()) { dto in
      dto = MessageDTO.testDirectMessage()
    }

    #expect(coordinator.messages.isEmpty)
    #expect(coordinator.renderStateID == renderIDBefore)
  }

  @Test
  func `update mutates an existing message in place and bumps renderStateID`() {
    let coordinator = ChatCoordinator.makeTestFixture()
    let message = MessageDTO.testDirectMessage(text: "before")
    _ = coordinator.append(message)
    let renderIDBefore = coordinator.renderStateID

    coordinator.update(messageID: message.id) { dto in
      dto = MessageDTO.testDirectMessage(id: message.id, text: "after")
    }

    #expect(coordinator.messages.first?.text == "after")
    #expect(coordinator.renderStateID == renderIDBefore &+ 1)
  }

  @Test
  func `scheduleBake fires renderStateInvalidated when setRenderState rejects stale build`() async {
    let coordinator = ChatCoordinator.makeTestFixture()
    let message = MessageDTO.testDirectMessage()
    _ = coordinator.append(message)

    let invalidatedBox = MainActorBox<Int>(value: 0)
    coordinator.renderStateInvalidated = { _ in
      invalidatedBox.value += 1
    }

    let inputs = MessageBuildInputs(
      messageID: message.id,
      previewState: .idle,
      loadedPreview: nil,
      cachedURL: nil,
      isInlineImageURL: false,
      hasInlineImageRef: false,
      hasPreviewImageRef: false,
      hasPreviewIconRef: false,
      imageIsGIF: false,
      formattedText: nil,
      baseColor: .incoming,
      formattedPath: nil,
      senderResolution: NodeNameResolution(displayName: "", matchKind: .unresolved),
      showTimestamp: false,
      showDirectionGap: false,
      showSenderName: false,
      showNewMessagesDivider: false
    )

    coordinator.scheduleBakeInternal(
      work: { @concurrent in
        [MessageFragmentBuilder.makeItem(for: message, inputs: inputs, envInputs: .default)]
      },
      apply: { items in
        coordinator.renderState.with(items: items, itemIndexByID: items.indexByID())
      }
    )

    // Advance renderStateID before the off-main bake lands on main.
    _ = coordinator.append(MessageDTO.testDirectMessage())

    await coordinator.buildItemsTask?.value

    #expect(coordinator.renderState.items.isEmpty)
    #expect(invalidatedBox.value == 1)
  }

  @Test
  func `setRenderState returns false on stale capturedID`() {
    let coordinator = ChatCoordinator.makeTestFixture()
    let staleID = coordinator.renderStateID
    _ = coordinator.append(MessageDTO.testDirectMessage())

    let applied = coordinator.setRenderState(
      ChatRenderState.empty.with(hasMoreMessages: false),
      capturedID: staleID
    )

    #expect(!applied)
    #expect(coordinator.renderState.hasMoreMessages == true)
  }

  @Test
  func `setRenderState applies when capturedID matches`() {
    let coordinator = ChatCoordinator.makeTestFixture()
    let currentID = coordinator.renderStateID

    let applied = coordinator.setRenderState(
      ChatRenderState.empty.with(hasMoreMessages: false),
      capturedID: currentID
    )

    #expect(applied)
    #expect(coordinator.renderState.hasMoreMessages == false)
  }

  @Test
  func `enqueueReload unions IDs into pendingReloadIDs`() {
    let coordinator = ChatCoordinator.makeTestFixture()
    let id1 = UUID()
    let id2 = UUID()

    coordinator.enqueueReload(updatedMessageIDs: [id1])
    coordinator.enqueueReload(updatedMessageIDs: [id2])

    // The drain Task is scheduled but cannot run before this
    // synchronous test returns, so `pendingReloadIDs` still holds
    // both unioned IDs at this point.
    #expect(coordinator.pendingReloadIDs.contains(id1))
    #expect(coordinator.pendingReloadIDs.contains(id2))
    #expect(coordinator.reloadInFlight)
  }

  /// Ack / retry / fail / heard-repeat / reaction events route through
  /// `enqueueReload` and then `applyReloadedIDs`, which refreshes the
  /// canonical DTO in `messages`. The coordinator invokes
  /// `renderItemRebuilder` for each refreshed ID so the view model
  /// rebuilds the affected `MessageItem` in `renderState.items`; without
  /// that callback the rendered bubble would stay visually stale until
  /// an unrelated event forced a full timeline rebuild.
  @Test
  func `applyReloadedIDs invokes renderItemRebuilder after refreshing a DTO`() async throws {
    let radioID = UUID()
    let contactID = UUID()
    let initial = MessageDTO.testDirectMessage(
      radioID: radioID,
      contactID: contactID,
      text: "before",
      status: .dmOutgoing(.pending)
    )
    let (runtime, dataStore) = try TestRustSeed.open(
      devices: [.init(radioID: radioID)],
      contacts: [.init(id: contactID, radioID: radioID)],
      messages: [
        .init(
          id: initial.id,
          radioID: radioID,
          contactID: contactID,
          text: initial.text,
          status: .dmOutgoing(.failed)
        )
      ]
    )
    defer { runtime.shutdown() }
    let canonicalRadioID = try #require(try await dataStore.fetchDevices().first?.radioID)
    let canonicalContactID = try #require(try await dataStore.fetchContacts(radioID: canonicalRadioID).first?.id)
    let seededMessage = try #require(try await dataStore.fetchMessages(radioID: canonicalRadioID, contactID: canonicalContactID).first)
    let reloadedInitial = MessageDTO.testDirectMessage(
      id: seededMessage.id,
      radioID: canonicalRadioID,
      contactID: canonicalContactID,
      text: "before",
      status: .dmOutgoing(.pending)
    )
    let registry = ChatCoordinatorRegistry(dataStore: dataStore)

    let conversationID = ChatConversationID.dm(radioID: canonicalRadioID, contactID: canonicalContactID)
    let coordinator = registry.coordinator(for: conversationID)
    _ = coordinator.append(reloadedInitial)

    let rebuiltIDs = MainActorBox<[UUID]>(value: [])
    coordinator.renderItemRebuilder = { id in
      rebuiltIDs.value.append(id)
    }

    coordinator.enqueueReload(messageID: reloadedInitial.id)

    let deadline = ContinuousClock.now + .seconds(10)
    while coordinator.reloadInFlight, ContinuousClock.now < deadline {
      try? await Task.sleep(for: .milliseconds(10))
    }

    #expect(!coordinator.reloadInFlight)
    #expect(rebuiltIDs.value == [reloadedInitial.id])
    #expect(coordinator.messagesByID[reloadedInitial.id]?.status == .dmOutgoing(.failed))
  }

  /// Regression: once a row has flipped to `.failed`, a stale event-stream
  /// `applyStatusUpdate(.pending)` (e.g., a delayed `messageStatusResolved`
  /// landing after the queue marked the row terminal) must not flicker the
  /// bubble back to "Sending". Only an explicit user-initiated retry
  /// (`userInitiated: true`) is allowed to downgrade `.failed → .pending`.
  @Test
  func `applyStatusUpdate blocks .failed -> .pending unless userInitiated`() {
    let coordinator = ChatCoordinator.makeTestFixture()
    let message = MessageDTO.testDirectMessage(status: .dmOutgoing(.pending))
    _ = coordinator.append(message)

    coordinator.applyStatusUpdate(messageID: message.id, status: .dmOutgoing(.failed))
    #expect(coordinator.messagesByID[message.id]?.status == .dmOutgoing(.failed))

    // Non-user-initiated downgrade is blocked.
    coordinator.applyStatusUpdate(messageID: message.id, status: .dmOutgoing(.pending))
    #expect(coordinator.messagesByID[message.id]?.status == .dmOutgoing(.failed))

    // User-initiated retry bypasses the guard.
    coordinator.applyStatusUpdate(messageID: message.id, status: .dmOutgoing(.pending), userInitiated: true)
    #expect(coordinator.messagesByID[message.id]?.status == .dmOutgoing(.pending))
  }

  @Test
  func `cancelled queued performWindowOperation throws immediately without breaking mutual exclusion`() async throws {
    let coordinator = ChatCoordinator.makeTestFixture()
    let (gateStream, gate) = AsyncStream<Void>.makeStream()
    let (enteredStream, entered) = AsyncStream<Void>.makeStream()
    var order: [String] = []

    let first = Task { @MainActor in
      try await coordinator.performWindowOperation {
        order.append("first-start")
        entered.yield()
        entered.finish()
        for await _ in gateStream {}
        order.append("first-end")
      }
    }
    for await _ in enteredStream {}

    let cancelled = Task { @MainActor in
      try await coordinator.performWindowOperation {
        order.append("cancelled-ran")
      }
    }
    let third = Task { @MainActor in
      try await coordinator.performWindowOperation {
        order.append("third-ran")
      }
    }
    await Task.yield()

    cancelled.cancel()
    await #expect(throws: CancellationError.self) {
      try await cancelled.value
    }
    #expect(order == ["first-start"])

    gate.finish()
    try await first.value
    try await third.value
    #expect(order == ["first-start", "first-end", "third-ran"])
  }

  @Test
  func `phase transitions advance from uninitialized to loading to loaded and remain idempotent`() {
    let loadingFlow = ChatCoordinator.makeTestFixture()
    #expect(loadingFlow.renderState.phase == .uninitialized)

    let beforeBegin = loadingFlow.renderStateID
    loadingFlow.beginLoading()
    #expect(loadingFlow.renderState.phase == .loading)
    #expect(loadingFlow.renderStateID == beforeBegin &+ 1)

    let whileLoading = loadingFlow.renderStateID
    loadingFlow.beginLoading()
    #expect(loadingFlow.renderState.phase == .loading)
    #expect(loadingFlow.renderStateID == whileLoading)

    loadingFlow.markLoaded()
    #expect(loadingFlow.renderState.phase == .loaded)
    #expect(loadingFlow.renderStateID == whileLoading &+ 1)

    let whileLoaded = loadingFlow.renderStateID
    loadingFlow.beginLoading()
    loadingFlow.markLoaded()
    #expect(loadingFlow.renderState.phase == .loaded)
    #expect(loadingFlow.renderStateID == whileLoaded)

    let directLoaded = ChatCoordinator.makeTestFixture()
    let beforeMark = directLoaded.renderStateID
    directLoaded.markLoaded()
    #expect(directLoaded.renderState.phase == .loaded)
    #expect(directLoaded.renderStateID == beforeMark &+ 1)

    let replacedNonEmpty = ChatCoordinator.makeTestFixture()
    replacedNonEmpty.replaceAll([MessageDTO.testDirectMessage()])
    #expect(replacedNonEmpty.renderState.phase == .loaded)

    let replacedEmpty = ChatCoordinator.makeTestFixture()
    replacedEmpty.beginLoading()
    replacedEmpty.replaceAll([])
    #expect(replacedEmpty.renderState.phase == .loaded)
    #expect(replacedEmpty.messages.isEmpty)
  }

  /// Same regression scope as `applyReloadedIDs_invokesRenderItemRebuilder`,
  /// but verifies the rebuilder is not invoked for IDs that are not present
  /// in the coordinator's canonical `messages` array. Paginated-out
  /// messages must not fire a per-ID rebuild because there is no
  /// corresponding `MessageItem` to refresh.
  @Test
  func `applyReloadedIDs skips renderItemRebuilder for unknown IDs`() async throws {
    let radioID = UUID()
    let contactID = UUID()
    let pagedOut = MessageDTO.testDirectMessage(
      radioID: radioID,
      contactID: contactID,
      text: "paged out",
      status: .dmOutgoing(.sent)
    )
    let (runtime, dataStore) = try TestRustSeed.open(
      devices: [.init(radioID: radioID)],
      contacts: [.init(id: contactID, radioID: radioID)],
      messages: [
        .init(
          id: pagedOut.id,
          radioID: radioID,
          contactID: contactID,
          text: pagedOut.text,
          status: .dmOutgoing(.sent)
        )
      ]
    )
    defer { runtime.shutdown() }
    let registry = ChatCoordinatorRegistry(dataStore: dataStore)

    let conversationID = ChatConversationID.dm(radioID: radioID, contactID: contactID)
    let coordinator = registry.coordinator(for: conversationID)

    let rebuiltIDs = MainActorBox<[UUID]>(value: [])
    coordinator.renderItemRebuilder = { id in
      rebuiltIDs.value.append(id)
    }

    coordinator.enqueueReload(messageID: pagedOut.id)

    let deadline = ContinuousClock.now + .seconds(10)
    while coordinator.reloadInFlight, ContinuousClock.now < deadline {
      try? await Task.sleep(for: .milliseconds(10))
    }

    #expect(!coordinator.reloadInFlight)
    #expect(rebuiltIDs.value.isEmpty)
  }

  // MARK: - Ownership arbitration

  @Test
  func `interactive owner supersedes prime and drops stale mutations and bakes`() {
    let coordinator = ChatCoordinator.makeTestFixture()
    let primeOwner = TestOwner()
    let interactiveOwner = TestOwner()
    let seeded = MessageDTO.testDirectMessage(text: "seeded")

    #expect(coordinator.bindOwner(primeOwner, role: .prime))
    #expect(coordinator.isCurrentOwner(primeOwner))
    coordinator.replaceAll([seeded], owner: primeOwner)
    #expect(coordinator.messages.count == 1)

    var rebuilderHits: [String] = []
    let bound = coordinator.bindOwner(
      interactiveOwner,
      role: .interactive,
      renderItemRebuilder: { _ in rebuilderHits.append("interactive") }
    )
    #expect(bound)
    #expect(coordinator.isCurrentOwner(interactiveOwner))
    #expect(!coordinator.isCurrentOwner(primeOwner))
    #expect(!coordinator.bindOwner(primeOwner, role: .prime))

    let renderStateIDBefore = coordinator.renderStateID
    let messagesBefore = coordinator.messages
    let renderStateBefore = coordinator.renderState
    let extra = MessageDTO.testDirectMessage(text: "stale")

    coordinator.replaceAll([], owner: primeOwner)
    #expect(!coordinator.append(extra, owner: primeOwner))
    coordinator.prepend([extra], owner: primeOwner)
    coordinator.appendBatch([extra], owner: primeOwner)
    coordinator.update(messageID: seeded.id, owner: primeOwner) { $0.text = "clobber" }
    coordinator.remove(messageID: seeded.id, owner: primeOwner)
    coordinator.replaceMessagesPreservingByID([], owner: primeOwner)
    coordinator.beginLoading(owner: primeOwner)
    coordinator.markLoaded(owner: primeOwner)
    coordinator.updateRenderState(owner: primeOwner) { $0.with(isLoadingOlder: true) }
    coordinator.updateRenderItem(id: seeded.id, owner: primeOwner) { $0 }
    coordinator.applyStatusUpdate(messageID: seeded.id, status: .dmOutgoing(.failed), owner: primeOwner)
    coordinator.scheduleBake(
      owner: primeOwner,
      work: { @concurrent in [MessageItem]() },
      apply: { _ in .empty }
    )
    coordinator.enqueueReload(messageID: seeded.id, owner: primeOwner)

    #expect(coordinator.renderStateID == renderStateIDBefore)
    #expect(coordinator.messages == messagesBefore)
    #expect(coordinator.renderState == renderStateBefore)
    #expect(coordinator.buildItemsTask == nil)
    #expect(!coordinator.reloadInFlight)

    coordinator.renderItemRebuilder?(seeded.id)
    #expect(rebuilderHits == ["interactive"])
  }

  @Test
  func `releaseOwner vacates slot for prime without letting a superseded owner evict successor`() {
    let coordinator = ChatCoordinator.makeTestFixture()
    let ownerA = TestOwner()
    let ownerB = TestOwner()
    let primeOwner = TestOwner()

    #expect(coordinator.bindOwner(ownerA, role: .interactive))
    #expect(coordinator.bindOwner(ownerB, role: .interactive))

    // Stale owner release must not evict ownerB.
    coordinator.releaseOwner(ownerA)
    #expect(coordinator.isCurrentOwner(ownerB))
    #expect(!coordinator.bindOwner(primeOwner, role: .prime))

    // Active owner release vacates slot for prime.
    coordinator.releaseOwner(ownerB)
    #expect(!coordinator.isCurrentOwner(ownerB))
    #expect(coordinator.bindOwner(primeOwner, role: .prime))
    #expect(coordinator.isCurrentOwner(primeOwner))

    // Deallocated interactive owner also vacates the slot.
    do {
      let transientOwner = TestOwner()
      #expect(coordinator.bindOwner(transientOwner, role: .interactive))
    }
    let secondPrime = TestOwner()
    #expect(coordinator.bindOwner(secondPrime, role: .prime))
    #expect(coordinator.isCurrentOwner(secondPrime))
  }

  // MARK: - Batch reload

  @Test
  func `applyReloadedIDs batch refreshes multiple messages in timeline order and skips unknown IDs`() async throws {
    let radioID = UUID()
    let contactID = UUID()
    let first = MessageDTO.testDirectMessage(
      radioID: radioID,
      contactID: contactID,
      text: "first",
      timestamp: 1000,
      status: .dmOutgoing(.pending)
    )
    let second = MessageDTO.testDirectMessage(
      radioID: radioID,
      contactID: contactID,
      text: "second",
      timestamp: 2000,
      status: .dmOutgoing(.sent)
    )
    let third = MessageDTO.testDirectMessage(
      radioID: radioID,
      contactID: contactID,
      text: "third",
      timestamp: 3000,
      status: .dmOutgoing(.sent)
    )
    let pagedOutID = UUID()

    let (runtime, dataStore) = try TestRustSeed.open(
      devices: [.init(radioID: radioID)],
      contacts: [.init(id: contactID, radioID: radioID)],
      messages: [
        .init(
          id: first.id,
          radioID: radioID,
          contactID: contactID,
          text: first.text,
          timestamp: first.timestamp,
          status: .dmOutgoing(.delivered)
        ),
        .init(
          id: second.id,
          radioID: radioID,
          contactID: contactID,
          text: second.text,
          timestamp: second.timestamp,
          status: .dmOutgoing(.sent),
          heardRepeats: 3,
          reactionSummary: "👍:2"
        ),
        .init(
          id: third.id,
          radioID: radioID,
          contactID: contactID,
          text: third.text,
          timestamp: third.timestamp,
          status: .dmOutgoing(.failed)
        ),
      ]
    )
    defer { runtime.shutdown() }

    let canonicalRadioID = try #require(try await dataStore.fetchDevices().first?.radioID)
    let canonicalContactID = try #require(try await dataStore.fetchContacts(radioID: canonicalRadioID).first?.id)
    let seeded = try await dataStore.fetchMessages(radioID: canonicalRadioID, contactID: canonicalContactID)
    let seededFirst = try #require(seeded.first { $0.text == "first" })
    let seededSecond = try #require(seeded.first { $0.text == "second" })
    let seededThird = try #require(seeded.first { $0.text == "third" })
    let reloadedFirst = MessageDTO.testDirectMessage(id: seededFirst.id, radioID: canonicalRadioID, contactID: canonicalContactID, text: "first", timestamp: 1000, status: .dmOutgoing(.pending))
    let reloadedSecond = MessageDTO.testDirectMessage(id: seededSecond.id, radioID: canonicalRadioID, contactID: canonicalContactID, text: "second", timestamp: 2000, status: .dmOutgoing(.sent))
    let reloadedThird = MessageDTO.testDirectMessage(id: seededThird.id, radioID: canonicalRadioID, contactID: canonicalContactID, text: "third", timestamp: 3000, status: .dmOutgoing(.sent))
    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let coordinator = registry.coordinator(for: .dm(radioID: canonicalRadioID, contactID: canonicalContactID))
    coordinator.replaceAll([reloadedFirst, reloadedSecond, reloadedThird])

    let rebuiltIDs = MainActorBox<[UUID]>(value: [])
    coordinator.renderItemRebuilder = { id in
      rebuiltIDs.value.append(id)
    }

    let renderIDBefore = coordinator.renderStateID
    coordinator.enqueueReload(updatedMessageIDs: [reloadedThird.id, pagedOutID, reloadedFirst.id, reloadedSecond.id])
    await coordinator.coalescedReloadTask?.value

    #expect(!coordinator.reloadInFlight)
    #expect(coordinator.messages.map(\.id) == [reloadedFirst.id, reloadedSecond.id, reloadedThird.id])
    #expect(coordinator.messagesByID[reloadedFirst.id]?.status == .dmOutgoing(.delivered))
    #expect(coordinator.messagesByID[reloadedSecond.id]?.heardRepeats == 3)
    #expect(coordinator.messagesByID[reloadedSecond.id]?.reactionSummary == "👍:2")
    #expect(coordinator.messagesByID[reloadedThird.id]?.status == .dmOutgoing(.failed))
    #expect(rebuiltIDs.value == [reloadedFirst.id, reloadedSecond.id, reloadedThird.id])
    #expect(coordinator.renderStateID == renderIDBefore &+ 1)
  }

  @Test
  func `active outgoing reaction tracking filters by conversation and reconciles status and delete events`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let alicePK = Data(repeating: 0x21, count: 32)
    let bobPK = Data(repeating: 0x22, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let contactID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: alicePK)
    let otherContactID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: bobPK)
    let targetMessage = MessageDTO.testDirectMessage(
      radioID: radioID,
      contactID: contactID,
      text: "Target message",
      timestamp: 1000,
      status: .dmOutgoing(.delivered)
    )
    let otherMessage = MessageDTO.testDirectMessage(
      radioID: radioID,
      contactID: otherContactID,
      text: "Other conversation",
      timestamp: 1001,
      status: .dmOutgoing(.delivered)
    )

    let (runtime, dataStore) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      contacts: [
        .init(id: UUID(), radioID: rawRadioID, publicKey: alicePK, name: "Alice"),
        .init(id: UUID(), radioID: rawRadioID, publicKey: bobPK, name: "Bob")
      ],
      messages: [
        .init(
          id: targetMessage.id,
          radioID: rawRadioID,
          contactID: contactID,
          text: targetMessage.text,
          timestamp: targetMessage.timestamp,
          status: .dmOutgoing(.delivered)
        ),
        .init(
          id: otherMessage.id,
          radioID: rawRadioID,
          contactID: otherContactID,
          text: otherMessage.text,
          timestamp: otherMessage.timestamp,
          status: .dmOutgoing(.delivered)
        )
      ]
    )
    defer { runtime.shutdown() }

    let seededTarget = try #require(try await dataStore.fetchMessages(radioID: radioID, contactID: contactID).first)
    let seededOther = try #require(try await dataStore.fetchMessages(radioID: radioID, contactID: otherContactID).first)

    let myReaction = ReactionDTO(
      messageID: seededTarget.id,
      emoji: "🔥",
      senderName: "Me",
      messageHash: "deadbeef",
      rawText: "🔥\ndeadbeef",
      receivedAt: Date(timeIntervalSince1970: 1_700_000_110),
      contactID: contactID,
      radioID: radioID,
      status: .outgoingFailed
    )
    let otherReaction = ReactionDTO(
      messageID: seededOther.id,
      emoji: "👍",
      senderName: "Me",
      messageHash: "cafebabe",
      rawText: "👍\ncafebabe",
      receivedAt: Date(timeIntervalSince1970: 1_700_000_111),
      contactID: otherContactID,
      radioID: radioID,
      status: .outgoingFailed
    )
    try await dataStore.saveReaction(myReaction)
    try await dataStore.saveReaction(otherReaction)

    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let coordinator = registry.coordinator(for: .dm(radioID: radioID, contactID: contactID))
    let owner = TestOwner()
    let rebuiltIDs = MainActorBox<[UUID]>(value: [])
    coordinator.bindOwner(
      owner,
      role: .interactive,
      renderItemRebuilder: { id in rebuiltIDs.value.append(id) }
    )
    coordinator.replaceAll([seededTarget], owner: owner)

    await coordinator.refreshActiveOutgoingReactions()
    let savedMyReaction = try #require(try await dataStore.fetchReactions(for: seededTarget.id).first)
    #expect(coordinator.activeOutgoingReactions.map(\.id) == [savedMyReaction.id])
    #expect(coordinator.failedOutgoingReactions.map(\.id) == [savedMyReaction.id])
    #expect(coordinator.activeOutgoingReactions(forMessageID: seededTarget.id).map(\.id) == [savedMyReaction.id])

    coordinator.applyReactionStatusResolved(
      reactionID: savedMyReaction.id,
      messageID: seededTarget.id,
      status: .outgoingPending,
      summary: [],
      contactID: contactID,
      channelID: nil,
      owner: owner
    )
    #expect(coordinator.activeOutgoingReactions.map(\.id) == [savedMyReaction.id])
    #expect(coordinator.failedOutgoingReactions.isEmpty)

    let sentSummary = [ReactionSummaryItem(emoji: "🔥", count: 1)]
    coordinator.applyReactionStatusResolved(
      reactionID: savedMyReaction.id,
      messageID: seededTarget.id,
      status: .outgoingSent,
      summary: sentSummary,
      contactID: contactID,
      channelID: nil,
      owner: owner
    )
    #expect(coordinator.activeOutgoingReactions.isEmpty)
    #expect(coordinator.messagesByID[seededTarget.id]?.reactionSummaryItems == sentSummary)
    #expect(coordinator.messagesByID[seededTarget.id]?.reactionSummary == "🔥:1")

    coordinator.applyReactionDeleted(
      reactionID: savedMyReaction.id,
      messageID: seededTarget.id,
      summary: [],
      contactID: contactID,
      channelID: nil,
      owner: owner
    )
    #expect(coordinator.messagesByID[seededTarget.id]?.reactionSummaryItems.isEmpty == true)
    #expect(coordinator.messagesByID[seededTarget.id]?.reactionSummary == nil)
    #expect(rebuiltIDs.value.count == 3)
  }

  @Test
  func `bakeStateStorage accepts typed ChatBakeStateBox`() {
    let coordinator = ChatCoordinator.makeTestFixture()
    let box = TestBakeStateBox()
    coordinator.bakeStateStorage = box
    #expect(coordinator.bakeStateStorage === box)
  }

  @Test
  func `MessageFooter splits DM, channel, and incoming delivery states`() {
    let env = EnvInputs.default
    let dmFailed = MessageDTO.testDirectMessage(
      status: .dmOutgoing(.failed),
      heardRepeats: 2
    )
    let channelFailed = MessageDTO.testChannelMessage(
      status: .channelOutgoing(.failed),
      heardRepeats: 2
    )
    let incoming = MessageDTO.testDirectMessage(
      direction: .incoming,
      status: .received,
      heardRepeats: 2
    )

    let inputsFor: (MessageDTO) -> MessageBuildInputs = { msg in
      MessageBuildInputs(
        messageID: msg.id,
        previewState: .idle,
        loadedPreview: nil,
        cachedURL: nil,
        isInlineImageURL: false,
        hasInlineImageRef: false,
        hasPreviewImageRef: false,
        hasPreviewIconRef: false,
        imageIsGIF: false,
        formattedText: nil,
        baseColor: msg.isOutgoing ? .outgoing : .incoming,
        formattedPath: nil,
        senderResolution: NodeNameResolution(displayName: "", matchKind: .unresolved),
        showTimestamp: false,
        showDirectionGap: false,
        showSenderName: false,
        showNewMessagesDivider: false
      )
    }

    let dmItem = MessageFragmentBuilder.makeItem(for: dmFailed, inputs: inputsFor(dmFailed), envInputs: env)
    let channelItem = MessageFragmentBuilder.makeItem(for: channelFailed, inputs: inputsFor(channelFailed), envInputs: env)
    let incomingItem = MessageFragmentBuilder.makeItem(for: incoming, inputs: inputsFor(incoming), envInputs: env)

    #expect(dmItem.footer.status == .dmOutgoing(.failed))
    #expect(dmItem.footer.showsNoReceipt)
    #expect(channelItem.footer.status == .channelOutgoing(.failed))
    #expect(!channelItem.footer.showsNoReceipt)
    #expect(incomingItem.footer.status == .received)
    #expect(!incomingItem.footer.showsNoReceipt)
    #expect(!incomingItem.footer.showStatusRow)
  }

  @Test
  func `initialPageSize caps cold open at 200 when unread count exceeds 200`() {
    #expect(ChatCoordinator.maxInitialPageSize == 200)
    #expect(ChatCoordinator.initialPageSize(unreadCount: 201) == 200)
    #expect(ChatCoordinator.initialPageSize(unreadCount: 1500) == 200)
  }
}

@MainActor
private final class TestBakeStateBox: ChatBakeStateBox {}

@MainActor
private final class TestOwner {}

/// Test-only main-actor mutable box for closure-side recording.
@MainActor
private final class MainActorBox<Value> {
  var value: Value
  init(value: Value) {
    self.value = value
  }
}
