import Foundation
import OSLog

@MainActor
public protocol ChatBakeStateBox: AnyObject {}

/// Role a bound timeline writer plays.
///
/// `.interactive` is the live conversation UI: binding it always succeeds
/// and revokes any prior writer. `.prime` is a speculative warm
/// (navigation-time prefetch, arrival-time refresh): binding succeeds only
/// while no live interactive owner exists, so a prime can populate an idle
/// coordinator but can never write over an open chat.
public enum ChatWriterRole: String, Sendable {
  case interactive
  case prime
}

/// Per-(radio, conversation) source of truth for chat timeline state.
///
/// Replaces the parallel-storage model on `ChatViewModel`. Two
/// `ChatViewModel`s pointing at the same conversation — iPad split view,
/// sheet dismissal, navigation transitions — share one `ChatCoordinator`;
/// the registry resolves instances by `ChatConversationID`.
///
/// Owned by `ChatCoordinatorRegistry` on `AppState`. Lifetime is bounded
/// by LRU eviction and backup restore, not by the connection.
@Observable
@MainActor
public final class ChatCoordinator {
  /// Messages fetched per pagination page. `hardReset` uses this as the
  /// window-refetch floor; `ChatViewModel` uses it for initial-load sizing.
  public static let pageSize: Int = 50

  /// Read messages loaded above the first unread so the "New Messages" divider
  /// has a little context to sit beneath rather than pinning to the very top.
  public static let dividerReadContext: Int = 12

  /// Ceiling on the first-page fetch. Remaining unread pages in via `loadOlder`;
  /// the divider stays on the oldest row of this window and is not recomputed.
  public static let maxInitialPageSize: Int = 200

  /// Messages fetched on each side of a deep search target in a centered window.
  public static let centeredWindowHalfSize: Int = 60

  /// Initial fetch size: at least `pageSize`, enough unread plus read context
  /// to land the divider when that fits, otherwise `maxInitialPageSize`.
  public static func initialPageSize(unreadCount: Int) -> Int {
    min(max(pageSize, unreadCount + dividerReadContext), maxInitialPageSize)
  }

  public let conversationID: ChatConversationID

  @ObservationIgnored
  let logger = Logger(subsystem: "com.mc1", category: "ChatCoordinator")

  /// Canonical loaded-messages list. Mutated only inside this class;
  /// every reader either reads `messagesByID` (O(1) lookup) or
  /// `renderState.items` (the rendered timeline).
  public internal(set) var messages: [MessageDTO] = []

  /// O(1) lookup keyed by message ID. The guard at every append /
  /// update / event-handler site reads this, never `renderState`.
  ///
  /// Pairing invariant: every `messagesByID` mutation must trigger a
  /// downstream `renderState.items` change — typically via the
  /// `renderStateID` bump + off-main `scheduleBake` → `setRenderState`
  /// apply chain on `ChatCoordinator`. View-body callers reach this map
  /// only transitively through observation-tracked `renderState.items`;
  /// cells re-render when items change. Any mutation that bypasses the
  /// standard mutate-then-renderStateID-bump flow must manually
  /// invalidate `renderState.items`, or drop `@ObservationIgnored` here.
  @ObservationIgnored
  public internal(set) var messagesByID: [UUID: MessageDTO] = [:]

  /// Immutable timeline snapshot rendered by the chat table. Rebuilt
  /// from `messages` by the off-main builder; assigned on main only.
  public internal(set) var renderState: ChatRenderState = .empty

  /// Pending and failed outgoing reactions targeting messages in this conversation,
  /// ordered by `receivedAt` ascending.
  public internal(set) var activeOutgoingReactions: [ReactionDTO] = []

  public var failedOutgoingReactions: [ReactionDTO] {
    activeOutgoingReactions.filter(\.status.hasFailed)
  }

  public func activeOutgoingReactions(forMessageID messageID: UUID) -> [ReactionDTO] {
    activeOutgoingReactions.filter { $0.messageID == messageID }
  }

