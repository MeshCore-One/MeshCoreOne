import Foundation

extension ChatCoordinator {
  /// Schedules an off-main Bake pass fenced by `renderStateID`, superseding any
  /// earlier pass and dropping silently if `owner` no longer holds ownership.
  public func scheduleBake<Output: Sendable>(
    owner: AnyObject,
    priority: TaskPriority = .userInitiated,
    work: @escaping @Sendable () async -> Output?,
    apply: @escaping @MainActor (Output) -> ChatRenderState,
    postApply: (@MainActor () -> Void)? = nil
  ) {
    ifCurrentOwner(owner, operation: "scheduleBake") {
      scheduleBakeInternal(
        priority: priority,
        ownerCheck: { [weak self, weak owner] in
          guard let self, let owner else { return false }
          return self.isCurrentOwner(owner)
        },
        work: work,
        apply: apply,
        postApply: postApply
      )
    }
  }

  func scheduleBakeInternal<Output: Sendable>(
    priority: TaskPriority = .userInitiated,
    ownerCheck: (@MainActor () -> Bool)? = nil,
    work: @escaping @Sendable () async -> Output?,
    apply: @escaping @MainActor (Output) -> ChatRenderState,
    postApply: (@MainActor () -> Void)? = nil
  ) {
    renderStateID &+= 1
    let capturedID = renderStateID

    buildItemsTask?.cancel()
    buildItemsTask = Task(priority: priority) { @concurrent [weak self] in
      guard let output = await work() else { return }
      await self?.applyBakedOutput(
        output,
        capturedID: capturedID,
        ownerCheck: ownerCheck,
        apply: apply,
        postApply: postApply
      )
    }
  }

  private func applyBakedOutput<Output: Sendable>(
    _ output: Output,
    capturedID: UInt64,
    ownerCheck: (@MainActor () -> Bool)?,
    apply: @MainActor (Output) -> ChatRenderState,
    postApply: (@MainActor () -> Void)?
  ) {
    guard !Task.isCancelled else { return }
    if let ownerCheck, !ownerCheck() { return }
    guard capturedID == renderStateID else {
      renderStateInvalidated?(false)
      return
    }
    let newState = apply(output)
    let applied = setRenderState(newState, capturedID: capturedID)
    if !applied {
      renderStateInvalidated?(false)
      return
    }
    postApply?()
  }
}
