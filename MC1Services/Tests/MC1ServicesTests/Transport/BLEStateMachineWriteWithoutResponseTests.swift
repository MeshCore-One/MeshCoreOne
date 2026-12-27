@preconcurrency import CoreBluetooth
import Foundation
@testable import MC1Services
import os
import Testing

/// Covers the `.withoutResponse` readiness continuation and capability capture.
/// Production send admission and native origins are exercised by the transport harness.
@Suite("BLEStateMachine write-without-response path")
struct BLEStateMachineWriteWithoutResponseTests {
  // MARK: - Helpers

  /// Polls until the state machine has installed its readiness continuation, so the test
  /// can deterministically signal readiness without racing the suspending task.
  private func waitUntilAwaiting(_ sm: BLEStateMachine) async -> Bool {
    for _ in 0..<200 {
      if await sm.isAwaitingWriteWithoutResponseReady { return true }
      try? await Task.sleep(for: .milliseconds(5))
    }
    return false
  }

  /// Reports the deadline without joining noncooperative work. The caller still owns
  /// the operation and must release and join it during cleanup when the deadline wins.
  private func completesWithin(
    _ duration: Duration,
    sleep: @escaping @Sendable (Duration) async throws -> Void = { try await Task.sleep(for: $0) },
    _ work: @escaping @Sendable () async -> Void
  ) async -> Bool {
    let race = CompletionRace()
    let observer = Task { await work(); await race.resolve(true) }
    let timer = Task {
      do { try await sleep(duration) } catch { return }
      await race.resolve(false)
    }
    let result = await race.value()
    observer.cancel()
    timer.cancel()
    return result
  }

  private actor CompletionRace {
    var result: Bool?
    var continuation: CheckedContinuation<Bool, Never>?

    func resolve(_ value: Bool) {
      guard result == nil else { return }
      result = value
      continuation?.resume(returning: value)
      continuation = nil
    }

    func value() async -> Bool {
      if let result { return result }
      return await withCheckedContinuation { continuation = $0 }
    }
  }

  private actor SuspendedWork {
    var continuation: CheckedContinuation<Void, Never>?
    var isWaiting: Bool {
      continuation != nil
    }

    func wait() async {
      await withCheckedContinuation { continuation = $0 }
    }

    func release() {
      continuation?.resume()
      continuation = nil
    }
  }

  private actor DeadlineObservation {
    var result: Bool?
    func record(_ value: Bool) {
      result = value
    }
  }

  @Test
  func `deadline reports stalled work before its owner releases and joins it`() async {
    let work = SuspendedWork()
    let observation = DeadlineObservation()
    let clock = BLETestOperationClock()
    let parkedTask = Task { await work.wait() }
    while await !work.isWaiting {
      await Task.yield()
    }
    let detector = Task {
      let result = await completesWithin(.seconds(1), sleep: { try await clock.clock.sleep(for: $0) }) { await parkedTask.value }
      await observation.record(result)
    }

    while clock.sleeperCount == 0 {
      await Task.yield()
    }
    clock.advance(by: .seconds(1))
    // The deadline is controlled; this separate bound only allows the observer to run.
    let observationDeadline = ContinuousClock.now.advanced(by: .seconds(1))
    while await observation.result == nil, ContinuousClock.now < observationDeadline {
      await Task.yield()
    }
    #expect(await observation.result == false)
    await work.release()
    await parkedTask.value
    await detector.value
    #expect(await observation.result == false)
  }

  // MARK: - Readiness gating

  @Test
  func `readiness wait returns immediately when peripheral is already ready`() async {
    let sm = BLEStateMachine()

    let finished = await completesWithin(.seconds(1)) {
      _ = try? await sm.awaitWriteWithoutResponseReadiness(alreadyReady: true)
    }

    #expect(finished)
    #expect(await sm.isAwaitingWriteWithoutResponseReady == false)
  }

  @Test
  func `readiness wait resumes when the peripheral signals it can write again`() async {
    let sm = BLEStateMachine()

    let waiter = Task { _ = try? await sm.awaitWriteWithoutResponseReadiness(alreadyReady: false) }
    #expect(await waitUntilAwaiting(sm))

    await sm.resumeWriteWithoutResponseReadiness()

    #expect(await completesWithin(.seconds(3)) { await waiter.value })
    #expect(await sm.isAwaitingWriteWithoutResponseReady == false)
  }

  @Test
  func `readiness wait resumes on disconnect so a sender never hangs across a drop`() async {
    let sm = BLEStateMachine()

    let waiter = Task { _ = try? await sm.awaitWriteWithoutResponseReadiness(alreadyReady: false) }
    #expect(await waitUntilAwaiting(sm))

    await sm.disconnect()

    #expect(await completesWithin(.seconds(3)) { await waiter.value })
    #expect(await sm.isAwaitingWriteWithoutResponseReady == false)
  }

  @Test
  func `readiness wait fails via the timeout backstop when the peripheral stays silent`() async {
    let sm = BLEStateMachine(writeTimeout: 0.5)

    let waiter = Task { () -> Bool in
      do {
        try await sm.awaitWriteWithoutResponseReadiness(alreadyReady: false)
        return false
      } catch {
        return true
      }
    }
    #expect(await waitUntilAwaiting(sm))

    // No ready callback and no disconnect — only the backstop timeout can release it.
    let finished = await completesWithin(.seconds(3)) { _ = await waiter.value }
    #expect(finished)
    #expect(await waiter.value)
    #expect(await sm.isAwaitingWriteWithoutResponseReady == false)
  }

