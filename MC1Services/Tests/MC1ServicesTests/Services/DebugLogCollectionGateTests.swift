import Foundation
@testable import MC1Services
import os
import Testing

/// Serialized because each test reassigns `DebugLogBuffer.shared` and the process `collectDebugLogs` key.
/// Other suites write that key, so a missing or stored-false attempt retries until the value holds across `record`.
@Suite("DebugLogBuffer collection gate", .serialized)
struct DebugLogCollectionGateTests {
  private static let key = AppStorageKey.collectDebugLogs.rawValue
  private static let maxReadBackAttempts = 5

  private struct CapturedKey {
    let value: Any?
    init() {
      value = UserDefaults.standard.object(forKey: DebugLogCollectionGateTests.key)
    }

    func restore() {
      if let value {
        UserDefaults.standard.set(value, forKey: DebugLogCollectionGateTests.key)
      } else {
        UserDefaults.standard.removeObject(forKey: DebugLogCollectionGateTests.key)
      }
    }
  }

  /// Assigns `buffer` to `DebugLogBuffer.shared` and reads it back. Retries because another suite can reassign the global in between.
  private func writeAndReadBack(_ buffer: DebugLogBuffer, attempts: Int = maxReadBackAttempts) -> Bool {
    for _ in 0..<attempts {
      DebugLogBuffer.shared = buffer
      if DebugLogBuffer.shared === buffer {
        return true
      }
    }
    return false
  }

  @Test
  func `missing key means off so record drops the entry and the store stays empty`() async throws {
    try await DebugLogGlobalTestLock.withLock {
      let captured = CapturedKey()
      defer { captured.restore() }

      let runtime = try TestRustRuntime()
      defer { runtime.shutdown() }
      let store = RustDataStore(host: runtime.host)
      let buffer = DebugLogBuffer(dataStore: store)
      var stayedEmpty = false
      for _ in 0..<Self.maxReadBackAttempts {
        let category = UUID().uuidString
        UserDefaults.standard.removeObject(forKey: Self.key)
        guard UserDefaults.standard.object(forKey: Self.key) == nil else { continue }
        DebugLogBuffer.shared = nil
        DebugLogBuffer.resetPendingStateForTesting()
        DebugLogBuffer.record(
          DebugLogEntryDTO(level: .info, subsystem: "test", category: category, message: "dropped")
        )
        guard UserDefaults.standard.object(forKey: Self.key) == nil, writeAndReadBack(buffer) else { continue }
        await buffer.flush()
        try? await Task.sleep(for: .milliseconds(50))
        let matches = try await store.fetchDebugLogEntries(since: .distantPast, limit: 200)
          .filter { $0.category == category }
        stayedEmpty = matches.isEmpty
        if stayedEmpty { break }
      }
      DebugLogBuffer.shared = nil
      #expect(stayedEmpty)
    }
  }

  @Test
  func `collection off drops the entry and the store stays empty`() async throws {
    try await DebugLogGlobalTestLock.withLock {
      let captured = CapturedKey()
      defer { captured.restore() }

      let runtime = try TestRustRuntime()
      defer { runtime.shutdown() }
      let store = RustDataStore(host: runtime.host)
      let buffer = DebugLogBuffer(dataStore: store)
      var stayedEmpty = false
      for _ in 0..<Self.maxReadBackAttempts {
        let category = UUID().uuidString
        UserDefaults.standard.set(false, forKey: Self.key)
        guard UserDefaults.standard.object(forKey: Self.key) != nil,
              UserDefaults.standard.bool(forKey: Self.key) == false else { continue }
        DebugLogBuffer.shared = nil
        DebugLogBuffer.resetPendingStateForTesting()
        DebugLogBuffer.record(
          DebugLogEntryDTO(level: .info, subsystem: "test", category: category, message: "dropped")
        )
        guard UserDefaults.standard.bool(forKey: Self.key) == false, writeAndReadBack(buffer) else { continue }
        await buffer.flush()
        try? await Task.sleep(for: .milliseconds(50))
        let matches = try await store.fetchDebugLogEntries(since: .distantPast, limit: 200)
          .filter { $0.category == category }
        stayedEmpty = matches.isEmpty
        if stayedEmpty { break }
      }
      DebugLogBuffer.shared = nil
      #expect(stayedEmpty)
    }
  }

