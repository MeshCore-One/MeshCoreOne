import Foundation
@testable import MC1
@testable import MC1Services
import Testing

/// Verifies that event-stream handling either applies status updates in place
/// (`messageStatusResolved`) or routes through the coordinator's `enqueueReload`
/// chokepoint for events that need a fresh DTO read (`messageResent`,
/// `messageFailed`, `heardRepeatRecorded`, `reactionReceived`, `messageRetrying`).
/// `ChatCoordinator` coalesces concurrent IDs into one load cycle so no
/// ack / retry / fail / heard-repeat / reaction event is dropped during an
/// off-main timeline build.
@Suite("ChatViewModel event-stream guards")
@MainActor
struct ChatViewModelEventGuardTests {
  private func makeMessage(status: MessageStatus = .dmOutgoing(.pending)) -> MessageDTO {
    MessageDTO(
      id: UUID(),
      radioID: UUID(),
      contactID: UUID(),
      channelID: nil,
      text: "hello",
      timestamp: 1000,
      createdAt: Date(timeIntervalSince1970: 1000),
      direction: .outgoing,
      status: status,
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

  @Test
  func `messageStatusResolved applies status in place via the coordinator`() async {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)

    let message = makeMessage()
    _ = coordinator.append(message)

    await viewModel.handle(.messageStatusResolved(messageID: message.id, status: .dmOutgoing(.delivered)))

    #expect(coordinator.messagesByID[message.id]?.status == .dmOutgoing(.delivered))
    #expect(coordinator.reloadInFlight == false,
            "messageStatusResolved no longer schedules a reload — it mutates the DTO in place.")
  }

  @Test
  func `messageStatusResolved with no coordinator is a no-op`() async {
    let viewModel = ChatViewModel()
    // Intentionally leave coordinator unbound to mirror the
    // conversation-list view-model lifecycle.

    await viewModel.handle(.messageStatusResolved(messageID: UUID(), status: .dmOutgoing(.sent)))
    // No assertion needed beyond reaching this line without a crash:
    // the handler must guard on `coordinator != nil`.
  }

  @Test
  func `messageResent schedules a reload via the coordinator`() async {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)

    let message = makeMessage(status: .dmOutgoing(.failed))
    _ = coordinator.append(message)

    #expect(!coordinator.reloadInFlight)
    await viewModel.handle(.messageResent(messageID: message.id))
    #expect(coordinator.reloadInFlight,
            "messageResent must schedule a reload so heardRepeats / sendCount / status refresh together")
  }

  @Test
  func `messageFailed schedules a reload via the coordinator`() async {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)

    let message = makeMessage()
    _ = coordinator.append(message)

    #expect(!coordinator.reloadInFlight)
    await viewModel.handle(.messageFailed(messageID: message.id))
    #expect(coordinator.reloadInFlight,
            "messageFailed must schedule a reload so the bubble re-reads the failed status")
  }

  @Test
  func `heardRepeatRecorded schedules a reload via the coordinator`() async {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)

    let message = makeMessage(status: .dmOutgoing(.sent))
    _ = coordinator.append(message)

    #expect(!coordinator.reloadInFlight)
    await viewModel.handle(.heardRepeatRecorded(messageID: message.id, count: 2))
    #expect(coordinator.reloadInFlight,
            "heardRepeatRecorded must schedule a reload so the bubble re-reads heardRepeats")
  }

  @Test
  func `reactionReceived schedules a reload via the coordinator`() async {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)

    let message = makeMessage(status: .dmOutgoing(.delivered))
    _ = coordinator.append(message)

    #expect(!coordinator.reloadInFlight)
    await viewModel.handle(.reactionReceived(messageID: message.id, summary: "👍 1"))
    #expect(coordinator.reloadInFlight,
            "reactionReceived must schedule a reload so the reaction badge appears")
  }

  @Test
  func `messageStatusResolved does not downgrade .delivered to .sent`() async {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)

    let message = makeMessage()
    _ = coordinator.append(message)

    await viewModel.handle(.messageStatusResolved(messageID: message.id, status: .dmOutgoing(.delivered), roundTripTime: 1500))
    #expect(coordinator.messagesByID[message.id]?.status == .dmOutgoing(.delivered))

    await viewModel.handle(.messageStatusResolved(messageID: message.id, status: .dmOutgoing(.sent)))
    #expect(coordinator.messagesByID[message.id]?.status == .dmOutgoing(.delivered), "Late .sent must not downgrade .delivered")
    #expect(coordinator.messagesByID[message.id]?.roundTripTime == 1500, "Late .sent must not clobber RTT")
  }

  @Test
  func `messageStatusResolved with timestampUpdated schedules a reload and dispatcher forwards flag`() async {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)

    let message = makeMessage()
    _ = coordinator.append(message)

    await viewModel.handle(.messageStatusResolved(
      messageID: message.id,
      status: .dmOutgoing(.sent),
      timestampUpdated: true
    ))
    #expect(coordinator.messagesByID[message.id]?.status == .dmOutgoing(.sent))
    #expect(coordinator.reloadInFlight)

    let id = UUID()
    #expect(
      MessageEventDispatcher.mapMessageStatusEvent(
        .statusResolved(messageID: id, status: .dmOutgoing(.sent), roundTripTime: 120, timestampUpdated: true)
      ) == .messageStatusResolved(messageID: id, status: .dmOutgoing(.sent), roundTripTime: 120, timestampUpdated: true)
    )
    #expect(
      MessageEventDispatcher.mapMessageStatusEvent(
        .statusResolved(messageID: id, status: .dmOutgoing(.sent), roundTripTime: nil, timestampUpdated: false)
      ) == .messageStatusResolved(messageID: id, status: .dmOutgoing(.sent), roundTripTime: nil, timestampUpdated: false)
    )
  }

  /// Guards `appendMessageIfNew` against reading stale `renderState.itemIndexByID`
  /// while an off-main `buildItems()` cycle is in flight.
  @Test
  func `appendMessageIfNew skips a message already present in messagesByID`() {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)

    let message = MessageDTO(
      id: UUID(),
      radioID: UUID(),
      contactID: UUID(),
      channelID: nil,
      text: "hello",
      timestamp: 1000,
      createdAt: Date(timeIntervalSince1970: 1000),
      direction: .outgoing,
      status: .dmOutgoing(.sent),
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

    _ = coordinator.append(message)

    viewModel.appendMessageIfNew(message)

    #expect(viewModel.messages.count == 1,
            "appendMessageIfNew must not duplicate when messagesByID already holds the id")
    #expect(viewModel.messagesByID.count == 1)
  }
}
