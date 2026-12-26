import Foundation
import MC1Services

/// Shared fetch → divider → filter → write → bake sequence used by live
/// conversation opens and by `ChatTimelinePrimer`. Stateless; all mutable
/// state lives on the passed writer and bake instance.
@MainActor
enum ChatTimelinePopulator {
  enum Outcome {
    case loaded
    /// Target message was absent or a hidden outgoing reaction on a centered jump.
    case messageNotFound
    /// `CancellationError`: silent; a superseding load refetches.
    case cancelled
    /// No data store: the never-paired open, which has no error to report.
    case unavailable
    /// Caller decides the surface: user-facing copy on screen, the error
    /// itself in a log.
    case failed(Error)
  }

  enum WindowStrategy: Sendable {
    case live(anchorSortDate: Date?)
    case centered(messageID: UUID)

    var isCentered: Bool {
      if case .centered = self { return true }
      return false
    }
  }

  struct PopulateResult {
    let outcome: Outcome
    let hasMoreNewer: Bool
  }

  /// Populates `writer`'s coordinator and bakes render items. Owns the
  /// loading bracket. `strategy` selects live-tail replacement/refresh or
  /// a bounded window centered on a target message.
  static func populate(
    _ conversation: ChatConversationType,
    writer: ChatTimelineWriter,
    dataStore: DataStore?,
    bake: ChatMessageBakeState,
    envInputs: EnvInputs,
    senderTables: @MainActor () -> ChatSenderTables,
    postApply: (@MainActor () -> Void)?,
    strategy: WindowStrategy,
    preserveDetachedUntilBaked: Bool = false,
    pruneOffWindowCaches: Bool = false,
    takePendingTailArrivals: (@MainActor () -> [MessageDTO])? = nil,
    isCurrent: @MainActor () -> Bool
  ) async -> PopulateResult {
    writer.beginLoading()

    guard let dataStore else {
      writer.markLoaded()
      return PopulateResult(outcome: .unavailable, hasMoreNewer: false)
    }

    // Clear a stuck prepend/append spinner from a page fetch that raced a disconnect.
    writer.updateRenderState { $0.with(isLoadingOlder: false, isLoadingNewer: false) }

    do {
      #if DEBUG
        if let error = writer.testPopulateFetchError {
          throw error
        }
      #endif

      let isDM: Bool
      let rawMessages: [MessageDTO]
      let hasMoreOlder: Bool
      let hasMoreNewer: Bool
      var oldestCursor: MessagePageCursor?
      var newestCursor: MessagePageCursor?
      let unreadCount: Int

      switch strategy {
      case let .centered(centeredMessageID):
        let centered: CenteredMessageWindow?
        switch conversation {
        case let .dm(contact):
          isDM = true
          centered = try await dataStore.fetchCenteredMessageWindow(
            messageID: centeredMessageID,
            radioID: contact.radioID,
            contactID: contact.id,
            olderCount: ChatCoordinator.centeredWindowHalfSize,
            newerCount: ChatCoordinator.centeredWindowHalfSize
          )
        case let .channel(channel):
          isDM = false
          centered = try await dataStore.fetchCenteredMessageWindow(
            messageID: centeredMessageID,
            radioID: channel.radioID,
            channelIndex: channel.index,
            olderCount: ChatCoordinator.centeredWindowHalfSize,
            newerCount: ChatCoordinator.centeredWindowHalfSize
          )
        }
        guard let centered else {
          writer.markLoaded()
          return PopulateResult(outcome: .messageNotFound, hasMoreNewer: false)
        }
        rawMessages = centered.messages
        hasMoreOlder = centered.hasMoreOlder
        hasMoreNewer = centered.hasMoreNewer
        oldestCursor = centered.oldestCursor
        newestCursor = centered.newestCursor
        unreadCount = 0

      case let .live(anchorSortDate):
        unreadCount = await currentUnreadCount(for: conversation, dataStore: dataStore)
        let floorLimit = ChatCoordinator.initialPageSize(unreadCount: unreadCount)
        let window: (messages: [MessageDTO], hasMore: Bool)

        switch conversation {
        case let .dm(contact):
          isDM = true
          window = try await dataStore.fetchMessageWindow(
            radioID: contact.radioID,
            contactID: contact.id,
            anchorSortDate: anchorSortDate,
            floorLimit: floorLimit
          )
        case let .channel(channel):
          isDM = false
          window = try await dataStore.fetchMessageWindow(
            radioID: channel.radioID,
            channelIndex: channel.index,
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

      #if DEBUG
        await writer.testPopulateAfterFetchHook?()
      #endif
      try Task.checkCancellation()
      guard isCurrent() else { throw CancellationError() }

      var unfilteredCount = rawMessages.count
      var fetchedMessages = rawMessages

      if strategy.isCentered {
        bake.newMessagesDividerMessageID = nil
        bake.dividerComputed = true
      } else {
        // Divider from the unfiltered fetch so a hidden outgoing reaction at
        // the boundary still places the line at the correct visual index.
        bake.computeDividerPosition(from: fetchedMessages, unreadCount: unreadCount, isDM: isDM)
      }
      fetchedMessages = bake.filterOutgoingReactionMessages(fetchedMessages, isDM: isDM)

      await bake.precomputeOffMain(
        for: fetchedMessages,
        envInputs: envInputs,
        priority: writer.role == .prime ? .utility : .userInitiated
      )
      try Task.checkCancellation()
      guard isCurrent() else { throw CancellationError() }

      if !hasMoreNewer, let takePendingTailArrivals {
        while true {
          let buffered = takePendingTailArrivals()
          guard !buffered.isEmpty else { break }
          let merged = ChatTimeline.mergeBufferedTailArrivals(
            into: fetchedMessages,
            buffered: buffered,
            isDM: isDM,
            bake: bake,
            oldestCursor: oldestCursor,
            newestCursor: newestCursor
          )
          oldestCursor = merged.oldestCursor
          newestCursor = merged.newestCursor
          unfilteredCount += merged.added.count
          guard !merged.added.isEmpty else { continue }
          await bake.precomputeOffMain(
            for: merged.added,
            envInputs: envInputs,
            priority: writer.role == .prime ? .utility : .userInitiated
          )
          try Task.checkCancellation()
          guard isCurrent() else { throw CancellationError() }
          fetchedMessages = MessageDTO.reorderSameSenderClusters(merged.merged)
        }
      }

      if pruneOffWindowCaches || strategy.isCentered {
        bake.pruneToLiveIDs(Set(fetchedMessages.map(\.id)))
      }

      let reportedHasNewer = (preserveDetachedUntilBaked && !hasMoreNewer) ? true : hasMoreNewer
      writer.updateRenderState {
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
      writer.replaceAll(fetchedMessages)

      bake.bakeAll(
        messages: fetchedMessages,
        writer: writer,
        envInputs: envInputs,
        senderTables: senderTables(),
        postApply: postApply
      )

      writer.markLoaded()
      return PopulateResult(outcome: .loaded, hasMoreNewer: hasMoreNewer)
    } catch is CancellationError {
      writer.markLoaded()
      return PopulateResult(outcome: .cancelled, hasMoreNewer: false)
    } catch {
      writer.markLoaded()
      return PopulateResult(outcome: .failed(error), hasMoreNewer: false)
    }
  }

  /// The pushed DTO's unread count can be stale by the time populate runs
  /// (messages arriving during the push transition), which would misplace the
  /// divider and undersize the first page. Read the store's current count,
  /// falling back to the DTO's when the lookup misses. Safe on a live open:
  /// `loadMessages` clears unread only after populate returns.
  private static func currentUnreadCount(
    for conversation: ChatConversationType,
    dataStore: DataStore
  ) async -> Int {
    switch conversation {
    case let .dm(contact):
      let fresh = await (try? dataStore.fetchContact(id: contact.id)) ?? nil
      return fresh?.unreadCount ?? contact.unreadCount
    case let .channel(channel):
      let fresh = await (try? dataStore.fetchChannel(radioID: channel.radioID, index: channel.index)) ?? nil
      return fresh?.unreadCount ?? channel.unreadCount
    }
  }
}
