import Foundation

public func waitUntil(
  timeout: Duration = .seconds(10),
  pollingInterval: Duration = .milliseconds(10),
  _ message: String = "waitUntil timed out",
  condition: @escaping @MainActor () async throws -> Bool
) async throws {
  let deadline = ContinuousClock.now + timeout
  for _ in 0..<3 {
    if try await condition() { return }
    await Task.yield()
  }
  var currentInterval = min(pollingInterval, .microseconds(500))
  while ContinuousClock.now < deadline {
    if try await condition() { return }
    try await Task.sleep(for: currentInterval)
    currentInterval = min(currentInterval * 2, pollingInterval)
  }
  if try await condition() { return }
  struct WaitTimeoutError: Error, CustomStringConvertible {
    let description: String
  }
  throw WaitTimeoutError(description: message)
}

public func waitUntilClockAdvances(
  _ clock: TestClock,
  timeout: Duration = .seconds(5),
  _ message: String = "waitUntil timed out",
  _ condition: @escaping @MainActor () async throws -> Bool
) async throws {
  try await waitUntil(timeout: timeout, message) {
    if try await condition() { return true }
    if clock.sleeperCount > 0 { clock.advanceToNextSleep() }
    return false
  }
}
