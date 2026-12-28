import Foundation
@testable import MC1Services
import os

final class BLETestOperationClock: Clock, @unchecked Sendable {
  typealias Duration = Swift.Duration
  typealias Instant = ContinuousClock.Instant

  private struct Sleeper {
    let id: UUID
    let deadline: Instant
    let continuation: CheckedContinuation<Void, Error>
  }

  private struct State {
    var now = ContinuousClock.now
    var sleepers: [Sleeper] = []
  }

  private let state = OSAllocatedUnfairLock(initialState: State())

  var now: Instant {
    state.withLock { $0.now }
  }

  var minimumResolution: Duration {
    .zero
  }

  var clock: any Clock<Duration> {
    self
  }

  var sleeperCount: Int {
    state.withLock { $0.sleepers.count }
  }

  func advance(by duration: Duration) {
    let ready = state.withLock { state in
      state.now = state.now.advanced(by: duration)
      let ready = state.sleepers.filter { $0.deadline <= state.now }
      state.sleepers.removeAll { $0.deadline <= state.now }
      return ready
    }
    ready.forEach { $0.continuation.resume() }
  }

  func sleep(until deadline: Instant, tolerance: Duration? = nil) async throws {
    let id = UUID()
    try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
        let shouldFinish = state.withLock { state -> Bool? in
          guard !Task.isCancelled else { return false }
          if deadline <= state.now { return true }
          state.sleepers.append(Sleeper(id: id, deadline: deadline, continuation: continuation))
          return nil
        }
        if shouldFinish == false {
          continuation.resume(throwing: CancellationError())
        } else if shouldFinish == true {
          continuation.resume()
        }
      }
    } onCancel: {
      let sleeper = self.state.withLock { state -> Sleeper? in
        guard let index = state.sleepers.firstIndex(where: { $0.id == id }) else { return nil }
        return state.sleepers.remove(at: index)
      }
      sleeper?.continuation.resume(throwing: CancellationError())
    }
  }
}
