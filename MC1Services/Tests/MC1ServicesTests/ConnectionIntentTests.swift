import Foundation
@testable import MC1Services
import Testing

@Suite("ConnectionIntent Persistence Tests")
struct ConnectionIntentPersistenceTests {
  private func withIsolatedDefaults(_ body: (UserDefaults) -> Void) {
    let suiteName = "test.\(UUID().uuidString)"
    let defaults = UserDefaults(suiteName: suiteName)!
    defer { defaults.removePersistentDomain(forName: suiteName) }
    body(defaults)
  }

  @Test
  func `userDisconnected persists and restores`() {
    withIsolatedDefaults { defaults in
      ConnectionIntent.userDisconnected.persist(to: defaults)
      let restored = ConnectionIntent.restored(from: defaults)
      #expect(restored == .userDisconnected)
    }
  }

  @Test
  func `none clears persisted userDisconnected`() {
    withIsolatedDefaults { defaults in
      ConnectionIntent.userDisconnected.persist(to: defaults)
      #expect(ConnectionIntent.restored(from: defaults) == .userDisconnected)

      ConnectionIntent.none.persist(to: defaults)
      #expect(ConnectionIntent.restored(from: defaults) == .none)
    }
  }

  @Test
  func `wantsConnection clears persisted userDisconnected`() {
    withIsolatedDefaults { defaults in
      ConnectionIntent.userDisconnected.persist(to: defaults)
      #expect(ConnectionIntent.restored(from: defaults) == .userDisconnected)

      ConnectionIntent.wantsConnection().persist(to: defaults)
      #expect(ConnectionIntent.restored(from: defaults) == .none)
    }
  }

  @Test
  func `restored returns .none when nothing persisted`() {
    withIsolatedDefaults { defaults in
      #expect(ConnectionIntent.restored(from: defaults) == .none)
    }
  }
}
