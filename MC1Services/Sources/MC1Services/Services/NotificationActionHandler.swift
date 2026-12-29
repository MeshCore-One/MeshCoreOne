import Foundation
import os

/// Executes the multi-service transactions behind notification actions:
/// quick reply, mark-as-read, and reaction notifications. Owned by
/// `ServiceContainer`; app notification routing delegates here and injects
/// app-layer inputs via `configure(isConnectionReady:localNodeName:onSaveDraft:)`.
@MainActor
public final class NotificationActionHandler {
  private static let logger = Logger(subsystem: "com.mc1", category: "NotificationActionHandler")

  // MARK: - Reaction Preview Truncation

  nonisolated static let reactionPreviewMaxLength = 50
  nonisolated static let reactionPreviewKeepLength = 47
  nonisolated static let reactionPreviewEllipsis = "..."

  /// Truncates a reacted-to message for display in the notification body.
  nonisolated static func reactionPreview(for text: String) -> String {
    text.count > reactionPreviewMaxLength
      ? String(text.prefix(reactionPreviewKeepLength)) + reactionPreviewEllipsis
      : text
  }

  // MARK: - Dependencies

  private let dataStore: RustDataStore
  private let messageService: MessageService
  private let notificationService: NotificationService
  private let syncCoordinator: SyncCoordinator

  /// Whether this handler's connection is ready to send for the requested
  /// radio. Reads live state because notifications can outlive a connection.
  private var isConnectionReady: @MainActor (UUID) -> Bool = { _ in false }

  /// The connected device's node name, used to suppress self-reaction
  /// notifications. Nil means `configure` has not yet been called; a
  /// non-nil closure that returns nil means configured but the device name
  /// is not yet known. Injected as a closure because identity reconciliation
  /// can refresh the connected device at runtime.
  private var localNodeName: (@MainActor () -> String?)?
  private var onSaveDraft: (@MainActor (UUID, String) -> Void)?

  public init(
    dataStore: RustDataStore,
    messageService: MessageService,
    notificationService: NotificationService,
    syncCoordinator: SyncCoordinator
  ) {
    self.dataStore = dataStore
    self.messageService = messageService
    self.notificationService = notificationService
    self.syncCoordinator = syncCoordinator
  }

  /// Injects the app-layer inputs. Idempotent; re-run per connection when
  /// notification handling is configured.
  public func configure(
    isConnectionReady: @escaping @MainActor (UUID) -> Bool,
    localNodeName: @escaping @MainActor () -> String?,
    onSaveDraft: (@MainActor (UUID, String) -> Void)? = nil
  ) {
    self.isConnectionReady = isConnectionReady
    self.localNodeName = localNodeName
    self.onSaveDraft = onSaveDraft
  }

  /// Whether `configure` has been called. Used to distinguish the pre-wiring
  /// window from the steady-state where node name may legitimately be nil.
  var isConfigured: Bool {
    localNodeName != nil
  }

  // MARK: - Quick Reply

  public func handleQuickReply(contactID: UUID, text: String) async {
    guard let contact = try? await dataStore.fetchContact(id: contactID) else { return }

    if isConnectionReady(contact.radioID) {
      do {
        _ = try await messageService.sendDirectMessage(text: text, to: contact)

        // Clear unread state - user replied so they've seen the chat
        try? await dataStore.clearUnreadCount(contactID: contactID)
        try? await dataStore.clearUnreadMentionCount(contactID: contactID)
        await notificationService.removeDeliveredNotifications(forContactID: contactID)
        notificationService.scheduleBadgeUpdate()
        syncCoordinator.notifyConversationsChanged()
        return
      } catch {
        // Fall through to draft handling
      }
    }

    onSaveDraft?(contactID, text)
    await notificationService.postQuickReplyFailedNotification(
      contactName: contact.displayName,
      contactID: contactID
    )
  }

  public func handleChannelQuickReply(radioID: UUID, channel: NotificationChannelTarget, text: String) async {
    let resolvedChannel = await channel.resolveChannel(radioID: radioID, in: dataStore)
    guard let resolvedChannel else {
      if case let .channelID(channelID) = channel {
        await notificationService.postChannelQuickReplyFailedNotification(
          channelName: channelDisplayName(name: nil, slotIndex: nil),
          radioID: radioID,
          channelID: channelID
        )
      }
      return
    }

    let channelID = resolvedChannel.id
    let channelName = channelDisplayName(name: resolvedChannel.name, slotIndex: resolvedChannel.slotIndex)

    guard resolvedChannel.slotIndex != nil, isConnectionReady(radioID) else {
      await notificationService.postChannelQuickReplyFailedNotification(
        channelName: channelName,
        radioID: radioID,
        channelID: channelID
      )
      return
    }

    do {
      _ = try await messageService.sendChannelMessage(
        text: text,
        channelID: channelID,
        radioID: radioID
      )

      try? await dataStore.clearChannelUnreadCount(channelID: channelID)
      await notificationService.removeDeliveredNotifications(
        forChannelID: channelID,
        radioID: radioID,
        legacyChannelIndex: resolvedChannel.slotIndex ?? channel.legacySlotIndex
      )
      notificationService.scheduleBadgeUpdate()
      syncCoordinator.notifyConversationsChanged()
    } catch {
      await notificationService.postChannelQuickReplyFailedNotification(
        channelName: channelName,
        radioID: radioID,
        channelID: channelID
      )
    }
  }

