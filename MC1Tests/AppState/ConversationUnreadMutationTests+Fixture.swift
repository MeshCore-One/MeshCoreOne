import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

extension ConversationUnreadMutationTests {
  @MainActor
  final class Fixture {
    let harness: ConnectedAppTestHarness
    let appState: AppState
    let store: PersistenceStore
    let radioID: UUID
    let contact: ContactDTO
    let conversation: Conversation
    let viewModel: ConversationListViewModel
    let recorder: Recorder
    let defaults: UserDefaults
    let suite: String
    var services: ServiceContainer
    var currentRadioID: UUID?
    var currentStore: PersistenceStore?
    private var extraContainers: [ServiceContainer] = []
    private var replacementEventsTask: Task<Void, Never>?

    init(kind: Kind, level: NotificationLevel = .all) async throws {
      let recorder = Recorder()
      let radioID = UUID()
      let harness = try await ConnectedAppTestHarness(
        publicKey: Data(repeating: 0xA1, count: 32),
        nodeName: "Radio",
        preSeededRadioID: radioID,
        notificationSystemOperations: .init(
          setBadgeCount: { _ in },
          deliveredRequests: { [] },
          removeDeliveredNotifications: { _ in }
        ),
        conversationUnreadOperations: .init(
          shouldPublish: { _ in true },
          read: AppState.ConversationUnreadOperations.live.read,
          publish: { _, count in recorder.publish(count) }
        )
      )
      let suite = harness.suiteName
      let defaults = harness.defaults
      for key in [AppStorageKey.notificationBadgeEnabled, .notifyContactMessages, .notifyChannelMessages, .notifyRoomMessages] {
        defaults.set(true, forKey: key.rawValue)
      }
      let appState = harness.appState
      let store = harness.manager.persistenceStore
      let contact = ContactDTO(
        id: UUID(), radioID: radioID, publicKey: Data(repeating: 0xAB, count: 32), name: "Ada",
        typeRawValue: ContactType.chat.rawValue, flags: 0, outPathLength: 0, outPath: Data(),
        lastAdvertTimestamp: 0, latitude: 0, longitude: 0, lastModified: 0, lastHeardTimestamp: nil,
        nickname: nil, isBlocked: false, isMuted: level == .muted, isFavorite: false,
        lastMessageDate: Date(timeIntervalSince1970: 1000), unreadCount: 3
      )
      let conversation: Conversation
      switch kind {
      case .direct:
        try await store.saveContact(contact)
        await harness.radio.setContact(MeshContact(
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
        ))
        for timestamp in UInt32(1000)...UInt32(1002) {
          try await store.saveMessage(MessageDTO(
            id: UUID(), radioID: radioID, contactID: contact.id, channelIndex: nil,
            text: "Message \(timestamp)", timestamp: timestamp,
            createdAt: Date(timeIntervalSince1970: TimeInterval(timestamp)), direction: .incoming,
            status: .delivered, textType: .plain, ackCode: nil, pathLength: 0, snr: nil,
            senderKeyPrefix: nil, senderNodeName: nil, isRead: false, replyToID: nil,
            roundTripTime: nil, heardRepeats: 0, retryAttempt: 0, maxRetryAttempts: 0
          ))
        }
        conversation = .direct(contact)
      case .channel:
        let channel = ChannelDTO(
          id: UUID(), radioID: radioID, index: 1, name: "General",
          secret: Data(repeating: 0x22, count: 16), isEnabled: true,
          lastMessageDate: Date(), unreadCount: 3, unreadMentionCount: 1, notificationLevel: level
        )
        try await store.saveChannel(channel)
        await harness.radio.setChannel(index: channel.index, name: channel.name, secret: channel.secret)
        let savedChannel = try #require(try await store.fetchChannel(radioID: radioID, index: channel.index))
        conversation = .channel(savedChannel)
      case .room:
        let room = RemoteNodeSessionDTO(
          radioID: radioID, publicKey: Data(repeating: 0xCD, count: 32), name: "Room",
          role: .roomServer, unreadCount: 3, notificationLevel: level, lastMessageDate: Date()
        )
        try await store.saveRemoteNodeSessionDTO(room)
        conversation = .room(room)
      }
      let snapshot = try await harness.connect()
      let services = snapshot.services
      let notificationService = NotificationService(
        notificationDefaults: defaults,
        systemOperations: .init(
          setBadgeCount: { recorder.badges.append($0) },
          deliveredRequests: { [] },
          removeDeliveredNotifications: { _ in }
        ),
        badgeUpdateDebounce: .zero
      )
      notificationService.getBadgeCount = {
        await (try? store.getTotalUnreadCounts(radioID: radioID)) ?? (contacts: 0, channels: 0, rooms: 0)
      }
      self.harness = harness
      self.suite = suite
      self.defaults = defaults
      self.recorder = recorder
      self.appState = appState
      self.store = store
      self.radioID = radioID
      self.contact = contact
      self.conversation = conversation
      self.services = services
      self.currentRadioID = radioID
      self.currentStore = store
      self.viewModel = ConversationListViewModel()
      viewModel.configureForTesting(dependencies: .testDefaults(
        dataStore: { self.currentStore }, notificationService: { notificationService },
        syncCoordinator: { self.services.syncCoordinator }, connectionState: { .ready },
        currentRadioID: { self.currentRadioID }
      ))
      appState.wireSyncDataEvents(snapshot: snapshot)
      await appState.unreadRefreshTask?.value
      recorder.publications.removeAll()
      recorder.badges.removeAll()
      await appState.refreshConversations().value
      await viewModel.requestConversationReload()?.value
      try #require(await recorder.publications == [total()])
    }

