import Foundation
import os
import UserNotifications

// MARK: - Notification Categories

/// Notification category identifiers
enum NotificationCategory: String {
  case directMessage = "DIRECT_MESSAGE"
  case channelMessage = "CHANNEL_MESSAGE"
  case channelMessageReadOnly = "CHANNEL_MESSAGE_READ_ONLY"
  case roomMessage = "ROOM_MESSAGE"
  case reaction = "REACTION"
  case lowBattery = "LOW_BATTERY"
}

/// Notification action identifiers
enum NotificationAction: String {
  case reply = "REPLY_ACTION"
  case markRead = "MARK_READ_ACTION"
  case dismiss = "DISMISS_ACTION"
}

// MARK: - Notification Service

/// Service for managing local notifications.
/// Handles message notifications, quick reply actions, and battery warnings.
@Observable
@MainActor
public final class NotificationService {
  // MARK: - Properties

  private let logger = Logger(subsystem: "com.mc1", category: "Notifications")
  @ObservationIgnored private let notificationDefaults: UserDefaults
  @ObservationIgnored private let systemOperations: SystemOperations
  @ObservationIgnored private let badgeUpdateDebounce: Duration

  /// Whether notification permissions are authorized
  public private(set) var isAuthorized: Bool = false

  /// Current authorization status
  public private(set) var authorizationStatus: UNAuthorizationStatus = .notDetermined

  /// Provider for localized notification strings
  private var stringProvider: NotificationStringProvider?

  /// Sets the string provider for localized notification content.
  /// - Parameter provider: The provider implementation from the app layer
  public func setStringProvider(_ provider: NotificationStringProvider) {
    stringProvider = provider
  }

  /// Read access for same-module collaborators (`NotificationActionHandler`)
  /// that build localized display strings.
  var strings: NotificationStringProvider? {
    stringProvider
  }

  /// Badge count
  public private(set) var badgeCount: Int = 0

  /// Whether message notifications are temporarily suppressed (during sync window)
  public var isSuppressingNotifications: Bool = false

  // MARK: - Active Conversation Tracking

  public var activeContactID: UUID?

  public var activeChannelID: UUID?

  public var activeChannelRadioID: UUID?

  public var activeRoomSessionID: UUID?

  @ObservationIgnored public var onActiveConversationChanged: ((UUID?, UUID?, UUID?) -> Void)?

  public func setActiveConversation(
    contactID: UUID? = nil,
    channelID: UUID? = nil,
    channelRadioID: UUID? = nil,
    roomSessionID: UUID? = nil
  ) {
    activeContactID = contactID
    activeChannelID = channelID
    activeChannelRadioID = channelRadioID
    activeRoomSessionID = roomSessionID
    onActiveConversationChanged?(contactID, channelID, channelRadioID)
  }

  // MARK: - Badge Management

  /// Callback to get total unread count from data layer
  /// Returns (contactUnread, channelUnread, roomUnread) tuple for preference-aware calculation
  /// Installed by `AppState.wireServicesIfConnected`.
  public var getBadgeCount: (@Sendable () async -> (contacts: Int, channels: Int, rooms: Int))?

  /// Pending badge update task (for debouncing rapid updates)
  private var pendingBadgeUpdate: Task<Void, Never>?

  // MARK: - Initialization

  public convenience init() {
    self.init(notificationDefaults: .standard, systemOperations: .live)
  }

  public init(
    notificationDefaults: UserDefaults,
    systemOperations: SystemOperations,
    badgeUpdateDebounce: Duration = .milliseconds(100)
  ) {
    self.notificationDefaults = notificationDefaults
    self.systemOperations = systemOperations
    self.badgeUpdateDebounce = badgeUpdateDebounce
  }

  /// Sets up notification categories and checks current authorization status.
  public func setup() async {
    Self.registerCategories(stringProvider: stringProvider)
    await checkAuthorizationStatus()
  }

  // MARK: - Authorization

  /// Requests notification authorization.
  @discardableResult
  public func requestAuthorization() async -> Bool {
    do {
      let options: UNAuthorizationOptions = [.alert, .sound, .badge]
      let granted = try await UNUserNotificationCenter.current().requestAuthorization(options: options)
      isAuthorized = granted
      authorizationStatus = granted ? .authorized : .denied
      return granted
    } catch {
      isAuthorized = false
      authorizationStatus = .denied
      return false
    }
  }