  /// Monotonic counter incremented on every mutation of `messages` or
  /// every assignment to `renderState`. The off-main build captures
  /// this at start and discards its result if the counter has advanced
  /// when it returns to main. Companion `urlDetectionGeneration` on the
  /// view model gates `cachedURLs` writes from the URL-detection writer.
  /// Consumed by the off-main builder and internal mutation tracking
  /// only — no view body reads it.
  @ObservationIgnored
  public internal(set) var renderStateID: UInt64 = 0

  /// IDs accumulated since the last load cycle. The next coalesced load
  /// drains this set atomically. `enqueueReload(updatedMessageIDs:)` is
  /// the single chokepoint for ack / retry / fail / heard-repeat /
  /// reaction events. `@ObservationIgnored` because no view reads this
  /// set directly — readers consume `renderState` after the load cycle
  /// applies — and the registrar bookkeeping on every burst-event union
  /// would be wasted work.
  @ObservationIgnored
  var pendingReloadIDs: Set<UUID> = []

  /// Whether a load cycle is currently in flight. The chase-the-counter
  /// pattern in `coalescedReload` consults this. Also
  /// `@ObservationIgnored` for the same reason as `pendingReloadIDs`.
  @ObservationIgnored
  var reloadInFlight = false

  /// Gates concurrent loads while a `hardReset` is mid-flight. The
  /// scheduler guard prevents new `coalescedReload` Tasks from starting
  /// after a hardReset begins; the loop-top check in `coalescedReload`
  /// stops the already-running Task from draining `pendingReloadIDs` and
  /// stomping the freshly-refetched post-hardReset state with stale
  /// per-ID `update(messageID:)` writes. Cleared on hardReset completion
  /// via a `defer`-driven cleanup that also schedules any buffered IDs.
  @ObservationIgnored
  var hardResetInFlight = false

  /// In-flight off-main batch build. Cancelled before each new
  /// `scheduleBake` call so successive bakes do not pile up concurrent
  /// work. Mirrors the cancel-and-reassign pattern used by URL detection.
  @ObservationIgnored
  public internal(set) var buildItemsTask: Task<Void, Never>?

  /// In-flight coalesced-reload drain Task. Stored so `cancelInFlight`
  /// can stop it. Distinct from `reloadInFlight`, which breaks the running loop.
  @ObservationIgnored
  public internal(set) var coalescedReloadTask: Task<Void, Never>?

  /// In-flight hardReset refetch Task. See `coalescedReloadTask` for the
  /// teardown rationale.
  @ObservationIgnored
  public internal(set) var hardResetTask: Task<Void, Never>?

  @ObservationIgnored
  var activeReactionsRefreshTask: Task<Void, Never>?

  /// One reaction-scroll wait. Resumed when a render-state write can honor
  /// or retire that message. A later register replaces it.
  struct ScrollRenderWaiter {
    let messageID: UUID
    let token: UUID
    let resume: @MainActor () -> Void
  }

  @ObservationIgnored
  var scrollRenderWaiter: ScrollRenderWaiter?

  /// Completion marker for the latest window operation. `performWindowOperation`
  /// chains on it so populate, loadOlder, and hardReset never interleave.
  @ObservationIgnored
  var windowOperationTask: Task<Void, Never>?

  @MainActor
  private final class WindowOperationWaiter {
    private var continuation: CheckedContinuation<Bool, Never>?
    private var observer: Task<Void, Never>?
    private var isCancelled = false

    func install(_ continuation: CheckedContinuation<Bool, Never>, waitingOn prior: Task<Void, Never>) {
      if isCancelled {
        continuation.resume(returning: false)
        return
      }
      self.continuation = continuation
      observer = Task { @MainActor [weak self] in
        await prior.value
        self?.finish(completed: true)
      }
    }

    func cancel() {
      isCancelled = true
      observer?.cancel()
      observer = nil
      finish(completed: false)
    }

    private func finish(completed: Bool) {
      guard let continuation else { return }
      self.continuation = nil
      observer = nil
      continuation.resume(returning: completed)
    }
  }