  @Test
  func `peripheral-ready callback with no pending waiter is a safe no-op`() async {
    let sm = BLEStateMachine()

    await sm.resumeWriteWithoutResponseReadiness()

    #expect(await sm.isAwaitingWriteWithoutResponseReady == false)
  }

  // MARK: - Capability capture

  @Test
  func `capability is true when the write characteristic advertises writeWithoutResponse`() async {
    let sm = BLEStateMachine()
    let characteristic = CBMutableCharacteristic(
      type: CBUUID(string: BLEServiceUUID.txCharacteristic),
      properties: [.write, .writeWithoutResponse],
      value: nil,
      permissions: [.writeable]
    )

    await sm.captureWriteWithoutResponseCapability(from: characteristic)

    #expect(await sm.supportsWriteWithoutResponse == true)
  }

  @Test
  func `capability is false when the write characteristic is write-only (ESP32)`() async {
    let sm = BLEStateMachine()
    let characteristic = CBMutableCharacteristic(
      type: CBUUID(string: BLEServiceUUID.txCharacteristic),
      properties: [.write],
      value: nil,
      permissions: [.writeable]
    )

    await sm.captureWriteWithoutResponseCapability(from: characteristic)

    #expect(await sm.supportsWriteWithoutResponse == false)
  }

  // MARK: - notifyingSubmitted, length bounds, and FIFO waiters

  @Test
  func `sendWithoutResponse invokes notifyingSubmitted synchronously on ATT write command`() async throws {
    let harness = BLETransportHarness(supportsWriteWithoutResponse: true)
    let machine = BLEStateMachine(centralManager: harness.central)
    _ = try await harness.connect(machine)
    let binding = SessionTransportBinding()
    await machine.setSessionBinding(binding)
    let bleTransport = iOSBLETransport(stateMachine: machine)
    let boundTransport = await bleTransport.makeSessionTransport(deviceID: harness.deviceID, binding: binding)

    let observed = OSAllocatedUnfairLock(initialState: (callbacks: 0, payloadsBeforeCallback: -1))
    harness.isReadyToWrite = false
    let sendTask = Task {
      try await boundTransport.sendWithoutResponse(Data([0x1F, 0x01])) {
        observed.withLock {
          $0.callbacks += 1
          $0.payloadsBeforeCallback = harness.writePayloads.count
        }
      }
    }
    try #require(await harness.awaitCondition { await machine.isAwaitingWriteWithoutResponseReady })
    #expect(observed.withLock { $0.callbacks } == 0)

    harness.isReadyToWrite = true
    await machine.handlePeripheralReadyForWriteWithoutResponse(harness.peripheral)
    try await sendTask.value

    let snapshot = observed.withLock { $0 }
    #expect(snapshot.callbacks == 1)
    #expect(snapshot.payloadsBeforeCallback == 0)
    #expect(harness.writePayloads == [Data([0x1F, 0x01])])
    await machine.shutdown()
  }

  @Test
  func `sendWithoutResponse invokes notifyingSubmitted on ESP32 write-with-response fallback and skips when revoked`() async throws {
    let harness = BLETransportHarness(supportsWriteWithoutResponse: false)
    let machine = BLEStateMachine(centralManager: harness.central)
    _ = try await harness.connect(machine)
    let binding = SessionTransportBinding()
    await machine.setSessionBinding(binding)
    let bleTransport = iOSBLETransport(stateMachine: machine)
    let boundTransport = await bleTransport.makeSessionTransport(deviceID: harness.deviceID, binding: binding)

    let callbackCount = OSAllocatedUnfairLock(initialState: 0)
    let task = Task {
      try await boundTransport.sendWithoutResponse(Data([0x1F, 0x02])) {
        callbackCount.withLock { $0 += 1 }
      }
    }
    try #require(await harness.awaitCondition { harness.writePayloads == [Data([0x1F, 0x02])] })
    #expect(callbackCount.withLock { $0 } == 1)
    await harness.acknowledge(machine)
    try await task.value

    binding.revoke()
    let skippedCallbacks = OSAllocatedUnfairLock(initialState: 0)
    await #expect(throws: CancellationError.self) {
      try await boundTransport.sendWithoutResponse(Data([0x1F, 0x03])) {
        skippedCallbacks.withLock { $0 += 1 }
      }
    }
    #expect(skippedCallbacks.withLock { $0 } == 0)
    #expect(harness.writePayloads == [Data([0x1F, 0x02])])
    await machine.shutdown()
  }

  @Test
  func `sendWithoutResponse rejects oversized payload and preserves FIFO waiters`() async throws {
    let harness = BLETransportHarness(supportsWriteWithoutResponse: true)
    harness.maxWriteWithoutResponseLength = 4
    let machine = BLEStateMachine(centralManager: harness.central)
    _ = try await harness.connect(machine)

    await #expect {
      try await machine.sendWithoutResponse(Data([1, 2, 3, 4, 5]))
    } throws: { error in
      if case let .dataTooLarge(maxSize, actualSize) = error as? BLEError {
        return maxSize == 4 && actualSize == 5
      }
      return false
    }

    harness.isReadyToWrite = false
    let first = Task { try await machine.sendWithoutResponse(Data([0x01])) }
    try #require(await harness.awaitCondition { await machine.writeWithoutResponseWaiterCount == 1 })
    let second = Task { try await machine.sendWithoutResponse(Data([0x02])) }
    try #require(await harness.awaitCondition { await machine.writeWithoutResponseWaiterCount == 2 })

    harness.isReadyToWrite = true
    await machine.handlePeripheralReadyForWriteWithoutResponse(harness.peripheral)
    try await first.value
    try await second.value

    #expect(harness.writePayloads == [Data([0x01]), Data([0x02])])
    await machine.shutdown()
  }
}
