import Foundation
@testable import MC1
@testable import MC1Services

extension ChatViewModel.Dependencies {
  /// All-nil baseline for tests; override only the providers a test exercises.
  /// Production `configure` call sites state every dependency explicitly; the
  /// defaults here exist so each test reads as just its overrides.
  static func testDefaults(
    dataStore: @escaping @MainActor () -> DataStore? = { nil },
    messageService: @escaping @MainActor () -> MessageService? = { nil },
    notificationService: @escaping @MainActor () -> NotificationService? = { nil },
    channelService: @escaping @MainActor () -> ChannelService? = { nil },
    roomServerService: @escaping @MainActor () -> RoomServerService? = { nil },
    contactService: @escaping @MainActor () -> ContactService? = { nil },
    syncCoordinator: @escaping @MainActor () -> SyncCoordinator? = { nil },
    connectionState: @escaping @MainActor () -> DeviceConnectionState = { .disconnected },
    connectedDevice: @escaping @MainActor () -> DeviceDTO? = { nil },
    currentRadioID: @escaping @MainActor () -> UUID? = { nil },
    inlineImageDimensionsStore: @escaping @MainActor () -> InlineImageDimensionsStore? = { nil },
    prefetchDataStore: @escaping @MainActor () -> DataStore? = { nil }
  ) -> Self {
    ChatViewModel.Dependencies(
      dataStore: dataStore,
      messageService: messageService,
      notificationService: notificationService,
      channelService: channelService,
      roomServerService: roomServerService,
      contactService: contactService,
      syncCoordinator: syncCoordinator,
      connectionState: connectionState,
      connectedDevice: connectedDevice,
      currentRadioID: currentRadioID,
      inlineImageDimensionsStore: inlineImageDimensionsStore,
      prefetchDataStore: prefetchDataStore
    )
  }
}

extension ChatViewModel {
  /// Configures with `dependencies` and no screen-scoped extras.
  func configureForTesting(dependencies: ChatViewModel.Dependencies) {
    configure(
      dependencies: dependencies,
      onNavigateToMap: nil,
      linkPreviewCache: nil,
      chatCoordinatorRegistry: nil,
      conversation: nil
    )
  }
}

extension ConversationListViewModel.Dependencies {
  static func testDefaults(
    dataStore: @escaping @MainActor () -> DataStore? = { nil },
    notificationService: @escaping @MainActor () -> NotificationService? = { nil },
    syncCoordinator: @escaping @MainActor () -> SyncCoordinator? = { nil },
    connectionState: @escaping @MainActor () -> DeviceConnectionState = { .disconnected },
    currentRadioID: @escaping @MainActor () -> UUID? = { nil }
  ) -> Self {
    ConversationListViewModel.Dependencies(
      dataStore: dataStore,
      notificationService: notificationService,
      syncCoordinator: syncCoordinator,
      connectionState: connectionState,
      currentRadioID: currentRadioID
    )
  }
}

extension ConversationListViewModel {
  func configureForTesting(dependencies: ConversationListViewModel.Dependencies) {
    configure(dependencies: dependencies)
  }
}
