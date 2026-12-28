import Foundation
@testable import MC1Services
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
      #expect(preference.effective(for: kind, key: nil, override: .inherit).isOn == onByDefault)
      #expect(preference.effective(for: kind, key: member, override: .on) == .init(isOn: true, source: .explicit))
      #expect(preference.effective(for: kind, key: member, override: .off) == .init(isOn: false, source: .explicit))

      preference.setSelection(.fixed([member]), for: kind)
      #expect(preference.effective(for: kind, key: member, override: .inherit) == .init(isOn: true, source: .type))
      #expect(preference.effective(for: kind, key: otherRadio, override: .inherit).source == .fixedExclusion)
      #expect(preference.effective(for: kind, key: nil, override: .inherit).source == .fixedExclusion)

      preference.setSelection(.fixed([]), for: kind)
      #expect(preference.selection(for: kind).isOn)
      #expect(!preference.effective(for: kind, key: member, override: .inherit).isOn)
    }
  }

  @Test
  func `settings edits persist and failed saves leave committed values intact`() throws {
    let directory = try makeDirectory()
    defer { try? FileManager.default.removeItem(at: directory) }
    let url = directory.appending(path: "rules.json")
    let store = RustDataStore(textRulesURL: url)
    store.loadTextRules()

    let rule = TextRulesPreference.Rule(phrase: " alert ", lookIn: .message, match: .contains)
    try store.updateTextRules { $0.append(rule) }
    try store.updateTextRules { $0.setSelection(.fixed([]), for: .publicChannel) }
    let committed = try #require(store.textRulesPreference)
    #expect(committed.rules == [rule])
    #expect(committed.selection(for: .publicChannel) == .fixed([]))

    let reopened = RustDataStore(textRulesURL: url)
    reopened.loadTextRules()
    #expect(reopened.textRulesPreference == committed)
    let committedBytes = try Data(contentsOf: url)
    #expect(throws: CocoaError.self) {
      try store.updateTextRules { $0.append(.init(phrase: " \n", lookIn: .sender, match: .contains)) }
    }
    #expect(try Data(contentsOf: url) == committedBytes)

    try FileManager.default.removeItem(at: url)
    try FileManager.default.createDirectory(at: url, withIntermediateDirectories: false)
    #expect(throws: CocoaError.self) {
      try store.updateTextRules { $0.removeRule(id: rule.id) }
    }
    #expect(store.textRulesPreference == committed)
  }

  @Test
  func `unreadable preference bytes survive until successful retry`() async throws {
    let directory = try makeDirectory()
    defer { try? FileManager.default.removeItem(at: directory) }
    let url = directory.appending(path: "rules.json")
    let malformed = Data("invalid settings".utf8)
    try malformed.write(to: url)

    let store = RustDataStore(textRulesURL: url)
    store.loadTextRules()
    #expect(store.textRulesPreference == nil)
    #expect(!store.isTextRulesLoading)
    #expect(throws: CocoaError.self) {
      try store.updateTextRules { $0.setSelection(.all, for: .room) }
    }
    await store.retryTextRulesLoad()
    #expect(try Data(contentsOf: url) == malformed)
    #expect(store.textRulesPreference == nil)

    let recovered = TextRulesPreference()
    try JSONEncoder().encode(recovered).write(to: url)
    await store.retryTextRulesLoad()
    #expect(store.textRulesPreference == recovered)
    #expect(!store.isTextRulesLoading)
  }

  private func makeDirectory() throws -> URL {
    let directory = URL.temporaryDirectory.appending(path: UUID().uuidString)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    return directory
  }
}
