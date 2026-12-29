import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Notification quick reply wiring")
@MainActor
struct NotificationQuickReplyWiringTests {
  private static let channelIndex: UInt8 = 1
  private static let replyText = "notification reply"

  @Test
  func `ready radio rejects a notification from another radio`() async throws {
    let harness = try await makeHarness()
    defer { harness.cleanup() }
    let notificationRadioID = UUID()

    await harness.appState.handleNotificationAction(
      .channelReply(radioID: notificationRadioID, channelIndex: Self.channelIndex, text: Self.replyText)
    )

    #expect(try await messages(in: harness.services, radioID: notificationRadioID).isEmpty)
    #expect(try await messages(in: harness.services, radioID: harness.radioID).isEmpty)
  }

  @Test
  func `replaced service container rejects stale container on the same radio`() async throws {
    let harness = try await makeHarness()
    defer { harness.cleanup() }
    let staleServices = harness.services
    _ = try await harness.appState.connectionManager.connect(to: UUID(), forceReconnect: true)
    #expect(harness.appState.connectionManager.services !== staleServices)

    await staleServices.notificationActionHandler.handleChannelQuickReply(
      radioID: harness.radioID,
      channelIndex: Self.channelIndex,
      text: Self.replyText
    )

    #expect(try await messages(in: staleServices, radioID: harness.radioID).isEmpty)
  }

  @Test
  func `matching radio sends the reply and clears channel unread count`() async throws {
    let radioID = UUID()
    let channel = ChannelDTO(
      id: UUID(), radioID: radioID, index: Self.channelIndex, name: "Ops",
      secret: Data(repeating: 0x5A, count: 16), isEnabled: true,
      lastMessageDate: nil, unreadCount: 3
    )
    let harness = try await makeHarness(preSeededRadioID: radioID, channels: [channel])
    defer { harness.cleanup() }
    try await verifyAcceptedReply(harness, radioID: harness.radioID)
  }

  @Test
  func `a missing reply leaves the saved draft unchanged`() async throws {
    let contactID = UUID()
    let harness = try await seededHarness(contactID: contactID, text: "saved")
    defer { harness.cleanup() }
    let editor = directEditor(in: harness, contactID: contactID)

    harness.appState.applyPendingDirectReply(contactID: contactID, to: editor)

    #expect(editor.text == "saved")
  }

  @Test
  func `an empty reply is consumed and the saved draft stays`() async throws {
    let contactID = UUID()
    let harness = try await seededHarness(contactID: contactID, text: "saved")
    defer { harness.cleanup() }
    harness.appState.savePendingDirectReply("", forContactID: contactID)
    let editor = directEditor(in: harness, contactID: contactID)

    harness.appState.applyPendingDirectReply(contactID: contactID, to: editor)

    #expect(editor.text == "saved")
    #expect(harness.appState.consumePendingDirectReply(forContactID: contactID) == nil)
  }

  @Test
  func `a reply replaces a saved draft and a later edit wins`() async throws {
    let contactID = UUID()
    let harness = try await seededHarness(contactID: contactID, text: "saved")
    defer { harness.cleanup() }
    harness.appState.savePendingDirectReply("from notification", forContactID: contactID)
    let editor = directEditor(in: harness, contactID: contactID)

    harness.appState.applyPendingDirectReply(contactID: contactID, to: editor)
    #expect(editor.text == "from notification")
    editor.setText("typed after")
    harness.appState.applyPendingDirectReply(contactID: contactID, to: editor)

    #expect(editor.text == "typed after")
  }

  @Test
  func `a retired editor leaves the reply for its replacement`() async throws {
    let contactID = UUID()
    let harness = try await seededHarness(contactID: contactID, text: "saved")
    defer { harness.cleanup() }
    let id = ChatConversationID.dm(radioID: harness.radioID, contactID: contactID)
    let retired = harness.appState.chatDraftEditor(for: id)
    harness.appState.retireChatDraftEditor(for: id)
    harness.appState.savePendingDirectReply("for the new one", forContactID: contactID)

    harness.appState.applyPendingDirectReply(contactID: contactID, to: retired)
    let replacement = harness.appState.chatDraftEditor(for: id)
    harness.appState.applyPendingDirectReply(contactID: contactID, to: replacement)

    #expect(replacement !== retired)
    #expect(retired.text == "saved")
    #expect(replacement.text == "for the new one")
    #expect(harness.appState.consumePendingDirectReply(forContactID: contactID) == nil)
  }

