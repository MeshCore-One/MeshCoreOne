import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Synchronization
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
    let session = RoomMembershipDTO(
      radioID: radioID,
      publicKey: Data(repeating: 0xCC, count: 32),
      name: "Offline Room",
      isConnected: false
    )
    try await store.saveRoomMembershipDTO(session)

    let messageID = UUID()
    try await store.saveRoomMessage(RoomMessageDTO(
      id: messageID,
      roomMembershipID: session.id,
      author: .remote(prefix: Data([0xAA, 0xBB, 0xCC, 0xDD])),
      authorName: "Alice",
      text: "Saved offline message",
      timestamp: 1_700_000_000,
      createdAt: Date(timeIntervalSince1970: 1_700_000_000),
      status: .received,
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
    let session = RoomMembershipDTO(
      radioID: radioID,
      publicKey: Data(repeating: 0xEE, count: 32),
      name: "Error Recovery Room",
      isConnected: false
    )
    try await liveStore.saveRoomMembershipDTO(session)

    let savedID = UUID()
    try await liveStore.saveRoomMessage(RoomMessageDTO(
      id: savedID,
      roomMembershipID: session.id,
      author: .remote(prefix: Data([0xAA, 0xBB, 0xCC, 0xDD])),
      authorName: "Alice",
      text: "Recovered",
      timestamp: 1_700_000_030,
      createdAt: Date(timeIntervalSince1970: 1_700_000_030),
      status: .received,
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

  @Test
  func `hasInlineMedia false makes zero media-decoder calls while true prebakes off MainActor`() async throws {
    let store = try makeStore()
    let radioID = UUID()
    let session = RoomMembershipDTO(
      radioID: radioID,
      publicKey: Data(repeating: 0xAA, count: 32),
      name: "Media Prebake Room",
      isConnected: false
    )
    try await store.saveRoomMembershipDTO(session)

    let raster = MCOImageRaster(width: 2, height: 2, profile: 0, pixels: [0, 1, 1, 0])
    let im4Text = try MCOImageCodec.encodeRaster(raster, transport: .direct, senderNameByteCount: 0, nonce: 11).text
    let sq1Text = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""

    let plainMsg = RoomMessageDTO(
      roomMembershipID: session.id,
      author: .remote(prefix: Data([0x11, 0x22, 0x33, 0x44])),
      authorName: "Alice",
      text: "Plain message without inline media",
      timestamp: 1_700_000_100,
      hasInlineMedia: false
    )
    try await store.saveRoomMessage(plainMsg)

    let flaggedFalseMsg = RoomMessageDTO(
      roomMembershipID: session.id,
      author: .remote(prefix: Data([0x11, 0x22, 0x33, 0x44])),
      authorName: "Alice",
      text: "im4:fake sq1:fake",
      timestamp: 1_700_000_110,
      hasInlineMedia: false
    )

    struct CallLog: Sendable {
      var mcoCalls = 0
      var seqCalls = 0
      var calledOnMain = false
    }
    let log = Mutex(CallLog())
    let spyDecoders = MessageMediaDecoders(
      decodeMCOImageText: { text in
        let onMain = Thread.isMainThread
        log.withLock {
          $0.mcoCalls += 1
          $0.calledOnMain = $0.calledOnMain || onMain
        }
        return MCOImageCodec.content(from: text)
      },
      decodeMCOImageBytes: { MCOImageCodec.decode(bytes: $0) },
      parseMeshSeqText: { text in
        let onMain = Thread.isMainThread
        log.withLock {
          $0.seqCalls += 1
          $0.calledOnMain = $0.calledOnMain || onMain
        }
        return MeshSeqCodec.parsedSequenceMessage(from: text)
      },
      parseMeshSeqBytes: { MeshSeqCodec.parsedSequenceMessage(fromBytes: $0) }
    )

    let viewModel = RoomConversationViewModel(mediaDecoders: spyDecoders)
    viewModel.configure(
      roomServerService: { nil },
      dataStore: { store },
      syncCoordinator: { nil },
      notificationService: { nil }
    )

    await viewModel.loadMessages(for: session)
    viewModel.appendMessageIfNew(flaggedFalseMsg)
    viewModel.refreshTiledRows()

    let afterPlain = log.withLock { $0 }
    #expect(afterPlain.mcoCalls == 0)
    #expect(afterPlain.seqCalls == 0)
    #expect(viewModel.tiledRows.count == 2)

    let imageMsg = RoomMessageDTO(
      roomMembershipID: session.id,
      author: .remote(prefix: Data([0x11, 0x22, 0x33, 0x44])),
      authorName: "Alice",
      text: im4Text,
      timestamp: 1_700_000_120,
      hasInlineMedia: true
    )
    let seqMsg = RoomMessageDTO(
      roomMembershipID: session.id,
      author: .remote(prefix: Data([0x11, 0x22, 0x33, 0x44])),
      authorName: "Alice",
      text: sq1Text,
      timestamp: 1_700_000_130,
      hasInlineMedia: true
    )

    viewModel.appendMessageIfNew(imageMsg)
    await viewModel.mediaPrebakeTask?.value
    viewModel.appendMessageIfNew(seqMsg)
    await viewModel.mediaPrebakeTask?.value

    let afterInline = log.withLock { $0 }
    #expect(!afterInline.calledOnMain)
    #expect(afterInline.mcoCalls == 2)
    #expect(afterInline.seqCalls == 1)

    let imageRow = try #require(viewModel.tiledRows.first { $0.id == imageMsg.id })
    #expect(imageRow.mcoImage == .raster(raster))
    let seqRow = try #require(viewModel.tiledRows.first { $0.id == seqMsg.id })
    #expect(seqRow.meshSeqs.count == 1)

    viewModel.refreshTiledRows()
    let afterCachedRefresh = log.withLock { $0 }
    #expect(afterCachedRefresh.mcoCalls == afterInline.mcoCalls)
    #expect(afterCachedRefresh.seqCalls == afterInline.seqCalls)
  }

  @Test
  func `RoomMessageActionAvailability derives actions from RoomPostAuthor`() {
    let session = RoomMembershipDTO(
      radioID: UUID(),
      publicKey: Data(repeating: 0x10, count: 32),
      name: "Room",
      isConnected: true,
      permissionLevel: .readWrite
    )
    let selfMsg = RoomMessageDTO(
      roomMembershipID: session.id,
      author: .selfLocal,
      authorName: "Me",
      text: "hi",
      timestamp: 1
    )
    let selfAvailability = RoomMessageActionAvailability(message: selfMsg, canPost: session.canPost)
    #expect(!selfAvailability.canReply)
    #expect(!selfAvailability.canSendDM)
    #expect(selfAvailability.canSendAgain)

    let remoteWithPrefix = RoomMessageDTO(
      roomMembershipID: session.id,
      author: .remote(prefix: Data([0x01, 0x02, 0x03, 0x04])),
      authorName: "Alice",
      text: "hi",
      timestamp: 2
    )
    let remoteAvailability = RoomMessageActionAvailability(message: remoteWithPrefix, canPost: session.canPost)
    #expect(remoteAvailability.canReply)
    #expect(remoteAvailability.canSendDM)
    #expect(!remoteAvailability.canSendAgain)

    let remoteWithoutPrefix = RoomMessageDTO(
      roomMembershipID: session.id,
      author: .remote(prefix: nil),
      authorName: "Legacy",
      text: "hi",
      timestamp: 3
    )
    let legacyAvailability = RoomMessageActionAvailability(message: remoteWithoutPrefix, canPost: false)
    #expect(!legacyAvailability.canReply)
    #expect(!legacyAvailability.canSendDM)
    #expect(!legacyAvailability.canSendAgain)
  }

  @Test
  func `loadMessages loads bounded pageSize, loadOlderMessages prepends history, and after direction pages newer`() async throws {
    let store = try makeStore()
    let radioID = UUID()
    let session = RoomMembershipDTO(
      radioID: radioID,
      publicKey: Data(repeating: 0xAB, count: 32),
      name: "Paged Room",
      isConnected: false
    )
    try await store.saveRoomMembershipDTO(session)

    let totalCount = RoomConversationViewModel.pageSize + 15
    var seededIDsOldestFirst: [UUID] = []
    for index in 0..<totalCount {
      let id = UUID()
      seededIDsOldestFirst.append(id)
      try await store.saveRoomMessage(RoomMessageDTO(
        id: id,
        roomMembershipID: session.id,
        author: .remote(prefix: Data([0xAA, 0xBB, 0xCC, 0xDD])),
        authorName: "Alice",
        text: "Room message \(index)",
        timestamp: UInt32(1_700_000_000 + index),
        createdAt: Date(timeIntervalSince1970: TimeInterval(1_700_000_000 + index)),
        status: .received,
        failureSeen: false
      ))
    }

    let viewModel = RoomConversationViewModel()
    viewModel.configure(
      roomServerService: { nil },
      dataStore: { store },
      syncCoordinator: { nil },
      notificationService: { nil }
    )

    await viewModel.loadMessages(for: session)
    #expect(viewModel.messages.count == RoomConversationViewModel.pageSize)
    #expect(viewModel.hasMoreOlder)
    #expect(viewModel.messages.map(\.id) == Array(seededIDsOldestFirst.suffix(RoomConversationViewModel.pageSize)))

    await viewModel.loadOlderMessages()
    #expect(viewModel.messages.count == totalCount)
    #expect(!viewModel.hasMoreOlder)
    #expect(viewModel.messages.map(\.id) == seededIDsOldestFirst)

    let olderPage = try await store.fetchRoomMessageWindowPage(
      radioID: radioID,
      roomMembershipID: session.id,
      direction: .before,
      cursor: nil,
      offset: 10,
      limit: 5
    )
    let newerCursor = try #require(olderPage.newestCursor)
    let newerPage = try await store.fetchRoomMessageWindowPage(
      radioID: radioID,
      roomMembershipID: session.id,
      direction: .after,
      cursor: newerCursor,
      offset: 0,
      limit: 5
    )
    #expect(newerPage.messages.count == 5)
    #expect(newerPage.messages.map(\.id) == Array(seededIDsOldestFirst[(totalCount - 10)..<(totalCount - 5)]))
  }
}
