import AppIntents
import Foundation
import MC1Services

/// Stable indirection between App Intents and the live `AppState`. Registered
/// once with `AppDependencyManager`, it survives the before-first-unlock
/// `AppState` swap so an intent always reads the current connection state
/// rather than a captured throwaway. A `nil` `appState` means the app is still
/// launching or unavailable; intents await readiness or treat nil as not-ready,
/// never as disconnected.
@Observable
@MainActor
final class IntentBridge {
  private enum Readiness {
    case pending
    case unavailable
    case ready(AppState)
  }

  private(set) var appState: AppState?
  @ObservationIgnored private var readiness: Readiness = .pending
  @ObservationIgnored private var waiters: [UUID: CheckedContinuation<AppState?, Never>] = [:]

  func adopt(_ appState: AppState) {
    self.appState = appState
    readiness = .ready(appState)
    resumeAllWaiters(with: appState)
  }

  func markPending() {
    guard appState == nil else { return }
    readiness = .pending
  }

  func markUnavailable() {
    guard appState == nil else { return }
    readiness = .unavailable
    resumeAllWaiters(with: nil)
  }

  func waitForAppState(timeout: Duration = .seconds(5)) async -> AppState? {
    switch readiness {
    case let .ready(appState):
      return appState
    case .unavailable:
      return nil
    case .pending:
      break
    }

    guard !Task.isCancelled else { return nil }

    let waiterID = UUID()
    let timeoutTask = Task { @MainActor [weak self] in
      try? await Task.sleep(for: timeout)
      guard !Task.isCancelled else { return }
      self?.resumeWaiter(id: waiterID, with: nil)
    }
    defer { timeoutTask.cancel() }

    return await withTaskCancellationHandler {
      await withCheckedContinuation { continuation in
        switch readiness {
        case let .ready(appState):
          continuation.resume(returning: appState)
        case .unavailable:
          continuation.resume(returning: nil)
        case .pending:
          if Task.isCancelled {
            continuation.resume(returning: nil)
          } else {
            waiters[waiterID] = continuation
          }
        }
      }
    } onCancel: {
      Task { @MainActor [weak self] in
        self?.resumeWaiter(id: waiterID, with: nil)
      }
    }
  }

  private func resumeWaiter(id: UUID, with appState: AppState?) {
    guard let continuation = waiters.removeValue(forKey: id) else { return }
    continuation.resume(returning: appState)
  }

  private func resumeAllWaiters(with appState: AppState?) {
    let pending = waiters
    waiters.removeAll()
    for continuation in pending.values {
      continuation.resume(returning: appState)
    }
  }
}
