import Foundation
import os
import UserNotifications

public enum NotificationChannelTarget: Sendable, Equatable {
  case channelID(UUID)
  /// Read-only fallback for pre-upgrade delivered notifications that only carried `channelIndex`.
  case legacySlotIndex(UInt8)

  public var legacySlotIndex: UInt8? {
    if case let .legacySlotIndex(index) = self {
      return index
    }
    return nil
  }

  public func resolveChannel(radioID: UUID, in dataStore: RustDataStore) async -> ChannelDTO? {
    switch self {
    case let .channelID(id):
      try? await dataStore.fetchChannel(id: id)
    case let .legacySlotIndex(index):
      try? await dataStore.fetchChannel(radioID: radioID, index: index)
    }
  }
}

public enum NotificationUserAction: Sendable, Equatable {
  case directMessageReply(contactID: UUID, text: String)
  case channelReply(radioID: UUID, channel: NotificationChannelTarget, text: String)
  case directMessageMarkAsRead(contactID: UUID, messageID: UUID)
  case channelMarkAsRead(radioID: UUID, channel: NotificationChannelTarget, messageID: UUID)
  case roomMarkAsRead(sessionID: UUID, messageID: UUID)
  case reactionTap(contactID: UUID?, channel: NotificationChannelTarget?, radioID: UUID?, messageID: UUID)
  case newContactTap(contactID: UUID)
  case directMessageTap(contactID: UUID)
  case channelTap(radioID: UUID, channel: NotificationChannelTarget)
  case roomTap(sessionID: UUID)
}

public extension NotificationService {
  private static let routingLogger = Logger(subsystem: "com.mc1", category: "Notifications")

  nonisolated static func parseResponse(
    actionIdentifier: String,
    userInfo: [AnyHashable: Any],
    userText: String?
  ) -> NotificationUserAction? {
    switch actionIdentifier {
    case NotificationAction.reply.rawValue:
      guard let replyText = userText else { return nil }
      if let contactID = uuidValue(forKey: "contactID", in: userInfo) {
        return .directMessageReply(contactID: contactID, text: replyText)
      }
      if let channel = channelTargetValue(in: userInfo),
         let radioID = uuidValue(forKey: "radioID", in: userInfo) {
        return .channelReply(radioID: radioID, channel: channel, text: replyText)
      }
      return nil

    case NotificationAction.markRead.rawValue:
      guard let messageID = uuidValue(forKey: "messageID", in: userInfo) else { return nil }
      if let contactID = uuidValue(forKey: "contactID", in: userInfo) {
        return .directMessageMarkAsRead(contactID: contactID, messageID: messageID)
      }
      if let channel = channelTargetValue(in: userInfo),
         let radioID = uuidValue(forKey: "radioID", in: userInfo) {
        return .channelMarkAsRead(radioID: radioID, channel: channel, messageID: messageID)
      }
      if let sessionID = uuidValue(forKey: "sessionID", in: userInfo) {
        return .roomMarkAsRead(sessionID: sessionID, messageID: messageID)
      }
      return nil

    case UNNotificationDefaultActionIdentifier:
      let notificationType = userInfo["type"] as? String
      if notificationType == "reaction",
         let messageID = uuidValue(forKey: "messageID", in: userInfo) {
        return .reactionTap(
          contactID: uuidValue(forKey: "contactID", in: userInfo),
          channel: channelTargetValue(in: userInfo),
          radioID: uuidValue(forKey: "radioID", in: userInfo),
          messageID: messageID
        )
      }
      if let contactID = uuidValue(forKey: "contactID", in: userInfo) {
        return notificationType == "newContact"
          ? .newContactTap(contactID: contactID)
          : .directMessageTap(contactID: contactID)
      }
      if let channel = channelTargetValue(in: userInfo),
         let radioID = uuidValue(forKey: "radioID", in: userInfo) {
        return .channelTap(radioID: radioID, channel: channel)
      }
      if let sessionID = uuidValue(forKey: "sessionID", in: userInfo) {
        return .roomTap(sessionID: sessionID)
      }
      return nil

    default:
      return nil
    }
  }

  func shouldPresent(userInfo: [AnyHashable: Any]) -> UNNotificationPresentationOptions {
    if let contactID = Self.uuidValue(forKey: "contactID", in: userInfo),
       contactID == activeContactID {
      return []
    }
    if let channelID = Self.uuidValue(forKey: "channelID", in: userInfo),
       let radioID = Self.uuidValue(forKey: "radioID", in: userInfo),
       channelID == activeChannelID,
       radioID == activeChannelRadioID {
      return []
    }
    if let sessionID = Self.uuidValue(forKey: "sessionID", in: userInfo),
       sessionID == activeRoomSessionID {
      return []
    }
    return [.banner, .sound, .badge]
  }

