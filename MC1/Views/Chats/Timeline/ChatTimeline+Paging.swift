import Foundation
import MC1Services

extension ChatTimeline {
  private enum PageDirection {
    case older
    case newer
  }

  private enum WindowStrategy: Sendable {
    case live(anchorSortDate: Date?)
    case centered(messageID: UUID)

    var isCentered: Bool {
      if case .centered = self { return true }
      return false
    }
  }

  private struct ConversationReadState {
    let unreadCount: Int
    let lastReadWatermark: Int64?
    let lastReadSortDate: Date?
    let lastReadMessageID: UUID?
    let hasUnreadReminder: Bool
  }

  private struct PopulateResult {
    let outcome: Outcome
    let hasMoreNewer: Bool
  }

  // MARK: - Populate

  /// Populates and bakes the first page, refreshes the loaded window, or loads a centered search window.
  /// Returns `.unavailable` when unbound, not owner, or no data store is available.
  func open(
    _ conversation: ChatConversationType,
    populateMode: ChatPopulateMode,
    includingSortDate: Date? = nil,
    pruneOffWindowCaches: Bool = false
  ) async -> Outcome {
    guard !Task.isCancelled else { return .cancelled }
    self.conversation = conversation
    let boundCoordinator = coordinator
    let wasOwner = isOwner
    var outcome = Outcome.unavailable
    defer {
      if self.coordinator === boundCoordinator, isOwner == wasOwner {
        completePopulate(outcome)
      }
    }
    guard let coordinator = boundCoordinator, wasOwner else { return outcome }
    if pendingDividerReset {
      bake.newMessagesDividerMessageID = nil
      bake.dividerComputed = false
      pendingDividerReset = false
    }
    let isCentered = if case .centered = populateMode { true } else { false }
    // A zero-unread interactive open already presents at the bottom.
    // Freeze its divider before Populate can see a newer unread count.
    if role == .interactive, !openAnchorState.hasUnread, !isCentered {
      bake.dividerComputed = true
    }
    do {
      outcome = try await coordinator.performWindowOperation {
        try Task.checkCancellation()
        guard self.coordinator === coordinator, coordinator.isCurrentOwner(self) else {
          throw CancellationError()
        }
        let wasDetached = coordinator.renderState.hasNewerMessages
        let preserveDetachedUntilBaked = wasDetached
        let shouldBufferTailArrivals = wasDetached || isCentered
        if shouldBufferTailArrivals {
          isBufferingTailArrivals = true
          pendingTailArrivals.removeAll()
        }
        defer {
          isBufferingTailArrivals = false
          pendingTailArrivals.removeAll()
        }

        let strategy: WindowStrategy
        switch populateMode {
        case let .centered(messageID):
          strategy = .centered(messageID: messageID)
        case .replace, .refreshWindow:
          // Read the oldest date inside the lane so Populate preserves history
          // fetched by an earlier page operation; ignore detached historical slices.
          let refreshWindow = populateMode == .refreshWindow
            && !wasDetached
            && coordinator.conversationID == conversation.coordinatorID
            && coordinator.renderState.phase == .loaded
          let existingOldest: Date? = refreshWindow ? coordinator.messages.map(\.sortDate).min() : nil
          let anchorSortDate: Date? = [existingOldest, includingSortDate].compactMap(\.self).min()
          strategy = .live(anchorSortDate: anchorSortDate)
        }

        let result = await populate(
          conversation,
          coordinator: coordinator,
          strategy: strategy,
          preserveDetachedUntilBaked: preserveDetachedUntilBaked,
          pruneOffWindowCaches: pruneOffWindowCaches || wasDetached
        )

        if case .loaded = result.outcome {
          if isCentered || pruneOffWindowCaches || wasDetached {
            onWindowReplaced?(Set(coordinator.messages.map(\.id)))
          }
          if preserveDetachedUntilBaked, !result.hasMoreNewer {
            _ = await reattachLiveTailWhenBaked(coordinator: coordinator)
            guard !Task.isCancelled, self.coordinator === coordinator, coordinator.isCurrentOwner(self) else {
              return .cancelled
            }
          }
        }
        return result.outcome
      }
    } catch is CancellationError {
      outcome = .cancelled
    } catch {
      outcome = .failed(error)
    }
    return outcome
  }

