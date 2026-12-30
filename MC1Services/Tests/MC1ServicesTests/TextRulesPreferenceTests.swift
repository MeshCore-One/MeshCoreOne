import Foundation
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Text Rules preference")
struct TextRulesPreferenceTests {
  @Test
  func `type defaults and explicit choices are independent`() {
    var preference = TextRulesPreference()
    let member = TextRulesPreference.Key(radioID: UUID(), conversationID: UUID())
    let otherRadio = TextRulesPreference.Key(radioID: UUID(), conversationID: member.conversationID)

    for kind in TextRulesPreference.Kind.allCases {
      let onByDefault = kind == .publicChannel || kind == .hashtagChannel
      #expect(preference.selection(for: kind) == (onByDefault ? .all : .off))
      #expect(preference.effective(for: kind, key: nil).isOn == onByDefault)

      preference.setSelection(.fixed([member]), for: kind)
      #expect(preference.effective(for: kind, key: member) == .init(isOn: true, source: .type))
      #expect(preference.effective(for: kind, key: otherRadio).source == .fixedExclusion)
      #expect(preference.effective(for: kind, key: nil).source == .fixedExclusion)

      preference.setSelection(.fixed([]), for: kind)
      #expect(preference.selection(for: kind).isOn)
      #expect(!preference.effective(for: kind, key: member).isOn)
    }
  }

  @Test
  func `SQLite TextRules APIs persist rules selections overrides and full preferences across reopen`() async throws {
    let root = FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-text-rules-sqlite-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }

    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let contactPK = Data(repeating: 0x22, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let contactID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: contactPK)
    let publicChannelID = UUID()
    let ruleA = TextRulesPreference.Rule(phrase: " alert ", lookIn: .message, match: .contains)
    let ruleB = TextRulesPreference.Rule(phrase: "SPAMBOT", lookIn: .sender, match: .wholeField)
    let dmKey = TextRulesPreference.Key(radioID: radioID, conversationID: contactID)

    do {
      let runtime = try TestRustRuntime(rootDirectory: root)
      defer { runtime.shutdown(removeDirectory: false) }
      try await runtime.seedBackup(
        devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
        contacts: [.init(id: UUID(), radioID: rawRadioID, publicKey: contactPK, name: "Alice")],
        channels: [.init(id: publicChannelID, radioID: rawRadioID, index: 0, name: "Public")]
      )

      let store = RustDataStore(host: runtime.host)
      await store.loadTextRules()
      #expect(!store.isTextRulesLoading)
      #expect(store.textRulesPreference?.rules == [])

      #expect(try await store.upsertTextRule(ruleA))
      #expect(try await store.upsertTextRule(ruleB))
      #expect(try await !store.upsertTextRule(.init(phrase: " \n", lookIn: .sender, match: .contains)))
      #expect(try await store.fetchTextRules() == [ruleA, ruleB])

      try await store.setTextRulesSelection(.fixed([]), for: .publicChannel)
      try await store.setTextRulesSelection(.fixed([dmKey]), for: .directMessage)
      #expect(try await store.setConversationTextRulesOverride(kind: .directMessage, key: dmKey, enabled: false))
      #expect(try await store.setConversationTextRulesOverride(kind: .directMessage, key: dmKey, enabled: true))

      let deleted = try await store.deleteTextRule(id: ruleB.id)
      #expect(deleted)
      #expect(try await !store.deleteTextRule(id: UUID()))
      #expect(try await store.fetchTextRules() == [ruleA])

      try await store.replaceTextRules([ruleB, ruleA])
      #expect(try await store.fetchTextRules() == [ruleB, ruleA])

      let committed = try await store.fetchTextRulesPreference()
      #expect(committed.rules == [ruleB, ruleA])
      #expect(committed.selection(for: .publicChannel) == .fixed([]))
      #expect(committed.selection(for: .directMessage) == .fixed([dmKey]))
      #expect(store.textRulesPreference == committed)

      await #expect(throws: PersistenceStoreError.invalidData) {
        try await store.updateTextRules { $0.append(.init(phrase: " \n", lookIn: .sender, match: .contains)) }
      }
      #expect(try await store.fetchTextRulesPreference() == committed)

      var replacement = TextRulesPreference()
      replacement.append(ruleA)
      replacement.setSelection(.all, for: .room)
      replacement.setSelection(.fixed([dmKey]), for: .directMessage)
      try await store.saveTextRulesPreference(replacement)
      #expect(store.textRulesPreference == replacement)
      #expect(!FileManager.default.fileExists(atPath: root.appending(path: "TextRules.json").path))
    }

    let reopenedRuntime = try TestRustRuntime(rootDirectory: root)
    defer { reopenedRuntime.shutdown() }
    let reopened = RustDataStore(host: reopenedRuntime.host)
    await reopened.loadTextRules()
    #expect(reopened.textRulesPreference?.rules == [ruleA])
    #expect(reopened.textRulesPreference?.selection(for: .room) == .all)
    #expect(reopened.textRulesPreference?.selection(for: .directMessage) == .fixed([dmKey]))
  }

  @Test
  func `unbound store fails load cleanly and recovers after host binding and retry`() async throws {
    let runtime = try TestRustRuntime()
    defer { runtime.shutdown() }
    let store = RustDataStore(host: nil)

    await store.loadTextRules()
    #expect(store.textRulesPreference == nil)
    #expect(!store.isTextRulesLoading)
    await #expect(throws: PersistenceStoreError.self) {
      try await store.updateTextRules { $0.setSelection(.all, for: .room) }
    }

    store.bindHost(runtime.host)
    await store.retryTextRulesLoad()
    #expect(store.textRulesPreference == TextRulesPreference())
    #expect(!store.isTextRulesLoading)
  }
}