  private func seededHarness(contactID: UUID, text: String) async throws -> Harness {
    try await makeHarness { defaults, radioID in
      DraftStore(defaults: defaults).setDraft(
        text,
        for: .dm(radioID: radioID, contactID: contactID)
      )
    }
  }

  private func directEditor(in harness: Harness, contactID: UUID) -> ChatDraftEditor {
    harness.appState.chatDraftEditor(
      for: .dm(radioID: harness.radioID, contactID: contactID)
    )
  }

  private func verifyAcceptedReply(_ harness: Harness, radioID: UUID) async throws {
    await harness.appState.handleNotificationAction(
      .channelReply(radioID: radioID, channelIndex: Self.channelIndex, text: Self.replyText)
    )

    try await waitUntil("channel reply should persist and send") {
      let stored = await (try? messages(in: harness.services, radioID: radioID)) ?? []
      return stored.first?.status == .sent
    }
    let storedMessages = try await messages(in: harness.services, radioID: radioID)
    #expect(storedMessages.count == 1)
    let stored = try #require(storedMessages.first)
    #expect(stored.text == Self.replyText)
    #expect(stored.status == .sent)
    let updatedChannel = try await harness.services.dataStore.fetchChannel(
      radioID: radioID, index: Self.channelIndex
    )
    #expect(updatedChannel?.unreadCount == 0)
    #expect(await harness.radio.sentCount(for: .sendChannelMessage) == 1)
  }

  private func messages(in services: ServiceContainer, radioID: UUID) async throws -> [MessageDTO] {
    try await services.dataStore.fetchMessages(
      radioID: radioID, channelIndex: Self.channelIndex, limit: 50
    )
  }

  private struct Harness {
    let container: TestRustContainer
    let appState: AppState
    let services: ServiceContainer
    let radio: TestRadioTransport
    let radioID: UUID
    let defaults: UserDefaults
    let cleanup: () -> Void
  }

  private func makeHarness(
    preSeededRadioID: UUID? = nil,
    channels: [ChannelDTO] = [],
    prepareDefaults: ((UserDefaults, UUID) -> Void)? = nil
  ) async throws -> Harness {
    let publicKey = Data(repeating: 0x01, count: ProtocolLimits.publicKeySize)
    let deviceID = UUID()
    let devices: [DeviceDTO] = if let preSeededRadioID {
      [DeviceDTO.testFixture(id: deviceID, radioID: preSeededRadioID, publicKey: publicKey)]
    } else {
      []
    }
    let container = try TestRustSeed.openContainer(devices: devices, channels: channels)
    let suite = "test.notification-reply.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    defaults.removePersistentDomain(forName: suite)
    let radio = TestRadioTransport(
      publicKey: publicKey,
      maxChannels: 4
    )
    for channel in channels {
      await radio.setChannel(index: channel.index, name: channel.name, secret: channel.secret)
    }
    let picker = MockAccessorySetupKitService(requiresActiveSession: false)
    picker.isSessionActive = false
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      transport: radio,
      pairing: picker
    )
    _ = try await manager.connect(to: deviceID)
    let services = try #require(manager.services)
    let radioID = try #require(manager.connectedDevice?.radioID)
    prepareDefaults?(defaults, radioID)
    let appState = AppState(
      modelContainer: container,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: manager
    )
    appState.configureNotificationHandlers()
    return Harness(
      container: container,
      appState: appState,
      services: services,
      radio: radio,
      radioID: radioID,
      defaults: defaults,
      cleanup: {
        appState.shutdown()
        Task { @MainActor in
          await radio.releaseAllGates()
          _ = await manager.disconnect(reason: .userInitiated)
          container.shutdown()
          UserDefaults().removePersistentDomain(forName: suite)
        }
      }
    )
  }
}