  /// Fetch → divider → filter → write → single `@concurrent` Bake sequence
  /// shared by live opens and Prime.
  private func populate(
    _ conversation: ChatConversationType,
    coordinator: ChatCoordinator,
    strategy: WindowStrategy,
    preserveDetachedUntilBaked: Bool,
    pruneOffWindowCaches: Bool
  ) async -> PopulateResult {
    coordinator.beginLoading(owner: self)

    guard let dataStore = dataStoreProvider() else {
      coordinator.markLoaded(owner: self)
      return PopulateResult(outcome: .unavailable, hasMoreNewer: false)
    }

    // Clear a stuck prepend/append spinner from a page fetch that raced a disconnect.
    coordinator.updateRenderState(owner: self) { $0.with(isLoadingOlder: false, isLoadingNewer: false) }

    do {
      let rawMessages: [MessageDTO]
      let hasMoreOlder: Bool
      let hasMoreNewer: Bool
      var oldestCursor: MessagePageCursor?
      var newestCursor: MessagePageCursor?
      let readState: ConversationReadState

      switch strategy {
      case let .centered(centeredMessageID):
        let centered: CenteredMessageWindow? = switch conversation {
        case let .dm(contact):
          try await dataStore.fetchCenteredMessageWindow(
            messageID: centeredMessageID,
            radioID: contact.radioID,
            contactID: contact.id,
            olderCount: ChatCoordinator.centeredWindowHalfSize,
            newerCount: ChatCoordinator.centeredWindowHalfSize
          )
        case let .channel(channel):
          try await dataStore.fetchCenteredMessageWindow(
            messageID: centeredMessageID,
            radioID: channel.radioID,
            channelID: channel.id,
            olderCount: ChatCoordinator.centeredWindowHalfSize,
            newerCount: ChatCoordinator.centeredWindowHalfSize
          )
        }
        guard let centered else {
          coordinator.markLoaded(owner: self)
          return PopulateResult(outcome: .messageNotFound, hasMoreNewer: false)
        }
        rawMessages = centered.messages
        hasMoreOlder = centered.hasMoreOlder
        hasMoreNewer = centered.hasMoreNewer
        oldestCursor = centered.oldestCursor
        newestCursor = centered.newestCursor
        readState = ConversationReadState(
          unreadCount: 0,
          lastReadWatermark: nil,
          lastReadSortDate: nil,
          lastReadMessageID: nil,
          hasUnreadReminder: false
        )

      case let .live(anchorSortDate):
        readState = await currentReadState(for: conversation, dataStore: dataStore)
        let floorLimit = ChatCoordinator.initialPageSize(unreadCount: readState.unreadCount)
        let window: (messages: [MessageDTO], hasMore: Bool) = switch conversation {
        case let .dm(contact):
          try await dataStore.fetchMessageWindow(
            radioID: contact.radioID,
            contactID: contact.id,
            anchorSortDate: anchorSortDate,
            floorLimit: floorLimit
          )
        case let .channel(channel):
          try await dataStore.fetchMessageWindow(
            radioID: channel.radioID,
            channelID: channel.id,
            anchorSortDate: anchorSortDate,
            floorLimit: floorLimit
          )
        }
        rawMessages = window.messages
        hasMoreOlder = window.hasMore
        hasMoreNewer = false
        let boundaries = MessagePageCursor.boundaries(in: rawMessages)
        oldestCursor = boundaries.oldest
        newestCursor = boundaries.newest
      }

      try Task.checkCancellation()
      guard self.coordinator === coordinator, coordinator.isCurrentOwner(self) else {
        throw CancellationError()
      }

      var unfilteredCount = rawMessages.count
      var fetchedMessages = rawMessages

      if strategy.isCentered {
        bake.newMessagesDividerMessageID = nil
        bake.dividerComputed = true
      } else {
        bake.computeDividerPosition(
          from: fetchedMessages,
          lastReadWatermark: readState.lastReadWatermark,
          lastReadSortDate: readState.lastReadSortDate,
          lastReadMessageID: readState.lastReadMessageID,
          hasUnreadReminder: readState.hasUnreadReminder,
          unreadCount: readState.unreadCount
        )
      }

      if !hasMoreNewer, !pendingTailArrivals.isEmpty {
        let buffered = pendingTailArrivals
        pendingTailArrivals.removeAll()
        let merged = Self.mergeBufferedTailArrivals(
          into: fetchedMessages,
          buffered: buffered,
          oldestCursor: oldestCursor,
          newestCursor: newestCursor
        )
        oldestCursor = merged.oldestCursor
        newestCursor = merged.newestCursor
        unfilteredCount += merged.added.count
        if !merged.added.isEmpty {
          fetchedMessages = MessageDTO.reorderSameSenderClusters(merged.merged)
        }
      }

      if pruneOffWindowCaches || strategy.isCentered {
        bake.pruneToLiveIDs(Set(fetchedMessages.map(\.id)))
      }

      let reportedHasNewer = (preserveDetachedUntilBaked && !hasMoreNewer) ? true : hasMoreNewer
      coordinator.updateRenderState(owner: self) {
        $0.with(
          hasMoreMessages: hasMoreOlder,
          isLoadingOlder: false,
          hasNewerMessages: reportedHasNewer,
          isLoadingNewer: false,
          oldestCursor: .some(oldestCursor),
          newestCursor: .some(newestCursor),
          totalFetchedCount: unfilteredCount
        )
      }
      coordinator.replaceAll(fetchedMessages, owner: self)

      rebakeAll()
      async let activeReactions: Void = coordinator.refreshActiveOutgoingReactions()
      await coordinator.buildItemsTask?.value
      await activeReactions
      guard !Task.isCancelled, self.coordinator === coordinator, coordinator.isCurrentOwner(self) else {
        throw CancellationError()
      }

      coordinator.markLoaded(owner: self)
      return PopulateResult(outcome: .loaded, hasMoreNewer: hasMoreNewer)
    } catch is CancellationError {
      coordinator.markLoaded(owner: self)
      return PopulateResult(outcome: .cancelled, hasMoreNewer: false)
    } catch {
      coordinator.markLoaded(owner: self)
      return PopulateResult(outcome: .failed(error), hasMoreNewer: false)
    }
  }

