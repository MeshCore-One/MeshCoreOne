import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Conversation unread refresh")
@MainActor
struct ConversationUnreadRefreshTests {
  @Test
  func `live activity counts all conversation kinds on only its radio`() async throws {
    var publications: [Int] = []
    let radioID = UUID()
    let harness = try await ConnectedAppTestHarness(
      preSeededRadioID: radioID,
      conversationUnreadOperations: .init(
        shouldPublish: { _ in true },
        read: AppState.ConversationUnreadOperations.live.read,
        publish: { _, count in publications.append(count) }
      )
    )
    defer { Task { await harness.close() } }
    let appState = harness.appState
    let store = harness.manager.persistenceStore
    let contact = makeContact(radioID: radioID, byte: 0x31, unreadCount: 2)
    try await store.saveContact(contact)
    await harness.radio.setContact(meshContact(from: contact))
    try await store.saveContact(makeContact(radioID: UUID(), byte: 0x32, unreadCount: 7))
    let channel = ChannelDTO(
      id: UUID(), radioID: radioID, slotIndex: 1, name: "Channel", secret: Data(repeating: 0x41, count: 16), isEnabled: true,
      lastMessageDate: Date(), unreadCount: 3, notificationLevel: .all
    )
    try await store.saveChannel(channel)
    await harness.radio.setChannel(index: 1, name: channel.name, secret: channel.secret)
    try await store.saveRemoteNodeSessionDTO(RemoteNodeSessionDTO(
      radioID: radioID, publicKey: Data(repeating: 0xCD, count: 32), name: "Room",
      role: .roomServer, unreadCount: 5, notificationLevel: .all
    ))
    _ = try await harness.connect()
    appState.syncDataEventsTask?.cancel()
    appState.advertisementEventsTask?.cancel()
    await appState.unreadRefreshTask?.value
    publications.removeAll()

    await appState.refreshConversations().value

    #expect(publications == [10])
  }

  @Test(arguments: [0, 1, 2])
  func `old count cannot publish after a newer refresh or owner replacement`(replacement: Int) async throws {
    let arrived = Gate()
    let resume = Gate()
    var gateArmed = false
    var publications: [Int] = []
    let operations = AppState.ConversationUnreadOperations(
      shouldPublish: { _ in true },
      read: { store, radioID in
        let count = await AppState.ConversationUnreadOperations.live.read(store, radioID)
        if gateArmed {
          gateArmed = false
          await arrived.open()
          await resume.wait()
        }
        return count
      },
      publish: { _, count in publications.append(count) }
    )
    let radioID = UUID()
    let harness = try await ConnectedAppTestHarness(
      preSeededRadioID: radioID,
      conversationUnreadOperations: operations
    )
    defer { Task { await harness.close() } }
    let appState = harness.appState
    let store = harness.manager.persistenceStore
    let contact = makeContact(radioID: radioID, byte: 0x41, unreadCount: 7)
    try await store.saveContact(contact)
    await harness.radio.setContact(meshContact(from: contact))
    _ = try await harness.connect()
    appState.syncDataEventsTask?.cancel()
    appState.advertisementEventsTask?.cancel()
    await appState.unreadRefreshTask?.value
    publications.removeAll()
    let baseVersion = appState.conversationsVersion
    gateArmed = true
    let old = appState.refreshConversations()
    await arrived.wait()

    if replacement == 0 {
      try await store.setContactReadState(contact.id, isRead: true)
      await appState.refreshConversations().value
      await resume.open()
      await old.value
      #expect(publications == [0])
    } else {
      let nextRadioID = replacement == 1 ? UUID() : radioID
      try await store.setContactReadState(contact.id, isRead: true)
      _ = await harness.manager.disconnect(reason: .userInitiated)
      if replacement == 1 {
        let nextKey = Data(repeating: 0x99, count: 32)
        let nextDeviceID = UUID()
        try await store.saveDevice(DeviceDTO.testFixture(
          radioID: nextRadioID,
          publicKey: nextKey,
          nodeName: "Next",
          connectionMethods: [.bluetooth(peripheralUUID: nextDeviceID, displayName: "Next")]
        ))
        let nextContact = makeContact(radioID: nextRadioID, byte: 0x42, unreadCount: 2)
        try await store.saveContact(nextContact)
        await harness.radio.setContact(meshContact(from: nextContact))
        await harness.radio.configureSelfInfo(publicKey: nextKey, forDeviceID: nextDeviceID, nodeName: "Next")
        _ = try await harness.manager.connect(to: nextDeviceID, forceReconnect: true)
      } else {
        let nextContact = makeContact(radioID: nextRadioID, byte: 0x42, unreadCount: 2)
        try await store.saveContact(nextContact)
        await harness.radio.setContact(meshContact(from: nextContact))
        _ = try await harness.connect(forceReconnect: true)
      }
      appState.syncDataEventsTask?.cancel()
      appState.advertisementEventsTask?.cancel()
      if appState.unreadRefreshTask != old {
        await appState.unreadRefreshTask?.value
      }
      publications.removeAll()
      await resume.open()
      await old.value
      #expect(publications.isEmpty)
      await appState.refreshConversations().value
      #expect(publications == [2])
    }
    #expect(appState.conversationsVersion >= baseVersion + 2)
  }