  func channelDisplayName(name: String?, slotIndex: UInt8?) -> String {
    if let name, !name.isEmpty {
      return name
    }
    if let slotIndex {
      return notificationService.strings?.defaultChannelName(index: Int(slotIndex))
        ?? "Channel \(slotIndex)"
    }
    return "Channel"
  }

  // MARK: - Mark as Read

  public func handleMarkAsRead(contactID: UUID, messageID: UUID) async {
    try? await dataStore.markMessageAsRead(id: messageID)
    do {
      try await dataStore.clearUnreadCount(contactID: contactID)
      try await dataStore.clearUnreadMentionCount(contactID: contactID)
      await notificationService.removeDeliveredNotifications(forContactID: contactID)
      notificationService.scheduleBadgeUpdate()
      syncCoordinator.notifyConversationsChanged()
    } catch {
      // Silently ignore
    }
  }

  public func handleChannelMarkAsRead(radioID: UUID, channel: NotificationChannelTarget, messageID: UUID) async {
    try? await dataStore.markMessageAsRead(id: messageID)
    let resolvedChannel = await channel.resolveChannel(radioID: radioID, in: dataStore)
    do {
      if let resolvedChannel {
        try await dataStore.clearChannelUnreadCount(channelID: resolvedChannel.id)
        await notificationService.removeDeliveredNotifications(
          forChannelID: resolvedChannel.id,
          radioID: radioID,
          legacyChannelIndex: resolvedChannel.slotIndex ?? channel.legacySlotIndex
        )
      } else if case let .channelID(channelID) = channel {
        try await dataStore.clearChannelUnreadCount(channelID: channelID)
        await notificationService.removeDeliveredNotifications(
          forChannelID: channelID,
          radioID: radioID
        )
      } else if case let .legacySlotIndex(index) = channel {
        await notificationService.removeDeliveredNotifications(
          forChannelIDs: [],
          radioID: radioID,
          legacyChannelIndices: [index]
        )
      }
      notificationService.scheduleBadgeUpdate()
      syncCoordinator.notifyConversationsChanged()
    } catch {
      // Silently ignore
    }
  }

  public func handleRoomMarkAsRead(sessionID: UUID) async {
    do {
      try await dataStore.resetRoomUnreadCount(sessionID)
      await notificationService.removeDeliveredNotifications(forRoomSessionID: sessionID)
      notificationService.scheduleBadgeUpdate()
      syncCoordinator.notifyConversationsChanged()
    } catch {
      // Silently ignore
    }
  }

  // MARK: - Reactions

  /// Handle posting a notification when someone reacts to the user's message
  public func handleReactionNotification(messageID: UUID) async {
    // Suppress the notification entirely when configure() has not yet been
    // called. Posting during that window risks notifying the user about their
    // own reaction; missing a stranger's reaction for a moment is harmless.
    guard let localNodeNameClosure = localNodeName else {
      Self.logger.debug("Reaction notification suppressed: handler not yet configured")
      return
    }

    // Fetch the message to check if it's outgoing
    guard let message = try? await dataStore.fetchMessage(id: messageID),
          message.direction == .outgoing else {
      return
    }

    // Fetch the latest reaction for this message
    guard let reactions = try? await dataStore.fetchReactions(for: messageID, limit: 1),
          let latestReaction = reactions.first else {
      return
    }

    // Check if this is a self-reaction (user reacting to their own message)
    if let nodeName = localNodeNameClosure(),
       latestReaction.senderName == nodeName {
      return
    }

    // Check mute status based on message type
    let isMuted: Bool
    if let contactID = message.contactID {
      let contact = try? await dataStore.fetchContact(id: contactID)
      isMuted = contact?.isMuted ?? false
    } else if let channelID = message.channelID {
      let channel = try? await dataStore.fetchChannel(id: channelID)
      isMuted = channel?.isMuted ?? false
    } else {
      isMuted = false
    }

    guard !isMuted else { return }

    let previewSource = NotificationService.arrivalBody(content: message.content)
    let truncatedPreview = Self.reactionPreview(for: previewSource)
    let body = notificationService.strings?.reactionNotificationBody(
      emoji: latestReaction.emoji,
      messagePreview: truncatedPreview
    ) ?? "Reacted \(latestReaction.emoji) to your message: \"\(truncatedPreview)\""

    // Post the notification
    await notificationService.postReactionNotification(
      reactorName: latestReaction.senderName,
      body: body,
      messageID: messageID,
      contactID: message.contactID,
      channelID: message.channelID,
      radioID: message.channelID != nil ? message.radioID : nil
    )
  }
}
