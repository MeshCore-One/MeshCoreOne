import Foundation
import MC1Services
import OSLog

/// Assembles one conversation's timeline and owns Populate and Bake ordering.
/// Writer authority stays with ChatCoordinator for interactive opens and Prime.
@Observable
@MainActor
final class ChatTimeline {
  enum Outcome {
    case loaded
    case messageNotFound
    case cancelled
    case unavailable
    case failed(Error)
  }

  @ObservationIgnored
  let logger = Logger(subsystem: "com.mc1", category: "ChatTimeline")

  /// Role every `bind` claims the coordinator's owner slot with.
  @ObservationIgnored
  private(set) var role: ChatWriterRole

  /// Fallback bake state used until a coordinator is attached and its shared
  /// `bakeStateStorage` takes over.
  @ObservationIgnored
  private let fallbackBake = ChatMessageBakeState()

  /// Shared per-conversation bake state (preview/image caches, divider) feeding
  /// item builds. Not observed: redraw is decided by the `Equatable MessageItem`.
  var bake: ChatMessageBakeState {
    guard let coordinator else { return fallbackBake }
    if let shared = coordinator.bakeStateStorage as? ChatMessageBakeState {
      return shared
    }
    let shared = ChatMessageBakeState()
    coordinator.bakeStateStorage = shared
    return shared
  }

  /// Tracks whether `stageOpen` requested a divider reset that has not yet been
  /// applied to the owned shared bake state.
  @ObservationIgnored
  var pendingDividerReset = false

  @ObservationIgnored
  private var hasBoundDimensionsStore = false

  @ObservationIgnored
  private var inlineImageDimensionsStoreProvider: @MainActor () -> InlineImageDimensionsStore? = { nil }

  /// Shared per-conversation source of truth. Set by `attach` (read-only,
  /// safe pre-`configure`) or `bind` (with write ownership).
  private(set) var coordinator: ChatCoordinator?

  /// Whether this timeline currently holds write ownership on its coordinator.
  var isOwner: Bool {
    coordinator?.isCurrentOwner(self) ?? false
  }

  /// Environment-derived inputs baked into every `MessageItem`.
  var envInputs: EnvInputs = .default

  /// DTO refreshes keep the same conversation IDs, so paging can use the latest value.
  @ObservationIgnored
  var conversation: ChatConversationType?

  private(set) var openAnchorState = ChatOpenAnchorState(unreadCount: 0)

  #if DEBUG
    /// When set, `open` returns populate's failure contract without a process-global hook.
    var testPopulateError: Error?

    /// When set, `loadOlder` throws this after the fetch.
    var loadOlderTestError: Error?

    /// When set, `loadNewer` throws this after the fetch.
    var loadNewerTestError: Error?

    /// When set, populate throws this after the entry spinner clear.
    var testPopulateFetchError: Error?
  #endif

  /// Process-lifetime store when a radio has been paired. Nil until first pair.
  @ObservationIgnored
  var dataStoreProvider: @MainActor () -> DataStore? = { nil }

  /// Live sender tables for the bake; owners supply contacts they observe.
  @ObservationIgnored
  var senderTablesProvider: @MainActor () -> ChatSenderTables = { .empty }

  /// Runs after a full-timeline Bake applies; Prime leaves it nil.
  @ObservationIgnored
  var postApply: (@MainActor () -> Void)?

  /// Invoked when a disjoint window swap replaces loaded messages so callers can cancel off-window fetch tasks.
  @ObservationIgnored
  var onWindowReplaced: (@MainActor (Set<UUID>) -> Void)?

  /// Buffers live arrivals admitted while a tail-reattaching window operation is suspended.
  @ObservationIgnored
  var isBufferingTailArrivals = false

  @ObservationIgnored
  var pendingTailArrivals: [MessageDTO] = []

  init(role: ChatWriterRole) {
    self.role = role
  }

  // MARK: - Reads

  var messages: [MessageDTO] {
    coordinator?.messages ?? []
  }

  var messagesByID: [UUID: MessageDTO] {
    coordinator?.messagesByID ?? [:]
  }

  var renderState: ChatRenderState {
    coordinator?.renderState ?? .empty
  }

  var items: [MessageItem] {
    renderState.items
  }

  var itemIndexByID: [UUID: Int] {
    renderState.itemIndexByID
  }

  func bindInlineImageDimensionsStore(
    _ provider: @escaping @MainActor () -> InlineImageDimensionsStore?
  ) {
    inlineImageDimensionsStoreProvider = provider
    hasBoundDimensionsStore = true
    if coordinator == nil || isOwner {
      bake.bindInlineImageDimensionsStore(provider)
    }
  }

  // MARK: - Binding

  /// Exposes cached messages before binding without claiming ownership,
  /// so transient view instances cannot displace a live owner.
  func attach(_ coordinator: ChatCoordinator) {
    self.coordinator = coordinator
  }

