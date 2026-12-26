@preconcurrency import CoreBluetooth
import Foundation
@testable import MC1Services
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
  func `stream totals retain their binding across native renewal`() async throws {
    struct Outcome {
      let received: [Data]
      let connectCount: Int
      let firstBinding: String
      let nextBinding: String
      let messages: [String]

      var isComplete: Bool {
        messages.contains { $0.contains("Ingress finished") && $0.contains("binding=\(nextBinding)") }
      }
    }

    let outcome = try await runWithOwnedBuffer(isComplete: \.isComplete) { fixture in
      let firstBinding = String(describing: ObjectIdentifier(fixture.binding))
      let firstStream = await fixture.view.receivedData
      fixture.native.rx.value = Data([1])
      for _ in 0..<514 {
        fixture.bridge.peripheral(fixture.native.peripheral, didUpdateValueFor: fixture.native.rx, error: nil)
      }
      let consumer = Task { for await _ in firstStream {} }
      consumer.cancel()
      await consumer.value
      fixture.bridge.peripheral(fixture.native.peripheral, didUpdateValueFor: fixture.native.rx, error: nil)

      let replacement = SessionTransportBinding()
      let nextBinding = String(describing: ObjectIdentifier(replacement))
      let nextView = await fixture.adapter.makeSessionTransport(deviceID: fixture.native.deviceID, binding: replacement)
      await fixture.adapter.refreshDataStream(sessionBinding: replacement)
      let nextStream = await nextView.receivedData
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
        records.contains { $0.contains("Ingress finished") && $0.contains("binding=\(nextBinding)") }
      }
      return Outcome(
        received: received,
        connectCount: fixture.native.connectCount,
        firstBinding: firstBinding,
        nextBinding: nextBinding,
        messages: messages
      )
    }

    #expect(outcome.received == [Data([2])])
    #expect(outcome.connectCount == 1)
    let first = outcome.messages.first { $0.contains("Ingress finished") && $0.contains("binding=\(outcome.firstBinding)") }
    let next = outcome.messages.first { $0.contains("Ingress finished") && $0.contains("binding=\(outcome.nextBinding)") }
    #expect(first?.contains("stream=1 ") == true)
    #expect(first?.contains("accepted=512 dropped=2 rejected=0 terminated=1") == true)
    #expect(next?.contains("stream=2 ") == true)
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

  @Test
  func `liveness records distinguish a rejected binding from its successor`() async throws {
    struct Outcome {
      let deviceID: UUID
      let oldBinding: String
      let currentBinding: String
      let stillLiveForOldBinding: Bool
      let liveAfterRevoke: UUID?
      let messages: [String]

      var isComplete: Bool {
        messages.contains { $0.contains("Session revoked") && $0.contains("binding=\(currentBinding)") }
      }
    }

    let outcome = try await runWithOwnedBuffer(isComplete: \.isComplete) { fixture in
      let oldBinding = String(describing: ObjectIdentifier(fixture.binding))
      await fixture.machine.setAppSessionLive(deviceID: fixture.native.deviceID, sessionBinding: fixture.binding)
      let replacement = SessionTransportBinding()
      let currentBinding = String(describing: ObjectIdentifier(replacement))
      _ = await fixture.adapter.makeSessionTransport(deviceID: fixture.native.deviceID, binding: replacement)
      await fixture.machine.setAppSessionLive(deviceID: fixture.native.deviceID, sessionBinding: replacement)
      await fixture.machine.setAppSessionLive(deviceID: nil, sessionBinding: fixture.binding)
      let stillLiveForOldBinding = await fixture.machine.isAppSessionLive(deviceID: fixture.native.deviceID)
      replacement.revoke()
      await fixture.machine.setAppSessionLive(deviceID: fixture.native.deviceID, sessionBinding: replacement)
      await fixture.machine.setAppSessionLive(deviceID: nil, sessionBinding: replacement)
      let liveAfterRevoke = await fixture.machine.currentAppSessionLiveDeviceID
      let messages = try await fixture.records { records in
        records.contains { $0.contains("Session revoked") && $0.contains("binding=\(currentBinding)") }
      }
      return Outcome(
        deviceID: fixture.native.deviceID,
        oldBinding: oldBinding,
        currentBinding: currentBinding,
        stillLiveForOldBinding: stillLiveForOldBinding,
        liveAfterRevoke: liveAfterRevoke,
        messages: messages
      )
    }

    #expect(outcome.stillLiveForOldBinding)
    #expect(outcome.liveAfterRevoke == nil)
    #expect(outcome.messages.contains {
      $0.contains("Session live binding=\(outcome.currentBinding)") && $0.contains("device=\(outcome.deviceID.uuidString.prefix(8))")
    })
    #expect(outcome.messages.contains {
      $0.contains("Session live rejected") && $0.contains("binding=\(outcome.oldBinding)")
        && $0.contains("currentBinding=\(outcome.currentBinding)") && $0.contains("reason=bindingMismatch")
    })
    #expect(outcome.messages.contains {
      $0.contains("Session live rejected") && $0.contains("binding=\(outcome.currentBinding)") && $0.contains("reason=revoked")
    })
    #expect(outcome.messages.contains { $0.contains("Session revoked binding=\(outcome.currentBinding)") })
  }

  @MainActor
  private struct Fixture {
    let native: BLETransportHarness
    let machine: BLEStateMachine
    let bridge: BLEDelegateHandler
    let adapter: iOSBLETransport
    let binding: SessionTransportBinding
    let view: SessionBoundTransport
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
      let adapter = iOSBLETransport(stateMachine: machine)
      let binding = SessionTransportBinding()
      let view = await adapter.makeSessionTransport(deviceID: native.deviceID, binding: binding)
      let runtime = try TestRustRuntime()
      let store = RustDataStore(host: runtime.host)
      let buffer = DebugLogBuffer(dataStore: store)
      let previous = DebugLogBuffer.shared
      let captured = UserDefaults.standard.object(forKey: AppStorageKey.collectDebugLogs.rawValue)
      DebugLogBuffer.enableCollection()
      DebugLogBuffer.shared = buffer
      do {
        try await view.connect()
        return Self(
          native: native, machine: machine, bridge: bridge, adapter: adapter, binding: binding,
          view: view, runtime: runtime, store: store, buffer: buffer, previousBuffer: previous, capturedPreference: captured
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
