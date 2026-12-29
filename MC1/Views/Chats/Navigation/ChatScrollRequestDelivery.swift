import Foundation

/// Route-matched consumption of a pending reaction-scroll request.
enum ChatScrollRequestDelivery {
  private enum ScrollDeliveryStep {
    case consume
    case awaitBake
    case centeredLoad
    case dropRequest
    case loadOlder
  }

  @MainActor
  private static func nextStep(
    request: PendingScrollTarget,
    timeline: ChatTimeline,
    attemptedCenteredLoad: Bool,
    hasCenteredLoader: Bool
  ) -> ScrollDeliveryStep {
    if timeline.itemIndexByID[request.messageID] != nil {
      return .consume
    }
    if timeline.messagesByID[request.messageID] != nil {
      return .awaitBake
    }
    let shouldUseCenteredLoad = request.deliveryMode == .centeredWindow || timeline.renderState.hasNewerMessages
    if !attemptedCenteredLoad, shouldUseCenteredLoad, hasCenteredLoader {
      return .centeredLoad
    }
    if attemptedCenteredLoad || !timeline.renderState.hasMoreMessages {
      return .dropRequest
    }
    return .loadOlder
  }

  /// Pages and bakes the target before consuming its request. A replaced or
  /// cancelled request cannot scroll a conversation after an await.
  @MainActor
  static func takeIfHonorable(
    from navigation: NavigationCoordinator,
    kind: ChatRoute.Kind,
    conversationID: UUID,
    canHonor: Bool,
    timeline: ChatTimeline,
    loadTargetByID: (@MainActor (UUID) async -> TimelineJumpOutcome)? = nil,
    loadOlder: @MainActor () async -> Void
  ) async -> UUID? {
    await takeRequestIfHonorable(
      from: navigation,
      kind: kind,
      conversationID: conversationID,
      canHonor: canHonor,
      timeline: timeline,
      loadTargetByID: loadTargetByID,
      loadOlder: loadOlder
    )?.messageID
  }

  @MainActor
  static func takeRequestIfHonorable(
    from navigation: NavigationCoordinator,
    kind: ChatRoute.Kind,
    conversationID: UUID,
    canHonor: Bool,
    timeline: ChatTimeline,
    loadTargetByID: (@MainActor (UUID) async -> TimelineJumpOutcome)? = nil,
    loadOlder: @MainActor () async -> Void
  ) async -> PendingScrollTarget? {
    guard canHonor,
          let request = navigation.pendingScrollTarget,
          request.matches(kind: kind, conversationID: conversationID),
          let coordinator = timeline.coordinator,
          timeline.isOwner else { return nil }

    func isCurrent() -> Bool {
      !Task.isCancelled
        && navigation.pendingScrollTarget?.requestID == request.requestID
        && timeline.coordinator === coordinator
        && coordinator.isCurrentOwner(timeline)
    }

    var attemptedCenteredLoad = false

    while isCurrent() {
      switch nextStep(
        request: request,
        timeline: timeline,
        attemptedCenteredLoad: attemptedCenteredLoad,
        hasCenteredLoader: loadTargetByID != nil
      ) {
      case .consume:
        return navigation.takePendingScrollTargetRequest(
          matchingKind: kind,
          conversationID: conversationID
        )

      case .awaitBake:
        let baked = await timeline.awaitBakedItem(
          id: request.messageID,
          coordinator: coordinator,
          canContinue: isCurrent
        )
        guard isCurrent() else { return nil }
        guard baked || timeline.messagesByID[request.messageID] == nil else { return nil }

      case .centeredLoad:
        attemptedCenteredLoad = true
        guard let loadTargetByID else { continue }
        let outcome = await loadTargetByID(request.messageID)
        guard isCurrent() else { return nil }
        switch outcome {
        case .loaded:
          continue
        case .messageNotFound, .failed:
          _ = navigation.takePendingScrollTargetRequest(
            matchingKind: kind,
            conversationID: conversationID
          )
          return nil
        case .cancelled:
          return nil
        }

      case .dropRequest:
        _ = navigation.takePendingScrollTargetRequest(
          matchingKind: kind,
          conversationID: conversationID
        )
        return nil

      case .loadOlder:
        // Hidden reaction rows still advance the persisted paging offset.
        let fetchedCount = timeline.renderState.totalFetchedCount
        await loadOlder()
        guard isCurrent() else { return nil }
        let targetPresent = timeline.itemIndexByID[request.messageID] != nil
          || timeline.messagesByID[request.messageID] != nil
        if timeline.renderState.totalFetchedCount > fetchedCount
          || !timeline.renderState.hasMoreMessages
          || targetPresent {
          continue
        }
        await coordinator.waitForHonorableScrollRender(messageID: request.messageID)
      }
    }
    return nil
  }
}
