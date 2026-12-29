import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@MainActor
struct ChatTimelineOpeningCancellationTests {
  private enum Metrics {
    static let unreadCount = 1
    static let readCount = 1
    static let timestamp: UInt32 = 1_700_000_000
    static let channelIndex: UInt8 = 1
  }

  enum Retry: Sendable {
    case loaded
    case failed
    case noUnread
  }

  @Test(arguments: [Retry.loaded, .failed, .noUnread])
  func `cancelled first unread open withholds cached items until a terminal retry`(
    retry: Retry
  ) async throws {
    let store = try PersistenceStore(modelContainer: PersistenceStore.createContainer(inMemory: true))
    let radioID = UUID()
    let seededChannel = makeChannel(radioID: radioID)
    try await store.saveChannel(seededChannel)
    let channel = try #require(try await store.fetchChannel(radioID: radioID, index: Metrics.channelIndex))
    for index in 0..<(Metrics.readCount + Metrics.unreadCount) {
      let timestamp = Metrics.timestamp + UInt32(index)
      try await store.saveMessage(MessageDTO.testFixture(
        radioID: radioID, channelIndex: channel.index, text: "Message \(index)", timestamp: timestamp,
        createdAt: Date(timeIntervalSince1970: TimeInterval(timestamp)),
        direction: .incoming,
        status: .delivered,
        isRead: index < Metrics.readCount
      ))
    }
    let coordinator = ChatCoordinator(
      conversationID: .channel(radioID: radioID, channelIndex: channel.index), dataStore: store
    )
    let prime = ChatTimeline(role: .prime)
    prime.bind(coordinator, dataStore: { store }, senderTables: { .empty }, postApply: nil)
    let primeOutcome = await prime.open(.channel(channel), populateMode: .replace)
    guard case .loaded = primeOutcome else {
      Issue.record("The closed conversation must be primed before testing its first open")
      return
    }
    await coordinator.buildItemsTask?.value
    prime.releaseOwnership()

    var activeStore: PersistenceStore = store
    let timeline = ChatTimeline(role: .interactive)
    timeline.stageOpen(.channel(channel))
    timeline.bind(coordinator, dataStore: { activeStore }, senderTables: { .empty }, postApply: nil)
    try #require(timeline.items.isEmpty == false)
    try #require(timeline.firstSnapshot == .withhold)

    let cancelled = await Task { @MainActor in
      withUnsafeCurrentTask { $0?.cancel() }
      let outcome = await timeline.open(.channel(channel), populateMode: .refreshWindow)
      if case .cancelled = outcome { return true }
      return false
    }.value

    try #require(cancelled)
    #expect(timeline.firstSnapshot == .withhold,
            "A cancelled first open must not present cached items at the bottom before its retry")

    switch retry {
    case .loaded:
      break
    case .failed:
      activeStore = RustDataStore(host: nil)
    case .noUnread:
      try await store.clearChannelUnreadCount(channelID: channel.id)
    }
    let retryOutcome = await timeline.open(.channel(channel), populateMode: .refreshWindow)
    switch (retry, retryOutcome) {
    case (.loaded, .loaded), (.noUnread, .loaded), (.failed, .failed):
      break
    default:
      Issue.record("The retry must reach its expected terminal outcome")
      return
    }
    await coordinator.buildItemsTask?.value
    switch retry {
    case .loaded:
      let dividerID = try #require(timeline.bake.newMessagesDividerMessageID)
      #expect(timeline.firstSnapshot == .present(target: dividerID))
      timeline.consumeAnchor()

      let settledSnapshot = timeline.firstSnapshot
      let refreshCancelled = await Task {
        withUnsafeCurrentTask { $0?.cancel() }
        let outcome = await timeline.open(.channel(channel), populateMode: .refreshWindow)
        if case .cancelled = outcome { return true }
        return false
      }.value
      #expect(refreshCancelled)
      #expect(timeline.firstSnapshot == settledSnapshot)
    case .failed, .noUnread:
      #expect(timeline.firstSnapshot == .present(target: nil))
    }
  }

  @Test(arguments: [false, true])
  func `unbound entry settles only when its task has not been cancelled`(cancelled: Bool) async {
    let channel = makeChannel(radioID: UUID())
    let timeline = ChatTimeline(role: .interactive)
    timeline.stageOpen(.channel(channel))
    await Task {
      if cancelled {
        withUnsafeCurrentTask { $0?.cancel() }
      }
      let outcome = await timeline.open(.channel(channel), populateMode: .refreshWindow)
      switch (cancelled, outcome) {
      case (true, .cancelled), (false, .unavailable):
        break
      default:
        Issue.record("Cancelled entry must be distinguished from an unavailable writer")
      }
    }.value

    #expect(timeline.firstSnapshot == (cancelled ? .withhold : .present(target: nil)))
  }

  private func makeChannel(radioID: UUID) -> ChannelDTO {
    ChannelDTO(
      id: UUID(), radioID: radioID, index: Metrics.channelIndex, name: "Fixture", secret: Data(),
      isEnabled: true, lastMessageDate: nil, unreadCount: Metrics.unreadCount
    )
  }
}