  /// Claims this timeline's owner role and installs weakly captured Bake hooks.
  /// A denied Prime retains read access; hooks no-op when their owner is gone.
  @discardableResult
  func bind(
    _ coordinator: ChatCoordinator,
    dataStore: @escaping @MainActor () -> DataStore?,
    senderTables: @escaping @MainActor () -> ChatSenderTables,
    postApply: (@MainActor () -> Void)?,
    roleOverride: ChatWriterRole? = nil
  ) -> Bool {
    if let roleOverride {
      role = roleOverride
    }
    dataStoreProvider = dataStore
    senderTablesProvider = senderTables
    self.postApply = postApply
    self.coordinator = coordinator
    let wasAlreadyOwner = coordinator.isCurrentOwner(self)
    let bound = coordinator.bindOwner(
      self,
      role: role,
      renderItemRebuilder: { [weak self] messageID in
        self?.rebakeRow(messageID)
      },
      renderStateInvalidated: { [weak self] didReplaceWindow in
        self?.handleRenderStateInvalidated(didReplaceWindow: didReplaceWindow)
      }
    )
    if bound {
      syncSharedBakeAfterBind(resetDivider: pendingDividerReset || role == .prime || !wasAlreadyOwner)
    }
    return bound
  }

  private func syncSharedBakeAfterBind(resetDivider: Bool) {
    if hasBoundDimensionsStore {
      bake.bindInlineImageDimensionsStore(inlineImageDimensionsStoreProvider)
    }
    if resetDivider {
      bake.newMessagesDividerMessageID = nil
      bake.dividerComputed = false
      pendingDividerReset = false
    }
  }

  private func handleRenderStateInvalidated(didReplaceWindow: Bool) {
    if didReplaceWindow, let coordinator {
      let liveIDs = Set(coordinator.messages.map(\.id))
      bake.pruneToLiveIDs(liveIDs)
      onWindowReplaced?(liveIDs)
    }
    rebakeAll()
  }

  /// Releases ownership for Prime while off screen, because SwiftUI can
  /// retain a popped destination's state beyond its visible lifetime.
  func releaseOwnership() {
    coordinator?.releaseOwner(self)
    isBufferingTailArrivals = false
    pendingTailArrivals.removeAll()
  }

  // MARK: - Environment

  /// Update env-derived inputs and rebake everything when the value changes
  /// and there are messages to rebake. Idempotent on no-change.
  func applyEnvInputs(_ new: EnvInputs) {
    let old = envInputs
    guard old != new else { return }
    // Retry cached map-snapshot failures when the network returns, rather than
    // waiting for memory pressure to evict failures from the outage.
    if old.isOffline, !new.isOffline {
      MapSnapshotStore.shared.clearFailures()
    }
    envInputs = new
    if new.textFormattingChangedFrom(old) {
      if coordinator == nil || isOwner {
        bake.invalidateFormattedTextCache()
      }
      coordinator?.invalidateBake(owner: self)
    }
    guard !messages.isEmpty else { return }
    if new.differsOnlyInMapAppearanceOrOffline(from: old),
       bake.mapPreviewRequestIndex.isEmpty,
       items.count == messages.count,
       !bake.formattedTextCache.isEmpty {
      return
    }
    rebakeAll()
  }

  // MARK: - Open anchor

  /// Captures this open's unread count and defers the shared divider reset until
  /// this timeline owns the coordinator so read-only transient instances cannot
  /// clobber an active conversation's divider.
  func stageOpen(_ conversation: ChatConversationType) {
    self.conversation = conversation
    openAnchorState = ChatOpenAnchorState(unreadCount: conversation.unreadCount)
    pendingDividerReset = true
  }

  func completePopulate(_ outcome: ChatTimeline.Outcome) {
    openAnchorState.completePopulate(outcome)
  }

  /// Bake's divider changes alongside coordinator mutations, so observing the
  /// current items and open state keeps this decision current.
  var firstSnapshot: ChatOpenAnchorState.FirstSnapshotDecision {
    firstSnapshot(hasPendingScrollTarget: false, resolvedScrollTargetID: nil)
  }

  func firstSnapshot(
    hasPendingScrollTarget: Bool,
    resolvedScrollTargetID: UUID?
  ) -> ChatOpenAnchorState.FirstSnapshotDecision {
    let dividerMessageID = pendingDividerReset ? nil : bake.newMessagesDividerMessageID
    let dividerRowOnScreen = dividerMessageID.flatMap { id -> Bool? in
      guard let index = itemIndexByID[id], items.indices.contains(index) else { return nil }
      return items[index].grouping.showNewMessagesDivider
    } ?? false
    return openAnchorState.firstSnapshot(
      dividerMessageID: dividerMessageID,
      dividerRowOnScreen: dividerRowOnScreen,
      hasPendingScrollTarget: hasPendingScrollTarget,
      resolvedScrollTargetID: resolvedScrollTargetID,
      isDetachedFromTail: renderState.hasNewerMessages
    )
  }

  /// Marks the one-shot open positioning as spent. Called when the view's
  /// list has positioned on the anchor; later snapshots present freely.
  func consumeAnchor() {
    openAnchorState.consumeAnchor()
  }
}
