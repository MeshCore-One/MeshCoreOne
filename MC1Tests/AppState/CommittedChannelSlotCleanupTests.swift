import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Committed channel slot cleanup", .serialized)
@MainActor
struct CommittedChannelSlotCleanupTests {
  @Test(arguments: [false, true])
  func `a committed channel reassignment retires cached state after its link retires`(replacementRadio: Bool) async throws {
    let harness = try Harness()
    do {
      try await checkCommittedCleanup(in: harness, replacementRadio: replacementRadio)
    } catch {
      await harness.close()
      throw error
    }
    await harness.close()
  }

  private func checkCommittedCleanup(in harness: Harness, replacementRadio: Bool) async throws {
    let app = harness.app
    let manager = app.connectionManager
    let store = manager.persistenceStore
    let other = try await harness.prepareReplacement()
    await harness.radio.setChannel(index: 0, name: "Prior", secret: harness.priorSecret)
    _ = try await manager.connect(to: harness.deviceID)
    let old = try #require(manager.currentConnection)
    harness.trackLogBuffer(old.services)
    await app.wireServices(for: old)
    let channel = try #require(try await store.fetchChannel(radioID: old.device.radioID, index: 0))
    let id = ChatConversationID.channel(radioID: old.device.radioID, channelID: channel.id)
    let editor = app.chatDraftEditor(for: id)
    editor.setText("private draft")
    editor.flush()
    let registry = try #require(app.ensureChatCoordinatorRegistry())
    let coordinator = registry.coordinator(for: id)
    app.navigation.navigateToChannel(with: channel, scrollToMessageID: UUID())

    let otherChannel = try #require(try await store.fetchChannels(radioID: other.radioID).first)
    let otherID = ChatConversationID.channel(radioID: other.radioID, channelID: otherChannel.id)
    let otherEditor = app.chatDraftEditor(for: otherID)
    otherEditor.setText("other draft")
    otherEditor.flush()
    let otherCoordinator = registry.coordinator(for: otherID)

    await harness.radio.setChannel(index: 0, name: "Replacement", secret: harness.replacementSecret)
    try await old.services.channelService.setChannelWithSecret(
      radioID: old.device.radioID,
      index: 0,
      name: "Replacement",
      secret: harness.replacementSecret
    )
    try await waitUntil("channel slot reassignment should dismiss the open chat") {
      app.navigation.chatsSelectedRoute == nil
    }
    if replacementRadio {
      _ = try await manager.connectViaWiFi(host: "other.local", port: ConnectionMethod.defaultWiFiPort)
      app.navigation.navigateToChannel(with: otherChannel, scrollToMessageID: harness.otherScrollTarget)
    } else {
      _ = await manager.disconnect(reason: .userInitiated)
    }

    #expect(!manager.isCurrent(old))
    let replacement = try #require(try await store.fetchChannel(radioID: old.device.radioID, index: 0))
    #expect(replacement.secret == harness.replacementSecret)
    #expect(replacement.id != channel.id)
    let replacementID = ChatConversationID.channel(radioID: old.device.radioID, channelID: replacement.id)
    #expect(DraftStore(defaults: harness.defaults).draft(for: id) == "private draft")
    #expect(registry.existingCoordinator(for: id) === coordinator)
    let replacementEditor = app.chatDraftEditor(for: replacementID)
    #expect(replacementEditor !== editor)
    #expect(replacementEditor.text.isEmpty)
    #expect(registry.coordinator(for: replacementID) !== coordinator)
    replacementEditor.setText("replacement draft")
    replacementEditor.flush()
    #expect(DraftStore(defaults: harness.defaults).draft(for: replacementID) == "replacement draft")
    #expect(DraftStore(defaults: harness.defaults).draft(for: id) == "private draft")

    #expect(app.chatDraftEditor(for: otherID) === otherEditor)
    #expect(otherEditor.text == "other draft")
    #expect(DraftStore(defaults: harness.defaults).draft(for: otherID) == "other draft")
    #expect(registry.existingCoordinator(for: otherID) === otherCoordinator)
    if replacementRadio {
      #expect(manager.currentConnection?.device.radioID == other.radioID)
      #expect(app.navigation.chatsSelectedRoute == .channel(otherChannel))
      #expect(app.navigation.pendingScrollTarget?.messageID == harness.otherScrollTarget)
    } else {
      #expect(app.navigation.chatsSelectedRoute == nil)
      #expect(app.navigation.pendingScrollTarget == nil)
      _ = try await manager.connect(to: harness.deviceID)
      try harness.trackLogBuffer(#require(manager.services))
      #expect(manager.currentConnection?.device.radioID == old.device.radioID)
      #expect(app.chatDraftEditor(for: replacementID) === replacementEditor)
      #expect(DraftStore(defaults: harness.defaults).draft(for: replacementID) == "replacement draft")
    }
  }

  @MainActor
  private final class Harness {
    let container: TestRustContainer
    let app: AppState
    let defaults: UserDefaults
    let radio = TestRadioTransport(publicKey: Data(repeating: 0xA1, count: ProtocolLimits.publicKeySize))
    let otherRadio = TestRadioTransport(publicKey: Data(repeating: 0xB1, count: ProtocolLimits.publicKeySize))
    let deviceID = UUID()
    let otherScrollTarget = UUID()
    let priorSecret = Data(repeating: 0x11, count: ProtocolLimits.channelSecretSize)
    let replacementSecret = Data(repeating: 0x22, count: ProtocolLimits.channelSecretSize)
    private let suiteName = "test.committed-channel-cleanup.\(UUID())"
    private let previousDebugLogBuffer = DebugLogBuffer.shared
    private var ownedDebugLogBuffers: [DebugLogBuffer] = []

    init() throws {
      defaults = try #require(UserDefaults(suiteName: suiteName))
      container = try PersistenceStore.createContainer(inMemory: true)
      let pairing = MockAccessorySetupKitService(requiresActiveSession: false)
      pairing.isSessionActive = false
      let otherRadio = otherRadio
      let manager = ConnectionManager(
        modelContainer: container, defaults: defaults, stateMachine: MockBLEStateMachine(), transport: radio,
        pairing: pairing,
        makeWiFiTransport: { otherRadio }
      )
      app = AppState(modelContainer: container, isPlaceholder: true, defaults: defaults, injectedConnectionManager: manager)
    }

    func prepareReplacement() async throws -> DeviceDTO {
      let device = DeviceDTO.testFixture(
        radioID: UUID(),
        publicKey: Data(repeating: 0xB1, count: ProtocolLimits.publicKeySize),
        nodeName: "Other",
        pairingState: .paired
      )
      try await app.connectionManager.persistenceStore.saveDevice(device)
      _ = try await app.connectionManager.persistenceStore.saveChannel(
        radioID: device.radioID, from: ChannelInfo(index: 0, name: "Other", secret: priorSecret)
      )
      await otherRadio.setChannel(index: 0, name: "Other", secret: priorSecret)
      return device
    }

    func trackLogBuffer(_ services: ServiceContainer) {
      ownedDebugLogBuffers.append(services.debugLogBuffer)
    }

    func close() async {
      await radio.releaseAllGates()
      await otherRadio.releaseAllGates()
      _ = await app.connectionManager.disconnect(reason: .userInitiated)
      app.tearDownAppStateSessionState()
      app.shutdown()
      for buffer in ownedDebugLogBuffers {
        await buffer.shutdown()
      }
      container.shutdown()
      if let current = DebugLogBuffer.shared, ownedDebugLogBuffers.contains(where: { $0 === current }) {
        DebugLogBuffer.shared = previousDebugLogBuffer
      }
      defaults.removePersistentDomain(forName: suiteName)
    }
  }
}