  /// Checks current authorization status.
  public func checkAuthorizationStatus() async {
    let status = await systemOperations.authorizationStatus()
    authorizationStatus = status
    isAuthorized = status == .authorized
  }

  // MARK: - Sending Notifications

  /// App `Chats` table entry that names an MCOimg, so a notification never shows Base91.
  private nonisolated static let mcoImageNameKey = "chats.mcoimg.image"
  private nonisolated static let mcoImageNameTable = "Chats"
  private nonisolated static let mcoImageNameFallback = "Pixel drawing"
  private nonisolated static let meshSeqNameKey = "chats.meshseq.sequence"
  private nonisolated static let meshSeqNameFallback = "Music sequence"

  /// Localized MCOimg name from the app bundle, or the English fallback when the table is absent.
  nonisolated static func mcoImageName(bundle: Bundle = .main) -> String {
    bundle.localizedString(forKey: mcoImageNameKey, value: mcoImageNameFallback, table: mcoImageNameTable)
  }

  nonisolated static func meshSeqName(bundle: Bundle = .main) -> String {
    bundle.localizedString(forKey: meshSeqNameKey, value: meshSeqNameFallback, table: mcoImageNameTable)
  }

  /// Space-joined MECP reading, then the sender prefix. Decode runs on `content`
  /// alone so a channel body is never parsed as `Ada: MECP/…`. Binary MCOimg and
  /// MeshSeq payloads project directly from bytes without text round-tripping.
  public nonisolated static func arrivalBody(
    content: MessageContent,
    senderName: String? = nil,
    bundle: Bundle = .main
  ) -> String {
    let body: String = switch content {
    case .mcoImageBytes:
      mcoImageName(bundle: bundle)
    case let .meshSeqBytes(bytes):
      MeshSeqCodec.fastSummary(
        bytes: bytes,
        fallbackTitle: meshSeqName(bundle: bundle)
      ) ?? meshSeqName(bundle: bundle)
    case let .text(messageText, hasInlineMedia):
      if hasInlineMedia, MCOImageCodec.isMCOImageText(messageText) {
        mcoImageName(bundle: bundle)
      } else if hasInlineMedia, let preview = MeshSeqCodec.fastDisplaySummaryText(
        for: messageText,
        fallbackTitle: meshSeqName(bundle: bundle)
      ) {
        preview
      } else {
        MECPCatalog.displayText(messageText, bundle: bundle)
      }
    }
    if let senderName, !senderName.isEmpty {
      return "\(senderName): \(body)"
    }
    return body
  }

  nonisolated static func arrivalBody(
    messageText: String,
    senderName: String? = nil,
    bundle: Bundle = .main
  ) -> String {
    arrivalBody(
      content: .text(
        messageText,
        hasInlineMedia: MCOImageCodec.hasMCOImagePrefix(messageText)
          || MeshSeqCodec.containsTextPrefix(messageText)
      ),
      senderName: senderName,
      bundle: bundle
    )
  }

  /// Posts a notification for a direct message.
  public func postDirectMessageNotification(
    from contactName: String,
    contactID: UUID,
    messageText: String,
    messageContent: MessageContent? = nil,
    messageID: UUID,
    isMuted: Bool = false,
    scope: ReceiveScope? = nil
  ) async {
    guard !isMuted, scope?.isCurrent != false, isAuthorized else { return }

    // Check granular preference
    guard preferences.contactMessagesEnabled else { return }

    // Skip system notification if suppressed (during sync window)
    // Unread counts and badges are updated separately by the caller
    guard !isSuppressingNotifications else { return }

    let content = UNMutableNotificationContent()
    content.title = contactName
    content.body = if let messageContent {
      Self.arrivalBody(content: messageContent)
    } else {
      Self.arrivalBody(messageText: messageText)
    }
    content.sound = preferences.soundEnabled ? .default : nil
    content.categoryIdentifier = NotificationCategory.directMessage.rawValue
    content.userInfo = [
      "contactID": contactID.uuidString,
      "messageID": messageID.uuidString,
      "type": "directMessage"
    ]
    content.threadIdentifier = contactID.uuidString

    let request = UNNotificationRequest(
      identifier: messageID.uuidString,
      content: content,
      trigger: nil
    )

    do {
      try await systemOperations.addNotificationRequest(request)
    } catch {
      logger.warning("Failed to post notification: \(error.localizedDescription)")
    }
  }

