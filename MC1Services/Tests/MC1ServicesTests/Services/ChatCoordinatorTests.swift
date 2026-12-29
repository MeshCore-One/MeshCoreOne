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
      status: .sending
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
          status: .failed
        )
      ]
    )
    defer { runtime.shutdown() }
    let registry = ChatCoordinatorRegistry(dataStore: dataStore)

    let conversationID = ChatConversationID.dm(radioID: radioID, contactID: contactID)
    let coordinator = registry.coordinator(for: conversationID)
    _ = coordinator.append(initial)

    let rebuiltIDs = MainActorBox<[UUID]>(value: [])
    coordinator.renderItemRebuilder = { id in
      rebuiltIDs.value.append(id)
    }

    coordinator.enqueueReload(messageID: initial.id)

    let deadline = ContinuousClock.now + .seconds(10)
    while coordinator.reloadInFlight, ContinuousClock.now < deadline {
      try? await Task.sleep(for: .milliseconds(10))
    }

    #expect(!coordinator.reloadInFlight)
    #expect(rebuiltIDs.value == [initial.id])
    #expect(coordinator.messagesByID[initial.id]?.status == .failed)
  }

  /// Regression: once a row has flipped to `.failed`, a stale event-stream
  /// `applyStatusUpdate(.pending)` (e.g., a delayed `messageStatusResolved`
  /// landing after the queue marked the row terminal) must not flicker the
  /// bubble back to "Sending". Only an explicit user-initiated retry
  /// (`userInitiated: true`) is allowed to downgrade `.failed → .pending`.
  @Test
  func `applyStatusUpdate blocks .failed -> .pending unless userInitiated`() {
    let coordinator = ChatCoordinator.makeTestFixture()
    let message = MessageDTO.testDirectMessage(status: .pending)
    _ = coordinator.append(message)

    coordinator.applyStatusUpdate(messageID: message.id, status: .failed)
    #expect(coordinator.messagesByID[message.id]?.status == .failed)

    // Non-user-initiated downgrade is blocked.
    coordinator.applyStatusUpdate(messageID: message.id, status: .pending)
    #expect(coordinator.messagesByID[message.id]?.status == .failed)

    // User-initiated retry bypasses the guard.
    coordinator.applyStatusUpdate(messageID: message.id, status: .pending, userInitiated: true)
    #expect(coordinator.messagesByID[message.id]?.status == .pending)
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
      status: .sent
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
          status: .sent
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
    coordinator.applyStatusUpdate(messageID: seeded.id, status: .failed, owner: primeOwner)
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
      status: .sending
    )
    let second = MessageDTO.testDirectMessage(
      radioID: radioID,
      contactID: contactID,
      text: "second",
      timestamp: 2000,
      status: .sent
    )
    let third = MessageDTO.testDirectMessage(
      radioID: radioID,
      contactID: contactID,
      text: "third",
      timestamp: 3000,
      status: .sent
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
          status: .delivered
        ),
        .init(
          id: second.id,
          radioID: radioID,
          contactID: contactID,
          text: second.text,
          timestamp: second.timestamp,
          status: .sent,
          heardRepeats: 3,
          reactionSummary: "👍:2"
        ),
        .init(
          id: third.id,
          radioID: radioID,
          contactID: contactID,
          text: third.text,
          timestamp: third.timestamp,
          status: .failed
        ),
      ]
    )
    defer { runtime.shutdown() }

    let registry = ChatCoordinatorRegistry(dataStore: dataStore)
    let coordinator = registry.coordinator(for: .dm(radioID: radioID, contactID: contactID))
    coordinator.replaceAll([first, second, third])

    let rebuiltIDs = MainActorBox<[UUID]>(value: [])
    coordinator.renderItemRebuilder = { id in
      rebuiltIDs.value.append(id)
    }

    let renderIDBefore = coordinator.renderStateID
    coordinator.enqueueReload(updatedMessageIDs: [third.id, pagedOutID, first.id, second.id])
    await coordinator.coalescedReloadTask?.value

    #expect(!coordinator.reloadInFlight)
    #expect(coordinator.messages.map(\.id) == [first.id, second.id, third.id])
    #expect(coordinator.messagesByID[first.id]?.status == .delivered)
    #expect(coordinator.messagesByID[second.id]?.heardRepeats == 3)
    #expect(coordinator.messagesByID[second.id]?.reactionSummary == "👍:2")
    #expect(coordinator.messagesByID[third.id]?.status == .failed)
    #expect(rebuiltIDs.value == [first.id, second.id, third.id])
    #expect(coordinator.renderStateID == renderIDBefore &+ 1)
  }

  @Test
  func `active outgoing reaction tracking filters by conversation and reconciles status and delete events`() async throws {
    let radioID = UUID()
    let contactID = UUID()
    let otherContactID = UUID()
    let targetMessage = MessageDTO.testDirectMessage(
      radioID: radioID,
      contactID: contactID,
      text: "Target message",
      timestamp: 1000,
      status: .delivered
    )
    let otherMessage = MessageDTO.testDirectMessage(
      radioID: radioID,
      contactID: otherContactID,
      text: "Other conversation",
      timestamp: 1001,
      status: .delivered
    )

    let (runtime, dataStore) = try TestRustSeed.open(
      devices: [.init(radioID: radioID)],
      contacts: [
        .init(id: contactID, radioID: radioID, publicKey: Data(repeating: 0x21, count: 32), name: "Alice"),
        .init(id: otherContactID, radioID: radioID, publicKey: Data(repeating: 0x22, count: 32), name: "Bob")
      ],
      messages: [
        .init(
          id: targetMessage.id,
          radioID: radioID,
          contactID: contactID,
          text: targetMessage.text,
          timestamp: targetMessage.timestamp,
          status: .delivered
        ),
        .init(
          id: otherMessage.id,
          radioID: radioID,
          contactID: otherContactID,
          text: otherMessage.text,
          timestamp: otherMessage.timestamp,
          status: .delivered
        )
      ]
    )
    defer { runtime.shutdown() }

    let myReaction = ReactionDTO(
      messageID: targetMessage.id,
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
      messageID: otherMessage.id,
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
    coordinator.replaceAll([targetMessage], owner: owner)

    await coordinator.refreshActiveOutgoingReactions()
    #expect(coordinator.activeOutgoingReactions.map(\.id) == [myReaction.id])
    #expect(coordinator.failedOutgoingReactions.map(\.id) == [myReaction.id])
    #expect(coordinator.activeOutgoingReactions(forMessageID: targetMessage.id).map(\.id) == [myReaction.id])

    coordinator.applyReactionStatusResolved(
      reactionID: myReaction.id,
      messageID: targetMessage.id,
      status: .outgoingPending,
      summary: [],
      contactID: contactID,
      channelID: nil,
      owner: owner
    )
    #expect(coordinator.activeOutgoingReactions.map(\.id) == [myReaction.id])
    #expect(coordinator.failedOutgoingReactions.isEmpty)

    let sentSummary = [ReactionSummaryItem(emoji: "🔥", count: 1)]
    coordinator.applyReactionStatusResolved(
      reactionID: myReaction.id,
      messageID: targetMessage.id,
      status: .outgoingSent,
      summary: sentSummary,
      contactID: contactID,
      channelID: nil,
      owner: owner
    )
    #expect(coordinator.activeOutgoingReactions.isEmpty)
    #expect(coordinator.messagesByID[targetMessage.id]?.reactionSummaryItems == sentSummary)
    #expect(coordinator.messagesByID[targetMessage.id]?.reactionSummary == "🔥:1")

    coordinator.applyReactionDeleted(
      reactionID: myReaction.id,
      messageID: targetMessage.id,
      summary: [],
      contactID: contactID,
      channelID: nil,
      owner: owner
    )
    #expect(coordinator.messagesByID[targetMessage.id]?.reactionSummaryItems.isEmpty == true)
    #expect(coordinator.messagesByID[targetMessage.id]?.reactionSummary == nil)
    #expect(rebuiltIDs.value.count == 3)
  }
}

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