  @Test
  func `disableCollection clears rows, sets key false, and drains buffers`() async throws {
    try await DebugLogGlobalTestLock.withLock {
      let captured = CapturedKey()
      defer { captured.restore() }

      let runtime = try TestRustRuntime()
      defer { runtime.shutdown() }
      let store = RustDataStore(host: runtime.host)
      let category = UUID().uuidString

      UserDefaults.standard.set(true, forKey: Self.key)
      #expect(UserDefaults.standard.bool(forKey: Self.key))
      let seed = DebugLogEntryDTO(level: .info, subsystem: "test", category: category, message: "seed")
      try await store.saveDebugLogEntries([seed])
      #expect(try await store.countDebugLogEntries() == 1)

      let buffer = DebugLogBuffer(dataStore: store)
      DebugLogBuffer.shared = buffer
      await buffer.append(
        DebugLogEntryDTO(level: .info, subsystem: "test", category: category, message: "unflushed")
      )
      DebugLogBuffer.record(
        DebugLogEntryDTO(level: .info, subsystem: "test", category: category, message: "pending")
      )

      try await DebugLogBuffer.disableCollection(persistenceStore: store)

      #expect(UserDefaults.standard.bool(forKey: Self.key) == false)
      #expect(try await store.countDebugLogEntries() == 0)

      UserDefaults.standard.set(true, forKey: Self.key)
      DebugLogBuffer.shared = nil
      DebugLogBuffer.resetPendingStateForTesting()
      let buffer2 = DebugLogBuffer(dataStore: store)
      #expect(writeAndReadBack(buffer2))
      await buffer2.flush()
      try? await Task.sleep(for: .milliseconds(50))
      #expect(try await store.countDebugLogEntries() == 0)
      DebugLogBuffer.shared = nil
    }
  }

