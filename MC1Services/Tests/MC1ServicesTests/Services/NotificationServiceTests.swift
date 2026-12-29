// NotificationServiceTests.swift
import Foundation
@testable import MC1Services
import Testing
import UserNotifications

@Suite("NotificationService Tests")
struct NotificationServiceTests {
  // MARK: - Routing Parsing Tests

  @Test
  func `parseResponse maps quick reply, mark read, and default taps including legacy channelIndex fallback`() {
    let contactID = UUID()
    let messageID = UUID()
    let radioID = UUID()
    let channelID = UUID()
    let sessionID = UUID()

    #expect(
      NotificationService.parseResponse(
        actionIdentifier: NotificationAction.reply.rawValue,
        userInfo: ["contactID": contactID.uuidString],
        userText: "hi"
      ) == .directMessageReply(contactID: contactID, text: "hi")
    )
    #expect(
      NotificationService.parseResponse(
        actionIdentifier: NotificationAction.reply.rawValue,
        userInfo: ["channelID": channelID.uuidString, "radioID": radioID.uuidString],
        userText: "ch"
      ) == .channelReply(radioID: radioID, channel: .channelID(channelID), text: "ch")
    )
    #expect(
      NotificationService.parseResponse(
        actionIdentifier: NotificationAction.reply.rawValue,
        userInfo: ["channelIndex": 2, "radioID": radioID.uuidString],
        userText: "legacy"
      ) == .channelReply(radioID: radioID, channel: .legacySlotIndex(2), text: "legacy")
    )
    #expect(
      NotificationService.parseResponse(
        actionIdentifier: NotificationAction.markRead.rawValue,
        userInfo: ["channelID": channelID.uuidString, "radioID": radioID.uuidString, "messageID": messageID.uuidString],
        userText: nil
      ) == .channelMarkAsRead(radioID: radioID, channel: .channelID(channelID), messageID: messageID)
    )
    #expect(
      NotificationService.parseResponse(
        actionIdentifier: NotificationAction.markRead.rawValue,
        userInfo: ["channelIndex": 4, "radioID": radioID.uuidString, "messageID": messageID.uuidString],
        userText: nil
      ) == .channelMarkAsRead(radioID: radioID, channel: .legacySlotIndex(4), messageID: messageID)
    )
    #expect(
      NotificationService.parseResponse(
        actionIdentifier: NotificationAction.markRead.rawValue,
        userInfo: ["sessionID": sessionID.uuidString, "messageID": messageID.uuidString],
        userText: nil
      ) == .roomMarkAsRead(sessionID: sessionID, messageID: messageID)
    )
    #expect(
      NotificationService.parseResponse(
        actionIdentifier: UNNotificationDefaultActionIdentifier,
        userInfo: ["type": "reaction", "messageID": messageID.uuidString, "contactID": contactID.uuidString],
        userText: nil
      ) == .reactionTap(contactID: contactID, channel: nil, radioID: nil, messageID: messageID)
    )
    #expect(
      NotificationService.parseResponse(
        actionIdentifier: UNNotificationDefaultActionIdentifier,
        userInfo: [
          "type": "reaction",
          "messageID": messageID.uuidString,
          "channelID": channelID.uuidString,
          "radioID": radioID.uuidString
        ],
        userText: nil
      ) == .reactionTap(contactID: nil, channel: .channelID(channelID), radioID: radioID, messageID: messageID)
    )
    #expect(
      NotificationService.parseResponse(
        actionIdentifier: UNNotificationDefaultActionIdentifier,
        userInfo: ["channelID": channelID.uuidString, "radioID": radioID.uuidString],
        userText: nil
      ) == .channelTap(radioID: radioID, channel: .channelID(channelID))
    )
    #expect(
      NotificationService.parseResponse(
        actionIdentifier: UNNotificationDefaultActionIdentifier,
        userInfo: ["channelIndex": 1, "radioID": radioID.uuidString],
        userText: nil
      ) == .channelTap(radioID: radioID, channel: .legacySlotIndex(1))
    )
    #expect(
      NotificationService.parseResponse(
        actionIdentifier: UNNotificationDefaultActionIdentifier,
        userInfo: ["type": "newContact", "contactID": contactID.uuidString],
        userText: nil
      ) == .newContactTap(contactID: contactID)
    )
  }

  @Test
  @MainActor
  func `shouldPresent suppresses notifications matching the active conversation`() {
    let service = NotificationService()
    let contactID = UUID()
    let channelID = UUID()
    let radioID = UUID()
    let sessionID = UUID()

    service.setActiveConversation(contactID: contactID)
    #expect(service.shouldPresent(userInfo: ["contactID": contactID.uuidString]) == [])
    #expect(service.shouldPresent(userInfo: ["contactID": UUID().uuidString]) == [.banner, .sound, .badge])

    service.setActiveConversation(channelID: channelID, channelRadioID: radioID)
    #expect(service.shouldPresent(userInfo: ["channelID": channelID.uuidString, "radioID": radioID.uuidString]) == [])
    #expect(service.shouldPresent(userInfo: ["channelID": channelID.uuidString, "radioID": UUID().uuidString]) == [.banner, .sound, .badge])
    #expect(service.shouldPresent(userInfo: ["channelID": UUID().uuidString, "radioID": radioID.uuidString]) == [.banner, .sound, .badge])

    service.setActiveConversation(roomSessionID: sessionID)
    #expect(service.shouldPresent(userInfo: ["sessionID": sessionID.uuidString]) == [])
  }

  @Test
  @MainActor
  func `Room message notification is suppressed when isSuppressingNotifications is true`() async {
    let service = NotificationService()
    service.isSuppressingNotifications = true

    // Should return without posting (no crash, no notification)
    await service.postRoomMessageNotification(
      roomName: "TestRoom",
      sessionID: UUID(),
      senderName: "Alice",
      messageText: "Hello",
      messageID: UUID(),
      notificationLevel: .all
    )

    // Badge count should not increment when suppressed
    #expect(service.badgeCount == 0)
  }

  @Test
  @MainActor
  func `setActiveConversation populates only the passed slot and clears the rest`() {
    let service = NotificationService()
    let contactID = UUID()
    let channelID = UUID()
    let channelRadioID = UUID()
    let roomSessionID = UUID()

    // Pre-populate every slot so the setter must clear the unpassed ones.
    service.activeContactID = contactID
    service.activeChannelID = channelID
    service.activeChannelRadioID = channelRadioID
    service.activeRoomSessionID = roomSessionID

    // Opening a DM clears channel and room slots.
    service.setActiveConversation(contactID: contactID)
    #expect(service.activeContactID == contactID)
    #expect(service.activeChannelID == nil)
    #expect(service.activeChannelRadioID == nil)
    #expect(service.activeRoomSessionID == nil)

    // Opening a channel clears the contact slot.
    let nextChannelID = UUID()
    service.setActiveConversation(channelID: nextChannelID, channelRadioID: channelRadioID)
    #expect(service.activeContactID == nil)
    #expect(service.activeChannelID == nextChannelID)
    #expect(service.activeChannelRadioID == channelRadioID)
    #expect(service.activeRoomSessionID == nil)

    // Opening a room clears the channel slots.
    service.setActiveConversation(roomSessionID: roomSessionID)
    #expect(service.activeContactID == nil)
    #expect(service.activeChannelID == nil)
    #expect(service.activeChannelRadioID == nil)
    #expect(service.activeRoomSessionID == roomSessionID)
  }

  @Test
  @MainActor
  func `onActiveConversationChanged emits exact tuples across DM, channel, room, and clear transitions`() {
    struct Snapshot: Equatable {
      let contactID: UUID?
      let channelID: UUID?
      let channelRadioID: UUID?
    }

    let service = NotificationService()
    let contactID = UUID()
    let channelID = UUID()
    let channelRadioID = UUID()
    let roomSessionID = UUID()
    var recorded: [Snapshot] = []
    service.onActiveConversationChanged = { contact, channel, radio in
      recorded.append(Snapshot(contactID: contact, channelID: channel, channelRadioID: radio))
    }

    service.setActiveConversation(contactID: contactID)
    service.setActiveConversation(channelID: channelID, channelRadioID: channelRadioID)
    service.setActiveConversation(roomSessionID: roomSessionID)
    service.setActiveConversation()

    #expect(recorded == [
      Snapshot(contactID: contactID, channelID: nil, channelRadioID: nil),
      Snapshot(contactID: nil, channelID: channelID, channelRadioID: channelRadioID),
      Snapshot(contactID: nil, channelID: nil, channelRadioID: nil),
      Snapshot(contactID: nil, channelID: nil, channelRadioID: nil)
    ])
  }

  @Test
  @MainActor
  func `low battery notification is keyed by radio and uses the current message`() async throws {
    let fixture = try await LowBatteryNotificationFixture()
    defer { fixture.cleanup() }
    let radioID = UUID()
    let posted = await fixture.service.postLowBatteryNotification(
      radioID: radioID,
      deviceName: "Field Radio",
      batteryPercentage: 15
    )
    #expect(posted)
    let request = try #require(fixture.recorder.requests.first)
    #expect(request.identifier == "low-battery-\(radioID.uuidString)")
    #expect(request.content.title == "Low Battery")
    #expect(request.content.body == "Field Radio battery is at 15%")
    #expect(request.content.userInfo["radioID"] as? String == radioID.uuidString)
    #expect(request.content.userInfo["batteryPercentage"] as? Int == 15)
    #expect(fixture.service.canPostLowBatteryNotification)
  }

  @Test
  @MainActor
  func `low battery notification follows a fresh enabled flag`() async throws {
    let fixture = try await LowBatteryNotificationFixture()
    defer { fixture.cleanup() }
    // Contact messages off returns after the preference cache fills, before UserNotifications.
    fixture.defaults.set(false, forKey: AppStorageKey.notifyContactMessages.rawValue)
    await fixture.service.postDirectMessageNotification(
      from: "Ada",
      contactID: UUID(),
      messageText: "hello",
      messageID: UUID()
    )
    fixture.defaults.set(false, forKey: AppStorageKey.notifyLowBattery.rawValue)
    let posted = await fixture.service.postLowBatteryNotification(
      radioID: UUID(),
      deviceName: "Field Radio",
      batteryPercentage: 15
    )
    #expect(!posted)
    #expect(!fixture.service.canPostLowBatteryNotification)
    #expect(fixture.recorder.requests.isEmpty)
  }

  @Test
  @MainActor
  func `low battery notification is skipped when unauthorized or the system rejects it`() async throws {
    let fixture = try await LowBatteryNotificationFixture()
    defer { fixture.cleanup() }
    fixture.recorder.authorizationStatus = .denied
    await fixture.service.checkAuthorizationStatus()
    let unauthorized = await fixture.service.postLowBatteryNotification(
      radioID: UUID(),
      deviceName: "Field Radio",
      batteryPercentage: 15
    )
    #expect(!unauthorized)
    #expect(fixture.recorder.requests.isEmpty)

    fixture.recorder.authorizationStatus = .authorized
    await fixture.service.checkAuthorizationStatus()
    fixture.recorder.shouldFail = true
    let rejected = await fixture.service.postLowBatteryNotification(
      radioID: UUID(),
      deviceName: "Field Radio",
      batteryPercentage: 15
    )
    #expect(!rejected)
    #expect(fixture.recorder.requests.isEmpty)
  }

  @Test
  @MainActor
  func `checkAuthorizationStatus refreshes cached status and isAuthorized`() async throws {
    let suiteName = "test.notification-auth-refresh.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suiteName))
    defaults.removePersistentDomain(forName: suiteName)
    defer { defaults.removePersistentDomain(forName: suiteName) }

    let box = AuthorizationStatusBox(status: .notDetermined)
    let service = NotificationService(
      notificationDefaults: defaults,
      systemOperations: NotificationService.SystemOperations(
        setBadgeCount: { _ in },
        deliveredRequests: { [] },
        removeDeliveredNotifications: { _ in },
        authorizationStatus: { box.status }
      )
    )

    await service.checkAuthorizationStatus()
    #expect(service.authorizationStatus == .notDetermined)
    #expect(!service.isAuthorized)

    box.status = .authorized
    await service.checkAuthorizationStatus()
    #expect(service.authorizationStatus == .authorized)
    #expect(service.isAuthorized)

    box.status = .denied
    await service.checkAuthorizationStatus()
    #expect(service.authorizationStatus == .denied)
    #expect(!service.isAuthorized)
  }

  @Test
  @MainActor
  func `message notifications route through systemOperations without setting content badge`() async throws {
    let fixture = try await LowBatteryNotificationFixture()
    defer { fixture.cleanup() }
    let contactID = UUID()
    let channelID = UUID()
    let radioID = UUID()
    let sessionID = UUID()
    await fixture.service.postDirectMessageNotification(
      from: "Alice",
      contactID: contactID,
      messageText: "Hello",
      messageID: UUID()
    )
    await fixture.service.postChannelMessageNotification(
      channelName: "Public",
      channelID: channelID,
      radioID: radioID,
      senderName: "Bob",
      messageText: "Broadcast",
      messageID: UUID(),
      notificationLevel: .all,
      hasSelfMention: false,
      scope: ReceiveScope(radioID: radioID, link: CancellationToken(), partition: CancellationToken())
    )
    await fixture.service.postRoomMessageNotification(
      roomName: "Camp",
      sessionID: sessionID,
      senderName: "Carol",
      messageText: "Ready",
      messageID: UUID(),
      notificationLevel: .all
    )

    #expect(fixture.recorder.requests.count == 3)
    #expect(fixture.recorder.requests.allSatisfy { $0.content.badge == nil })
    let channelRequest = fixture.recorder.requests[1]
    #expect(channelRequest.content.categoryIdentifier == NotificationCategory.channelMessage.rawValue)
    #expect(channelRequest.content.userInfo["channelID"] as? String == channelID.uuidString)
    #expect(channelRequest.content.userInfo["channelIndex"] == nil)
  }

  @Test
  @MainActor
  func `unslotted channel notification disables quick-reply category`() async throws {
    let fixture = try await LowBatteryNotificationFixture()
    defer { fixture.cleanup() }
    let radioID = UUID()
    let channelID = UUID()

    await fixture.service.postChannelMessageNotification(
      channelName: "Archived",
      channelID: channelID,
      radioID: radioID,
      canReply: false,
      senderName: "Bob",
      messageText: "Offline update",
      messageID: UUID(),
      notificationLevel: .all,
      hasSelfMention: false,
      scope: ReceiveScope(radioID: radioID, link: CancellationToken(), partition: CancellationToken())
    )

    let request = try #require(fixture.recorder.requests.first)
    #expect(request.content.categoryIdentifier == NotificationCategory.channelMessageReadOnly.rawValue)

    let categories = NotificationService.notificationCategories()
    let readOnlyCategory = try #require(
      categories.first { $0.identifier == NotificationCategory.channelMessageReadOnly.rawValue }
    )
    #expect(readOnlyCategory.actions.map(\.identifier) == [NotificationAction.markRead.rawValue])

    let replyCategory = try #require(
      categories.first { $0.identifier == NotificationCategory.channelMessage.rawValue }
    )
    #expect(
      replyCategory.actions.map(\.identifier)
        == [NotificationAction.reply.rawValue, NotificationAction.markRead.rawValue]
    )
  }
}