  @Test
  func `refreshConversations skips unread store read when live activity is inactive`() async throws {
    var reads = 0
    var publications: [Int] = []
    let radioID = UUID()
    let harness = try await ConnectedAppTestHarness(
      preSeededRadioID: radioID,
      conversationUnreadOperations: .init(
        shouldPublish: { $0.hasActiveActivity },
        read: { store, radioID in
          reads += 1
          return await AppState.ConversationUnreadOperations.live.read(store, radioID)
        },
        publish: { _, count in publications.append(count) }
      )
    )
    defer { Task { await harness.close() } }
    let appState = harness.appState
    _ = try await harness.connect()
    reads = 0
    publications.removeAll()
    let baseVersion = appState.conversationsVersion

    #expect(!appState.liveActivityManager.hasActiveActivity)
    await appState.refreshConversations().value

    #expect(appState.conversationsVersion == baseVersion + 1)
    #expect(reads == 0)
    #expect(publications.isEmpty)
  }

  @Test
  func `background view refreshes defer version bumps until foreground and still publish unread`() async throws {
    let suite = "ConversationUnreadRefresh.\(UUID())"
    let defaults = try #require(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    var publications: [Int] = []
    let radioID = UUID()
    let harness = try await ConnectedAppTestHarness(
      preSeededRadioID: radioID,
      conversationUnreadOperations: .init(
        shouldPublish: { _ in true },
        read: AppState.ConversationUnreadOperations.live.read,
        publish: { _, count in publications.append(count) }
      )
    )
    defer { Task { await harness.close() } }
    let appState = harness.appState
    let store = harness.manager.persistenceStore
    let contact = makeContact(radioID: radioID, byte: 0x51, unreadCount: 4)
    try await store.saveContact(contact)
    await harness.radio.setContact(meshContact(from: contact))
    _ = try await harness.connect()
    appState.syncDataEventsTask?.cancel()
    appState.advertisementEventsTask?.cancel()
    await appState.unreadRefreshTask?.value
    publications.removeAll()

    appState.updateScenePhase(.background)
    let initialConversations = appState.conversationsVersion
    let initialContacts = appState.contactsVersion

    await appState.refreshConversations().value
    await appState.refreshConversations().value
    appState.noteContactsChanged()
    appState.noteContactsChanged()

    #expect(appState.conversationsVersion == initialConversations)
    #expect(appState.contactsVersion == initialContacts)
    #expect(publications == [4, 4])

    appState.updateScenePhase(.active)

    #expect(appState.conversationsVersion == initialConversations + 1)
    #expect(appState.contactsVersion == initialContacts + 1)

    appState.updateScenePhase(.active)
    #expect(appState.conversationsVersion == initialConversations + 1)
    #expect(appState.contactsVersion == initialContacts + 1)
  }

  private func makeContact(radioID: UUID, byte: UInt8 = 0x61, unreadCount: Int) -> ContactDTO {
    ContactDTO(
      id: UUID(), radioID: radioID, publicKey: Data(repeating: byte, count: 32), name: "Test",
      typeRawValue: ContactType.chat.rawValue, flags: 0, outPathLength: 0, outPath: Data(),
      lastAdvertTimestamp: 0, latitude: 0, longitude: 0, lastModified: 0, lastHeardTimestamp: nil,
      nickname: nil, isBlocked: false, isMuted: false, isFavorite: false, lastMessageDate: Date(), unreadCount: unreadCount
    )
  }

  private func meshContact(from contact: ContactDTO) -> MeshContact {
    MeshContact(
      id: contact.id.uuidString,
      publicKey: contact.publicKey,
      type: contact.type,
      flags: ContactFlags(rawValue: contact.flags),
      outPathLength: contact.outPathLength,
      outPath: contact.outPath,
      advertisedName: contact.name,
      lastAdvertisement: Date(timeIntervalSince1970: 0),
      latitude: 0,
      longitude: 0,
      lastModified: Date(timeIntervalSince1970: 0)
    )
  }

  private actor Gate {
    private var waiter: CheckedContinuation<Void, Never>?
    private var isOpen = false

    func wait() async {
      if isOpen { return }
      await withCheckedContinuation { waiter = $0 }
    }

    func open() {
      isOpen = true
      waiter?.resume()
      waiter = nil
    }
  }
}
