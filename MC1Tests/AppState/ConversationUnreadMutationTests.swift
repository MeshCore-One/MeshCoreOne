import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Conversation unread mutations", .timeLimit(.minutes(1)))
@MainActor
struct ConversationUnreadMutationTests {
  enum Kind: Sendable { case direct, channel, room }

  struct LevelChange: Sendable {
    let kind: Kind
    let from: NotificationLevel
    let to: NotificationLevel
    let expected: Int
  }

  @Test
  func `DM deletion publishes zero and preserves the contact`() async throws {
    let fixture = try await Fixture(kind: .direct)
    defer { fixture.shutdown() }
    try #require(try await fixture.store.fetchMessages(radioID: fixture.contact.radioID, contactID: fixture.contact.id).count == 3)

    fixture.viewModel.removeConversation(fixture.conversation)
    try await fixture.viewModel.deleteDirectConversation(for: fixture.contact)
    fixture.viewModel.confirmDirectRemoval(fixture.contact)
    await fixture.viewModel.requestConversationReload()?.value
    await fixture.finishEvents()

    #expect(fixture.viewModel.allConversations.isEmpty)
    #expect(try await fixture.store.fetchMessages(radioID: fixture.contact.radioID, contactID: fixture.contact.id).isEmpty)
    let contact = try #require(try await fixture.store.fetchContact(id: fixture.contact.id))
    #expect(contact.unreadCount == 0)
    #expect(contact.lastMessageDate == nil)
    #expect(fixture.recorder.publications == [3, 0])
    #expect(fixture.recorder.badges == [0])
  }

  @Test(arguments: [
    LevelChange(kind: .direct, from: .all, to: .muted, expected: 0),
    LevelChange(kind: .channel, from: .all, to: .mentionsOnly, expected: 1),
    LevelChange(kind: .room, from: .muted, to: .all, expected: 3)
  ])
  func `notification levels publish persisted preference-aware totals`(change: LevelChange) async throws {
    let fixture = try await Fixture(kind: change.kind, level: change.from)
    defer { fixture.shutdown() }
    let initial = fixture.recorder.publications

    await fixture.viewModel.setNotificationLevel(fixture.conversation, level: change.to)
    await fixture.finishEvents()

    #expect(await fixture.total() == change.expected)
    #expect(fixture.viewModel.liveConversation(id: fixture.conversation.id)?.notificationLevel == change.to)
    #expect(fixture.recorder.publications == initial + [change.expected])
    #expect(fixture.recorder.badges == [change.expected])
  }
}
