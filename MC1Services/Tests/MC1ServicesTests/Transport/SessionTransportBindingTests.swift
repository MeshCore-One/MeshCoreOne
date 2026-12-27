import Foundation
@testable import MC1Services
import Synchronization
import Testing

@Suite("Session transport binding")
struct SessionTransportBindingTests {
  @Test
  func `revocation rejects every queued physical submission and receive access`() async throws {
    let physical = GatedPhysicalTransport()
    let binding = SessionTransportBinding()
    let transport = SessionBoundTransport(transport: physical, binding: binding)
    let writing = Task { try await transport.send(Data([1])) }
    try await waitUntil("physical send should park") {
      await physical.sendIsWaiting
    }

    binding.revoke()
    let settled = CallTracker()
    let joining = Task {
      await binding.waitForQuiescence()
      settled.markCalled()
    }
    for _ in 0..<5 {
      await Task.yield()
    }
    #expect(!settled.wasCalled)
    await physical.releaseSend()
    await #expect(throws: CancellationError.self) { try await writing.value }
    await joining.value
    #expect(settled.wasCalled)

    await #expect(throws: CancellationError.self) { try await transport.connect() }
    await #expect(throws: CancellationError.self) { try await transport.sendWithoutResponse(Data([2])) }
    var iterator = await transport.receivedData.makeAsyncIterator()
    #expect(await iterator.next() == nil)
    #expect(await physical.submissions.isEmpty)

    let replacement = SessionBoundTransport(transport: physical, binding: SessionTransportBinding())
    try await replacement.sendWithoutResponse(Data([3]))
    #expect(await physical.submissions == [Data([3])])
  }

  @Test
  func `serializer holds slot until exchange finishes after its caller is cancelled`() async throws {
    let serializer = RequestResponseSerializer()
    let gate = ExchangeGate()
    let caller = Task {
      try await serializer.withSerialization { await gate.wait() }
    }
    try await waitUntil("serialized exchange should park") {
      await gate.isWaiting
    }
    caller.cancel()
    await #expect(throws: CancellationError.self) { try await caller.value }

    let secondStarted = CallTracker()
    let second = Task {
      try await serializer.withSerialization {
        secondStarted.markCalled()
        return true
      }
    }
    for _ in 0..<5 {
      await Task.yield()
    }
    #expect(!secondStarted.wasCalled)

    await gate.release()
    let probe = try await second.value
    #expect(probe)
    #expect(secondStarted.wasCalled)
  }

  @Test
  func `bound send withholds notifyingSubmitted until physical submission and skips on revocation`() async throws {
    let physical = GatedPhysicalTransport()
    let binding = SessionTransportBinding()
    let transport = SessionBoundTransport(transport: physical, binding: binding)
    let submitted = CallTracker()

    let parked = Task {
      try await transport.send(Data([0x10])) {
        submitted.markCalled()
      }
    }
    try await waitUntil("physical send should park") {
      await physical.sendIsWaiting
    }
    #expect(!submitted.wasCalled)

    binding.revoke()
    await physical.releaseSend()
    await #expect(throws: CancellationError.self) { try await parked.value }
    #expect(!submitted.wasCalled)
    #expect(await physical.submissions.isEmpty)

    let activeTransport = SessionBoundTransport(transport: physical, binding: SessionTransportBinding())
    let activeSubmitted = CallTracker()
    let activeSend = Task {
      try await activeTransport.send(Data([0x11])) {
        activeSubmitted.markCalled()
      }
    }
    try await waitUntil("active physical send should park") {
      await physical.sendIsWaiting
    }
    #expect(!activeSubmitted.wasCalled)
    await physical.releaseSend()
    try await activeSend.value
    #expect(activeSubmitted.wasCalled)
    #expect(await physical.submissions == [Data([0x11])])
  }
}

private final class CallTracker: Sendable {
  private let called = Mutex(false)

  var wasCalled: Bool {
    called.withLock { $0 }
  }

  func markCalled() {
    called.withLock { $0 = true }
  }
}

private actor GatedPhysicalTransport: MeshTransport {
  private var waiter: CheckedContinuation<Void, Never>?
  private(set) var submissions: [Data] = []
  var sendIsWaiting: Bool {
    waiter != nil
  }

  var isConnected: Bool {
    true
  }

  func receivedData(sessionBinding: SessionTransportBinding?) -> AsyncStream<Data> {
    AsyncStream { $0.finish() }
  }

  func connect(sessionBinding: SessionTransportBinding?) {}
  func disconnect(sessionBinding: SessionTransportBinding?) {}

  func send(
    _ data: Data,
    sessionBinding: SessionTransportBinding?,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws {
    await withCheckedContinuation { waiter = $0 }
    if let sessionBinding {
      try sessionBinding.performIfActive {
        submissions.append(data)
        notifyingSubmitted?()
      }
      return
    }
    submissions.append(data)
    notifyingSubmitted?()
  }

  func sendWithoutResponse(
    _ data: Data,
    sessionBinding: SessionTransportBinding?,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws {
    if let sessionBinding {
      try sessionBinding.performIfActive {
        submissions.append(data)
        notifyingSubmitted?()
      }
      return
    }
    submissions.append(data)
    notifyingSubmitted?()
  }

  func releaseSend() {
    waiter?.resume()
    waiter = nil
  }
}

private actor ExchangeGate {
  private var waiter: CheckedContinuation<Void, Never>?
  var isWaiting: Bool {
    waiter != nil
  }

  func wait() async {
    await withCheckedContinuation { waiter = $0 }
  }

  func release() {
    waiter?.resume()
    waiter = nil
  }
}
