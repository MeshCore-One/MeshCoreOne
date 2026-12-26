import Foundation
import Synchronization

/// Authority captured before receive can suspend. Link teardown and partition retirement
/// invalidate the same authority at both the store and the buffered event consumer.
public struct ReceiveScope: Sendable, Equatable {
  public final class Lifetime: Sendable {
    private let active = Mutex(true)

    public init() {}

    public var isCurrent: Bool {
      active.withLock { $0 }
    }

    func retire() {
      active.withLock { $0 = false }
    }
  }

  public let radioID: UUID
  private let link: Lifetime
  private let partition: Lifetime

  init(radioID: UUID, link: Lifetime, partition: Lifetime) {
    self.radioID = radioID
    self.link = link
    self.partition = partition
  }

  public static func == (lhs: Self, rhs: Self) -> Bool {
    lhs.radioID == rhs.radioID && lhs.link === rhs.link && lhs.partition === rhs.partition
  }

  public var isCurrent: Bool {
    link.isCurrent && partition.isCurrent
  }

  func retireLink() {
    link.retire()
  }
}

struct RadioOperationGate: Sendable {
  let host: RustRuntimeHost
  let boundRadioID: UUID?
  let expectedGeneration: UInt64?
  let containerLifetime: ReceiveScope.Lifetime?
  let serviceLifetime: ReceiveScope.Lifetime?

  init(
    host: RustRuntimeHost,
    boundRadioID: UUID? = nil,
    expectedGeneration: UInt64? = nil,
    containerLifetime: ReceiveScope.Lifetime? = nil,
    serviceLifetime: ReceiveScope.Lifetime? = nil
  ) {
    self.host = host
    self.boundRadioID = boundRadioID
    self.expectedGeneration = expectedGeneration
    self.containerLifetime = containerLifetime
    self.serviceLifetime = serviceLifetime
  }

  var isRetired: Bool {
    if let containerLifetime, !containerLifetime.isCurrent { return true }
    if let serviceLifetime, !serviceLifetime.isCurrent { return true }
    return false
  }

  var activeRadioID: UUID? {
    guard !isRetired, !host.isClosed else { return nil }
    let state = host.connectionState
    if let expectedGeneration, expectedGeneration != 0, state.generationOrNil != expectedGeneration {
      return nil
    }
    guard let liveRadioID = state.radioIDOrNil else { return nil }
    if let boundRadioID, liveRadioID != boundRadioID { return nil }
    return liveRadioID
  }

  func isActive(for targetRadioID: UUID) -> Bool {
    activeRadioID == targetRadioID
  }

  func requireActive(
    radioID targetRadioID: UUID,
    throwing error: @autoclosure () -> some Error
  ) throws {
    guard isActive(for: targetRadioID) else {
      throw error()
    }
  }

  func requireActiveBound(throwing error: @autoclosure () -> some Error) throws {
    if let boundRadioID {
      try requireActive(radioID: boundRadioID, throwing: error())
    } else if activeRadioID == nil {
      throw error()
    }
  }

  func with(serviceLifetime: ReceiveScope.Lifetime) -> RadioOperationGate {
    RadioOperationGate(
      host: host,
      boundRadioID: boundRadioID,
      expectedGeneration: expectedGeneration,
      containerLifetime: containerLifetime,
      serviceLifetime: serviceLifetime
    )
  }
}
