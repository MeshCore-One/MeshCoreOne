@preconcurrency import CoreBluetooth
import Foundation
@testable import MC1Services
import os
import Testing

@Suite("BLE write submission")
struct BLEStateMachineWriteSubmissionTests {
  @Test
  func `a disconnected slot throws before writeValue and a dropped link resumes the pending write`() async throws {
    let harness = BLETransportHarness()
    let machine = BLEStateMachine(centralManager: harness.central)
    _ = try await harness.connect(machine)
    defer { Task { await machine.shutdown() } }

    harness.peripheralState = .disconnected
    await #expect(throws: MeshTransportError.notConnected) {
      try await machine.send(Data([0x01]))
    }
    #expect(harness.writePayloads.isEmpty)

    harness.peripheralState = .connected
    let pending = Task {
      try await machine.send(Data([0x02]))
    }
    let wrote = await harness.awaitCondition { harness.writePayloads == [Data([0x02])] }
    try #require(wrote)
    await machine.disconnect()

    let error = await #expect(throws: BLEError.self) {
      try await pending.value
    }
    guard case .notConnected? = error else {
      Issue.record("Expected the pending write to resume notConnected, got \(String(describing: error))")
      return
    }
  }

  @Test
  func `notifyingSubmitted waits for write queue and skips if cancelled before writeValue`() async throws {
    let harness = BLETransportHarness()
    let clock = BLETestOperationClock()
    let machine = BLEStateMachine(
      centralManager: harness.central,
      operationClock: clock.clock
    )
    _ = try await harness.connect(machine)

    let first = Task { try await machine.send(Data([0x01])) }
    try #require(await harness.awaitCondition { harness.writePayloads == [Data([0x01])] })

    let queuedNotified = OSAllocatedUnfairLock(initialState: false)
    let queued = Task {
      try await machine.send(Data([0x02])) {
        queuedNotified.withLock { $0 = true }
      }
    }
    try #require(await harness.awaitCondition { await machine.queuedWriteCount == 1 })
    #expect(!queuedNotified.withLock { $0 })

    let cancelledNotified = OSAllocatedUnfairLock(initialState: false)
    let cancelledQueued = Task {
      try await machine.send(Data([0x03])) {
        cancelledNotified.withLock { $0 = true }
      }
    }
    try #require(await harness.awaitCondition { await machine.queuedWriteCount == 2 })
    cancelledQueued.cancel()
    await #expect(throws: CancellationError.self) {
      try await cancelledQueued.value
    }
    #expect(!cancelledNotified.withLock { $0 })

    await harness.acknowledge(machine)
    try await first.value

    try #require(await harness.awaitCondition { harness.writePayloads == [Data([0x01]), Data([0x02])] })
    #expect(queuedNotified.withLock { $0 })

    await harness.acknowledge(machine)
    try await queued.value
    #expect(harness.writePayloads == [Data([0x01]), Data([0x02])])
    await machine.shutdown()
  }

  @Test
  func `cancelUnsubmittedWrites fails queued withResponse waiters while keeping in-flight write intact`() async throws {
    let harness = BLETransportHarness()
    let machine = BLEStateMachine(centralManager: harness.central)
    _ = try await harness.connect(machine)

    let submitted = Task { try await machine.send(Data([0x10])) }
    try #require(await harness.awaitCondition { harness.writePayloads == [Data([0x10])] })

    let queuedNotified = OSAllocatedUnfairLock(initialState: false)
    let queuedFirst = Task {
      try await machine.send(Data([0x20])) {
        queuedNotified.withLock { $0 = true }
      }
    }
    try #require(await harness.awaitCondition { await machine.queuedWriteCount == 1 })

    let queuedSecond = Task { try await machine.send(Data([0x30])) }
    try #require(await harness.awaitCondition { await machine.queuedWriteCount == 2 })

    await machine.cancelUnsubmittedWrites()

    await #expect(throws: MeshTransportError.cancelledBeforeSubmission) {
      try await queuedFirst.value
    }
    await #expect(throws: MeshTransportError.cancelledBeforeSubmission) {
      try await queuedSecond.value
    }
    #expect(!queuedNotified.withLock { $0 })
    #expect(await machine.queuedWriteCount == 0)
    #expect(harness.writePayloads == [Data([0x10])])

    await harness.acknowledge(machine)
    try await submitted.value
    await machine.shutdown()
  }
}
