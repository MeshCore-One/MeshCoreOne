import Foundation
@testable import MC1
@testable import MC1Services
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
    let replacement = ServiceContainer(
      host: harness.container.host,
      dataStore: harness.services.dataStore,
      radioID: harness.radioID
    )
    defer { Task { await replacement.tearDown() } }
    harness.appState.connectionManager.setTestState(services: replacement)

    await harness.services.notificationActionHandler.handleChannelQuickReply(
      radioID: harness.radioID,
      channelIndex: Self.channelIndex,
      text: Self.replyText
    )

    #expect(try await messages(in: harness.services, radioID: harness.radioID).isEmpty)
  }

  @Test
  func `matching radio sends the reply and clears channel unread count`() async throws {
    let harness = try await makeHarness()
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
    let channel = ChannelDTO(
      id: UUID(), radioID: radioID, index: Self.channelIndex, name: "Ops",
      secret: Data(repeating: 0x5A, count: 16), isEnabled: true,
      lastMessageDate: nil, unreadCount: 3
    )
    try await harness.services.dataStore.saveChannel(channel)
    await harness.radio.setChannel(index: Self.channelIndex, name: "Ops", secret: channel.secret)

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
      radioID: radioID, channelIndex: Self.channelIndex, limit: 50, offset: 0
    )
  }

  private struct Harness {
    let container: TestRustContainer
    let appState: AppState
    let services: ServiceContainer
    let radio: ConnectionTestRadioTransport
    let radioID: UUID
    let defaults: UserDefaults
    let cleanup: () -> Void
  }

  private func makeHarness(
    prepareDefaults: ((UserDefaults, UUID) -> Void)? = nil
  ) async throws -> Harness {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let suite = "test.notification-reply.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    let radio = ConnectionTestRadioTransport(
      publicKey: Data(repeating: 0x01, count: ProtocolLimits.publicKeySize),
      maxChannels: 4
    )
    let picker = MockAccessorySetupKitService()
    picker.isSessionActive = false
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      transport: radio,
      pairing: AccessorySetupPairingService(accessorySetupKit: picker, requiresActiveSession: false)
    )
    _ = try await manager.connect(to: UUID())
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