  nonisolated static func notificationCategories(
    stringProvider: (any NotificationStringProvider)? = nil
  ) -> Set<UNNotificationCategory> {
    let replyAction = UNTextInputNotificationAction(
      identifier: NotificationAction.reply.rawValue,
      title: stringProvider?.replyActionTitle ?? "Reply",
      options: [.authenticationRequired],
      textInputButtonTitle: stringProvider?.sendButtonTitle ?? "Send",
      textInputPlaceholder: stringProvider?.messagePlaceholder ?? "Message..."
    )

    let markReadAction = UNNotificationAction(
      identifier: NotificationAction.markRead.rawValue,
      title: stringProvider?.markAsReadActionTitle ?? "Mark as Read",
      options: []
    )

    let directMessageCategory = UNNotificationCategory(
      identifier: NotificationCategory.directMessage.rawValue,
      actions: [replyAction, markReadAction],
      intentIdentifiers: [],
      options: [.customDismissAction]
    )

    let channelMessageCategory = UNNotificationCategory(
      identifier: NotificationCategory.channelMessage.rawValue,
      actions: [replyAction, markReadAction],
      intentIdentifiers: [],
      options: [.customDismissAction]
    )

    let channelMessageReadOnlyCategory = UNNotificationCategory(
      identifier: NotificationCategory.channelMessageReadOnly.rawValue,
      actions: [markReadAction],
      intentIdentifiers: [],
      options: [.customDismissAction]
    )

    let roomMessageCategory = UNNotificationCategory(
      identifier: NotificationCategory.roomMessage.rawValue,
      actions: [markReadAction],
      intentIdentifiers: [],
      options: [.customDismissAction]
    )

    let reactionCategory = UNNotificationCategory(
      identifier: NotificationCategory.reaction.rawValue,
      actions: [],
      intentIdentifiers: [],
      options: []
    )

    let lowBatteryCategory = UNNotificationCategory(
      identifier: NotificationCategory.lowBattery.rawValue,
      actions: [],
      intentIdentifiers: [],
      options: []
    )

    return [
      directMessageCategory,
      channelMessageCategory,
      channelMessageReadOnlyCategory,
      roomMessageCategory,
      reactionCategory,
      lowBatteryCategory
    ]
  }

  static func registerCategories(stringProvider: (any NotificationStringProvider)? = nil) {
    UNUserNotificationCenter.current().setNotificationCategories(
      notificationCategories(stringProvider: stringProvider)
    )
  }

  static func postQuickReplyFailedNotification(
    contactName: String,
    contactID: UUID,
    stringProvider: (any NotificationStringProvider)? = nil,
    systemOperations: SystemOperations = .live
  ) async {
    guard await systemOperations.authorizationStatus() == .authorized else { return }
    let request = quickReplyFailedRequest(
      contactName: contactName,
      contactID: contactID,
      stringProvider: stringProvider
    )
    await addNotificationRequest(request, via: systemOperations)
  }

  static func postChannelQuickReplyFailedNotification(
    channelName: String,
    radioID: UUID,
    channelID: UUID,
    stringProvider: (any NotificationStringProvider)? = nil,
    systemOperations: SystemOperations = .live
  ) async {
    guard await systemOperations.authorizationStatus() == .authorized else { return }
    let request = channelQuickReplyFailedRequest(
      channelName: channelName,
      radioID: radioID,
      channelID: channelID,
      stringProvider: stringProvider
    )
    await addNotificationRequest(request, via: systemOperations)
  }

  static func quickReplyFailedRequest(
    contactName: String,
    contactID: UUID,
    stringProvider: (any NotificationStringProvider)?
  ) -> UNNotificationRequest {
    let content = UNMutableNotificationContent()
    content.title = stringProvider?.quickReplyFailedTitle ?? "Message Not Sent"
    content.body = stringProvider?.quickReplyFailedBody(conversationName: contactName)
      ?? "Your reply to \(contactName) couldn't be sent."
    content.sound = .default
    content.categoryIdentifier = NotificationCategory.directMessage.rawValue
    content.userInfo = [
      "contactID": contactID.uuidString,
      "type": "quickReplyFailed"
    ]

    return UNNotificationRequest(
      identifier: "quick-reply-failed-\(contactID.uuidString)-\(Date().timeIntervalSince1970)",
      content: content,
      trigger: nil
    )
  }

  static func channelQuickReplyFailedRequest(
    channelName: String,
    radioID: UUID,
    channelID: UUID,
    stringProvider: (any NotificationStringProvider)?
  ) -> UNNotificationRequest {
    let content = UNMutableNotificationContent()
    content.title = stringProvider?.quickReplyFailedTitle ?? "Message Not Sent"
    content.body = stringProvider?.quickReplyFailedBody(conversationName: channelName)
      ?? "Your reply to \(channelName) couldn't be sent."
    content.sound = .default
    content.userInfo = [
      "channelID": channelID.uuidString,
      "radioID": radioID.uuidString,
      "type": "channelQuickReplyFailed"
    ]

    return UNNotificationRequest(
      identifier: "channel-reply-failed-\(radioID.uuidString)-\(channelID.uuidString)-\(Date().timeIntervalSince1970)",
      content: content,
      trigger: nil
    )
  }

  private static func addNotificationRequest(
    _ request: UNNotificationRequest,
    via systemOperations: SystemOperations
  ) async {
    do {
      try await systemOperations.addNotificationRequest(request)
    } catch {
      routingLogger.warning("Failed to post notification: \(error.localizedDescription)")
    }
  }

  private nonisolated static func uuidValue(forKey key: String, in userInfo: [AnyHashable: Any]) -> UUID? {
    (userInfo[key] as? String).flatMap(UUID.init(uuidString:))
  }

  private nonisolated static func channelTargetValue(in userInfo: [AnyHashable: Any]) -> NotificationChannelTarget? {
    if let channelID = uuidValue(forKey: "channelID", in: userInfo) {
      return .channelID(channelID)
    }
    if let channelIndex = channelIndexValue(in: userInfo) {
      return .legacySlotIndex(channelIndex)
    }
    return nil
  }

  private nonisolated static func channelIndexValue(in userInfo: [AnyHashable: Any]) -> UInt8? {
    (userInfo["channelIndex"] as? Int).flatMap(UInt8.init(exactly:))
  }
}
