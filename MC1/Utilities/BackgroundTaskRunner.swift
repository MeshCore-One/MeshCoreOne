import MC1Services
import Synchronization
import UIKit

/// Holds a background task open while `run` executes so the system does not suspend the
/// process mid-write. A SQLite lock held at suspension terminates the app with `0xdead10cc`.
@MainActor
struct BackgroundTaskRunner {
  typealias Begin = @MainActor (_ name: String, _ onExpiration: @escaping @MainActor () -> Void) -> UIBackgroundTaskIdentifier
  typealias End = @MainActor (UIBackgroundTaskIdentifier) -> Void

  static var activeRuntimeHostProvider: (@MainActor () -> RustRuntimeHost?)?

  private nonisolated static let appActiveState = Mutex(false)
  private static let sharedCoordinator = BackgroundAssertionCoordinator()

  nonisolated static var isAppActive: Bool {
    appActiveState.withLock { $0 }
  }

  nonisolated static func setAppActive(_ active: Bool) {
    appActiveState.withLock { $0 = active }
  }

  static func installRuntimeBackgroundAssertionHook() {
    setAppActive(UIApplication.shared.applicationState == .active)
    RustRuntimeHost.setBackgroundAssertionAcquirer { name, host in
      guard !BackgroundTaskRunner.isAppActive else { return nil }
      return await MainActor.run {
        BackgroundTaskRunner.sharedCoordinator.acquire(named: name, host: host)
      }
    }
  }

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
    var expirationDrainTask: Task<Void, Never>?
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
    let resolveHost: @MainActor () -> RustRuntimeHost? = {
      host ?? Self.activeRuntimeHostProvider?()
    }
    assertion.identifier = begin(name) {
      assertion.expired = true
      let targetHost = resolveHost()
      targetHost?.cancelBackgroundWork()
      onExpiration?()
      // Drain active SQLite read/write/lifecycle queues before ending the background task so iOS
      // cannot suspend the process while SQLite still holds WAL locks.
      if let targetHost {
        assertion.expirationDrainTask = Task { @MainActor in
          await targetHost.drainInFlightWorkForSuspension()
          release()
        }
      } else {
        release()
      }
    }
    if assertion.expired, assertion.expirationDrainTask == nil {
      release()
    }
    do {
      let result = try await operation()
      if let drainTask = assertion.expirationDrainTask {
        await drainTask.value
      }
      release()
      return result
    } catch {
      if let drainTask = assertion.expirationDrainTask {
        await drainTask.value
      }
      release()
      throw error
    }
  }
}

@MainActor
private final class BackgroundAssertionCoordinator {
  @MainActor
  private final class WeakHost {
    weak var host: RustRuntimeHost?
    init(_ host: RustRuntimeHost) {
      self.host = host
    }
  }

  @MainActor
  private final class Group {
    var identifier = UIBackgroundTaskIdentifier.invalid
    var activeCount = 0
    var expired = false
    var drainTask: Task<Void, Never>?
    var hosts: [ObjectIdentifier: WeakHost] = [:]
  }

  private var currentGroup: Group?

  func acquire(named name: String, host: RustRuntimeHost) -> RustRuntimeHost.BackgroundAssertionToken? {
    guard UIApplication.shared.applicationState != .active else {
      BackgroundTaskRunner.setAppActive(true)
      return nil
    }
    let group: Group
    if let existing = currentGroup, !existing.expired, existing.identifier != .invalid {
      existing.hosts[ObjectIdentifier(host)] = WeakHost(host)
      group = existing
    } else {
      let created = Group()
      // Register host before beginBackgroundTask so a synchronous expiration callback drains it.
      created.hosts[ObjectIdentifier(host)] = WeakHost(host)
      created.identifier = UIApplication.shared.beginBackgroundTask(withName: name) { [weak self, weak created] in
        guard let created else { return }
        created.expired = true
        let activeHosts = created.hosts.values.compactMap(\.host)
        for targetHost in activeHosts {
          targetHost.cancelBackgroundWork()
        }
        created.drainTask = Task { @MainActor in
          for targetHost in activeHosts {
            await targetHost.drainInFlightWorkForSuspension()
          }
          self?.endGroup(created)
        }
      }
      guard created.identifier != .invalid else { return nil }
      if created.expired {
        if created.drainTask == nil {
          endGroup(created)
        }
        return nil
      }
      currentGroup = created
      group = created
    }

    group.activeCount += 1

    return RustRuntimeHost.BackgroundAssertionToken { [weak self, weak group] in
      await MainActor.run {
        guard let self, let group else { return }
        group.activeCount = max(0, group.activeCount - 1)
        guard group.activeCount == 0 else { return }
        if group.drainTask == nil {
          self.endGroup(group)
        }
      }
    }
  }

  private func endGroup(_ group: Group) {
    guard group.identifier != .invalid else { return }
    let id = group.identifier
    group.identifier = .invalid
    if currentGroup === group {
      currentGroup = nil
    }
    UIApplication.shared.endBackgroundTask(id)
  }
}
