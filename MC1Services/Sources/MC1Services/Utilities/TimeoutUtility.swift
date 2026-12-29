import Foundation

// MARK: - Timeout Error

/// Error thrown when an async operation exceeds its timeout.
public struct TimeoutError: Error, LocalizedError, Sendable {
  public let operationName: String
  public let timeout: Duration

  public var errorDescription: String? {
    "Operation '\(operationName)' timed out after \(timeout)"
  }
}

// MARK: - Timeout Helpers

/// Races an async operation against a deadline, throwing `TimeoutError` when the
/// deadline fires first. Uses `SuspendingClock` so the deadline pauses while iOS
/// suspends the app; current callers wrap BLE operations that should not time out
/// during suspension. See `raceAgainstDeadline` for the cancellation contract.
public func withTimeout<T: Sendable>(
  _ timeout: Duration,
  operationName: String = #function,
  operation: @escaping @Sendable () async throws -> T
) async throws -> T {
  try await raceAgainstDeadline(
    sleepUntilDeadline: { try await Task.sleep(for: timeout, clock: .suspending) },
    makeTimeoutError: { TimeoutError(operationName: operationName, timeout: timeout) },
    operation: operation
  )
}

private func raceAgainstDeadline<T: Sendable>(
  sleepUntilDeadline: @escaping @Sendable () async throws -> Void,
  makeTimeoutError: @escaping @Sendable () -> any Error,
  operation: @escaping @Sendable () async throws -> T
) async throws -> T {
  try await withThrowingTaskGroup(of: T.self) { group in
    defer { group.cancelAll() }
    group.addTask { try await operation() }
    group.addTask {
      try await sleepUntilDeadline()
      throw makeTimeoutError()
    }
    guard let result = try await group.next() else {
      throw makeTimeoutError()
    }
    return result
  }
}
