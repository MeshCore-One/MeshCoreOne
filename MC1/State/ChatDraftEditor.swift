import Foundation
import MC1Services
import Observation

@Observable
@MainActor
final class ChatDraftEditor {
  private static let draftSaveDebounce: Duration = .milliseconds(500)

  let conversationID: ChatConversationID

  private(set) var text: String

  @ObservationIgnored private let store: DraftStore
  @ObservationIgnored private let clock: any Clock<Duration>
  @ObservationIgnored private var isDirty = false
  @ObservationIgnored private var saveTask: Task<Void, Never>?

  init(conversationID: ChatConversationID, store: DraftStore, clock: (any Clock<Duration>)? = nil) {
    self.conversationID = conversationID
    self.store = store
    self.clock = clock ?? ContinuousClock()
    text = store.draft(for: conversationID) ?? ""
  }

  func setText(_ newText: String) {
    guard text != newText else { return }
    text = newText
    isDirty = true
    scheduleSave()
  }

  func importPendingReply(consuming consume: () -> String?) {
    guard let reply = consume() else { return }
    if reply.isEmpty { return }
    setText(reply)
  }

  func flush() {
    saveTask?.cancel()
    saveTask = nil
    saveIfStillDirty()
  }

  func reset() {
    saveTask?.cancel()
    saveTask = nil
    text = ""
    isDirty = false
    store.clearDraft(for: conversationID)
  }

  private func scheduleSave() {
    saveTask?.cancel()
    saveTask = Task { [weak self, clock] in
      try? await clock.sleep(for: Self.draftSaveDebounce)
      guard !Task.isCancelled else { return }
      self?.saveIfStillDirty()
    }
  }

  private func saveIfStillDirty() {
    guard isDirty else { return }
    store.setDraft(text, for: conversationID)
    isDirty = false
  }
}