  public func postChannelMessageNotification(
    channelName: String,
    channelID: UUID,
    radioID: UUID,
    canReply: Bool = true,
    senderName: String?,
    messageText: String,
    messageContent: MessageContent? = nil,
    messageID: UUID,
    notificationLevel: NotificationLevel,
    hasSelfMention: Bool,
    scope: ReceiveScope
  ) async {
    guard scope.isCurrent, notificationLevel != .muted, notificationLevel != .mentionsOnly || hasSelfMention, isAuthorized else { return }

    guard preferences.channelMessagesEnabled else { return }

    guard !isSuppressingNotifications else { return }

    let content = UNMutableNotificationContent()
    content.title = channelName
    content.body = if let messageContent {
      Self.arrivalBody(content: messageContent, senderName: senderName)
    } else {
      Self.arrivalBody(messageText: messageText, senderName: senderName)
    }
    content.sound = preferences.soundEnabled ? .default : nil
    content.categoryIdentifier = (
      canReply ? NotificationCategory.channelMessage : NotificationCategory.channelMessageReadOnly
    ).rawValue
    content.userInfo = [
      "channelID": channelID.uuidString,
      "radioID": radioID.uuidString,
      "messageID": messageID.uuidString,
      "type": "channelMessage"
    ]
    content.threadIdentifier = "channel-\(radioID.uuidString)-\(channelID.uuidString)"

    let request = UNNotificationRequest(
      identifier: messageID.uuidString,
      content: content,
      trigger: nil
    )

    do {
      try await systemOperations.addNotificationRequest(request)
    } catch {
      logger.warning("Failed to post notification: \(error.localizedDescription)")
    }
  }

  /// Posts a notification for a room message.
  public func postRoomMessageNotification(
    roomName: String,
    sessionID: UUID,
    senderName: String?,
    messageText: String,
    messageID: UUID,
    notificationLevel: NotificationLevel,
    scope: ReceiveScope? = nil
  ) async {
    guard notificationLevel != .muted, isAuthorized else { return }

    // Check granular preference
    guard preferences.roomMessagesEnabled else { return }

    // Skip system notification if suppressed (during sync window)
    guard !isSuppressingNotifications else { return }

    let content = UNMutableNotificationContent()
    content.title = roomName
    content.body = Self.arrivalBody(messageText: messageText, senderName: senderName)
    content.sound = preferences.soundEnabled ? .default : nil
    content.categoryIdentifier = NotificationCategory.roomMessage.rawValue
    content.userInfo = [
      "roomName": roomName,
      "sessionID": sessionID.uuidString,
      "messageID": messageID.uuidString,
      "type": "roomMessage"
    ]
    content.threadIdentifier = "room-\(sessionID.uuidString)"

    let request = UNNotificationRequest(
      identifier: messageID.uuidString,
      content: content,
      trigger: nil
    )

    guard scope?.isCurrent != false else { return }
    do {
      try await systemOperations.addNotificationRequest(request)
    } catch {
      logger.warning("Failed to post notification: \(error.localizedDescription)")
    }
  }

  /// Posts a notification that a new contact was discovered.
  /// - Parameters:
  ///   - contactName: Display name of the discovered contact
  ///   - contactID: Unique identifier for the contact
  ///   - contactType: Type of node discovered (contact, repeater, or room)
  public func postNewContactNotification(
    contactName: String,
    contactID: UUID,
    contactType: ContactType
  ) async {
    guard isAuthorized else { return }

    // Check granular preference
    guard preferences.newContactDiscoveredEnabled else { return }

    // Per-type filtering
    switch contactType {
    case .chat, .sensor: guard preferences.discoveryContactEnabled else { return }
    case .repeater: guard preferences.discoveryRepeaterEnabled else { return }
    case .room: guard preferences.discoveryRoomEnabled else { return }
    }

    // Get localized title from provider, fallback to English
    let title = stringProvider?.discoveryNotificationTitle(for: contactType)
      ?? defaultDiscoveryTitle(for: contactType)

    let content = UNMutableNotificationContent()
    content.title = title
    content.body = contactName.isEmpty
      ? (stringProvider?.unknownContactName ?? "Unknown Contact")
      : contactName
    content.sound = preferences.soundEnabled ? .default : nil
    content.threadIdentifier = "discovery"
    content.userInfo = [
      "contactID": contactID.uuidString,
      "type": "newContact"
    ]

    let request = UNNotificationRequest(
      identifier: "new-contact-\(contactID.uuidString)",
      content: content,
      trigger: nil
    )

    do {
      try await systemOperations.addNotificationRequest(request)
    } catch {
      logger.warning("Failed to post notification: \(error.localizedDescription)")
    }
  }

