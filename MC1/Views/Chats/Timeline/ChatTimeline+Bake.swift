import Foundation
import MC1Services

extension ChatTimeline {
  // MARK: - Baking

  /// Rebuilds every render item from canonical messages via the single
  /// `@concurrent` Bake pipeline. Drops silently when unbound or not owner.
  func rebakeAll() {
    guard let coordinator, coordinator.isCurrentOwner(self) else { return }
    bake.scheduleBake(
      messages: coordinator.messages,
      on: coordinator,
      owner: self,
      priority: role == .prime ? .utility : .userInitiated,
      envInputs: envInputs,
      senderTables: senderTablesProvider(),
      postApply: postApply
    )
  }

  /// Rebuilds a single row's `MessageItem` with current preview, image, and
  /// message state. No-ops when unbound, not owner, or message is absent.
  func rebakeRow(_ messageID: UUID) {
    guard let coordinator, coordinator.isCurrentOwner(self) else { return }
    let messages = coordinator.messages
    guard let index = messages.firstIndex(where: { $0.id == messageID }) else {
      logger.warning("rebake requested for missing message id \(messageID)")
      return
    }
    let message = messages[index]
    let previous: MessageDTO? = index > 0 ? messages[index - 1] : nil
    let next: MessageDTO? = index + 1 < messages.count ? messages[index + 1] : nil
    coordinator.updateRenderItem(id: messageID, owner: self) { _ in
      makeItem(for: message, previous: previous, next: next)
    }
  }

  /// Builds one `MessageItem` from current bake and env state.
  func makeItem(for message: MessageDTO, previous: MessageDTO?, next: MessageDTO?) -> MessageItem {
    MessageFragmentBuilder.makeItem(
      for: message,
      inputs: bake.makeBuildInputs(
        for: message,
        previous: previous,
        next: next,
        envInputs: envInputs,
        senderTables: senderTablesProvider()
      ),
      envInputs: envInputs
    )
  }
}
