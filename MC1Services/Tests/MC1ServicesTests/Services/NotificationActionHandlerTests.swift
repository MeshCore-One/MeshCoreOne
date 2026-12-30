import Foundation
@testable import MC1Services
@testable import MC1TestSupport
import Testing
import UserNotifications

@Suite("NotificationActionHandler Tests")
struct NotificationActionHandlerTests {
  /// Minimal provider for channel-name fallback selection tests.
  private struct MockStringProvider: NotificationStringProvider {
    func discoveryNotificationTitle(for type: ContactType) -> String {
      "Mock Title"
    }

    var replyActionTitle: String {
      "Mock Reply"
    }

    var sendButtonTitle: String {
      "Mock Send"
    }

    var messagePlaceholder: String {
      "Mock Placeholder"
    }

    var markAsReadActionTitle: String {
      "Mock Mark as Read"
    }

    var lowBatteryTitle: String {
      "Mock Low Battery"
    }

    func lowBatteryBody(deviceName: String, percentage: Int) -> String {
      "Mock Battery"
    }

    var quickReplyFailedTitle: String {
      "Mock Not Sent"
    }

    func quickReplyFailedBody(conversationName: String) -> String {
      "Mock Failed"
    }

    var unknownContactName: String {
      "Mock Unknown"
    }

    func defaultChannelName(index: Int) -> String {
      "Localized Channel \(index)"
    }

    func reactionNotificationBody(emoji: String, messagePreview: String) -> String {
      "Mock reacted \(emoji) to \(messagePreview)"
    }
  }

  // MARK: - Reaction Preview Truncation

  @Test(arguments: [
    (String(repeating: "a", count: 49), String(repeating: "a", count: 49)),
    (String(repeating: "b", count: 50), String(repeating: "b", count: 50)),
    (String(repeating: "c", count: 51), String(repeating: "c", count: 47) + "...")
  ])
  func `reactionPreview preserves up to 50 characters and truncates longer text`(text: String, expected: String) {
    #expect(NotificationActionHandler.reactionPreview(for: text) == expected)
  }

  // MARK: - Channel Display Name Fallback

  @Test
  @MainActor
  func `channelDisplayName prefers stored name and falls back to string provider`() throws {
    let runtime = try TestRustRuntime()
    defer { runtime.shutdown() }
    let services = ServiceContainer(
      host: runtime.host,
      radioID: UUID(),
      assignSharedDebugLogBuffer: false
    )
    services.notificationService.setStringProvider(MockStringProvider())
    let handler = services.notificationActionHandler

    #expect(handler.channelDisplayName(name: "Rescue Net", slotIndex: 2) == "Rescue Net")
    #expect(handler.channelDisplayName(name: nil, slotIndex: 3) == "Localized Channel 3")
    #expect(handler.channelDisplayName(name: nil, slotIndex: nil) == "Channel")
  }

