import Foundation
@testable import MC1
@testable import MC1Services
import Testing

/// A shared coordinator can retain a previous open's Bake, so readiness must
/// use this open's divider and the current flag-bearing row together.
@Suite("Open-at-divider composition")
@MainActor
struct ChatOpenAtDividerCompositionTests {
  @Test
  func `reopen on a warm coordinator never presents the previous session's divider`() async {
    let staleMessages = (0..<50).map { makeMessage(index: $0) }
    let coordinator = await makeWarmCoordinator(staleMessages: staleMessages, staleUnreadCount: 20)
    let staleDividerID = staleMessages[30].id
    let bakedDividerItemID = coordinator.renderState.items.first { $0.grouping.showNewMessagesDivider }?.id
    #expect(bakedDividerItemID == staleDividerID)

    // Attach without populating so the previous open's page remains cached.
    let reopenedViewModel = ChatViewModel()
    reopenedViewModel.attachCoordinator(coordinator)
    reopenedViewModel.timeline.stageOpen(makeConversation(unreadCount: 1))

    #expect(reopenedViewModel.timeline.firstSnapshot == .withhold)
  }

  @Test
  func `a fresh divider presents only after its baked row is applied`() async {
    let staleMessages = (0..<50).map { makeMessage(index: $0) }
    let coordinator = await makeWarmCoordinator(staleMessages: staleMessages, staleUnreadCount: 20)

    let newMessages = (50..<68).map { makeMessage(index: $0) }
    let currentMessages = staleMessages + newMessages

    // The divider is computed while the coordinator still holds the previous Bake.
    let reopenedViewModel = ChatViewModel()
    reopenedViewModel.attachCoordinator(coordinator)
    reopenedViewModel.timeline.stageOpen(makeConversation(unreadCount: newMessages.count))
    reopenedViewModel.bindTestCoordinator(coordinator)
    reopenedViewModel.bake.computeDividerPosition(
      from: currentMessages,
      lastReadWatermark: Int64(staleMessages.count),
      unreadCount: newMessages.count
    )
    #expect(reopenedViewModel.bake.newMessagesDividerMessageID == newMessages[0].id)

    reopenedViewModel.timeline.completePopulate(.loaded)

    #expect(reopenedViewModel.timeline.firstSnapshot == .withhold)
    coordinator.seedMessages(currentMessages)
    reopenedViewModel.buildItems()
    await coordinator.buildItemsTask?.value

    #expect(reopenedViewModel.timeline.firstSnapshot == .present(target: newMessages[0].id))
  }

  @Test
  func `a warm page containing the divider message but baked without the divider withholds`() async {
    // Prior bake had no unread backlog, so items carry no divider flag even
    // though this open treats those messages as unread.
    let staleMessages = (0..<50).map { makeMessage(index: $0) }
    let coordinator = await makeWarmCoordinator(staleMessages: staleMessages, staleUnreadCount: 0)
    #expect(!coordinator.renderState.items.contains { $0.grouping.showNewMessagesDivider })

    let reopenedViewModel = ChatViewModel()
    reopenedViewModel.attachCoordinator(coordinator)
    reopenedViewModel.timeline.stageOpen(makeConversation(unreadCount: 8))
    reopenedViewModel.bindTestCoordinator(coordinator)
    reopenedViewModel.bake.computeDividerPosition(
      from: staleMessages,
      lastReadWatermark: 42,
      unreadCount: 8
    )
    #expect(reopenedViewModel.bake.newMessagesDividerMessageID == staleMessages[42].id)

    #expect(reopenedViewModel.timeline.firstSnapshot == .withhold)
  }

  @Test
  func `computeDividerPosition falls back to lastReadSortDate and lastReadMessageID when lastReadWatermark is nil`() {
    let messages = (0..<10).map { makeMessage(index: $0) }
    let viewModel = ChatViewModel()
    let lastRead = messages[6]
    viewModel.bake.computeDividerPosition(
      from: messages,
      lastReadWatermark: nil,
      lastReadSortDate: lastRead.sortDate,
      lastReadMessageID: lastRead.id,
      unreadCount: 3
    )
    #expect(viewModel.bake.newMessagesDividerMessageID == messages[7].id)
  }
}

private func makeConversation(unreadCount: Int) -> ChatConversationType {
  .channel(ChannelDTO(
    id: UUID(), radioID: UUID(), slotIndex: 1, name: "Fixture", secret: Data(),
    isEnabled: true, lastMessageDate: nil, unreadCount: unreadCount
  ))
}

/// A coordinator carrying a previous session's fully baked page, including its
/// "New Messages" divider, built through the real bake path.
@MainActor
private func makeWarmCoordinator(
  staleMessages: [MessageDTO],
  staleUnreadCount: Int
) async -> ChatCoordinator {
  let coordinator = ChatCoordinator.makeTestFixture()
  let previousSession = ChatViewModel()
  previousSession.bindTestCoordinator(coordinator)
  coordinator.seedMessages(staleMessages)
  previousSession.bake.computeDividerPosition(
    from: staleMessages,
    lastReadWatermark: staleUnreadCount > 0 ? Int64(max(0, staleMessages.count - staleUnreadCount)) : Int64(staleMessages.count),
    unreadCount: staleUnreadCount
  )
  previousSession.buildItems()
  await coordinator.buildItemsTask?.value
  coordinator.markLoadedFixture()
  return coordinator
}

private func makeMessage(index: Int) -> MessageDTO {
  let timestamp = UInt32(1_700_000_000 + index * 60)
  return MessageDTO(
    id: UUID(),
    admittedSeq: Int64(index + 1),
    radioID: UUID(),
    contactID: UUID(),
    channelID: nil,
    text: "message \(index)",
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
