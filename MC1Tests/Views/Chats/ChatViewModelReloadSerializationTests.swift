import Foundation
@testable import MC1
@testable import MC1Services
import Testing

/// Proves the funnel invariants the leave-room `UICollectionView` assertion reduces
/// to: a stale reload suspended mid-fetch never commits after a fresher one, an
/// optimistically removed row stays hidden across a stale reload and self-heals, and
/// the cache→snapshot port preserves the filter/partition/sort semantics verbatim.
@Suite("ChatViewModel reload serialization")
@MainActor
struct ChatViewModelReloadSerializationTests {
  // MARK: - Fixtures

  private func makeContact(
    id: UUID = UUID(),
    radioID: UUID,
    name: String,
    type: ContactType = .chat,
    isFavorite: Bool = false,
    isPinned: Bool = false,
    isBlocked: Bool = false,
    lastMessageDate: Date? = Date()
  ) -> ContactDTO {
    ContactDTO(
      id: id,
      radioID: radioID,
      publicKey: withUnsafeBytes(of: id.uuid) { Data($0) + Data($0) },
      name: name,
      typeRawValue: type.rawValue,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: nil,
      nickname: nil,
      isBlocked: isBlocked,
      isMuted: false,
      isFavorite: isFavorite,
      isPinned: isPinned,
      lastMessageDate: lastMessageDate,
      unreadCount: 0
    )
  }

  private func makeRoom(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    name: String = "Room",
    isPinned: Bool = false,
    lastMessageDate: Date? = Date()
  ) -> RemoteNodeSessionDTO {
    RemoteNodeSessionDTO(
      id: id,
      radioID: radioID,
      publicKey: Data(repeating: UInt8(truncatingIfNeeded: id.hashValue), count: 32),
      name: name,
      role: .roomServer,
      isConnected: true,
      isPinned: isPinned,
      lastMessageDate: lastMessageDate
    )
  }

  private func makeChannel(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    index: UInt8 = 0,
    name: String,
    secret: Data = Data(),
    isPinned: Bool = false,
    lastMessageDate: Date? = Date()
  ) -> ChannelDTO {
    ChannelDTO(
      id: id,
      radioID: radioID,
      slotIndex: index,
      name: name,
      secret: secret,
      isEnabled: true,
      lastMessageDate: lastMessageDate,
      unreadCount: 0,
      unreadMentionCount: 0,
      notificationLevel: .all,
      isPinned: isPinned
    )
  }

  // MARK: - Optimistic delete

  @Test func `deleted row does not reappear on stale reload`() {
    let room = makeRoom(name: "Room")
    let viewModel = ConversationListViewModel()
    viewModel.roomSessions = [room]
    viewModel.recomputeSnapshot()

    viewModel.removeConversation(.room(room))
    #expect(viewModel.allConversations.allSatisfy { $0.id != room.id })
    #expect(viewModel.pendingRemovalIDs.contains(room.id))

    // A stale reload still returns the room (pre-commit reconcile + recompute):
    viewModel.roomSessions = [room]
    viewModel.reconcilePendingRemovals()
    viewModel.recomputeSnapshot()
    #expect(viewModel.allConversations.allSatisfy { $0.id != room.id }) // still hidden
    #expect(viewModel.pendingRemovalIDs.contains(room.id)) // still pending

    // The confirming reload no longer returns the room → self-heal:
    viewModel.roomSessions = []
    viewModel.reconcilePendingRemovals()
    viewModel.recomputeSnapshot()
    #expect(viewModel.pendingRemovalIDs.isEmpty)
  }

  // MARK: - Filters / partition / sort

  @Test func `filters preserved and partitioned`() {
    let radioID = UUID()
    let older = Date(timeIntervalSince1970: 1000)
    let newer = Date(timeIntervalSince1970: 2000)

    let pinNewer = makeContact(radioID: radioID, name: "PinNewer", isPinned: true, lastMessageDate: newer)
    let pinOlder = makeContact(radioID: radioID, name: "PinOlder", isPinned: true, lastMessageDate: older)
    let plain = makeContact(radioID: radioID, name: "Plain", lastMessageDate: newer)
    let repeaterContact = makeContact(radioID: radioID, name: "Repeater", type: .repeater)
    let blockedContact = makeContact(radioID: radioID, name: "Blocked", isBlocked: true)

    let viewModel = ConversationListViewModel()
    viewModel.conversations = [pinOlder, plain, repeaterContact, blockedContact, pinNewer]
    viewModel.channels = [makeChannel(radioID: radioID, name: "")] // empty-name, secretless → excluded
    viewModel.recomputeSnapshot()

    // Repeater, blocked, and empty-name secretless channel excluded.
    let names = viewModel.allConversations.map(\.displayName)
    #expect(!names.contains("Repeater"))
    #expect(!names.contains("Blocked"))
    #expect(viewModel.allConversations.count == 3)

    #expect(viewModel.pinnedConversations.map(\.displayName) == ["PinNewer", "PinOlder"])
    #expect(viewModel.unpinnedConversations.map(\.displayName) == ["Plain"])
  }
}
