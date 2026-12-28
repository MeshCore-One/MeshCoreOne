import Foundation
import Synchronization

public final class CancellationToken: Sendable {
  private let cancelled = Mutex(false)

  public init() {}

  public var isCancelled: Bool {
    cancelled.withLock { $0 }
  }

  public var isActive: Bool {
    !isCancelled
  }

  public func cancel() {
    cancelled.withLock { $0 = true }
  }

  public func checkActive() throws {
    guard isActive else { throw CancellationError() }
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