  /// Default English titles when no string provider is set.
  func defaultDiscoveryTitle(for type: ContactType) -> String {
    switch type {
    case .chat: "New Contact Discovered"
    case .repeater: "New Repeater Discovered"
    case .room: "New Room Discovered"
    case .sensor: "New Sensor Discovered"
    }
  }

  public func postReactionNotification(
    reactorName: String,
    body: String,
    messageID: UUID,
    contactID: UUID?,
    channelID: UUID?,
    radioID: UUID?
  ) async {
    guard isAuthorized else { return }

    guard preferences.reactionNotificationsEnabled else { return }

    guard !isSuppressingNotifications else { return }

    let content = UNMutableNotificationContent()
    content.title = reactorName
    content.body = body

    content.sound = preferences.soundEnabled ? .default : nil
    content.categoryIdentifier = NotificationCategory.reaction.rawValue

    var userInfo: [String: Any] = [
      "messageID": messageID.uuidString,
      "type": "reaction"
    ]
    if let contactID {
      userInfo["contactID"] = contactID.uuidString
      content.threadIdentifier = "reaction-contact-\(contactID.uuidString)"
    }
    if let channelID, let radioID {
      userInfo["channelID"] = channelID.uuidString
      userInfo["radioID"] = radioID.uuidString
      content.threadIdentifier = "reaction-channel-\(radioID.uuidString)-\(channelID.uuidString)"
    }
    content.userInfo = userInfo

    // Unique identifier per reaction to avoid replacing previous notifications
    let request = UNNotificationRequest(
      identifier: "reaction-\(messageID.uuidString)-\(reactorName)-\(Date().timeIntervalSince1970)",
      content: content,
      trigger: nil
    )

    do {
      try await systemOperations.addNotificationRequest(request)
    } catch {
      logger.warning("Failed to post notification: \(error.localizedDescription)")
    }
  }

  /// Whether a low-battery alert can be submitted. The enabled flag is read on each call.
  public var canPostLowBatteryNotification: Bool {
    let fresh = NotificationPreferences(defaults: notificationDefaults)
    return isAuthorized && fresh.lowBatteryEnabled
  }

  /// Posts a low battery warning notification.
  /// - Returns: `true` when the system accepted the request.
  public func postLowBatteryNotification(
    radioID: UUID,
    deviceName: String,
    batteryPercentage: Int
  ) async -> Bool {
    let fresh = NotificationPreferences(defaults: notificationDefaults)
    guard isAuthorized, fresh.lowBatteryEnabled else { return false }

    let content = UNMutableNotificationContent()
    content.title = stringProvider?.lowBatteryTitle ?? "Low Battery"
    content.body = stringProvider?.lowBatteryBody(deviceName: deviceName, percentage: batteryPercentage)
      ?? "\(deviceName) battery is at \(batteryPercentage)%"
    content.sound = fresh.soundEnabled ? .default : nil
    content.categoryIdentifier = NotificationCategory.lowBattery.rawValue
    content.userInfo = [
      "type": "lowBattery",
      "batteryPercentage": batteryPercentage,
      "radioID": radioID.uuidString
    ]

    let request = UNNotificationRequest(
      identifier: "low-battery-\(radioID.uuidString)",
      content: content,
      trigger: nil
    )

    do {
      try await systemOperations.addNotificationRequest(request)
      return true
    } catch {
      logger.warning("Failed to post notification: \(error.localizedDescription)")
      return false
    }
  }

  public func postQuickReplyFailedNotification(
    contactName: String,
    contactID: UUID
  ) async {
    guard isAuthorized else { return }
    let request = Self.quickReplyFailedRequest(
      contactName: contactName,
      contactID: contactID,
      stringProvider: stringProvider
    )
    do {
      try await systemOperations.addNotificationRequest(request)
    } catch {
      logger.warning("Failed to post notification: \(error.localizedDescription)")
    }
  }

  public func postChannelQuickReplyFailedNotification(
    channelName: String,
    radioID: UUID,
    channelID: UUID
  ) async {
    guard isAuthorized else { return }
    let request = Self.channelQuickReplyFailedRequest(
      channelName: channelName,
      radioID: radioID,
      channelID: channelID,
      stringProvider: stringProvider
    )
    do {
      try await systemOperations.addNotificationRequest(request)
    } catch {
      logger.warning("Failed to post notification: \(error.localizedDescription)")
    }
  }

