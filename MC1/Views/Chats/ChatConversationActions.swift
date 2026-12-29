import MC1Services
import SwiftUI

/// Service sequences for deleting channels and leaving rooms. Navigation updates
/// stay in the caller so both the split host and list column share one route.
enum ChatConversationActions {
  /// A channel deletion that failed, surfaced in a retry alert.
  struct Failure {
    let channel: ChannelDTO
    let message: String
  }

  enum DeleteError: LocalizedError {
    case servicesUnavailable

    var errorDescription: String? {
      switch self {
      case .servicesUnavailable: L10n.Chats.Chats.Error.servicesUnavailable
      }
    }
  }

  /// Deletes a channel (clearing its radio slot when slotted, or deleting locally when unslotted),
  /// then clears local draft/playback state and delivered notifications.
  @MainActor
  static func deleteChannel(_ channel: ChannelDTO, appState: AppState) async throws {
    if let channelService = appState.services?.channelService {
      try await channelService.deleteChannel(radioID: channel.radioID, channelID: channel.id)
    } else if !channel.isSlotted, let dataStore = appState.offlineDataStore {
      try await dataStore.deleteChannel(radioID: channel.radioID, channelID: channel.id)
    } else {
      throw DeleteError.servicesUnavailable
    }
    appState.clearDeletedChannelState(radioID: channel.radioID, channelID: channel.id)
    if let notificationService = appState.services?.notificationService {
      await notificationService.removeDeliveredNotifications(
        forChannelID: channel.id,
        radioID: channel.radioID,
        legacyChannelIndex: channel.slotIndex
      )
      await notificationService.updateBadgeCount()
    } else {
      let identifiers = await NotificationService.deliveredNotificationIdentifiers(
        forChannelID: channel.id,
        radioID: channel.radioID,
        legacyChannelIndex: channel.slotIndex
      )
      if !identifiers.isEmpty {
        NotificationService.SystemOperations.live.removeDeliveredNotifications(identifiers)
      }
    }
  }

  /// Leaves a room session and removes its backing contact, then refreshes the badge.
  @MainActor
  static func leaveRoom(_ session: RemoteNodeSessionDTO, appState: AppState) async throws {
    guard let services = appState.services else {
      throw DeleteError.servicesUnavailable
    }
    try await services.roomServerService.leaveRoom(sessionID: session.id)
    try await services.contactService.removeContact(
      radioID: session.radioID,
      publicKey: session.publicKey
    )
    await services.notificationService.removeDeliveredNotifications(forRoomSessionID: session.id)
    await services.notificationService.updateBadgeCount()
  }
}
