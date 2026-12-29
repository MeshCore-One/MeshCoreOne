import CoreLocation
import MC1Services
import os

#if DEBUG
  private let launchRouteLogger = Logger(subsystem: "com.mc1", category: "LaunchRoute")

  extension NavigationCoordinator {
    func applyLaunchRoute(
      _ route: LaunchRoute,
      dataStore: PersistenceStore,
      activeRadioID: UUID?
    ) async {
      switch route {
      case let .tab(tab):
        selectedTab = tab.rawValue

      case .discovery:
        navigateToDiscovery()

      case .watchlist:
        guard let activeRadioID else {
          navigateToContacts()
          launchRouteLogger.warning("Launch route watchlist skipped: no active radioID")
          return
        }
        navigateToWatchlist(radioID: activeRadioID)

      case let .mapCoordinate(latitude, longitude):
        navigateToMap(coordinate: CLLocationCoordinate2D(latitude: latitude, longitude: longitude))

      case let .tool(tool):
        navigateToTool(tool)

      case let .setting(detail):
        navigateToSetting(detail)

      case let .channel(query):
        guard let activeRadioID else {
          selectedTab = AppTab.chats.rawValue
          launchRouteLogger.warning("Launch route channel '\(query, privacy: .public)' skipped: no active radioID")
          return
        }
        let channels = await (try? dataStore.fetchChannels(radioID: activeRadioID)) ?? []
        guard let channel = LaunchRoute.matchChannel(query: query, in: channels) else {
          selectedTab = AppTab.chats.rawValue
          launchRouteLogger.warning("Launch route channel '\(query, privacy: .public)' not found among \(channels.count) channels")
          return
        }
        navigateToChannel(with: channel)

      case let .directMessage(query):
        guard let activeRadioID else {
          selectedTab = AppTab.chats.rawValue
          launchRouteLogger.warning("Launch route DM '\(query, privacy: .public)' skipped: no active radioID")
          return
        }
        let contacts = await ((try? dataStore.fetchContacts(radioID: activeRadioID)) ?? [])
          .filter { !$0.isVirtualLocalCli }
        let match = LaunchRoute.matchContact(query: query, typeFilter: .chat, in: contacts)
          ?? LaunchRoute.matchContact(query: query, typeFilter: nil, in: contacts)
        guard let contact = match else {
          selectedTab = AppTab.chats.rawValue
          launchRouteLogger.warning("Launch route DM '\(query, privacy: .public)' not found among \(contacts.count) contacts")
          return
        }
        navigateToChat(with: contact)

      case let .room(query):
        guard let activeRadioID else {
          selectedTab = AppTab.chats.rawValue
          launchRouteLogger.warning("Launch route room '\(query, privacy: .public)' skipped: no active radioID")
          return
        }
        let sessions = await (try? dataStore.fetchRemoteNodeSessions(radioID: activeRadioID)) ?? []
        if let session = LaunchRoute.matchRoomSession(query: query, in: sessions) {
          navigateToRoom(with: session)
          return
        }
        let contacts = await ((try? dataStore.fetchContacts(radioID: activeRadioID)) ?? [])
          .filter { !$0.isVirtualLocalCli }
        guard let roomContact = LaunchRoute.matchContact(query: query, typeFilter: .room, in: contacts) else {
          selectedTab = AppTab.chats.rawValue
          launchRouteLogger.warning("Launch route room '\(query, privacy: .public)' not found")
          return
        }
        navigateToContactDetail(roomContact)
        pendingContactDetailAction = .joinRoom(contactID: roomContact.id)

      case let .contact(query, typeFilter, action):
        guard let activeRadioID else {
          navigateToContacts()
          launchRouteLogger.warning("Launch route contact '\(query, privacy: .public)' skipped: no active radioID")
          return
        }
        let contacts = await ((try? dataStore.fetchContacts(radioID: activeRadioID)) ?? [])
          .filter { !$0.isVirtualLocalCli }
        guard let contact = LaunchRoute.matchContact(query: query, typeFilter: typeFilter, in: contacts) else {
          navigateToContacts()
          launchRouteLogger.warning("Launch route contact '\(query, privacy: .public)' not found among \(contacts.count) contacts")
          return
        }
        navigateToContactDetail(contact)
        switch action {
        case .admin:
          pendingContactDetailAction = .adminAuth(contactID: contact.id)
        case .telemetry:
          pendingContactDetailAction = .telemetry(contactID: contact.id)
        case .joinRoom:
          pendingContactDetailAction = .joinRoom(contactID: contact.id)
        case nil:
          break
        }
      }
    }
  }
#endif
