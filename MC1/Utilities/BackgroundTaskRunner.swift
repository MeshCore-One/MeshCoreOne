import MC1Services
import UIKit

/// Holds a background task open while `run` executes so the system does not suspend the
/// process mid-write. A SQLite lock held at suspension terminates the app with `0xdead10cc`.
@MainActor
struct BackgroundTaskRunner {
  typealias Begin = @MainActor (_ name: String, _ onExpiration: @escaping @MainActor () -> Void) -> UIBackgroundTaskIdentifier
  typealias End = @MainActor (UIBackgroundTaskIdentifier) -> Void

  static var activeRuntimeHostProvider: (@MainActor () -> RustRuntimeHost?)?

  let begin: Begin
  let end: End

  static let live = BackgroundTaskRunner(
    begin: { name, onExpiration in
      UIApplication.shared.beginBackgroundTask(withName: name, expirationHandler: onExpiration)
    },
    end: { UIApplication.shared.endBackgroundTask($0) }
  )

  private final class Assertion {
    var identifier = UIBackgroundTaskIdentifier.invalid
    var expired = false
  }

  @discardableResult
  func run<T>(
    named name: String,
    host: RustRuntimeHost? = nil,
    onExpiration: (@MainActor () -> Void)? = nil,
    operation: () async throws -> T
  ) async rethrows -> T {
    let assertion = Assertion()
    let end = end
    let release: @MainActor () -> Void = {
      guard assertion.identifier != .invalid else { return }
      end(assertion.identifier)
      assertion.identifier = .invalid
    }
    assertion.identifier = begin(name) {
      assertion.expired = true
      (host ?? Self.activeRuntimeHostProvider?())?.cancelBackgroundWork()
      onExpiration?()
      release()
    }
    if assertion.expired {
      release()
    }
    defer { release() }
    return try await operation()
  }
}
