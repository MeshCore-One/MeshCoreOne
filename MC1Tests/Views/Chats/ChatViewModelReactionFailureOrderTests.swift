import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("ChatViewModel failed reaction ordering")
@MainActor
struct ChatViewModelReactionFailureOrderTests {
  private static let baseTimestamp: UInt32 = 1_700_000_000
  private static let olderRowRemainder = 3
  private static let emoji = "👀"
  private static let senderName = "Melody"

  @Test(arguments: [false, true], LoadedWindow.allCases)
  private func `failed outgoing reaction surfaces without mutating message order or paging counts`(
    isChannel: Bool, window: LoadedWindow
  ) async throws {
    let environment = try await makeEnvironment(isChannel: isChannel, window: window)
    let viewModel = environment.viewModel
    if window != .firstPage {
      await viewModel.loadOlderMessages()
    }
    await viewModel.coordinator?.buildItemsTask?.value
    let rawCount = viewModel.totalFetchedCount
    let expected = Array(environment.history.suffix(rawCount))
    let oldestVisibleID = try #require(viewModel.messages.first?.id)
    #expect(rawCount == (window == .firstPage ? environment.history.count : ChatCoordinator.pageSize * 2))
    expectChronologicalMessages(viewModel, expected: expected, rawCount: rawCount)
    #expect(viewModel.failedOutgoingReactions.isEmpty)

    let failedReaction = ReactionDTO(
      id: UUID(),
      messageID: environment.target.id,
      emoji: Self.emoji,
      senderName: "Test Radio",
      messageHash: "deadbeef",
      rawText: "r:deadbeef:\(Self.emoji)",
      receivedAt: Date(timeIntervalSince1970: TimeInterval(environment.target.timestamp + 1)),
      contactID: environment.target.contactID,
      radioID: environment.target.radioID,
      status: .outgoingFailed,
      failureSeen: false
    )
    try await environment.store.saveReaction(failedReaction)

    await viewModel.handle(.reactionStatusResolved(
      reactionID: failedReaction.id,
      messageID: environment.target.id,
      status: .outgoingFailed,
      summary: [],
      contactID: environment.target.contactID,
      channelID: environment.target.channelID
    ))

    expectChronologicalMessages(viewModel, expected: expected, rawCount: rawCount)
    #expect(viewModel.messagesByID[oldestVisibleID] != nil)
    #expect(viewModel.failedOutgoingReactions.map(\.id) == [failedReaction.id])
    #expect(viewModel.sendErrorMessage == L10n.Chats.Chats.Alert.UnableToSend.message)

    await viewModel.handle(.reactionDeleted(
      reactionID: failedReaction.id,
      messageID: environment.target.id,
      summary: [],
      contactID: environment.target.contactID,
      channelID: environment.target.channelID
    ))
    #expect(viewModel.failedOutgoingReactions.isEmpty)

    if window != .firstPage {
      #expect(viewModel.hasMoreMessages)
      await viewModel.loadOlderMessages()
      await viewModel.coordinator?.buildItemsTask?.value
      expectChronologicalMessages(viewModel, expected: environment.history, rawCount: environment.history.count)
      #expect(viewModel.hasMoreMessages == false)
    }
  }

  private func expectChronologicalMessages(_ viewModel: ChatViewModel, expected: [MessageDTO], rawCount: Int) {
    #expect(viewModel.messages.map(\.id) == expected.map(\.id))
    #expect(viewModel.items.map(\.id) == expected.map(\.id))
    #expect(viewModel.messages.map(\.sortDate) == viewModel.messages.map(\.sortDate).sorted())
    #expect(viewModel.totalFetchedCount == rawCount)
  }

  private func makeEnvironment(isChannel: Bool, window: LoadedWindow) async throws -> Environment {
    let store = try PersistenceStore(modelContainer: PersistenceStore.createContainer(inMemory: true))
    let radioID = UUID()
    let viewModel = ChatViewModel()
    viewModel.configureForTesting(dependencies: .testDefaults(
      dataStore: { store }, connectionState: { .ready }, currentRadioID: { radioID }
    ))
    let contactID: UUID?
    let channelID: UUID?
    let conversationID: ChatConversationID
    if isChannel {
      let channel = ChannelDTO(
        id: UUID(), radioID: radioID, slotIndex: 0, name: "test",
        secret: Data(repeating: 1, count: 16), isEnabled: true,
        lastMessageDate: nil, unreadCount: 0
      )
      try await store.saveChannel(channel)
      viewModel.currentChannel = channel
      contactID = nil
      channelID = channel.id
      conversationID = .channel(radioID: radioID, channelID: channel.id)
    } else {
      let contact = ContactDTO(
        id: UUID(), radioID: radioID, publicKey: Data(repeating: 2, count: 32),
        name: Self.senderName, typeRawValue: ContactType.chat.rawValue, flags: 0,
        outPathLength: 0, outPath: Data(), lastAdvertTimestamp: 0,
        latitude: 0, longitude: 0, lastModified: 0, lastHeardTimestamp: nil,
        nickname: nil, isBlocked: false, isMuted: false, isFavorite: false,
        lastMessageDate: nil, unreadCount: 0
      )
      try await store.saveContact(contact)
      viewModel.currentContact = contact
      contactID = contact.id
      channelID = nil
      conversationID = .dm(radioID: radioID, contactID: contact.id)
    }

    let olderCount = switch window {
    case .firstPage: 0
    case .paged: ChatCoordinator.pageSize * 2 + Self.olderRowRemainder
    case .boundary: Self.olderRowRemainder
    }
    var history: [MessageDTO] = []
    for index in 0..<olderCount {
      history.append(makeIncoming(
        radioID: radioID, contactID: contactID, channelID: channelID,
        text: "Message \(index)", timestamp: Self.baseTimestamp + UInt32(index)
      ))
    }
    let target = makeIncoming(
      radioID: radioID, contactID: contactID, channelID: channelID,
      text: "Reaction target", timestamp: Self.baseTimestamp + UInt32(olderCount)
    )
    history.append(target)
    let newerCount = window == .boundary ? ChatCoordinator.pageSize * 2 : 2
    for index in 1...newerCount {
      history.append(makeIncoming(
        radioID: radioID, contactID: contactID, channelID: channelID,
        text: "Newer message \(index)", timestamp: target.timestamp + UInt32(index)
      ))
    }
    for message in history {
      try await store.saveMessage(message)
    }
    viewModel.bindTestCoordinator(ChatCoordinator(conversationID: conversationID, dataStore: store))
    if let channel = viewModel.currentChannel {
      await viewModel.loadChannelMessages(for: channel, populateMode: .replace)
    } else if let contact = viewModel.currentContact {
      await viewModel.loadMessages(for: contact, populateMode: .replace)
    }
    return Environment(viewModel: viewModel, store: store, target: target, history: history)
  }

  private func makeIncoming(
    radioID: UUID, contactID: UUID?, channelID: UUID?, text: String, timestamp: UInt32
  ) -> MessageDTO {
    MessageDTO.testFixture(
      radioID: radioID, contactID: contactID, channelID: channelID,
      text: text, timestamp: timestamp,
      createdAt: Date(timeIntervalSince1970: TimeInterval(timestamp)),
      direction: .incoming,
      status: .delivered,
      senderNodeName: channelID != nil ? Self.senderName : nil
    )
  }

  private struct Environment {
    let viewModel: ChatViewModel
    let store: PersistenceStore
    let target: MessageDTO
    let history: [MessageDTO]
  }

  private enum LoadedWindow: CaseIterable, Sendable {
    case firstPage
    case paged
    case boundary
  }
}
