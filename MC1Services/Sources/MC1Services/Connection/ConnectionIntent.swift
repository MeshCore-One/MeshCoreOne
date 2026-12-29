import Foundation

enum ConnectionIntent: Equatable {
  case none
  case userDisconnected
  case wantsConnection

  // MARK: - Persistence

  private static let persistenceKey = PersistenceKeys.userExplicitlyDisconnected

  /// Only .userDisconnected is persisted; other states are transient.
  func persist(to defaults: UserDefaults = .standard) {
    switch self {
    case .userDisconnected:
      defaults.set(true, forKey: Self.persistenceKey)
    case .none, .wantsConnection:
      defaults.removeObject(forKey: Self.persistenceKey)
    }
  }

  static func restored(from defaults: UserDefaults = .standard) -> ConnectionIntent {
    defaults.bool(forKey: persistenceKey) ? .userDisconnected : .none
  }

  // MARK: - Convenience

  var wantsConnection: Bool {
    if case .wantsConnection = self { return true }
    return false
  }

  var isUserDisconnected: Bool {
    self == .userDisconnected
  }
}
