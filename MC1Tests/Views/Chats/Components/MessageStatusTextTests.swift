@testable import MC1
@testable import MC1Services
import Testing

@Suite("Message status text")
struct MessageStatusTextTests {
  private func makeFooter(
    status: MessageStatus,
    isChannelMessage: Bool,
    showStatusRow: Bool = true,
    heardRepeats: Int = 0,
    retryAttempt: Int = 0,
    maxRetryAttempts: Int = 0
  ) -> MessageFooter {
    MessageFooter(
      showHop: false,
      hopCount: 0,
      formattedPath: nil,
      regionToShow: nil,
      sendTimeToShow: nil,
      sendTimeWasCorrected: false,
      showStatusRow: showStatusRow,
      status: status,
      isChannelMessage: isChannelMessage,
      heardRepeats: heardRepeats,
      retryAttempt: retryAttempt,
      maxRetryAttempts: maxRetryAttempts,
      sendCount: 1
    )
  }

  /// A DM `.sent` only means the radio queued the packet; it must read as
  /// in-progress so the user never sees a settled "Sent" that later fails.
  @Test
  func `DM .sent renders as Sending`() {
    let text = MessageStatusText.text(for: makeFooter(status: .sent, isChannelMessage: false))
    #expect(text == L10n.Chats.Chats.Message.Status.sending)
  }

  /// A channel broadcast has no ACK, so `.sent` is its terminal success state.
  @Test
  func `Channel .sent renders as Sent`() {
    let text = MessageStatusText.text(for: makeFooter(status: .sent, isChannelMessage: true))
    #expect(text == L10n.Chats.Chats.Message.Status.sent)
  }

  @Test
  func `DM .delivered still renders as Delivered`() {
    let text = MessageStatusText.text(for: makeFooter(status: .delivered, isChannelMessage: false))
    #expect(text == L10n.Chats.Chats.Message.Status.delivered)
  }

  @Test
  func `DM .failed still renders as Failed`() {
    let text = MessageStatusText.text(for: makeFooter(status: .failed, isChannelMessage: false))
    #expect(text == L10n.Chats.Chats.Message.Status.failed)
  }

  /// VoiceOver reads this in place of the bubble's chips, so it must carry the count and "No ACK".
  @Test
  func `DM .failed after being heard announces No ACK and the repeat count`() {
    let text = MessageStatusText.text(for: makeFooter(status: .failed, isChannelMessage: false, heardRepeats: 3))
    #expect(text.contains(L10n.Chats.Chats.Message.Status.failed))
    #expect(text.contains(L10n.Chats.Chats.Message.Status.noAck))
    #expect(text.contains("3 \(L10n.Chats.Chats.Message.Repeat.plural)"))
  }

  @Test
  func `No ACK shows only on a failed outgoing DM that was heard`() {
    #expect(makeFooter(status: .failed, isChannelMessage: false, heardRepeats: 1).showsNoAck)
    #expect(!makeFooter(status: .failed, isChannelMessage: false, heardRepeats: 0).showsNoAck)
    #expect(!makeFooter(status: .failed, isChannelMessage: true, heardRepeats: 1).showsNoAck)
    #expect(!makeFooter(status: .failed, isChannelMessage: false, showStatusRow: false, heardRepeats: 1).showsNoAck)
    for status in [MessageStatus.pending, .sending, .sent, .retrying, .delivered] {
      #expect(!makeFooter(status: status, isChannelMessage: false, heardRepeats: 1).showsNoAck)
    }
  }

  @Test(arguments: [
    (0, 7, 2, 8),
    (6, 7, 8, 8),
    (1, 2, 3, 3),
  ])
  func `DM retry progress includes the initial send in both counts`(
    retryAttempt: Int,
    maxRetryAttempts: Int,
    attempt: Int,
    total: Int
  ) {
    let footer = makeFooter(
      status: .retrying,
      isChannelMessage: false,
      retryAttempt: retryAttempt,
      maxRetryAttempts: maxRetryAttempts
    )
    #expect(MessageStatusText.text(for: footer) == L10n.Chats.Chats.Message.Status.retryingAttempt(attempt, total))
  }
}
