import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("RoomConversationViewModel offline load")
@MainActor
struct RoomConversationViewModelOfflineTests {
  private func makeStore() throws -> PersistenceStore {
    let container = try PersistenceStore.createContainer(inMemory: true)
    return PersistenceStore(modelContainer: container)
  }

  @Test
  func `loadMessages falls back to dataStore when roomServerService is nil`() async throws {
    let store = try makeStore()
    let radioID = UUID()
    let session = RemoteNodeSessionDTO(
      radioID: radioID,
      publicKey: Data(repeating: 0xCC, count: 32),
      name: "Offline Room",
      role: .roomServer,
      isConnected: false
    )
    try await store.saveRemoteNodeSessionDTO(session)

    let messageID = UUID()
    try await store.saveRoomMessage(RoomMessageDTO(
      id: messageID,
      sessionID: session.id,
      authorKeyPrefix: Data([0xAA, 0xBB, 0xCC, 0xDD]),
      authorName: "Alice",
      text: "Saved offline message",
      timestamp: 1_700_000_000,
      createdAt: Date(timeIntervalSince1970: 1_700_000_000),
      isFromSelf: false,
      status: .delivered,
      failureSeen: false
    ))

    let viewModel = RoomConversationViewModel()
    viewModel.configure(
      roomServerService: { nil },
      dataStore: { store },
      syncCoordinator: { nil },
      notificationService: { nil }
    )

    await viewModel.loadMessages(for: session)

    #expect(viewModel.hasLoadedOnce)
    #expect(!viewModel.isLoading)
    #expect(!viewModel.lastLoadFailed)
    #expect(viewModel.messages.map(\.id) == [messageID])
    #expect(viewModel.tiledRows.map(\.id) == [messageID])
  }

  @Test
  func `fetch failure sets lastLoadFailed and retry via ensureMessagesLoaded recovers`() async throws {
    let failingContainer = try PersistenceStore.createContainer(inMemory: true)
    let failingStore = PersistenceStore(modelContainer: failingContainer)
    failingContainer.shutdown()

    let liveStore = try makeStore()
    let radioID = UUID()
    let session = RemoteNodeSessionDTO(
      radioID: radioID,
      publicKey: Data(repeating: 0xEE, count: 32),
      name: "Error Recovery Room",
      role: .roomServer,
      isConnected: false
    )
    try await liveStore.saveRemoteNodeSessionDTO(session)

    let savedID = UUID()
    try await liveStore.saveRoomMessage(RoomMessageDTO(
      id: savedID,
      sessionID: session.id,
      authorKeyPrefix: Data([0xAA, 0xBB, 0xCC, 0xDD]),
      authorName: "Alice",
      text: "Recovered",
      timestamp: 1_700_000_030,
      createdAt: Date(timeIntervalSince1970: 1_700_000_030),
      isFromSelf: false,
      status: .delivered,
      failureSeen: false
    ))

    var activeStore: PersistenceStore = failingStore
    let viewModel = RoomConversationViewModel()
    viewModel.configure(
      roomServerService: { nil },
      dataStore: { activeStore },
      syncCoordinator: { nil },
      notificationService: { nil }
    )

    await viewModel.loadMessages(for: session)
    #expect(viewModel.hasLoadedOnce)
    #expect(viewModel.lastLoadFailed)
    #expect(viewModel.errorMessage != nil)
    #expect(viewModel.messages.isEmpty)

    activeStore = liveStore
    await viewModel.ensureMessagesLoaded(for: session)
    #expect(!viewModel.lastLoadFailed)
    #expect(viewModel.errorMessage == nil)
    #expect(viewModel.messages.map(\.id) == [savedID])

    activeStore = failingStore
    await viewModel.loadMessages(for: session)
    #expect(viewModel.lastLoadFailed)
    #expect(viewModel.messages.map(\.id) == [savedID])
  }
}
