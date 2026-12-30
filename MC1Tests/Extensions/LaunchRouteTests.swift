@testable import MC1TestSupport
#if DEBUG
  import Foundation
  @testable import MC1
  @testable import MC1Services
  import Testing

  @Suite("LaunchRoute Parsing and Resolution Tests")
  struct LaunchRouteTests {
    @Test(arguments: [
      (["MC1", "--route", "chats"], LaunchRoute.tab(.chats)),
      (["MC1", "--route=nodes"], LaunchRoute.tab(.nodes)),
      (["MC1", "--route", "contacts"], LaunchRoute.tab(.nodes)),
      (["MC1", "--route", "/map/"], LaunchRoute.tab(.map)),
      (["MC1", "--route", "tools"], LaunchRoute.tab(.tools)),
      (["MC1", "--route", "settings"], LaunchRoute.tab(.settings)),
      (["MC1", "--route", "chats/channel/0"], LaunchRoute.channel("0")),
      (["MC1", "--route=chats/channel/#MC1Lab"], LaunchRoute.channel("#MC1Lab")),
      (["MC1", "--route", "chats/dm/Maya"], LaunchRoute.directMessage("Maya")),
      (["MC1", "--route", "chats/direct/Oscar"], LaunchRoute.directMessage("Oscar")),
      (["MC1", "--route", "chats/room/Coruna"], LaunchRoute.room("Coruna")),
      (["MC1", "--route", "nodes/discovery"], LaunchRoute.discovery),
      (["MC1", "--route", "nodes/watchlist"], LaunchRoute.watchlist),
      (["MC1", "--route", "nodes/contact/Maya"], LaunchRoute.contact(query: "Maya", typeFilter: nil, action: nil)),
      (["MC1", "--route", "nodes/contact/Maya/telemetry"], LaunchRoute.contact(query: "Maya", typeFilter: nil, action: .telemetry)),
      (["MC1", "--route", "nodes/repeater/Hercules"], LaunchRoute.contact(query: "Hercules", typeFilter: .repeater, action: nil)),
      (["MC1", "--route", "nodes/repeater/Hercules/admin"], LaunchRoute.contact(query: "Hercules", typeFilter: .repeater, action: .admin)),
      (["MC1", "--route", "repeater-admin/Hercules"], LaunchRoute.contact(query: "Hercules", typeFilter: .repeater, action: .admin)),
      (["MC1", "--route", "nodes/room/Coruna/join"], LaunchRoute.contact(query: "Coruna", typeFilter: .room, action: .joinRoom)),
      (["MC1", "--route", "nodes/sensor/Farum/admin"], LaunchRoute.contact(query: "Farum", typeFilter: .sensor, action: .admin)),
      (["MC1", "--route", "map/43.3623,-8.4115"], LaunchRoute.mapCoordinate(latitude: 43.3623, longitude: -8.4115)),
      (["MC1", "--route", "tools/trace-path"], LaunchRoute.tool(.tracePath)),
      (["MC1", "--route", "tools/trace"], LaunchRoute.tool(.tracePath)),
      (["MC1", "--route", "tools/line-of-sight"], LaunchRoute.tool(.lineOfSight)),
      (["MC1", "--route", "tools/los"], LaunchRoute.tool(.lineOfSight)),
      (["MC1", "--route", "tools/rx-log"], LaunchRoute.tool(.rxLog)),
      (["MC1", "--route", "tools/live-map"], LaunchRoute.tool(.liveMap)),
      (["MC1", "--route", "tools/noise-floor"], LaunchRoute.tool(.noiseFloor)),
      (["MC1", "--route", "tools/node-discovery"], LaunchRoute.tool(.nodeDiscovery)),
      (["MC1", "--route", "tools/cli"], LaunchRoute.tool(.cli)),
      (["MC1", "--route", "settings/backup"], LaunchRoute.setting(.backup)),
      (["MC1", "--route", "settings/device-info"], LaunchRoute.setting(.deviceInfo)),
      (["MC1", "--route", "settings/blocks-and-filters"], LaunchRoute.setting(.blocksAndFilters)),
      (["MC1", "--route", "settings/blocks"], LaunchRoute.setting(.blocksAndFilters))
    ])
    func `parses valid launch routes`(arguments: [String], expected: LaunchRoute) {
      #expect(LaunchRoute.parse(arguments: arguments) == expected)
    }

    @Test(arguments: [
      ["MC1", "-screenshotMode"],
      ["MC1", "--route"],
      ["MC1", "--route="],
      ["MC1", "--route", "   "],
      ["MC1", "--route", "unknown"],
      ["MC1", "--route", "chats/channel"],
      ["MC1", "--route", "chats/unknown/0"],
      ["MC1", "--route", "tools/nonexistent"],
      ["MC1", "--route", "settings/nonexistent"],
      ["MC1", "--route", "map/91.0,0.0"],
      ["MC1", "--route", "map/0.0,181.0"],
      ["MC1", "--route", "map/not-a-coord"],
      ["MC1", "--route", "repeater-admin"]
    ])
    func `returns nil for missing or invalid launch routes`(arguments: [String]) {
      #expect(LaunchRoute.parse(arguments: arguments) == nil)
    }

    @Test func `matches channels by slot index or folded name`() {
      let radioID = UUID()
      let channels = [
        Self.makeChannel(radioID: radioID, name: "Public", index: 0),
        Self.makeChannel(radioID: radioID, name: "#MC1Lab", index: 1),
        Self.makeChannel(radioID: radioID, name: "Ops", index: 2)
      ]

      #expect(LaunchRoute.matchChannel(query: "1", in: channels)?.slotIndex == 1)
      #expect(LaunchRoute.matchChannel(query: "mc1lab", in: channels)?.slotIndex == 1)
      #expect(LaunchRoute.matchChannel(query: "#MC1Lab", in: channels)?.slotIndex == 1)
      #expect(LaunchRoute.matchChannel(query: "pub", in: channels)?.slotIndex == 0)
      #expect(LaunchRoute.matchChannel(query: "missing", in: channels) == nil)
    }

    @Test func `matches contacts by diacritic-folded name, type filter, or hex key prefix`() {
      let radioID = UUID()
      let oscar = Self.makeContact(radioID: radioID, name: "Óscar Pastoriza", type: .chat, keyByte: 0xAB)
      let repeater = Self.makeContact(radioID: radioID, name: "Hércules Tower", type: .repeater, keyByte: 0xCD)
      let vContact = Self.makeContact(
        radioID: radioID,
        name: "Local CLI",
        type: .chat,
        keyByte: 0xEF,
        isVirtualLocalCli: true
      )
      let contacts = [oscar, repeater, vContact]

      #expect(LaunchRoute.matchContact(query: "Oscar", typeFilter: .chat, in: contacts)?.id == oscar.id)
      #expect(LaunchRoute.matchContact(query: "hercules", typeFilter: .repeater, in: contacts)?.id == repeater.id)
      #expect(LaunchRoute.matchContact(query: "cdcd", typeFilter: .repeater, in: contacts)?.id == repeater.id)
      #expect(LaunchRoute.matchContact(query: "hercules", typeFilter: .chat, in: contacts) == nil)
      #expect(LaunchRoute.matchContact(query: "Local CLI", typeFilter: .chat, in: contacts) == nil)
      #expect(LaunchRoute.matchContact(query: "Local CLI", typeFilter: nil, in: contacts) == nil)
      #expect(LaunchRoute.matchContact(query: "efef", typeFilter: nil, in: contacts) == nil)
    }

    @Test @MainActor func `applies channel, repeater admin, room fallback, tool, and settings routes`() async throws {
      let suite = "test.launch-route.\(UUID().uuidString)"
      let defaults = try #require(UserDefaults(suiteName: suite))
      let container = try PersistenceStore.createContainer(inMemory: true)
      let otherRadioID = UUID()
      let preStore = PersistenceStore(modelContainer: container)
      try await preStore.saveChannel(Self.makeChannel(radioID: otherRadioID, name: "Foreign", index: 0))

      let joinedRoomKey = Data(repeating: 0x33, count: 32)
      let repeaterKey = Data(repeating: 0x11, count: 32)
      let roomContactKey = Data(repeating: 0x22, count: 32)
      let aliceKey = Data(repeating: 0x55, count: 32)
      let radio = TestRadioTransport()
      let vKey = try #require(VContactIdentity.publicKey(forSelfPublicKey: radio.publicKey))
      await radio.setChannel(index: 0, name: "Public", secret: Data(repeating: 0xAA, count: 16))
      await radio.setContact(MeshContact(
        id: UUID().uuidString,
        publicKey: aliceKey,
        type: .chat,
        flags: [],
        outPathLength: 0,
        outPath: Data(),
        advertisedName: "Alice",
        lastAdvertisement: Date(timeIntervalSince1970: 0),
        latitude: 0,
        longitude: 0,
        lastModified: Date(timeIntervalSince1970: 0)
      ))
      await radio.setContact(MeshContact(
        id: UUID().uuidString,
        publicKey: vKey,
        type: .chat,
        flags: [],
        outPathLength: 0,
        outPath: Data(),
        advertisedName: "Local CLI",
        lastAdvertisement: Date(timeIntervalSince1970: 0),
        latitude: 0,
        longitude: 0,
        lastModified: Date(timeIntervalSince1970: 0)
      ))
      await radio.setContact(MeshContact(
        id: UUID().uuidString,
        publicKey: joinedRoomKey,
        type: .room,
        flags: [],
        outPathLength: 0,
        outPath: Data(),
        advertisedName: "Joined Room",
        lastAdvertisement: Date(timeIntervalSince1970: 0),
        latitude: 0,
        longitude: 0,
        lastModified: Date(timeIntervalSince1970: 0)
      ))
      await radio.setContact(MeshContact(
        id: UUID().uuidString,
        publicKey: repeaterKey,
        type: .repeater,
        flags: [],
        outPathLength: 0,
        outPath: Data(),
        advertisedName: "Hércules Tower",
        lastAdvertisement: Date(timeIntervalSince1970: 0),
        latitude: 0,
        longitude: 0,
        lastModified: Date(timeIntervalSince1970: 0)
      ))
      await radio.setContact(MeshContact(
        id: UUID().uuidString,
        publicKey: roomContactKey,
        type: .room,
        flags: [],
        outPathLength: 0,
        outPath: Data(),
        advertisedName: "Coruña room",
        lastAdvertisement: Date(timeIntervalSince1970: 0),
        latitude: 0,
        longitude: 0,
        lastModified: Date(timeIntervalSince1970: 0)
      ))
      let picker = MockAccessorySetupKitService(requiresActiveSession: false)
      picker.isSessionActive = false
      let manager = ConnectionManager(
        modelContainer: container,
        defaults: defaults,
        stateMachine: MockBLEStateMachine(),
        transport: radio,
        pairing: picker
      )
      defer {
        Task { @MainActor in
          await radio.releaseAllGates()
          _ = await manager.disconnect(reason: .userInitiated)
          container.shutdown()
          UserDefaults().removePersistentDomain(forName: suite)
        }
      }

      _ = try await manager.connect(to: UUID())
      let services = try #require(manager.services)
      let radioID = try #require(manager.connectedDevice?.radioID)
      let dataStore = manager.persistenceStore

      let publicChannel = try #require(await dataStore.fetchChannel(radioID: radioID, index: 0))
      let repeater = try #require(await dataStore.fetchContact(radioID: radioID, publicKey: repeaterKey))
      let roomContact = try #require(await dataStore.fetchContact(radioID: radioID, publicKey: roomContactKey))
      let joinedRoomContact = try #require(await dataStore.fetchContact(radioID: radioID, publicKey: joinedRoomKey))
      let roomSession = try await services.roomServerService.joinRoom(
        radioID: radioID,
        contact: joinedRoomContact,
        password: "secret"
      )

      let coordinator = NavigationCoordinator()

      await coordinator.applyLaunchRoute(.channel("0"), dataStore: dataStore, activeRadioID: radioID)
      #expect(coordinator.selectedTab == AppTab.chats.rawValue)
      #expect(coordinator.chatsSelectedRoute == .channel(publicChannel))

      await coordinator.applyLaunchRoute(
        .contact(query: "Hercules", typeFilter: .repeater, action: .admin),
        dataStore: dataStore,
        activeRadioID: radioID
      )
      #expect(coordinator.selectedTab == AppTab.nodes.rawValue)
      #expect(coordinator.nodesSelection?.rootContact?.id == repeater.id)
      #expect(coordinator.nodesSelection?.rootContact?.name == repeater.name)
      #expect(coordinator.takePendingContactDetailAction(for: repeater.id) == .adminAuth(contactID: repeater.id))
      #expect(coordinator.takePendingContactDetailAction(for: repeater.id) == nil)

      await coordinator.applyLaunchRoute(.room("Joined"), dataStore: dataStore, activeRadioID: radioID)
      #expect(coordinator.selectedTab == AppTab.chats.rawValue)
      #expect(coordinator.chatsSelectedRoute == .room(roomSession))

      await coordinator.applyLaunchRoute(.room("Coruna"), dataStore: dataStore, activeRadioID: radioID)
      #expect(coordinator.selectedTab == AppTab.nodes.rawValue)
      #expect(coordinator.nodesSelection?.rootContact?.id == roomContact.id)
      #expect(coordinator.nodesSelection?.rootContact?.name == roomContact.name)
      #expect(coordinator.takePendingContactDetailAction(for: roomContact.id) == .joinRoom(contactID: roomContact.id))

      await coordinator.applyLaunchRoute(.tool(.tracePath), dataStore: dataStore, activeRadioID: radioID)
      #expect(coordinator.selectedTab == AppTab.tools.rawValue)
      #expect(coordinator.selectedTool == .tracePath)

      await coordinator.applyLaunchRoute(.setting(.backup), dataStore: dataStore, activeRadioID: nil)
      #expect(coordinator.selectedTab == AppTab.settings.rawValue)
      #expect(coordinator.selectedSetting == .backup)

      let alice = try #require(await dataStore.fetchContact(radioID: radioID, publicKey: aliceKey))
      let vContact = try #require(await dataStore.fetchContact(radioID: radioID, publicKey: vKey))
      #expect(!alice.isVirtualLocalCli)
      #expect(vContact.isVirtualLocalCli)

      await coordinator.applyLaunchRoute(.directMessage("Alice"), dataStore: dataStore, activeRadioID: radioID)
      #expect(coordinator.chatsSelectedRoute == .direct(alice))

      coordinator.setChatsRoute(nil)
      await coordinator.applyLaunchRoute(.directMessage("Local CLI"), dataStore: dataStore, activeRadioID: radioID)
      #expect(coordinator.chatsSelectedRoute == nil)

      coordinator.navigateToChat(with: vContact)
      #expect(coordinator.chatsSelectedRoute == .direct(vContact))
    }

    private static func makeChannel(radioID: UUID, name: String, index: UInt8) -> ChannelDTO {
      ChannelDTO(
        id: UUID(),
        radioID: radioID,
        slotIndex: index,
        name: name,
        secret: Data(),
        isEnabled: true,
        lastMessageDate: nil,
        unreadCount: 0,
        unreadMentionCount: 0,
        notificationLevel: .all,
        isPinned: false
      )
    }

    private static func makeContact(
      radioID: UUID,
      name: String,
      type: ContactType,
      keyByte: UInt8,
      isVirtualLocalCli: Bool = false
    ) -> ContactDTO {
      ContactDTO(
        id: UUID(),
        radioID: radioID,
        publicKey: Data(repeating: keyByte, count: 32),
        name: name,
        nodeType: ContactNodeType(contactType: type),
        flags: 0,
        outPathLength: 0,
        outPath: Data(),
        lastAdvertTimestamp: 0,
        latitude: 0,
        longitude: 0,
        lastModified: 0,
        lastHeardTimestamp: nil,
        nickname: nil,
        isBlocked: false,
        isMuted: false,
        isFavorite: false,
        lastMessageDate: nil,
        unreadCount: 0,
        unreadMentionCount: 0,
        ocvPreset: nil,
        customOCVArrayString: nil,
        isVirtualLocalCli: isVirtualLocalCli
      )
    }
  }
#endif