  /// Reads the store's current watermark and unread flags because the
  /// navigation-time DTO can lag behind arrivals during a push transition.
  private func currentReadState(
    for conversation: ChatConversationType,
    dataStore: DataStore
  ) async -> ConversationReadState {
    switch conversation {
    case let .dm(contact):
      if let fresh = await (try? dataStore.fetchContact(id: contact.id)) ?? nil {
        return ConversationReadState(
          unreadCount: fresh.unreadCount,
          lastReadWatermark: fresh.lastReadWatermark,
          lastReadSortDate: fresh.lastReadSortDate,
          lastReadMessageID: fresh.lastReadMessageID,
          hasUnreadReminder: fresh.hasUnreadReminder
        )
      }
      return ConversationReadState(
        unreadCount: contact.unreadCount,
        lastReadWatermark: contact.lastReadWatermark,
        lastReadSortDate: contact.lastReadSortDate,
        lastReadMessageID: contact.lastReadMessageID,
        hasUnreadReminder: contact.hasUnreadReminder
      )
    case let .channel(channel):
      if let fresh = await (try? dataStore.fetchChannel(id: channel.id)) ?? nil {
        return ConversationReadState(
          unreadCount: fresh.unreadCount,
          lastReadWatermark: fresh.lastReadWatermark,
          lastReadSortDate: fresh.lastReadSortDate,
          lastReadMessageID: fresh.lastReadMessageID,
          hasUnreadReminder: fresh.hasUnreadReminder
        )
      }
      return ConversationReadState(
        unreadCount: channel.unreadCount,
        lastReadWatermark: channel.lastReadWatermark,
        lastReadSortDate: channel.lastReadSortDate,
        lastReadMessageID: channel.lastReadMessageID,
        hasUnreadReminder: channel.hasUnreadReminder
      )
    }
  }

  // MARK: - Paging

