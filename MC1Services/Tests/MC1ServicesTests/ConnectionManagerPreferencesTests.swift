import Foundation
import MC1FFIBindings
@testable import MC1Services
@testable import MC1TestSupport
import Synchronization
import Testing

@Suite("ConnectionManager Preferences & TextRules Isolation", .timeLimit(.minutes(1)))
@MainActor
struct ConnectionManagerPreferencesTests {
  private static let pushMessagesWaiting: UInt8 = 0x83
  private static let respChannelMessageReceived: UInt8 = 0x08
  private static let wireMaxDirectMessageBytes = 160

  @Test
  func `SQLite TextRules persist without json files and filter live inbound channel messages`() async throws {
    let rustRoot = FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-rust-text-rules-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: rustRoot) }

    let initialRule = TextRulesPreference.Rule(phrase: "SPAMBOT", lookIn: .messageOrSender, match: .contains)
    let newRule = TextRulesPreference.Rule(phrase: "PHISHING", lookIn: .message, match: .contains)

    let runtime = try TestRustRuntime(rootDirectory: rustRoot)
    try await ConnectionManagerTestHarness.withHarness(runtime: runtime) { harness in
      let manager = harness.manager
      let store = manager.persistenceStore

      await store.loadTextRules()
      #expect(!store.isTextRulesLoading)
      #expect(store.textRulesPreference?.rules == [])

      #expect(try await store.upsertTextRule(initialRule))
      #expect(store.textRulesPreference?.rules == [initialRule])
      #expect(!FileManager.default.fileExists(atPath: rustRoot.appending(path: "TextRules.json").path))

      let result = try await harness.connectBLE()
      guard case let .operational(snapshot) = result else {
        Issue.record("Expected operational BLE snapshot")
        return
      }
      let radioID = snapshot.device.radioID
      let publicChannel = try #require(try await store.fetchChannel(radioID: radioID, index: 0))

      harness.bleResponder.enqueueInboundMessages([
        Self.channelMessageFrame(sender: "BotPeer", body: "SPAMBOT offer", timestamp: 1_700_000_200),
        Self.channelMessageFrame(sender: "Ranger", body: "Trail clear", timestamp: 1_700_000_201)
      ])
      await harness.bleTransport.injectInboundFrame(Data([Self.pushMessagesWaiting]))

      try await waitUntil("runtime should store clean message and block SQLite rule match") {
        let delivered = try await store.fetchMessages(radioID: radioID, channelID: publicChannel.id)
        let blocked = try await store.recentlyBlockedMessages()
        return delivered.map(\.text) == ["Trail clear"] && blocked.count == 1
      }

      try await store.updateTextRules { $0.append(newRule) }
      #expect(!FileManager.default.fileExists(atPath: rustRoot.appending(path: "TextRules.json").path))
      #expect(try await store.fetchTextRules() == [initialRule, newRule])

      harness.bleResponder.enqueueInboundMessages([
        Self.channelMessageFrame(sender: "BadActor", body: "PHISHING link", timestamp: 1_700_000_202)
      ])
      await harness.bleTransport.injectInboundFrame(Data([Self.pushMessagesWaiting]))

      try await waitUntil("updated SQLite TextRules should block newly added phrase") {
        let blocked = try await store.recentlyBlockedMessages()
        return blocked.count == 2
      }
      let finalDelivered = try await store.fetchMessages(radioID: radioID, channelID: publicChannel.id)
      #expect(finalDelivered.map(\.text) == ["Trail clear"])
    }
  }

  @Test
  func `DMSendBudget preference forwards to RustRuntimeHost on connect and live UserDefaults changes`() async throws {
    let peerKey = Data(repeating: 0x31, count: TestMeshLink.publicKeyLength)
    let peerEntry = ConnectionManagerTestHarness.ContactWireEntry(
      publicKey: peerKey,
      name: "DirectPeer",
      typeRawValue: MC1Services.ContactType.chat.rawValue,
      outPathLength: 1,
      outPath: Data([0xAA])
    )
    try await ConnectionManagerTestHarness.withHarness(contacts: [peerEntry]) { harness in
      let manager = harness.manager
      let result = try await harness.connectBLE()
      guard case let .operational(snapshot) = result else {
        Issue.record("Expected operational BLE snapshot")
        return
      }

      #expect(manager.lastPushedDMSendBudget == DMSendBudget(directAttempts: 4, floodAttempts: 4))
      let contact = try #require(
        try await manager.persistenceStore.fetchContact(radioID: snapshot.device.radioID, publicKey: peerKey)
      )

      let maxSingleAttemptBody = String(repeating: "x", count: Self.wireMaxDirectMessageBytes)
      let ffiContactID = ContactId(contact.id)

      await #expect(throws: (any Error).self) {
        let clock = harness.runtime.host.currentClock()
        _ = try await harness.runtime.host.runWrite { runtime in
          try runtime.sendDirectMessageReturning(
            messageId: UUID().ffiBytes,
            contactId: ffiContactID,
            text: maxSingleAttemptBody,
            textType: TextType.plain.rawValue,
            replyToId: nil,
            isResend: false,
            isSingleAttempt: false,
            clock: clock
          )
        }
      }

      harness.defaults.set(1, forKey: AppStorageKey.dmDirectAttempts.rawValue)
      harness.defaults.set(1, forKey: AppStorageKey.dmFloodAttempts.rawValue)
      NotificationCenter.default.post(name: UserDefaults.didChangeNotification, object: harness.defaults)

      try await waitUntil("UserDefaults change should push updated DMSendBudget(1, 1)") {
        manager.lastPushedDMSendBudget == DMSendBudget(directAttempts: 1, floodAttempts: 1)
      }

      let messageID = UUID()
      let sendClock = harness.runtime.host.currentClock()
      _ = try await harness.runtime.host.runWrite { runtime in
        try runtime.sendDirectMessageReturning(
          messageId: messageID.ffiBytes,
          contactId: ffiContactID,
          text: maxSingleAttemptBody,
          textType: TextType.plain.rawValue,
          replyToId: nil,
          isResend: false,
          isSingleAttempt: false,
          clock: sendClock
        )
      }
      try await waitUntil("updated DM budget allows 160-byte DM to reach wire") {
        harness.bleResponder.sentFrames.contains {
          $0.first == CommandCode.sendMessage.rawValue
        }
      }
      let stored = try #require(try await manager.persistenceStore.fetchMessage(id: messageID))
      #expect(stored.text == maxSingleAttemptBody)
    }
  }

  @Test
  func `RemoteFloodFallback preference forwards to RustRuntimeHost and gates route-reset flood fallback on timeout`() async throws {
    let repeaterKey = Data(repeating: 0x52, count: TestMeshLink.publicKeyLength)
    let repeaterEntry = ConnectionManagerTestHarness.ContactWireEntry(
      publicKey: repeaterKey,
      name: "RidgeRepeater",
      typeRawValue: MC1Services.ContactType.repeater.rawValue,
      outPathLength: 1,
      outPath: Data([0xBB])
    )
    try await ConnectionManagerTestHarness.withHarness(contacts: [repeaterEntry]) { harness in
      let manager = harness.manager
      harness.bleResponder.setLoginBehavior(.stallAfterSentAck(suggestedTimeoutMs: 1000))

      _ = try await harness.connectBLE()
      #expect(manager.lastPushedRemoteFloodFallback == true)

      let loginTarget = try FfiRemoteLoginTarget.node(
        publicKey: PublicKey(data: repeaterKey),
        role: RemoteNodeRole.repeater.rawValue,
        name: "RidgeRepeater",
        password: .explicit(Data("adminpw".utf8)),
        passwordPersistence: .preserveStored,
        requireAdmin: true,
        isBackground: false,
        useFloodOverride: false
      )

      harness.bleResponder.clearSentFrames()
      try await Self.runTimedOutLogin(host: harness.runtime.host, clock: harness.runtime.clock, target: loginTarget)
      let framesWithFallbackEnabled = harness.bleResponder.sentFrames
      #expect(framesWithFallbackEnabled.contains { $0.first == TestMeshLink.cmdSendLogin })
      #expect(framesWithFallbackEnabled.contains {
        $0.first == CommandCode.resetPath.rawValue
      })

      harness.defaults.set(false, forKey: AppStorageKey.remoteFloodFallback.rawValue)
      NotificationCenter.default.post(name: UserDefaults.didChangeNotification, object: harness.defaults)

      try await waitUntil("UserDefaults change should push RemoteFloodFallback == false") {
        manager.lastPushedRemoteFloodFallback == false
      }

      harness.bleResponder.clearSentFrames()
      try await Self.runTimedOutLogin(host: harness.runtime.host, clock: harness.runtime.clock, target: loginTarget)
      let framesWithFallbackDisabled = harness.bleResponder.sentFrames
      #expect(framesWithFallbackDisabled.contains { $0.first == TestMeshLink.cmdSendLogin })
      #expect(!framesWithFallbackDisabled.contains {
        $0.first == CommandCode.resetPath.rawValue
      })
    }
  }

  private static func runTimedOutLogin(
    host: RustRuntimeHost,
    clock: TestRustClock,
    target: FfiRemoteLoginTarget
  ) async throws {
    let finished = Mutex(false)
    let loginTask = Task {
      defer { finished.withLock { $0 = true } }
      _ = try? await host.runCancellableAsyncOp { runtime, engineClock, cancel in
        try await runtime.loginRemote(target: target, onFloodRetry: nil, clock: engineClock, cancel: cancel)
      }
    }
    try await waitUntil("timed-out login should complete as TestRustClock advances") {
      if finished.withLock({ $0 }) { return true }
      if clock.sleeperCount > 0 {
        clock.advance(milliseconds: 20000)
      }
      return finished.withLock { $0 }
    }
    await loginTask.value
  }

  private static func channelMessageFrame(sender: String, body: String, timestamp: UInt32) -> Data {
    Data([respChannelMessageReceived, 0x00, 0x01, 0x00])
      + TestMeshLink.littleEndianBytes(timestamp)
      + Data("\(sender): \(body)".utf8)
  }
}