  // MARK: - Badge Management Methods

  private var preferences: NotificationPreferences {
    NotificationPreferences(defaults: notificationDefaults)
  }

  /// Schedules a coalesced badge refresh without suspending the caller.
  public func scheduleBadgeUpdate(shouldPublish: @escaping @MainActor () -> Bool = { true }) {
    _ = enqueueBadgeUpdate(shouldPublish: shouldPublish)
  }

  /// Cancels any queued debounced badge update on service teardown.
  public func cancelPendingBadgeUpdate() {
    pendingBadgeUpdate?.cancel()
    pendingBadgeUpdate = nil
  }

  /// Updates the app badge count from the database, coalescing rapid arrivals.
  public func updateBadgeCount(shouldPublish: @escaping @MainActor () -> Bool = { true }) async {
    let update = enqueueBadgeUpdate(shouldPublish: shouldPublish)
    await withTaskCancellationHandler {
      await update.value
    } onCancel: {
      update.cancel()
    }
  }

  private func enqueueBadgeUpdate(shouldPublish: @escaping @MainActor () -> Bool) -> Task<Void, Never> {
    pendingBadgeUpdate?.cancel()
    let debounce = badgeUpdateDebounce
    let update = Task {
      if debounce > .zero {
        try? await Task.sleep(for: debounce)
      }
      guard !Task.isCancelled else { return }
      await performBadgeUpdate(shouldPublish: shouldPublish)
    }
    pendingBadgeUpdate = update
    return update
  }

  private func performBadgeUpdate(shouldPublish: @MainActor () -> Bool) async {
    guard let getBadgeCount else { return }
    let counts: (contacts: Int, channels: Int, rooms: Int) = if NotificationPreferences(defaults: notificationDefaults).badgeEnabled {
      await getBadgeCount()
    } else {
      (0, 0, 0)
    }
    guard !Task.isCancelled, self.getBadgeCount != nil, shouldPublish() else { return }
    let prefs = NotificationPreferences(defaults: notificationDefaults)
    let totalUnread = Self.badgeCount(unreadCounts: counts, preferences: prefs)
    if badgeCount != totalUnread {
      badgeCount = totalUnread
    }
    try? await systemOperations.setBadgeCount(totalUnread)
  }

  /// Remove a delivered notification by message ID
  public func removeDeliveredNotification(messageID: UUID) {
    systemOperations.removeDeliveredNotifications([messageID.uuidString])
  }

  public func removeDeliveredNotifications(forContactID contactID: UUID) async {
    await removeDeliveredNotifications(forContactIDs: [contactID])
  }

  /// Removes requests for these contacts with one delivered-request snapshot.
  public func removeDeliveredNotifications(forContactIDs contactIDs: Set<UUID>) async {
    let identifiers = await Self.deliveredNotificationIdentifiers(
      forContactIDs: contactIDs, systemOperations: systemOperations
    )
    if !identifiers.isEmpty { systemOperations.removeDeliveredNotifications(identifiers) }
  }

  public func removeDeliveredNotifications(
    forChannelID channelID: UUID,
    radioID: UUID,
    legacyChannelIndex: UInt8? = nil
  ) async {
    await removeDeliveredNotifications(
      forChannelIDs: [channelID],
      radioID: radioID,
      legacyChannelIndices: legacyChannelIndex.map { [$0] } ?? []
    )
  }

  public func removeDeliveredNotifications(
    forChannelIDs channelIDs: Set<UUID>,
    radioID: UUID,
    legacyChannelIndices: Set<UInt8> = []
  ) async {
    let identifiers = await Self.deliveredNotificationIdentifiers(
      forChannelIDs: channelIDs,
      radioID: radioID,
      legacyChannelIndices: legacyChannelIndices,
      systemOperations: systemOperations
    )
    if !identifiers.isEmpty { systemOperations.removeDeliveredNotifications(identifiers) }
  }

  public func removeDeliveredNotifications(forRoomSessionID sessionID: UUID) async {
    let identifiers = await Self.deliveredNotificationIdentifiers(
      forRoomSessionID: sessionID, systemOperations: systemOperations
    )
    if !identifiers.isEmpty { systemOperations.removeDeliveredNotifications(identifiers) }
  }
}