  @Test
  func `disableCollection rethrows a store failure with the key already false`() async {
    await DebugLogGlobalTestLock.withLock {
      let captured = CapturedKey()
      defer {
        captured.restore()
        DebugLogBuffer.shared = nil
      }

      struct ClearFailure: Error {}

      UserDefaults.standard.set(true, forKey: Self.key)
      #expect(UserDefaults.standard.bool(forKey: Self.key))

      let store = SpyDebugLogPersister()
      await store.seed(
        DebugLogEntryDTO(level: .info, subsystem: "test", category: "gate", message: "seed")
      )
      #expect(await store.savedEntries.count == 1)
      await store.setClearError(ClearFailure())

      await #expect(throws: ClearFailure.self) {
        try await DebugLogBuffer.disableCollection(persistenceStore: store)
      }
      #expect(UserDefaults.standard.bool(forKey: Self.key) == false)
      #expect(await store.savedEntries.count == 1)
      DebugLogBuffer.enableCollection()
      #expect(UserDefaults.standard.bool(forKey: Self.key))
    }
  }

  @Test
  func `disableCollection waits out a held save and leaves the store empty`() async throws {
    try await assertDisableWaitsOutHeldSave(releaseOutcome: .succeed)
  }

  @Test
  func `disableCollection waits out a failing save and a later flush adds nothing`() async throws {
    try await assertDisableWaitsOutHeldSave(releaseOutcome: .fail)
  }

  @Test
  func `append flush and shutdown leave the store unchanged when collection is off`() async throws {
    try await DebugLogGlobalTestLock.withLock {
      let captured = CapturedKey()
      defer { captured.restore() }
      UserDefaults.standard.set(false, forKey: Self.key)

      let runtime = try TestRustRuntime()
      defer { runtime.shutdown() }
      let store = RustDataStore(host: runtime.host)
      try await store.saveDebugLogEntries([
        DebugLogEntryDTO(level: .info, subsystem: "test", category: "off", message: "seed")
      ])
      let buffer = DebugLogBuffer(dataStore: store)
      await buffer.append(
        DebugLogEntryDTO(level: .info, subsystem: "test", category: "off", message: "dropped")
      )
      await buffer.flush()
      await buffer.shutdown()

      let messages = try await store.fetchDebugLogEntries(since: .distantPast, limit: 200).map(\.message)
      #expect(messages == ["seed"])
    }
  }

  @Test
  func `debug does not persist and info does`() async throws {
    try await DebugLogGlobalTestLock.withLock {
      let captured = CapturedKey()
      UserDefaults.standard.set(true, forKey: Self.key)
      defer {
        captured.restore()
        DebugLogBuffer.shared = nil
      }

      let runtime = try TestRustRuntime()
      defer { runtime.shutdown() }
      let store = RustDataStore(host: runtime.host)
      let buffer = DebugLogBuffer(dataStore: store)

      var messages: [String] = []
      for _ in 0..<Self.maxReadBackAttempts {
        let category = UUID().uuidString
        guard writeAndReadBack(buffer) else { continue }
        DebugLogBuffer.resetPendingStateForTesting()

        let logger = PersistentLogger(subsystem: "test.persist-gate", category: category)
        logger.debug("debug-line")
        logger.info("info-line")
        messages = try await pollForMessages(
          store,
          buffer: buffer,
          category: category,
          requiredMessage: "info-line"
        )
        if messages.contains("info-line") { break }
      }

      #expect(!messages.contains("debug-line"))
      #expect(messages.contains("info-line"))
    }
  }

  private func assertDisableWaitsOutHeldSave(releaseOutcome: SpyDebugLogPersister.ReleaseOutcome) async throws {
    try await DebugLogGlobalTestLock.withLock {
      let captured = CapturedKey()
      defer {
        captured.restore()
        DebugLogBuffer.shared = nil
      }

      for _ in 0..<Self.maxReadBackAttempts {
        UserDefaults.standard.set(true, forKey: Self.key)
        DebugLogBuffer.shared = nil
        DebugLogBuffer.resetPendingStateForTesting()

        let store = SpyDebugLogPersister()
        await store.seed(
          DebugLogEntryDTO(level: .info, subsystem: "test", category: "hold", message: "seed")
        )
        await store.setHoldSaves(true)
        let buffer = DebugLogBuffer(dataStore: store)
        guard writeAndReadBack(buffer) else { continue }

        await buffer.append(
          DebugLogEntryDTO(level: .info, subsystem: "test", category: "hold", message: "inflight")
        )
        let flushTask = Task { await buffer.flush() }
        do {
          try await waitUntil("save should park at the gate") {
            await store.heldSaveCount >= 1
          }
        } catch {
          await store.setHoldSaves(false)
          await store.releaseHeldSaves(.succeed)
          _ = await flushTask.value
          throw error
        }
        guard DebugLogBuffer.shared === buffer else {
          await store.setHoldSaves(false)
          await store.releaseHeldSaves(.succeed)
          _ = await flushTask.value
          continue
        }

        let finished = OSAllocatedUnfairLock(initialState: false)
        let disableTask = Task {
          try await DebugLogBuffer.disableCollection(persistenceStore: store)
          finished.withLock { $0 = true }
        }

        do {
          try await waitUntil("disable should take the key false while the save is held") {
            let keyIsOff = UserDefaults.standard.bool(forKey: Self.key) == false
            let saveIsHeld = await store.heldSaveCount >= 1
            return keyIsOff && saveIsHeld
          }
        } catch {
          await store.setHoldSaves(false)
          await store.releaseHeldSaves(.succeed)
          _ = try? await disableTask.value
          _ = await flushTask.value
          throw error
        }

        await Task.yield()
        await Task.yield()
        guard DebugLogBuffer.shared === buffer else {
          await store.setHoldSaves(false)
          await store.releaseHeldSaves(.succeed)
          _ = try? await disableTask.value
          _ = await flushTask.value
          continue
        }

        let returnedWhileHeld = finished.withLock { $0 }
        let stillHeld = await store.heldSaveCount >= 1
        let clearedWhileHeld = await store.clearCallCount > 0

        await store.setHoldSaves(false)
        await store.releaseHeldSaves(releaseOutcome)
        try await disableTask.value
        _ = await flushTask.value

        #expect(!returnedWhileHeld)
        #expect(stillHeld)
        #expect(!clearedWhileHeld)
        #expect(await store.clearCallCount == 1)
        #expect(UserDefaults.standard.bool(forKey: Self.key) == false)
        #expect(await store.savedEntries.isEmpty)

        await buffer.flush()
        await buffer.shutdown()
        #expect(await store.savedEntries.isEmpty)
        return
      }

      Issue.record("shared buffer was replaced before disable could wait out the save")
    }
  }

  private func pollForMessages(
    _ store: RustDataStore,
    buffer: DebugLogBuffer,
    category: String,
    requiredMessage: String,
    attempts: Int = 30,
    delay: Duration = .milliseconds(30)
  ) async throws -> [String] {
    for _ in 0..<attempts {
      await buffer.flush()
      let messages = try await store.fetchDebugLogEntries(since: .distantPast, limit: 200)
        .filter { $0.category == category }
        .map(\.message)
      if messages.contains(requiredMessage) {
        return messages
      }
      try? await Task.sleep(for: delay)
    }
    return try await store.fetchDebugLogEntries(since: .distantPast, limit: 200)
      .filter { $0.category == category }
      .map(\.message)
  }
}