  public func performWindowOperation<T>(
    _ operation: @MainActor () async throws -> T
  ) async throws -> T {
    try Task.checkCancellation()
    let prior = windowOperationTask
    let (turnEnded, turn) = AsyncStream<Void>.makeStream()
    windowOperationTask = Task {
      await prior?.value
      for await _ in turnEnded {}
    }
    defer { turn.finish() }
    if let prior {
      let waiter = WindowOperationWaiter()
      let completed = await withTaskCancellationHandler {
        await withCheckedContinuation { continuation in
          if Task.isCancelled {
            continuation.resume(returning: false)
            return
          }
          waiter.install(continuation, waitingOn: prior)
        }
      } onCancel: {
        Task { @MainActor in
          waiter.cancel()
        }
      }
      guard completed else { throw CancellationError() }
    }
    try Task.checkCancellation()
    return try await operation()
  }

  /// Data store used by `applyReloadedIDs` for per-ID fetches. Bound at
  /// construction by the registry. `@ObservationIgnored` — never read
  /// from a view body.
  @ObservationIgnored
  let dataStore: RustDataStore

  /// Per-ID render-item rebuild hook invoked by `applyReloadedIDs` after a
  /// successful DTO refresh. Installed only through `bindOwner(_:role:...)`.
  @ObservationIgnored
  public internal(set) var renderItemRebuilder: (@MainActor (UUID) -> Void)?

  /// Fires when `renderState.items` no longer reflects canonical `messages`
  /// and the bound owner must rebake. Installed only through `bindOwner(_:role:...)`.
  @ObservationIgnored
  public internal(set) var renderStateInvalidated: (@MainActor (Bool) -> Void)?

  /// Type-erased per-conversation bake cache owned by the app layer so split-view
  /// panes and navigation transitions sharing this coordinator reuse cached state.
  @ObservationIgnored
  public var bakeStateStorage: (any ChatBakeStateBox)?

  // MARK: - Ownership

  /// Current write owner. Owners release explicitly via `releaseOwner(_:)` on
  /// teardown; weak storage frees the slot if an owner deallocates without releasing.
  @ObservationIgnored
  private(set) weak var currentOwner: AnyObject?

  /// Role of `currentOwner` while non-nil; a deallocated owner is treated as vacant.
  @ObservationIgnored
  public private(set) var ownerRole: ChatWriterRole = .prime

  /// Whether `owner` currently holds write access to this coordinator.
  public func isCurrentOwner(_ owner: AnyObject) -> Bool {
    currentOwner === owner
  }

  /// Claims write access and installs rebuild hooks; `.interactive` supersedes any
  /// prior owner while `.prime` succeeds only while no `.interactive` owner is live.
  @discardableResult
  public func bindOwner(
    _ owner: AnyObject,
    role: ChatWriterRole,
    renderItemRebuilder: (@MainActor (UUID) -> Void)? = nil,
    renderStateInvalidated: (@MainActor (Bool) -> Void)? = nil
  ) -> Bool {
    if role == .prime, ownerRole == .interactive, currentOwner != nil {
      logger.info("bindOwner: prime bind denied; interactive owner active for \(String(describing: self.conversationID), privacy: .public)")
      return false
    }
    if currentOwner !== owner {
      buildItemsTask?.cancel()
    }
    currentOwner = owner
    ownerRole = role
    self.renderItemRebuilder = renderItemRebuilder
    self.renderStateInvalidated = renderStateInvalidated
    return true
  }

  /// Vacates the owner slot if `owner` still holds it, clearing rebuild hooks.
  public func releaseOwner(_ owner: AnyObject) {
    guard currentOwner === owner else { return }
    currentOwner = nil
    ownerRole = .prime
    renderItemRebuilder = nil
    renderStateInvalidated = nil
  }

  func ifCurrentOwner(_ owner: AnyObject, operation: String, _ body: () -> Void) {
    guard currentOwner === owner else {
      logger.info("stale owner dropped \(operation, privacy: .public)")
      return
    }
    body()
  }

  init(
    conversationID: ChatConversationID,
    dataStore: RustDataStore
  ) {
    self.conversationID = conversationID
    self.dataStore = dataStore
  }
}
