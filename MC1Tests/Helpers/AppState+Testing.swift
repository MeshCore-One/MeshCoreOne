import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport

@MainActor
extension AppState {
  convenience init(
    modelContainer: TestRustContainer,
    isPlaceholder: Bool = false,
    defaults: UserDefaults = .standard,
    injectedConnectionManager: ConnectionManager? = nil,
    injectedConnectionUI: ConnectionUIState? = nil,
    conversationUnreadOperations: ConversationUnreadOperations = .live
  ) {
    let resolvedManager = injectedConnectionManager
      ?? ConnectionManager(modelContainer: modelContainer, defaults: defaults)
    self.init(
      host: injectedConnectionManager == nil ? nil : modelContainer.host,
      isPlaceholder: isPlaceholder,
      defaults: defaults,
      injectedConnectionManager: resolvedManager,
      injectedConnectionUI: injectedConnectionUI,
      conversationUnreadOperations: conversationUnreadOperations
    )
  }
}
