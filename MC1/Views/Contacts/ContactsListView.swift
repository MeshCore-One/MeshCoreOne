import MC1Services
import SwiftUI

/// Screen lifetimes stay above the native navigation containers so resizing only replaces renderers.
struct ContactsListView: View {
  @Environment(\.appState) private var appState
  @Environment(\.horizontalSizeClass) private var sizeClass

  @State private var routes = NodesNavigationState()
  @State private var sidebar = ContactsSidebarState()
  @State private var blocked: BlockedContactsState?
  @State private var contact: ContactDetailState?
  @State private var discovery: DiscoveryState?
  @State private var history: TelemetryHistoryOverviewState?
  @State private var map: NodeLocationMapState?
  @State private var watchlistLogin: ContactDTO?
  @State private var rootRevision: Int?
  @State private var blockedRevision: Int?
  @State private var historyRoute: ContactRoute.TelemetryHistory?
  @State private var columnVisibility = NavigationSplitViewVisibility.all

  private var navigation: NavigationCoordinator {
    appState.navigation
  }

  private var detailPath: [NodesRoute] {
    routes.detailPath(in: navigation)
  }

  private var tabBarVisibility: Visibility {
    sizeClass == .compact ? .visible : .automatic
  }

  var body: some View {
    navigationContent
      .sectionSplitChrome(tabBarVisibility: tabBarVisibility)
      .modifier(ContactsSidebarPresenter(state: sidebar))
      .modifier(BlockedContactsPresenter(state: blocked))
      .modifier(DiscoveryPresenter(state: discovery))
      .modifier(ContactDetailPresenter(state: contact))
      .sheet(item: $watchlistLogin) { target in
        NodeAuthenticationSheet(
          contact: target,
          role: .repeater,
          requireAdmin: false,
          customTitle: target.displayName
        ) { _ in
          guard navigation.selectedTab == AppTab.nodes.rawValue,
                navigation.nodesSelection == .watchlist(radioID: target.radioID) else { return }
          watchlistLogin = nil
          appState.watchlistRefreshCoordinator.clearFailure(for: target)
          appState.watchlistRefreshCoordinator.refresh([target])
        }
        .presentationSizing(.page)
      }
      .onChange(of: sizeClass, initial: true) { _, value in
        routes.changeContainerMode(to: value == .regular ? .regularSplit : .compactStack) { revision in
          sidebar.beginContainerSwap(epoch: revision)
          blocked?.beginContainerSwap(epoch: revision)
          discovery?.beginContainerSwap(epoch: revision)
          contact?.beginContainerSwap(epoch: revision)
          history?.beginContainerSwap(epoch: revision)
          map?.beginContainerSwap(epoch: revision)
        }
        if routes.containerMode == .regularSplit { columnVisibility = .all }
      }
      .onChange(of: NodesNavigationState.stamp(in: navigation), initial: true) { _, _ in
        reconcileScreens()
      }
      .onChange(of: navigation.nodesSelection?.contact) { _, _ in
        reconcileScreens()
      }
      .onChange(of: sidebar.viewModel.contacts) { _, contacts in
        if let watchlistLogin, !contacts.contains(where: { $0.id == watchlistLogin.id && $0.isMyNode && $0.type == .repeater }) {
          self.watchlistLogin = nil
        }
        guard let selectedID = navigation.nodesSelection?.contact?.id,
              let updated = contacts.first(where: { $0.id == selectedID }) else { return }
        navigation.updateSelectedContact(updated)
      }
      .onChange(of: routes.sidebarRevision, initial: true) { _, _ in
        reconcileScreens()
      }
      .onChange(of: detailPath, initial: true) { _, _ in
        reconcileScreens()
      }
      .onChange(of: appState.servicesVersion) { _, _ in
        configureContact()
        history?.configure(appState: appState)
        updateContactActivity()
      }
      .onChange(of: appState.connectionManager.currentConnection?.generation) { _, _ in watchlistLogin = nil }
      .onChange(of: navigation.selectedTab) { _, _ in
        watchlistLogin = nil
        updateContactActivity()
      }
      .onAppear {
        updateContactActivity()
        #if DEBUG
          consumePendingContactDetailActionIfReady()
        #endif
      }
      .onDisappear { contact?.setActive(false, appState: appState) }
    #if DEBUG
      .onChange(of: navigation.pendingContactDetailAction) { _, _ in
        consumePendingContactDetailActionIfReady()
      }
    #endif
  }

