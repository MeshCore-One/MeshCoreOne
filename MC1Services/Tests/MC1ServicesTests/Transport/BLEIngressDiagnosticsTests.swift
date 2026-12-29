@preconcurrency import CoreBluetooth
import Foundation
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("BLE native ingress diagnostic correlation", .serialized)
@MainActor
struct BLEIngressDiagnosticsTests {
  private static let maxSharedBufferAttempts = 5

  private func runWithOwnedBuffer<T>(
    isComplete: (T) -> Bool,
    _ body: (Fixture) async throws -> T
  ) async throws -> T {
    try await DebugLogGlobalTestLock.withLock {
      var lastResult: T?
      for _ in 0..<Self.maxSharedBufferAttempts {
        let fixture = try await Fixture.make()
        let result: T
        do {
          result = try await body(fixture)
        } catch {
          await fixture.close()
          throw error
        }
        let stillOwned = DebugLogBuffer.shared === fixture.buffer && DebugLogBuffer.isCollectionEnabled
        await fixture.close()
        lastResult = result
        if isComplete(result) || stillOwned {
          return result
        }
      }
      return try #require(lastResult)
    }
  }

  @Test
  func `stream totals track stream sequence across native renewal`() async throws {
    struct Outcome {
      let received: [Data]
      let connectCount: Int
      let messages: [String]

      var isComplete: Bool {
        messages.contains { $0.contains("Ingress finished") && $0.contains("stream=2 ") }
      }
    }

    let outcome = try await runWithOwnedBuffer(isComplete: \.isComplete) { fixture in
      let firstStream = await fixture.machine.receivedData
      fixture.native.rx.value = Data([1])
      for _ in 0..<514 {
        fixture.bridge.peripheral(fixture.native.peripheral, didUpdateValueFor: fixture.native.rx, error: nil)
      }
      let consumer = Task { for await _ in firstStream {} }
      consumer.cancel()
      await consumer.value
      fixture.bridge.peripheral(fixture.native.peripheral, didUpdateValueFor: fixture.native.rx, error: nil)

      await fixture.machine.refreshDataStream()
      let nextStream = await fixture.machine.receivedData
      let stale = BLETransportHarness(deviceID: fixture.native.deviceID)
      stale.rx.value = Data([9])
      fixture.bridge.peripheral(stale.peripheral, didUpdateValueFor: stale.rx, error: nil)
      fixture.native.rx.value = Data([2])
      fixture.bridge.peripheral(fixture.native.peripheral, didUpdateValueFor: fixture.native.rx, error: nil)
      await fixture.machine.shutdown()
      var received: [Data] = []
      for await frame in nextStream {
        received.append(frame)
      }
      let messages = try await fixture.records { records in
        records.contains { $0.contains("Ingress finished") && $0.contains("stream=2 ") }
      }
      return Outcome(
        received: received,
        connectCount: fixture.native.connectCount,
        messages: messages
      )
    }

    #expect(outcome.received == [Data([2])])
    #expect(outcome.connectCount == 1)
    let first = outcome.messages.first { $0.contains("Ingress finished") && $0.contains("stream=1 ") }
    let next = outcome.messages.first { $0.contains("Ingress finished") && $0.contains("stream=2 ") }
    #expect(first?.contains("accepted=512 dropped=2 rejected=0 terminated=1") == true)
    #expect(next?.contains("accepted=1 dropped=0 rejected=1 terminated=0") == true)
    #expect(outcome.messages.contains { $0.contains("reason=buffer-full") && $0.contains("dropped=1") })
    #expect(outcome.messages.contains { $0.contains("reason=stream-terminated") && $0.contains("terminated=1") })
    #expect(outcome.messages.contains { $0.contains("Ingress rejected origin") && $0.contains("rejected=1") })
    for message in outcome.messages where message.contains("[BLE] Ingress") {
      for field in ["payload=", "pin=", "password=", "host=", "secret="] {
        #expect(!message.localizedCaseInsensitiveContains(field))
      }
    }
  }

  @MainActor
  private struct Fixture {
    let native: BLETransportHarness
    let machine: BLEStateMachine
    let bridge: BLEDelegateHandler
    let runtime: TestRustRuntime
    let store: RustDataStore
    let buffer: DebugLogBuffer
    let previousBuffer: DebugLogBuffer?
    let capturedPreference: Any?

    static func make(power: CBManagerState = .poweredOn) async throws -> Self {
      let native = BLETransportHarness()
      native.power = power
      let machine = BLEStateMachine(centralManager: native.central)
      let bridge = await machine.delegateHandler
      native.enableAutomaticCallbacks(bridge, onWrite: { _ in [] })
      await machine.setDeviceID(native.deviceID)
      let runtime = try TestRustRuntime()
      let store = RustDataStore(host: runtime.host)
      let buffer = DebugLogBuffer(dataStore: store)
      let previous = DebugLogBuffer.shared
      let captured = UserDefaults.standard.object(forKey: AppStorageKey.collectDebugLogs.rawValue)
      DebugLogBuffer.enableCollection()
      DebugLogBuffer.shared = buffer
      do {
        try await machine.connect()
        return Self(
          native: native, machine: machine, bridge: bridge,
          runtime: runtime, store: store, buffer: buffer, previousBuffer: previous, capturedPreference: captured
        )
      } catch {
        await machine.shutdown()
        await buffer.shutdown()
        runtime.shutdown()
        if DebugLogBuffer.shared === buffer { DebugLogBuffer.shared = previous }
        restorePreference(captured)
        throw error
      }
    }

    func records(until isComplete: ([String]) -> Bool) async throws -> [String] {
      let deadline = ContinuousClock.now.advanced(by: .seconds(2))
      var messages: [String] = []
      repeat {
        await buffer.flush()
        messages = try await store.fetchDebugLogEntries(since: .distantPast, limit: 2000).map(\.message)
        if isComplete(messages) { return messages }
        if DebugLogBuffer.shared !== buffer || !DebugLogBuffer.isCollectionEnabled {
          return messages
        }
        await Task.yield()
      } while ContinuousClock.now < deadline
      return messages
    }

    private static func restorePreference(_ value: Any?) {
      if let value {
        UserDefaults.standard.set(value, forKey: AppStorageKey.collectDebugLogs.rawValue)
      } else {
        UserDefaults.standard.removeObject(forKey: AppStorageKey.collectDebugLogs.rawValue)
      }
    }

    func close() async {
      await machine.shutdown()
      await buffer.shutdown()
      runtime.shutdown()
      if DebugLogBuffer.shared === buffer { DebugLogBuffer.shared = previousBuffer }
      Self.restorePreference(capturedPreference)
    }
  }
}
