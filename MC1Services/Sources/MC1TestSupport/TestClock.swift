import Foundation

public final class TestClock: Clock, @unchecked Sendable {
  public struct Instant: InstantProtocol {
    public var offset: Duration

    public init(offset: Duration) {
      self.offset = offset
    }

    public func advanced(by duration: Duration) -> Instant {
      Instant(offset: offset + duration)
    }

    public func duration(to other: Instant) -> Duration {
      other.offset - offset
    }

    public static func < (lhs: Instant, rhs: Instant) -> Bool {
      lhs.offset < rhs.offset
    }
  }

  public var minimumResolution: Duration {
    .zero
  }

  private let lock = NSLock()
  private var _now = Instant(offset: .zero)
  private var sleepers: [Sleeper] = []

  private struct Sleeper {
    let id: UUID
    let deadline: Instant
    let continuation: CheckedContinuation<Void, any Error>
  }

  public init() {}

  public var now: Instant {
    lock.lock()
    defer { lock.unlock() }
    return _now
  }

  public var sleeperCount: Int {
    lock.lock()
    defer { lock.unlock() }
    return sleepers.count
  }

  public var nextSleepDuration: Duration? {
    lock.lock()
    defer { lock.unlock() }
    guard let deadline = sleepers.map(\.deadline).min() else { return nil }
    return _now.duration(to: deadline)
  }

  public func sleep(until deadline: Instant, tolerance _: Duration? = nil) async throws {
    let id = UUID()
    try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
        lock.lock()
        if Task.isCancelled {
          lock.unlock()
          continuation.resume(throwing: CancellationError())
          return
        }
        if deadline <= _now {
          lock.unlock()
          continuation.resume()
          return
        }
        sleepers.append(Sleeper(id: id, deadline: deadline, continuation: continuation))
        lock.unlock()
      }
    } onCancel: {
      lock.lock()
      guard let index = sleepers.firstIndex(where: { $0.id == id }) else {
        lock.unlock()
        return
      }
      let sleeper = sleepers.remove(at: index)
      lock.unlock()
      sleeper.continuation.resume(throwing: CancellationError())
    }
  }

  public func advanceToNextSleep() {
    lock.lock()
    guard let next = sleepers.map(\.deadline).min() else {
      lock.unlock()
      return
    }
    _now = next
    let due = sleepers.filter { $0.deadline <= _now }
    sleepers.removeAll { $0.deadline <= _now }
    lock.unlock()
    for sleeper in due {
      sleeper.continuation.resume()
    }
  }

  public func advance(by duration: Duration = .zero) {
    lock.lock()
    _now = _now.advanced(by: duration)
    let due = sleepers.filter { $0.deadline <= _now }
    sleepers.removeAll { $0.deadline <= _now }
    lock.unlock()
    for sleeper in due {
      sleeper.continuation.resume()
    }
  }
}