  @ViewBuilder
  private var navigationContent: some View {
    switch routes.containerMode {
    case .compactStack:
      NavigationStack(path: routes.compactBinding(in: navigation)) {
        sidebarContent
          .navigationDestination(for: NodesRoute.self) { destination($0) }
      }
    case .regularSplit:
      NavigationSplitView(columnVisibility: $columnVisibility) {
        NavigationStack(path: routes.sidebarBinding()) {
          sidebarContent
            .navigationDestination(for: NodesRoute.self) { destination($0) }
        }
      } detail: {
        NavigationStack(path: routes.detailBinding(in: navigation)) {
          rootContent
            .id(navigation.nodesPresentationRevision)
            .sectionSplitColumnChrome()
            .navigationDestination(for: NodesRoute.self) { destination($0) }
        }
      }
      .navigationSplitViewStyle(.balanced)
    case nil:
      ProgressView()
    }
  }

  private var sidebarContent: some View {
    ContactsContentColumn(
      state: sidebar,
      blockedContactsRoute: .blockedContacts,
      containerSwapEpoch: routes.containerSwapEpoch
    )
    .sectionSplitColumnChrome()
  }

  @ViewBuilder
  private var rootContent: some View {
    if let root = NodesNavigationState.root(in: navigation) {
      destination(root)
    } else {
      ContentUnavailableView(L10n.Contacts.Contacts.List.selectNode, systemImage: "flipphone")
    }
  }

  private func destination(_ route: NodesRoute) -> some View {
    Group {
      switch route {
      case .blockedContacts:
        if let blocked { BlockedContactsView(state: blocked, containerSwapEpoch: routes.containerSwapEpoch) }
      case let .contact(id, revision):
        if navigation.nodesSelection?.contact?.id == id, navigation.nodesPresentationRevision == revision,
           rootRevision == revision, let contact, contact.currentContact.id == id {
          ContactDetailContent(
            state: contact, historyRoute: NodesRoute.savedHistory, containerSwapEpoch: routes.containerSwapEpoch
          )
        }
      case let .watchlist(radioID, revision):
        if navigation.nodesSelection?.watchlistRadioID == radioID, navigation.nodesPresentationRevision == revision,
           rootRevision == revision {
          let selfPublicKey = appState.connectedDevice?.radioID == radioID
            ? appState.connectedDevice?.publicKey
            : sidebar.viewModel.loadedPublicKey(for: radioID)
          WatchlistView(
            radioID: radioID,
            selfPublicKey: selfPublicKey,
            contacts: sidebar.viewModel.contacts,
            pendingRemovalIDs: sidebar.viewModel.pendingRemovalIDs,
            coordinator: appState.watchlistRefreshCoordinator,
            onSelect: { routes.openContact($0, in: navigation) },
            onLogIn: { watchlistLogin = $0 }
          )
        }
      case let .discovery(revision):
        if navigation.nodesSelection == .discovery, navigation.nodesPresentationRevision == revision,
           rootRevision == revision, let discovery {
          DiscoveryView(state: discovery, containerSwapEpoch: routes.containerSwapEpoch)
        }
      case let .savedHistory(route):
        if rootRevision == navigation.nodesPresentationRevision, historyRoute == route, let history {
          TelemetryHistoryOverviewView(state: history, containerSwapEpoch: routes.containerSwapEpoch) { snapshots, selectedID in
            openMap(snapshots: snapshots, selectedID: selectedID, from: history)
          }
          .navigationBarTitleDisplayMode(.inline)
        }
      case let .locationMap(presentationID):
        if rootRevision == navigation.nodesPresentationRevision,
           let map, map.presentationID == presentationID {
          NodeLocationMapView(state: map, containerSwapEpoch: routes.containerSwapEpoch)
        }
      }
    }
    .id(routes.containerSwapEpoch)
    .toolbarVisibility(.visible, for: .navigationBar)
  }

