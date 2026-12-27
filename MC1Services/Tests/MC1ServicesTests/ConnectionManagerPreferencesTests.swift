import Foundation
import MC1FFIBindings
@testable import MC1Services
import Synchronization
import Testing

@Suite("ConnectionManager Preferences & TextRules Isolation", .timeLimit(.minutes(1)))
@MainActor
struct ConnectionManagerPreferencesTests {
  private static let pushMessagesWaiting: UInt8 = 0x83
  private static let respChannelMessageReceived: UInt8 = 0x08
  private static let wireMaxDirectMessageBytes = 160

  @Test
  func `mc1-rust TextRules json falls back to legacy file without mutating it writes exclusively to mc1-rust and pushes rules to runtime`() async throws {
    let appSupportRoot = FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-app-support-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: appSupportRoot) }
    let rustRoot = appSupportRoot.appendingPathComponent(RustRuntimeHost.rootDirectoryName, isDirectory: true)
    let legacyURL = appSupportRoot.appendingPathComponent("TextRules.json")
    try FileManager.default.createDirectory(at: appSupportRoot, withIntermediateDirectories: true)

    var legacyPreference = TextRulesPreference()
    let legacyRule = TextRulesPreference.Rule(phrase: "SPAMBOT", lookIn: .messageOrSender, match: .contains)
    legacyPreference.append(legacyRule)
    let legacyOriginalBytes = try JSONEncoder().encode(legacyPreference)
    try legacyOriginalBytes.write(to: legacyURL, options: .atomic)

    let runtime = try TestRustRuntime(rootDirectory: rustRoot)
    try await ConnectionManagerTestHarness.withHarness(runtime: runtime) { harness in
      let manager = harness.manager
      let expectedRustTextRulesURL = rustRoot.appending(path: "TextRules.json")
      #expect(manager.textRulesURL.standardizedFileURL == expectedRustTextRulesURL.standardizedFileURL)
      #expect(manager.legacyTextRulesURL?.standardizedFileURL == legacyURL.standardizedFileURL)
      #expect(!FileManager.default.fileExists(atPath: expectedRustTextRulesURL.path))

      manager.loadTextRules()
      #expect(!manager.isTextRulesLoading)
      #expect(manager.textRulesPreference?.rules == [legacyRule])
      #expect(!FileManager.default.fileExists(atPath: expectedRustTextRulesURL.path))
      #expect(try Data(contentsOf: legacyURL) == legacyOriginalBytes)

      let result = try await harness.connectBLE()
      guard case let .operational(snapshot) = result else {
        Issue.record("Expected operational BLE snapshot")
        return
      }
      let radioID = snapshot.device.radioID

      harness.bleResponder.enqueueInboundMessages([
        Self.channelMessageFrame(sender: "BotPeer", body: "SPAMBOT offer", timestamp: 1_700_000_200),
        Self.channelMessageFrame(sender: "Ranger", body: "Trail clear", timestamp: 1_700_000_201)
      ])
      await harness.bleTransport.injectInboundFrame(Data([Self.pushMessagesWaiting]))

      try await waitUntil("runtime should store clean message and block legacy rule match") {
        let delivered = try await manager.persistenceStore.fetchMessages(radioID: radioID, channelIndex: 0)
        let blocked = try await manager.persistenceStore.recentlyBlockedMessages()
        return delivered.map(\.text) == ["Trail clear"] && blocked.count == 1
      }

      let newRule = TextRulesPreference.Rule(phrase: "PHISHING", lookIn: .message, match: .contains)
      try manager.updateTextRules { $0.append(newRule) }
      await Task { @MainActor in }.value
      try await harness.runtime.host.runWrite { _ in }

      #expect(FileManager.default.fileExists(atPath: expectedRustTextRulesURL.path))
      #expect(try Data(contentsOf: legacyURL) == legacyOriginalBytes)

      let persistedRustPreference = try JSONDecoder().decode(
        TextRulesPreference.self,
        from: Data(contentsOf: expectedRustTextRulesURL)
      )
      #expect(persistedRustPreference.rules == [legacyRule, newRule])

      let reopened = ConnectionManager(
        stateMachine: MockBLEStateMachine(),
        transport: MockMeshTransport(),
        textRulesURL: expectedRustTextRulesURL,
        legacyTextRulesURL: legacyURL
      )
      reopened.loadTextRules()
      #expect(reopened.textRulesPreference?.rules == [legacyRule, newRule])
      reopened.defaultsObserverTask?.cancel()

      harness.bleResponder.enqueueInboundMessages([
        Self.channelMessageFrame(sender: "BadActor", body: "PHISHING link", timestamp: 1_700_000_202)
      ])
      await harness.bleTransport.injectInboundFrame(Data([Self.pushMessagesWaiting]))

      try await waitUntil("updated TextRules pushed to runtime should block newly added phrase") {
        let blocked = try await manager.persistenceStore.recentlyBlockedMessages()
        return blocked.count == 2
      }
      let finalDelivered = try await manager.persistenceStore.fetchMessages(radioID: radioID, channelIndex: 0)
      #expect(finalDelivered.map(\.text) == ["Trail clear"])
      #expect(try Data(contentsOf: legacyURL) == legacyOriginalBytes)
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

      await #expect(throws: (any Error).self) {
        try await harness.runtime.host.dispatch(
          .enqueueDirectMessage(
            messageId: UUID().ffiBytes,
            contactId: contact.id.ffiBytes,
            text: maxSingleAttemptBody,
            textType: TextType.plain.rawValue,
            replyToId: nil,
            isResend: false,
            isSingleAttempt: false
          )
        )
      }

      harness.defaults.set(1, forKey: AppStorageKey.dmDirectAttempts.rawValue)
      harness.defaults.set(1, forKey: AppStorageKey.dmFloodAttempts.rawValue)
      NotificationCenter.default.post(name: UserDefaults.didChangeNotification, object: harness.defaults)

      try await waitUntil("UserDefaults change should push updated DMSendBudget(1, 1)") {
        manager.lastPushedDMSendBudget == DMSendBudget(directAttempts: 1, floodAttempts: 1)
      }

      let messageID = UUID()
      try await harness.runtime.host.dispatch(
        .enqueueDirectMessage(
          messageId: messageID.ffiBytes,
          contactId: contact.id.ffiBytes,
          text: maxSingleAttemptBody,
          textType: TextType.plain.rawValue,
          replyToId: nil,
          isResend: false,
          isSingleAttempt: false
        )
      )
      try await waitUntil("updated DM budget allows 160-byte DM to reach wire") {
        harness.bleResponder.sentFrames.contains {
          $0.first == ConnectionManagerTestHarness.RadioResponder.cmdSendMessage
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

      let loginTarget = FfiRemoteLoginTarget.node(
        publicKey: repeaterKey,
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
        $0.first == ConnectionManagerTestHarness.RadioResponder.cmdResetPath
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
        $0.first == ConnectionManagerTestHarness.RadioResponder.cmdResetPath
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