  @Test
  @MainActor
  func `handleMarkAsRead clears DM unreads, mentions, and conversation notifications even without matching message`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let contactPK = Data(repeating: 0x22, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let contactID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: contactPK)
    let recorder = ActionSystemRecorder()
    let notificationService = NotificationService(
      notificationDefaults: .standard,
      systemOperations: recorder.operations
    )
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      contacts: [
        .init(
          id: UUID(),
          radioID: rawRadioID,
          publicKey: contactPK,
          unreadCount: 3,
          unreadMentionCount: 2
        )
      ]
    )
    defer { runtime.shutdown() }
    let services = ServiceContainer(
      host: runtime.host,
      dataStore: store,
      radioID: radioID,
      notificationService: notificationService,
      assignSharedDebugLogBuffer: false
    )

    let matchContent = UNMutableNotificationContent()
    matchContent.userInfo = ["contactID": contactID.uuidString]
    let otherContent = UNMutableNotificationContent()
    otherContent.userInfo = ["contactID": UUID().uuidString]
    recorder.requests = [
      UNNotificationRequest(identifier: "c1", content: matchContent, trigger: nil),
      UNNotificationRequest(identifier: "c2", content: matchContent, trigger: nil),
      UNNotificationRequest(identifier: "other", content: otherContent, trigger: nil)
    ]

    await services.notificationActionHandler.handleMarkAsRead(
      contactID: contactID,
      messageID: UUID()
    )

    let updated = try #require(try await store.fetchContact(id: contactID))
    #expect(updated.unreadCount == 0)
    #expect(updated.unreadMentionCount == 0)
    #expect(recorder.removed == ["c1", "c2"])
  }

  @Test
  @MainActor
  func `handleChannelMarkAsRead clears channel unreads, mentions, and conversation notifications by channelID`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let chSecret = Data(repeating: 0x33, count: 16)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let channelID = try TestRustSeed.canonicalChannelID(radioID: radioID, slotIndex: 2, name: "Channel", secret: chSecret)
    let recorder = ActionSystemRecorder()
    let notificationService = NotificationService(
      notificationDefaults: .standard,
      systemOperations: recorder.operations
    )
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      channels: [
        .init(
          id: UUID(),
          radioID: rawRadioID,
          index: 2,
          secret: chSecret,
          unreadCount: 4,
          unreadMentionCount: 2
        )
      ]
    )
    defer { runtime.shutdown() }
    let services = ServiceContainer(
      host: runtime.host,
      dataStore: store,
      radioID: radioID,
      notificationService: notificationService,
      assignSharedDebugLogBuffer: false
    )

    let matchContent = UNMutableNotificationContent()
    matchContent.userInfo = ["channelID": channelID.uuidString, "radioID": radioID.uuidString]
    recorder.requests = [
      UNNotificationRequest(identifier: "ch1", content: matchContent, trigger: nil),
      UNNotificationRequest(identifier: "ch2", content: matchContent, trigger: nil)
    ]

    await services.notificationActionHandler.handleChannelMarkAsRead(
      radioID: radioID,
      channel: .channelID(channelID),
      messageID: UUID()
    )

    let updated = try #require(try await store.fetchChannel(id: channelID))
    #expect(updated.unreadCount == 0)
    #expect(updated.unreadMentionCount == 0)
    #expect(recorder.removed == ["ch1", "ch2"])
  }

  @Test
  @MainActor
  func `handleChannelMarkAsRead resolves pre-upgrade legacySlotIndex fallback via fetchChannel(radioID:index:)`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let chSecret = Data(repeating: 0x33, count: 16)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let channelID = try TestRustSeed.canonicalChannelID(radioID: radioID, slotIndex: 2, name: "Channel", secret: chSecret)
    let recorder = ActionSystemRecorder()
    let notificationService = NotificationService(
      notificationDefaults: .standard,
      systemOperations: recorder.operations
    )
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      channels: [
        .init(
          id: UUID(),
          radioID: rawRadioID,
          index: 2,
          secret: chSecret,
          unreadCount: 3,
          unreadMentionCount: 1
        )
      ]
    )
    defer { runtime.shutdown() }
    let services = ServiceContainer(
      host: runtime.host,
      dataStore: store,
      radioID: radioID,
      notificationService: notificationService,
      assignSharedDebugLogBuffer: false
    )

    let legacyContent = UNMutableNotificationContent()
    legacyContent.userInfo = ["channelIndex": 2, "radioID": radioID.uuidString]
    recorder.requests = [
      UNNotificationRequest(identifier: "legacy-ch", content: legacyContent, trigger: nil)
    ]

    await services.notificationActionHandler.handleChannelMarkAsRead(
      radioID: radioID,
      channel: .legacySlotIndex(2),
      messageID: UUID()
    )

    let updated = try #require(try await store.fetchChannel(id: channelID))
    #expect(updated.unreadCount == 0)
    #expect(updated.unreadMentionCount == 0)
    #expect(recorder.removed == ["legacy-ch"])
  }

  @Test
  @MainActor
  func `handleChannelQuickReply rejects unslotted channels even when connected and posts failure notification`() async throws {
    let runtime = try TestRustRuntime()
    defer { runtime.shutdown() }
    let store = RustDataStore(host: runtime.host)
    let link = TestMeshLink(nodeName: "QuickReplyRadio")
    let seededRadioID = UUID()
    let unslottedID = UUID()

    try await store.saveDevice(
      DeviceDTO.testFixture(
        radioID: seededRadioID,
        publicKey: link.publicKey,
        nodeName: "QuickReplyRadio"
      )
    )
    try await store.saveChannel(
      ChannelDTO(
        id: unslottedID,
        radioID: seededRadioID,
        slotIndex: nil,
        kind: .private,
        name: "Archived",
        secret: Data(repeating: 0x5A, count: 16),
        isEnabled: true,
        lastMessageDate: nil,
        unreadCount: 1
      )
    )

    let (_, radioID) = try await runtime.connectLink(link)
    #expect(radioID == seededRadioID)
    let persisted = try #require(try await store.fetchChannel(id: unslottedID))
    #expect(persisted.slotIndex == nil)

    let recorder = ActionSystemRecorder()
    let notificationService = NotificationService(
      notificationDefaults: .standard,
      systemOperations: recorder.operations
    )
    await notificationService.checkAuthorizationStatus()

    let services = ServiceContainer(
      host: runtime.host,
      dataStore: store,
      radioID: radioID,
      notificationService: notificationService,
      assignSharedDebugLogBuffer: false
    )
    services.notificationActionHandler.configure(
      isConnectionReady: { $0 == radioID },
      localNodeName: { "QuickReplyRadio" }
    )
    let sentBefore = link.sentFrames.count

    await services.notificationActionHandler.handleChannelQuickReply(
      radioID: radioID,
      channel: .channelID(unslottedID),
      text: "Should not send"
    )

    #expect(link.sentFrames.count == sentBefore)
    #expect(try await store.fetchMessages(radioID: radioID, channelID: unslottedID).isEmpty)
    let failureRequest = try #require(recorder.posted.first)
    #expect(failureRequest.content.userInfo["channelID"] as? String == unslottedID.uuidString)
    #expect(failureRequest.content.userInfo["type"] as? String == "channelQuickReplyFailed")
  }

  @Test
  @MainActor
  func `handleRoomMarkAsRead resets room unread count directly and clears room notifications`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let roomPK = Data(repeating: 0xAA, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let roomID = TestRustSeed.canonicalRoomID(radioID: radioID, publicKey: roomPK)
    let recorder = ActionSystemRecorder()
    let notificationService = NotificationService(
      notificationDefaults: .standard,
      systemOperations: recorder.operations
    )
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      remoteNodeSessions: [
        .init(
          id: UUID(),
          radioID: rawRadioID,
          publicKey: roomPK,
          name: "Room",
          role: .roomServer,
          unreadCount: 5
        )
      ]
    )
    defer { runtime.shutdown() }
    let services = ServiceContainer(
      host: runtime.host,
      dataStore: store,
      radioID: radioID,
      notificationService: notificationService,
      assignSharedDebugLogBuffer: false
    )

    let roomContent = UNMutableNotificationContent()
    roomContent.userInfo = ["sessionID": roomID.uuidString]
    recorder.requests = [
      UNNotificationRequest(identifier: "r1", content: roomContent, trigger: nil),
      UNNotificationRequest(identifier: "r2", content: roomContent, trigger: nil)
    ]

    await services.notificationActionHandler.handleRoomMarkAsRead(sessionID: roomID)

    let updated = try #require(try await store.fetchRoomMembership(id: roomID))
    #expect(updated.unreadCount == 0)
    #expect(recorder.removed == ["r1", "r2"])
  }
}

@MainActor
private final class ActionSystemRecorder {
  var requests: [UNNotificationRequest] = []
  var posted: [UNNotificationRequest] = []
  var removed: [String] = []

  var operations: NotificationService.SystemOperations {
    .init(
      setBadgeCount: { _ in },
      deliveredRequests: { self.requests },
      removeDeliveredNotifications: { self.removed.append(contentsOf: $0) },
      addNotificationRequest: { self.posted.append($0) },
      authorizationStatus: { .authorized }
    )
  }
}