    func total() async -> Int {
      await AppState.ConversationUnreadOperations.live.read(store, radioID)
    }

    func replaceServices() async throws {
      let snapshot = try await harness.connect(forceReconnect: true)
      services = snapshot.services
      appState.wireSyncDataEvents(snapshot: snapshot)
      await appState.unreadRefreshTask?.value
    }

    func replaceRadio() {
      guard let host = store.attachedHost else { return }
      let previousCoordinator = services.syncCoordinator
      Task { await previousCoordinator.retire() }
      appState.syncDataEventsTask?.cancel()
      replacementEventsTask?.cancel()
      let nextRadioID = UUID()
      currentRadioID = nextRadioID
      let nextServices = ServiceContainer(host: host, dataStore: store, radioID: nextRadioID)
      services = nextServices
      extraContainers.append(nextServices)
      observeReplacementEvents(from: nextServices)
    }

    func replaceStore(with nextStore: PersistenceStore) {
      guard let nextHost = nextStore.attachedHost else { return }
      let previousCoordinator = services.syncCoordinator
      Task { await previousCoordinator.retire() }
      appState.syncDataEventsTask?.cancel()
      replacementEventsTask?.cancel()
      currentStore = nextStore
      let nextServices = ServiceContainer(host: nextHost, dataStore: nextStore, radioID: radioID)
      services = nextServices
      extraContainers.append(nextServices)
      observeReplacementEvents(from: nextServices)
    }

    private func observeReplacementEvents(from nextServices: ServiceContainer) {
      let events = nextServices.syncCoordinator.dataEvents()
      let appState = appState
      replacementEventsTask = Task { @MainActor in
        for await event in events {
          guard !Task.isCancelled else { return }
          if case .conversationsChanged = event {
            appState.refreshConversations()
          }
        }
      }
    }

    func finishEvents() async {
      await services.syncCoordinator.retire()
      await appState.syncDataEventsTask?.value
      await replacementEventsTask?.value
      await appState.unreadRefreshTask?.value
    }

    func shutdown() {
      viewModel.configureForTesting(dependencies: .testDefaults())
      replacementEventsTask?.cancel()
      let harness = harness
      let extraContainers = extraContainers
      Task { @MainActor in
        for container in extraContainers {
          await container.tearDown()
        }
        await harness.close()
      }
    }
  }

  @MainActor
  final class Recorder {
    var publications: [Int] = []
    var badges: [Int] = []

    func publish(_ count: Int) {
      publications.append(count)
    }
  }
}