@MainActor
private final class AuthorizationStatusBox {
  var status: UNAuthorizationStatus

  init(status: UNAuthorizationStatus) {
    self.status = status
  }
}

@MainActor
private final class LowBatteryNotificationRecorder {
  var requests: [UNNotificationRequest] = []
  var shouldFail = false
  var authorizationStatus: UNAuthorizationStatus = .authorized
  private(set) var operations: NotificationService.SystemOperations!

  init() {
    operations = NotificationService.SystemOperations(
      setBadgeCount: { _ in },
      deliveredRequests: { [] },
      removeDeliveredNotifications: { _ in },
      addNotificationRequest: { [weak self] request in
        guard let self else { return }
        if self.shouldFail {
          throw LowBatteryNotificationPostError()
        }
        self.requests.append(request)
      },
      authorizationStatus: { [weak self] in
        self?.authorizationStatus ?? .notDetermined
      }
    )
  }
}

private struct LowBatteryNotificationPostError: Error {}

@MainActor
private struct LowBatteryNotificationFixture {
  let defaults: UserDefaults
  let suiteName: String
  let recorder: LowBatteryNotificationRecorder
  let service: NotificationService

  init() async throws {
    let suiteName = "test.low-battery-notification.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suiteName))
    defaults.removePersistentDomain(forName: suiteName)
    let recorder = LowBatteryNotificationRecorder()
    let service = NotificationService(notificationDefaults: defaults, systemOperations: recorder.operations)
    await service.checkAuthorizationStatus()
    self.defaults = defaults
    self.suiteName = suiteName
    self.recorder = recorder
    self.service = service
  }

  func cleanup() {
    defaults.removePersistentDomain(forName: suiteName)
  }
}
