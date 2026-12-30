import Foundation
import Synchronization

public final class CancellationToken: Sendable {
  private struct State: Sendable {
    var isCancelled = false
    var nextID: UInt64 = 1
    var handlers: [UInt64: @Sendable () -> Void] = [:]
  }

  private let state = Mutex(State())

  public init() {}

  public var isCancelled: Bool {
    state.withLock { $0.isCancelled }
  }

  public var isActive: Bool {
    !isCancelled
  }

  public func cancel() {
    let handlers = state.withLock { current -> [@Sendable () -> Void] in
      guard !current.isCancelled else { return [] }
      current.isCancelled = true
      let pending = Array(current.handlers.values)
      current.handlers.removeAll()
      return pending
    }
    for handler in handlers {
      handler()
    }
  }

  public func checkActive() throws {
    guard isActive else { throw CancellationError() }
  }

  func registerOnCancel(_ handler: @escaping @Sendable () -> Void) -> UInt64? {
    let (tokenID, fireImmediately) = state.withLock { current -> (UInt64?, Bool) in
      guard !current.isCancelled else { return (nil, true) }
      let id = current.nextID
      current.nextID &+= 1
      current.handlers[id] = handler
      return (id, false)
    }
    if fireImmediately {
      handler()
    }
    return tokenID
  }

  func unregisterOnCancel(_ id: UInt64) {
    _ = state.withLock { $0.handlers.removeValue(forKey: id) }
  }
}

/// Authority captured before receive can suspend. Link teardown and partition retirement
/// invalidate the same authority at both the store and the buffered event consumer.
public struct ReceiveScope: Sendable, Equatable {
  public let radioID: UUID
  private let link: CancellationToken
  private let partition: CancellationToken

  init(radioID: UUID, link: CancellationToken, partition: CancellationToken) {
    self.radioID = radioID
    self.link = link
    self.partition = partition
  }

  public static func == (lhs: Self, rhs: Self) -> Bool {
    lhs.radioID == rhs.radioID && lhs.link === rhs.link && lhs.partition === rhs.partition
  }

  public var isCurrent: Bool {
    link.isActive && partition.isActive
  }

  func retireLink() {
    link.cancel()
  }
}
