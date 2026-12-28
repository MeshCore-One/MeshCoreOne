import Foundation

extension ChatCoordinator {
  public func enqueueReload(updatedMessageIDs: Set<UUID>, owner: AnyObject) {
    ifCurrentOwner(owner, operation: "enqueueReload") {
      enqueueReload(updatedMessageIDs: updatedMessageIDs)
    }
  }

  public func enqueueReload(messageID: UUID, owner: AnyObject) {
    ifCurrentOwner(owner, operation: "enqueueReload") {
      enqueueReload(messageID: messageID)
    }
  }

  /// Single chokepoint for ack / retry / fail / heard-repeat / reaction
  /// events. Unions IDs into `pendingReloadIDs` and schedules a coalesced
  /// load if one is not already in flight. The load takes an atomic
  /// snapshot of the buffer, clears it, fetches fresh DTOs from the
  /// store, and applies. No event is ever dropped because no event asks
  /// "is this in render state?".
  func enqueueReload(updatedMessageIDs: Set<UUID>) {
    pendingReloadIDs.formUnion(updatedMessageIDs)
    scheduleCoalescedReload()
  }

  /// Convenience for the single-ID hot path.
  func enqueueReload(messageID: UUID) {
    enqueueReload(updatedMessageIDs: [messageID])
  }

  private func scheduleCoalescedReload() {
    guard !reloadInFlight, !hardResetInFlight else { return }
    reloadInFlight = true
    coalescedReloadTask = Task { [weak self] in
      await self?.coalescedReload()
    }
  }

  /// Drain `pendingReloadIDs` until empty: snapshot, clear, fetch, apply.
  /// Re-checks at the top of the loop so events landing during a fetch
  /// are reconciled in the next iteration. The `hardResetInFlight` break
  /// stops a mid-flight drain from stomping post-hardReset state with
  /// stale per-ID updates; the scheduler guard above prevents new
  /// Tasks, the break stops the running one.
  private func coalescedReload() async {
    while !pendingReloadIDs.isEmpty {
      if hardResetInFlight { break }
      let snapshot = pendingReloadIDs
      pendingReloadIDs.removeAll(keepingCapacity: true)
      await applyReloadedIDs(snapshot)
    }
    reloadInFlight = false
  }

  /// Batch fetch + atomic in-place update for coalesced reload IDs. A missing
  /// store row for an in-memory ID triggers `hardReset`; refreshed visible rows
  /// rebuild in timeline order via `renderItemRebuilder`.
  private func applyReloadedIDs(_ ids: Set<UUID>) async {
    let knownIDs = ids.filter { messagesByID[$0] != nil }
    guard !knownIDs.isEmpty else { return }

    let fetchedByID: [UUID: MessageDTO]
    do {
      fetchedByID = try await dataStore.fetchMessages(ids: Array(knownIDs))
    } catch {
      logger.warning("applyReloadedIDs batch fetch failed for \(knownIDs.count) ids: \(String(describing: error))")
      return
    }
    guard !Task.isCancelled, !hardResetInFlight else { return }

    var indexByID: [UUID: Int] = [:]
    indexByID.reserveCapacity(messages.count)
    for (index, message) in messages.enumerated() {
      indexByID[message.id] = index
    }

    var inconsistencyDetected = false
    var refreshedWithIndex: [(Int, UUID)] = []
    refreshedWithIndex.reserveCapacity(knownIDs.count)
    var hiddenReactionIDs: [UUID] = []
    var mutated = false

    for id in knownIDs {
      guard let index = indexByID[id] else { continue }
      if let fetched = fetchedByID[id] {
        messages[index] = fetched
        messagesByID[id] = fetched
        mutated = true
        if fetched.isHiddenOutgoingReaction(isDM: fetched.contactID != nil) {
          hiddenReactionIDs.append(id)
        } else {
          refreshedWithIndex.append((index, id))
        }
      } else {
        inconsistencyDetected = true
        logger.warning("applyReloadedIDs: fetch returned nil for known id \(id, privacy: .public)")
      }
    }

    if mutated {
      renderStateID &+= 1
    }
    for id in hiddenReactionIDs {
      _ = removeHiddenOutgoingReaction(messageID: id)
    }
    if let rebuilder = renderItemRebuilder, !refreshedWithIndex.isEmpty {
      refreshedWithIndex.sort { $0.0 < $1.0 }
      for (_, id) in refreshedWithIndex {
        rebuilder(id)
      }
    }
    if inconsistencyDetected {
      hardReset(reason: "fetch returned nil for in-memory message")
    }
  }