  /// Loads the next older page for the open conversation, prepends it, and
  /// rebakes. Returns the newly loaded messages (reaction-filtered and
  /// deduplicated) for caller-side bookkeeping; empty when skipped.
  @discardableResult
  func loadOlder() async throws -> [MessageDTO] {
    try await loadPage(direction: .older)
  }

  /// Loads the next newer page for a detached conversation window, appends it, and rebakes.
  /// Re-attaches to the live tail (reconciling mid-fetch arrivals) when the newest message is reached.
  @discardableResult
  func loadNewer() async throws -> [MessageDTO] {
    try await loadPage(direction: .newer)
  }

  private func loadPage(direction: PageDirection) async throws -> [MessageDTO] {
    guard let coordinator, coordinator.isCurrentOwner(self),
          let conversation, let dataStore = dataStoreProvider() else { return [] }
    do {
      return try await coordinator.performWindowOperation {
        try Task.checkCancellation()
        guard self.coordinator === coordinator, coordinator.isCurrentOwner(self) else { return [] }
        guard canStartPageLoad(direction: direction, coordinator: coordinator) else { return [] }

        if direction == .newer {
          isBufferingTailArrivals = true
        }
        defer {
          if direction == .newer {
            isBufferingTailArrivals = false
            if !coordinator.renderState.hasNewerMessages {
              pendingTailArrivals.removeAll()
            }
          }
        }

        setPageLoading(true, direction: direction, coordinator: coordinator)

        do {
          guard let cursor = directionalCursor(direction: direction, coordinator: coordinator) else {
            retireMissingCursor(direction: direction, coordinator: coordinator)
            return []
          }

          let page = try await fetchDirectionalPage(
            direction: direction,
            cursor: cursor,
            conversation: conversation,
            dataStore: dataStore
          )

          try Task.checkCancellation()
          guard self.coordinator === coordinator, coordinator.isCurrentOwner(self) else {
            throw CancellationError()
          }

          let unfilteredCount = page.messages.count
          let existingIDs = Set(coordinator.messages.map(\.id))
          let pageMessages = page.messages
            .filter { !existingIDs.contains($0.id) }

          var returnedMessages = pageMessages
          var totalIncrement = unfilteredCount
          var nextOldest = coordinator.renderState.oldestCursor
          var nextNewest = coordinator.renderState.newestCursor

          switch direction {
          case .older:
            if let boundary = page.boundaryCursor { nextOldest = boundary }
            coordinator.prepend(pageMessages, owner: self)
          case .newer:
            if let boundary = page.boundaryCursor { nextNewest = boundary }
            coordinator.appendBatch(pageMessages, owner: self)

            if !page.hasMore {
              let drained = drainNewerPageArrivals(
                coordinator: coordinator,
                oldestCursor: &nextOldest,
                newestCursor: &nextNewest,
                totalIncrement: &totalIncrement
              )
              returnedMessages.append(contentsOf: drained)
            }
          }

          let reordered = MessageDTO.reorderSameSenderClusters(coordinator.messages)
          coordinator.replaceMessagesPreservingByID(reordered, owner: self)

          // Retire the spinner and advance cursors before rebake so build sees the settled generation.
          commitPageRenderState(
            direction: direction,
            hasMoreOlder: page.hasMore,
            oldestCursor: nextOldest,
            newestCursor: nextNewest,
            totalIncrement: totalIncrement,
            coordinator: coordinator
          )

          rebakeAll()
          await coordinator.buildItemsTask?.value

          if direction == .newer, !page.hasMore {
            let residual = await reattachLiveTailWhenBaked(coordinator: coordinator)
            returnedMessages.append(contentsOf: residual)
          }
          return returnedMessages
        } catch is CancellationError {
          setPageLoading(false, direction: direction, coordinator: coordinator)
          return []
        } catch {
          setPageLoading(false, direction: direction, coordinator: coordinator)
          throw error
        }
      }
    } catch is CancellationError {
      return []
    } catch {
      throw error
    }
  }

  private func canStartPageLoad(direction: PageDirection, coordinator: ChatCoordinator) -> Bool {
    switch direction {
    case .older: !coordinator.renderState.isLoadingOlder && coordinator.renderState.hasMoreMessages
    case .newer: !coordinator.renderState.isLoadingNewer && coordinator.renderState.hasNewerMessages
    }
  }

