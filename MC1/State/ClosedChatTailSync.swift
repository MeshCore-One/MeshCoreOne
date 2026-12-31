import Foundation
import MC1Services

/// Re-primes warm closed ChatCoordinators on arrival so reopening starts bottom-anchored instead of doing an offset-preserving tail append.
@MainActor
final class ClosedChatTailSync {
  enum ConversationKind {
    case dm(contact: ContactDTO)
    case channel(radioID: UUID, channelID: UUID)

    var coordinatorID: ChatConversationID {
      switch self {
      case let .dm(contact):
        .dm(radioID: contact.radioID, contactID: contact.id)
      case let .channel(radioID, channelID):
        .channel(radioID: radioID, channelID: channelID)
      }
    }
  }

  struct Hooks {
    var registry: @MainActor () -> ChatCoordinatorRegistry?
    var dependencies: @MainActor () -> ChatFirstFramePrimer.Dependencies?
    var envInputs: @MainActor (ChatConversationType) -> EnvInputs?
    // Open conversations append arrivals directly; re-priming would race optimistic rows.
    var isConversationActive: @MainActor (ConversationKind) -> Bool
    var isInForeground: @MainActor () -> Bool
    var channel: @MainActor (UUID, UUID) async -> ChannelDTO?
    var contact: (@MainActor (UUID, UUID) async -> ContactDTO?)?
    var linkPreviewCache: @MainActor () -> (any LinkPreviewCaching)?
  }

  private let hooks: Hooks
  private let debounce: Duration

  private struct PendingRefresh {
    let token: UUID
    let task: Task<Void, Never>
  }

  private var pendingRefreshes: [ChatConversationID: PendingRefresh] = [:]

  var inFlight: [ChatConversationID: Task<Void, Never>] {
    pendingRefreshes.mapValues(\.task)
  }

  init(hooks: Hooks, debounce: Duration = .milliseconds(250)) {
    self.hooks = hooks
    self.debounce = debounce
  }

  func noteDirectMessage(contact: ContactDTO) {
    schedule(.dm(contact: contact))
  }

  func noteChannelMessage(radioID: UUID, channelID: UUID) {
    schedule(.channel(radioID: radioID, channelID: channelID))
  }

  func handleEnterBackground() {
    let entries = pendingRefreshes
    pendingRefreshes.removeAll()
    let registry = hooks.registry()
    for (id, entry) in entries {
      entry.task.cancel()
      registry?.remove(for: id)
    }
  }

  func cancelAll() {
    for entry in pendingRefreshes.values {
      entry.task.cancel()
    }
    pendingRefreshes.removeAll()
  }

  func cancel(for id: ChatConversationID) {
    pendingRefreshes.removeValue(forKey: id)?.task.cancel()
  }

  private func ensureWarmForegroundRegistry(
    for kind: ConversationKind,
    id: ChatConversationID
  ) -> ChatCoordinatorRegistry? {
    guard !Task.isCancelled,
          !hooks.isConversationActive(kind),
          let registry = hooks.registry()
    else { return nil }

    let isLoaded = registry.existingCoordinator(for: id)?.renderState.phase == .loaded
    guard hooks.isInForeground() else {
      pendingRefreshes.removeValue(forKey: id)?.task.cancel()
      if isLoaded {
        registry.remove(for: id)
      }
      return nil
    }
    return isLoaded ? registry : nil
  }

  private func schedule(_ kind: ConversationKind) {
    let id = kind.coordinatorID
    guard ensureWarmForegroundRegistry(for: kind, id: id) != nil,
          pendingRefreshes[id] == nil
    else { return }

    let debounce = debounce
    let token = UUID()
    let task = Task { [weak self] in
      defer {
        if let self, self.pendingRefreshes[id]?.token == token {
          self.pendingRefreshes[id] = nil
        }
      }
      try? await Task.sleep(for: debounce)
      guard let self, !Task.isCancelled else { return }
      await self.refresh(kind, id: id)
    }
    pendingRefreshes[id] = PendingRefresh(token: token, task: task)
  }

  private func refresh(_ kind: ConversationKind, id: ChatConversationID) async {
    // Re-validate after the debounce in case the chat opened, disconnected, or was evicted.
    guard ensureWarmForegroundRegistry(for: kind, id: id) != nil else {
      return
    }

    let conversation: ChatConversationType? = switch kind {
    case let .dm(contact):
      if let fetchContact = hooks.contact {
        await fetchContact(contact.radioID, contact.id).map(ChatConversationType.dm) ?? .dm(contact)
      } else {
        .dm(contact)
      }
    case let .channel(radioID, channelID):
      await hooks.channel(radioID, channelID).map(ChatConversationType.channel)
    }
    guard ensureWarmForegroundRegistry(for: kind, id: id) != nil,
          let conversation,
          let dependencies = hooks.dependencies(),
          let envInputs = hooks.envInputs(conversation)
    else { return }

    // A .prime bind fails if an interactive owner took over; mid-refresh opens revoke remaining writes.
    let primer = ChatFirstFramePrimer(
      dependencies: dependencies,
      linkPreviewCache: hooks.linkPreviewCache()
    )
    await primer.prebakeFirstFrame(conversation, envInputs: envInputs)
  }
}