  /// Drop all state and re-fetch the loaded window. Runs on the window
  /// lane so it cannot interleave with populate or loadOlder.
  func hardReset(reason: String) {
    logger.warning("ChatCoordinator hardReset: \(reason, privacy: .public)")
    hardResetInFlight = true
    let id = conversationID
    let dataStore = dataStore
    hardResetTask = Task { [weak self] in
      defer {
        self?.hardResetInFlight = false
        if let self, !Task.isCancelled, !self.pendingReloadIDs.isEmpty {
          self.scheduleCoalescedReload()
        }
      }
      await self?.performWindowOperation {
        do {
          try Task.checkCancellation()
          guard let self else { return }
          if self.renderState.hasNewerMessages, !self.messages.isEmpty {
            let anchorID = self.messages[self.messages.count / 2].id
            let centered: CenteredMessageWindow? = switch id.conversation {
            case let .dm(contactID):
              try await dataStore.fetchCenteredMessageWindow(
                messageID: anchorID,
                radioID: id.radioID,
                contactID: contactID,
                olderCount: Self.centeredWindowHalfSize,
                newerCount: Self.centeredWindowHalfSize
              )
            case let .channel(channelIndex):
              try await dataStore.fetchCenteredMessageWindow(
                messageID: anchorID,
                radioID: id.radioID,
                channelIndex: channelIndex,
                olderCount: Self.centeredWindowHalfSize,
                newerCount: Self.centeredWindowHalfSize
              )
            }
            #if DEBUG
              await self.hardResetAfterFetchHook?()
            #endif
            try Task.checkCancellation()
            if let centered {
              let unfilteredCount = centered.messages.count
              self.replaceAll(self.hidingOutgoingReactions(centered.messages))
              self.updateRenderState {
                $0.with(
                  hasMoreMessages: centered.hasMoreOlder,
                  isLoadingOlder: false,
                  hasNewerMessages: centered.hasMoreNewer,
                  isLoadingNewer: false,
                  oldestCursor: .some(centered.oldestCursor),
                  newestCursor: .some(centered.newestCursor),
                  totalFetchedCount: unfilteredCount
                )
              }
              self.renderStateInvalidated?(true)
              return
            }
          }

          let anchorSortDate = self.renderState.hasNewerMessages ? nil : self.messages.map(\.sortDate).min()
          let window: (messages: [MessageDTO], hasMore: Bool) = switch id.conversation {
          case let .dm(contactID):
            try await dataStore.fetchMessageWindow(
              contactID: contactID,
              anchorSortDate: anchorSortDate,
              floorLimit: Self.pageSize
            )
          case let .channel(channelIndex):
            try await dataStore.fetchMessageWindow(
              radioID: id.radioID,
              channelIndex: channelIndex,
              anchorSortDate: anchorSortDate,
              floorLimit: Self.pageSize
            )
          }
          #if DEBUG
            await self.hardResetAfterFetchHook?()
          #endif
          try Task.checkCancellation()
          let unfilteredCount = window.messages.count
          let boundaries = MessagePageCursor.boundaries(in: window.messages)
          self.replaceAll(self.hidingOutgoingReactions(window.messages))
          self.updateRenderState {
            $0.with(
              hasMoreMessages: window.hasMore,
              isLoadingOlder: false,
              hasNewerMessages: false,
              isLoadingNewer: false,
              oldestCursor: .some(boundaries.oldest),
              newestCursor: .some(boundaries.newest),
              totalFetchedCount: unfilteredCount
            )
          }
          self.renderStateInvalidated?(true)
        } catch is CancellationError {
        } catch {
          self?.logger.error("hardReset refetch failed: \(String(describing: error))")
        }
      }
    }
  }

  /// Cancel in-flight maintenance Tasks. Called from
  /// `ChatCoordinatorRegistry` before it drops this coordinator.
  func cancelInFlight() {
    buildItemsTask?.cancel()
    coalescedReloadTask?.cancel()
    hardResetTask?.cancel()
  }

  private func hidingOutgoingReactions(_ messages: [MessageDTO]) -> [MessageDTO] {
    let isDM = switch conversationID.conversation {
    case .dm: true
    case .channel: false
    }
    return messages.filter { !$0.isHiddenOutgoingReaction(isDM: isDM) }
  }
}
