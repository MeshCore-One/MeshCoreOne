import Foundation
@testable import MC1Services
import Security
import Synchronization

public final class TestRustClock: RustBridgeClock, Sendable {
  private struct Sleeper: Sendable {
    let id: UUID
    let wakeAtMs: UInt64
    let continuation: CheckedContinuation<Void, Error>
  }

  private struct State: Sendable {
    var monotonicMs: UInt64
    var unixSecs: UInt32
    var sleepers: [Sleeper] = []
    var sleeperObservers: [CheckedContinuation<Void, Never>] = []
    var nextSleeperObservers: [CheckedContinuation<Void, Never>] = []
  }

  private let state: Mutex<State>

  public init(initialMonotonicMs: UInt64 = 1000, initialUnixSeconds: UInt32 = 1_700_000_000) {
    state = Mutex(State(monotonicMs: initialMonotonicMs, unixSecs: initialUnixSeconds))
  }

  public var sleeperCount: Int {
    state.withLock { $0.sleepers.count }
  }

  public var maxSleepRemainingMs: UInt64? {
    state.withLock { current in
      current.sleepers.map { $0.wakeAtMs > current.monotonicMs ? $0.wakeAtMs - current.monotonicMs : 0 }.max()
    }
  }

  public func monotonicMilliseconds() -> UInt64 {
    state.withLock { $0.monotonicMs }
  }

  public func unixSeconds() -> UInt32 {
    state.withLock { $0.unixSecs }
  }

  public func setUnixSeconds(_ value: UInt32) {
    state.withLock { $0.unixSecs = value }
  }

  public func advance(milliseconds deltaMs: UInt64) {
    let ready = state.withLock { current -> [CheckedContinuation<Void, Error>] in
      current.monotonicMs &+= deltaMs
      let now = current.monotonicMs
      var due: [CheckedContinuation<Void, Error>] = []
      var remaining: [Sleeper] = []
      for sleeper in current.sleepers {
        if sleeper.wakeAtMs <= now {
          due.append(sleeper.continuation)
        } else {
          remaining.append(sleeper)
        }
      }
      current.sleepers = remaining
      return due
    }
    for continuation in ready {
      continuation.resume()
    }
  }

  public func advance(by duration: Duration) {
    let (seconds, attoseconds) = duration.components
    let ms = max(0, seconds) * 1000 + max(0, attoseconds) / 1_000_000_000_000_000
    advance(milliseconds: UInt64(ms))
  }

  public func waitForSleeper(minCount: Int = 1) async {
    while true {
      if sleeperCount >= minCount {
        return
      }
      await withCheckedContinuation { continuation in
        let alreadySatisfied = state.withLock { current -> Bool in
          if current.sleepers.count >= minCount {
            return true
          }
          current.sleeperObservers.append(continuation)
          return false
        }
        if alreadySatisfied {
          continuation.resume()
        }
      }
    }
  }

  public func waitForNextSleeperRegistration() async {
    await withCheckedContinuation { continuation in
      state.withLock { current in
        current.nextSleeperObservers.append(continuation)
      }
    }
  }

  public func sleep(milliseconds: UInt64) async throws {
    try Task.checkCancellation()
    let sleeperID = UUID()
    try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
        let outcome = state.withLock { current -> (immediate: Bool, observers: [CheckedContinuation<Void, Never>]) in
          if Task.isCancelled {
            return (true, [])
          }
          let wakeAt = current.monotonicMs &+ max(1, milliseconds)
          current.sleepers.append(Sleeper(id: sleeperID, wakeAtMs: wakeAt, continuation: continuation))
          let observers = current.sleeperObservers + current.nextSleeperObservers
          current.sleeperObservers.removeAll()
          current.nextSleeperObservers.removeAll()
          return (false, observers)
        }
        if outcome.immediate {
          continuation.resume(throwing: CancellationError())
          return
        }
        for observer in outcome.observers {
          observer.resume()
        }
      }
    } onCancel: {
      let cancelled = state.withLock { current -> CheckedContinuation<Void, Error>? in
        guard let index = current.sleepers.firstIndex(where: { $0.id == sleeperID }) else { return nil }
        return current.sleepers.remove(at: index).continuation
      }
      cancelled?.resume(throwing: CancellationError())
    }
  }
}

public final class TestClockRustBridgeAdapter: RustBridgeClock, Sendable {
  public let clock: TestClock

  public init(clock: TestClock) {
    self.clock = clock
  }

  public func monotonicMilliseconds() -> UInt64 {
    let (seconds, attoseconds) = clock.now.offset.components
    let ms = max(0, seconds) * 1000 + max(0, attoseconds) / 1_000_000_000_000_000
    return UInt64(ms) + 1000
  }

  public func unixSeconds() -> UInt32 {
    1_700_000_000 + UInt32(max(0, clock.now.offset.components.seconds))
  }

  public func sleep(milliseconds: UInt64) async throws {
    try await clock.sleep(
      until: clock.now.advanced(by: .milliseconds(Int64(milliseconds))),
      tolerance: nil
    )
  }
}

public final class TestKeychainStore: Sendable {
  public struct EntryKey: Hashable, Sendable {
    public let service: String
    public let account: String

    public init(service: String, account: String) {
      self.service = service
      self.account = account
    }
  }

  private struct State: Sendable {
    var items: [EntryKey: Data] = [:]
    var forcedStatus: OSStatus?
  }

  private let state = Mutex(State())

  public init() {}

  public func setForcedStatus(_ status: OSStatus?) {
    state.withLock { $0.forcedStatus = status }
  }

  public func rawData(service: String, account: String) -> Data? {
    state.withLock { $0.items[EntryKey(service: service, account: account)] }
  }

  public func setRawData(_ data: Data?, service: String, account: String) {
    state.withLock { $0.items[EntryKey(service: service, account: account)] = data }
  }

  public func recordedKeys() -> Set<EntryKey> {
    state.withLock { Set($0.items.keys) }
  }

  func makeClient() -> KeychainService.Client {
    KeychainService.Client(
      copyMatching: { [self] service, account, returnData in
        state.withLock { current in
          if let forced = current.forcedStatus {
            return (forced, nil)
          }
          guard let value = current.items[EntryKey(service: service, account: account)] else {
            return (errSecItemNotFound, nil)
          }
          return (errSecSuccess, returnData ? value : nil)
        }
      },
      add: { [self] service, account, data in
        state.withLock { current in
          if let forced = current.forcedStatus {
            return forced
          }
          let key = EntryKey(service: service, account: account)
          guard current.items[key] == nil else {
            return errSecDuplicateItem
          }
          current.items[key] = data
          return errSecSuccess
        }
      },
      update: { [self] service, account, data in
        state.withLock { current in
          if let forced = current.forcedStatus {
            return forced
          }
          let key = EntryKey(service: service, account: account)
          guard current.items[key] != nil else {
            return errSecItemNotFound
          }
          current.items[key] = data
          return errSecSuccess
        }
      },
      delete: { [self] service, account in
        state.withLock { current in
          if let forced = current.forcedStatus {
            return forced
          }
          let key = EntryKey(service: service, account: account)
          guard current.items.removeValue(forKey: key) != nil else {
            return errSecItemNotFound
          }
          return errSecSuccess
        }
      }
    )
  }
}
