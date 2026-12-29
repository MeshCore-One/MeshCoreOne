import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Chat draft editor")
@MainActor
struct ChatDraftEditorTests {
  private func makeDefaults() -> UserDefaults {
    let suiteName = "test.chat-draft-editor.\(UUID().uuidString)"
    let defaults = UserDefaults(suiteName: suiteName)!
    defaults.removePersistentDomain(forName: suiteName)
    return defaults
  }

  private func dmID() -> ChatConversationID {
    .dm(radioID: UUID(), contactID: UUID())
  }

  private func persistedDraft(in defaults: UserDefaults, for id: ChatConversationID) -> String? {
    DraftStore(defaults: defaults).draft(for: id)
  }

  @Test
  func `lookup seeds saved text and does not schedule a write`() {
    let defaults = makeDefaults()
    let id = dmID()
    DraftStore(defaults: defaults).setDraft("saved", for: id)

    let editor = ChatDraftEditor(conversationID: id, store: DraftStore(defaults: defaults))

    #expect(editor.text == "saved")
    editor.flush()
    #expect(persistedDraft(in: defaults, for: id) == "saved")
  }

  @Test
  func `flush writes the latest edit and an intentional clear deletes it`() {
    let defaults = makeDefaults()
    let id = dmID()
    DraftStore(defaults: defaults).setDraft("old", for: id)
    let editor = ChatDraftEditor(conversationID: id, store: DraftStore(defaults: defaults))

    editor.setText("latest")
    #expect(persistedDraft(in: defaults, for: id) == "old")
    editor.flush()
    #expect(persistedDraft(in: defaults, for: id) == "latest")

    editor.setText("   \n")
    editor.flush()
    #expect(editor.text == "   \n")
    #expect(persistedDraft(in: defaults, for: id) == nil)
  }

  @Test
  func `debounce persists the latest edit and a cancelled save does not overwrite it`() async throws {
    let defaults = makeDefaults()
    let id = dmID()
    let clock = TestClock()
    let editor = ChatDraftEditor(conversationID: id, store: DraftStore(defaults: defaults), clock: clock)
    defer { editor.flush() }

    editor.setText("first")
    try await waitUntil("first save should park") { clock.sleeperCount == 1 }
    clock.advance(by: .milliseconds(100))
    editor.setText("second")
    try await waitUntil("replacement save should park") { clock.sleeperCount == 1 }

    clock.advance(by: .milliseconds(400))
    try #require(clock.sleeperCount == 1)
    #expect(persistedDraft(in: defaults, for: id) == nil)
    clock.advance(by: .milliseconds(99))
    try #require(clock.sleeperCount == 1)
    #expect(persistedDraft(in: defaults, for: id) == nil)
    clock.advance(by: .milliseconds(1))
    try #require(clock.sleeperCount == 0)
    try await waitUntil("latest edit should persist after its quiet period") {
      persistedDraft(in: defaults, for: id) == "second"
    }

    editor.setText("third")
    try await waitUntil("third save should park") { clock.sleeperCount == 1 }
    editor.flush()
    try await waitUntil("flush should cancel pending debounce") { clock.sleeperCount == 0 }
    clock.advance(by: .seconds(1))
    #expect(persistedDraft(in: defaults, for: id) == "third")
  }

  @Test
  func `repeated lookup returns one editor and another key stays isolated`() {
    let defaults = makeDefaults()
    let id = dmID()
    DraftStore(defaults: defaults).setDraft("seed", for: id)
    let appState = AppState(defaults: defaults)
    defer { appState.shutdown() }

    let first = appState.chatDraftEditor(for: id)
    let second = appState.chatDraftEditor(for: id)
    #expect(first === second)
    #expect(first.text == "seed")

    let other = ChatConversationID.channel(radioID: UUID(), channelID: UUID())
    let isolated = appState.chatDraftEditor(for: other)
    isolated.setText("other")
    isolated.flush()

    #expect(isolated !== first)
    #expect(first.text == "seed")
    #expect(persistedDraft(in: defaults, for: id) == "seed")
    #expect(persistedDraft(in: defaults, for: other) == "other")
  }

  @Test
  func `reset cancels a pending save and still accepts a later edit`() async throws {
    let defaults = makeDefaults()
    let id = dmID()
    DraftStore(defaults: defaults).setDraft("saved", for: id)
    let clock = TestClock()
    let editor = ChatDraftEditor(conversationID: id, store: DraftStore(defaults: defaults), clock: clock)
    defer { editor.flush() }

    editor.setText("pending")
    try await waitUntil("save should park before reset") { clock.sleeperCount == 1 }
    editor.reset()
    try await waitUntil("reset should cancel pending debounce") { clock.sleeperCount == 0 }
    #expect(editor.text.isEmpty)
    #expect(persistedDraft(in: defaults, for: id) == nil)

    clock.advance(by: .seconds(1))
    #expect(persistedDraft(in: defaults, for: id) == nil)

    editor.setText("after")
    editor.flush()
    #expect(editor.text == "after")
    #expect(persistedDraft(in: defaults, for: id) == "after")
  }

  @Test
  func `shutdown flushes dirty text and clears cached editors`() {
    let defaults = makeDefaults()
    let appState = AppState(defaults: defaults)
    defer { appState.shutdown() }
    let id = dmID()
    let editor = appState.chatDraftEditor(for: id)
    editor.setText("dirty")

    appState.shutdown()

    #expect(persistedDraft(in: defaults, for: id) == "dirty")
    let reloaded = appState.chatDraftEditor(for: id)
    #expect(reloaded !== editor)
    #expect(reloaded.text == "dirty")
  }

  @Test
  func `session teardown keeps the same editor and its live text`() {
    let defaults = makeDefaults()
    let appState = AppState(defaults: defaults)
    defer { appState.shutdown() }
    let id = dmID()
    let editor = appState.chatDraftEditor(for: id)
    editor.setText("live")

    appState.tearDownAppStateSessionState()

    let again = appState.chatDraftEditor(for: id)
    #expect(again === editor)
    #expect(again.text == "live")
  }
}