  private func setPageLoading(_ isLoading: Bool, direction: PageDirection, coordinator: ChatCoordinator) {
    coordinator.updateRenderState(owner: self) { current in
      switch direction {
      case .older: current.with(isLoadingOlder: isLoading)
      case .newer: current.with(isLoadingNewer: isLoading)
      }
    }
  }

  private func directionalCursor(direction: PageDirection, coordinator: ChatCoordinator) -> MessagePageCursor? {
    switch direction {
    case .older:
      coordinator.renderState.oldestCursor ?? MessagePageCursor.boundaries(in: coordinator.messages).oldest
    case .newer:
      coordinator.renderState.newestCursor ?? MessagePageCursor.boundaries(in: coordinator.messages).newest
    }
  }

  private func retireMissingCursor(direction: PageDirection, coordinator: ChatCoordinator) {
    coordinator.updateRenderState(owner: self) { current in
      switch direction {
      case .older: current.with(hasMoreMessages: false, isLoadingOlder: false)
      case .newer: current.with(hasNewerMessages: false, isLoadingNewer: false)
      }
    }
  }

  private func fetchDirectionalPage(
    direction: PageDirection,
    cursor: MessagePageCursor,
    conversation: ChatConversationType,
    dataStore: DataStore
  ) async throws -> MessageCursorPage {
    switch (conversation, direction) {
    case let (.dm(contact), .older):
      try await dataStore.fetchMessagesOlderThan(
        cursor: cursor,
        radioID: contact.radioID,
        contactID: contact.id,
        limit: ChatCoordinator.pageSize
      )
    case let (.dm(contact), .newer):
      try await dataStore.fetchMessagesNewerThan(
        cursor: cursor,
        radioID: contact.radioID,
        contactID: contact.id,
        limit: ChatCoordinator.pageSize
      )
    case let (.channel(channel), .older):
      try await dataStore.fetchMessagesOlderThan(
        cursor: cursor,
        radioID: channel.radioID,
        channelID: channel.id,
        limit: ChatCoordinator.pageSize
      )
    case let (.channel(channel), .newer):
      try await dataStore.fetchMessagesNewerThan(
        cursor: cursor,
        radioID: channel.radioID,
        channelID: channel.id,
        limit: ChatCoordinator.pageSize
      )
    }
  }

  private func drainNewerPageArrivals(
    coordinator: ChatCoordinator,
    oldestCursor: inout MessagePageCursor?,
    newestCursor: inout MessagePageCursor?,
    totalIncrement: inout Int
  ) -> [MessageDTO] {
    var drained: [MessageDTO] = []
    while !pendingTailArrivals.isEmpty {
      let batch = pendingTailArrivals
      pendingTailArrivals.removeAll()
      let merged = Self.mergeBufferedTailArrivals(
        into: coordinator.messages,
        buffered: batch,
        oldestCursor: oldestCursor,
        newestCursor: newestCursor
      )
      oldestCursor = merged.oldestCursor
      newestCursor = merged.newestCursor
      totalIncrement += merged.added.count
      guard !merged.added.isEmpty else { continue }
      coordinator.appendBatch(merged.added, owner: self)
      drained.append(contentsOf: merged.added)
    }
    return drained
  }

  private func commitPageRenderState(
    direction: PageDirection,
    hasMoreOlder: Bool,
    oldestCursor: MessagePageCursor?,
    newestCursor: MessagePageCursor?,
    totalIncrement: Int,
    coordinator: ChatCoordinator
  ) {
    coordinator.updateRenderState(owner: self) { current in
      switch direction {
      case .older:
        current.with(
          hasMoreMessages: hasMoreOlder,
          isLoadingOlder: false,
          oldestCursor: .some(oldestCursor),
          totalFetchedCount: current.totalFetchedCount + totalIncrement
        )
      case .newer:
        current.with(
          isLoadingNewer: false,
          oldestCursor: .some(oldestCursor),
          newestCursor: .some(newestCursor),
          totalFetchedCount: current.totalFetchedCount + totalIncrement
        )
      }
    }
  }
}
