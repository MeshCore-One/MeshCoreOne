import Foundation
@testable import MC1
@testable import MC1TestSupport
import os
import Testing

@Suite(.serialized)
struct URLSafetyCheckerTests {
  @Test
  func `DNS timeout returns false promptly without waiting for blocked resolver`() async {
    let workerEntered = OSAllocatedUnfairLock(initialState: false)
    let releaseGate = DispatchSemaphore(value: 0)
    let finished = AsyncStream<Void>.makeStream()
    defer { releaseGate.signal() }

    let start = ContinuousClock.now
    let safe = await URLSafetyChecker.resolveAndCheck(
      host: "slow-dns.example",
      timeout: .milliseconds(50),
      resolver: { _ in
        workerEntered.withLock { $0 = true }
        releaseGate.wait()
        finished.continuation.finish()
        return true
      }
    )
    let elapsed = start.duration(to: .now)
    #expect(!safe)
    #expect(elapsed < .seconds(1))
    releaseGate.signal()
    if workerEntered.withLock({ $0 }) {
      for await _ in finished.stream {}
    }
  }

  @Test
  func `DNS task cancellation returns false promptly without waiting for blocked resolver`() async throws {
    let entered = OSAllocatedUnfairLock(initialState: false)
    let releaseGate = DispatchSemaphore(value: 0)
    let finished = AsyncStream<Void>.makeStream()
    defer { releaseGate.signal() }

    let start = ContinuousClock.now
    let task = Task {
      await URLSafetyChecker.resolveAndCheck(
        host: "cancel-dns.example",
        timeout: .seconds(5),
        resolver: { _ in
          entered.withLock { $0 = true }
          releaseGate.wait()
          finished.continuation.finish()
          return true
        }
      )
    }
    try await waitUntil("DNS resolver worker entered") { entered.withLock { $0 } }
    task.cancel()
    let safe = await task.value
    let elapsed = start.duration(to: .now)
    #expect(!safe)
    #expect(elapsed < .seconds(1))
    releaseGate.signal()
    for await _ in finished.stream {}
  }

  @Test
  func `Timed-out queued DNS lookups skip calling resolver`() async {
    let invocations = OSAllocatedUnfairLock(initialState: 0)
    let enteredCount = OSAllocatedUnfairLock(initialState: 0)
    let finishedCount = OSAllocatedUnfairLock(initialState: 0)
    let releaseGate = DispatchSemaphore(value: 0)
    let allFinished = AsyncStream<Void>.makeStream()
    defer {
      for _ in 0..<4 {
        releaseGate.signal()
      }
    }

    await withTaskGroup(of: Void.self) { group in
      for idx in 0..<4 {
        group.addTask {
          _ = await URLSafetyChecker.resolveAndCheck(
            host: "busy-\(idx).example",
            timeout: .seconds(10),
            resolver: { _ in
              enteredCount.withLock { $0 += 1 }
              releaseGate.wait()
              let completed = finishedCount.withLock { count -> Int in
                count += 1
                return count
              }
              if completed == 4 {
                allFinished.continuation.finish()
              }
              return true
            }
          )
        }
      }
      try? await waitUntil("all 4 DNS slots are occupied") {
        enteredCount.withLock { $0 } == 4
      }
      let queuedResult = await URLSafetyChecker.resolveAndCheck(
        host: "queued.example",
        timeout: .milliseconds(50),
        resolver: { _ in
          invocations.withLock { $0 += 1 }
          return true
        }
      )
      #expect(!queuedResult)
      for _ in 0..<4 {
        releaseGate.signal()
      }
    }

    for await _ in allFinished.stream {}
    _ = await URLSafetyChecker.resolveAndCheck(
      host: "drain-check.example",
      timeout: .seconds(5),
      resolver: { _ in true }
    )
    #expect(invocations.withLock { $0 } == 0)
  }
}