  private func reconcileScreens() {
    routes.synchronize(with: navigation)
    if let watchlistLogin, navigation.nodesSelection != .watchlist(radioID: watchlistLogin.radioID) {
      self.watchlistLogin = nil
    }
    if rootRevision != navigation.nodesPresentationRevision {
      contact?.end()
      discovery?.end()
      history?.end()
      map?.end()
      contact = nil
      discovery = nil
      history = nil
      historyRoute = nil
      map = nil
      rootRevision = navigation.nodesPresentationRevision
      if navigation.nodesSelection == .discovery {
        discovery = DiscoveryState()
        discovery?.beginContainerSwap(epoch: routes.containerSwapEpoch)
      }
    }
    reconcileContact()
    if routes.sidebarPath.isEmpty || blockedRevision != routes.sidebarRevision {
      blocked?.end()
      blocked = nil
      blockedRevision = routes.sidebarRevision
    }
    if !routes.sidebarPath.isEmpty, blocked == nil {
      blocked = BlockedContactsState()
      blocked?.beginContainerSwap(epoch: routes.containerSwapEpoch)
    }
    let nextHistory: ContactRoute.TelemetryHistory? = detailPath.compactMap { route in
      if case let .savedHistory(value) = route { return value }
      return nil
    }.first
    if nextHistory != historyRoute {
      history?.end()
      map?.end()
      history = nextHistory.map(TelemetryHistoryOverviewState.init(history:))
      historyRoute = nextHistory
      map = nil
      history?.beginContainerSwap(epoch: routes.containerSwapEpoch)
      history?.configure(appState: appState)
    }
    if !detailPath.contains(where: {
      if case .locationMap = $0 { return true }
      return false
    }) {
      map?.end()
      map = nil
    }
    updateContactActivity()
  }

  private func reconcileContact() {
    let selected = navigation.nodesSelection?.contact
    if contact?.currentContact.id != selected?.id {
      contact?.end()
      contact = selected.map(ContactDetailState.init(contact:))
      contact?.beginContainerSwap(epoch: routes.containerSwapEpoch)
      configureContact()
    } else if let selected {
      contact?.updateContact(selected)
    }
    #if DEBUG
      consumePendingContactDetailActionIfReady()
    #endif
  }

  #if DEBUG
    private func consumePendingContactDetailActionIfReady() {
      guard let contact,
            contact.isStillPresentedRoute,
            let action = navigation.takePendingContactDetailAction(for: contact.currentContact.id) else {
        return
      }
      Task { @MainActor in
        await Task.yield()
        guard contact.isStillPresentedRoute else { return }
        switch action {
        case .adminAuth:
          contact.showAdminAccess()
        case .telemetry:
          contact.showTelemetry()
        case .joinRoom:
          contact.showRoomJoinSheet = true
        }
      }
    }
  #endif

  private func configureContact() {
    guard let contact else { return }
    let revision = navigation.nodesPresentationRevision
    let contactID = contact.currentContact.id
    contact.configure(appState: appState, isCurrentPresentation: {
      navigation.nodesPresentationRevision == revision
        && navigation.nodesSelection?.contact?.id == contactID
    }) {
      guard navigation.nodesPresentationRevision == revision else { return }
      routes.closeContact(matching: contactID, in: navigation)
    }
  }

  private func updateContactActivity() {
    let front = detailPath.last ?? NodesNavigationState.root(in: navigation)
    let contactIsFront = if case .contact = front { true } else { false }
    contact?.setActive(
      navigation.selectedTab == AppTab.nodes.rawValue && contactIsFront,
      appState: appState
    )
  }

  private func openMap(
    snapshots: [NodeStatusSnapshotDTO], selectedID: UUID?, from source: TelemetryHistoryOverviewState
  ) {
    guard history === source, rootRevision == navigation.nodesPresentationRevision,
          detailPath.last == .savedHistory(source.history) else { return }
    map?.end()
    let entry = NodeLocationMapState(snapshots: snapshots, initialSelectedReportID: selectedID)
    entry.beginContainerSwap(epoch: routes.containerSwapEpoch)
    map = entry
    routes.openMap(presentationID: entry.presentationID, in: navigation)
  }
}

#Preview {
  ContactsListView()
    .environment(\.appState, AppState())
}
