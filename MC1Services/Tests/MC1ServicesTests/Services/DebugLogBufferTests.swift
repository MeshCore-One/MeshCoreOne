import Foundation
@testable import MC1Services
@testable import MC1TestSupport
import os
import Testing

enum DebugLogGlobalTestLock {
  private actor Gate {
    private var isLocked = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func acquire() async {
      if !isLocked {
        isLocked = true
        return
      }
      await withCheckedContinuation { continuation in
        waiters.append(continuation)
      }
    }

    func release() {
      if !waiters.isEmpty {
        waiters.removeFirst().resume()
      } else {
        isLocked = false
      }
    }
  }

  private static let gate = Gate()

  static func withLock<T>(
    isolation: isolated (any Actor)? = #isolation,
    _ body: () async throws -> T
  ) async rethrows -> T {
    await gate.acquire()
    do {
      let result = try await body()
      await gate.release()
      return result
    } catch {
      await gate.release()
      throw error
    }
  }

  static func clearSharedPending() async {
    let sink = DebugLogBuffer(dataStore: nil)
    DebugLogBuffer.shared = sink
    DebugLogBuffer.shared = nil
    await sink.discardPendingEntries()
  }
}

/// Serialized because each test reassigns `DebugLogBuffer.shared`, which `ServiceContainer.init` also reassigns.
/// A read right after a write can see another suite's buffer, so assertions retry.
@Suite("DebugLogBuffer Tests", .serialized)
struct DebugLogBufferTests {
  private static let maxReadBackAttempts = 5
  private static let collectionKey = AppStorageKey.collectDebugLogs.rawValue

  private func enableCollectionForTesting() -> Any? {
    let captured = UserDefaults.standard.object(forKey: Self.collectionKey)
    UserDefaults.standard.set(true, forKey: Self.collectionKey)
    return captured
  }

  private func restoreCollection(_ captured: Any?) {
    if let captured {
      UserDefaults.standard.set(captured, forKey: Self.collectionKey)
    } else {
      UserDefaults.standard.removeObject(forKey: Self.collectionKey)
    }
  }

  private func makeBuffer() throws -> (TestRustRuntime, RustDataStore, DebugLogBuffer) {
    let runtime = try TestRustRuntime()
    let store = RustDataStore(host: runtime.host)
    return (runtime, store, DebugLogBuffer(dataStore: store))
  }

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
  func `shared get and set round-trip through the lock`() async throws {
    try await DebugLogGlobalTestLock.withLock {
      let (runtime, _, buffer) = try makeBuffer()
      defer { runtime.shutdown() }
      #expect(writeAndReadBack(buffer))
      DebugLogBuffer.shared = nil
    }
  }

  @Test
  func `concurrent reads and writes of shared are race-free`() async throws {
    try await DebugLogGlobalTestLock.withLock {
      let (runtimeA, _, bufferA) = try makeBuffer()
      defer { runtimeA.shutdown() }
      let (runtimeB, _, bufferB) = try makeBuffer()
      defer { runtimeB.shutdown() }
      DebugLogBuffer.shared = bufferA

      await withTaskGroup(of: Void.self) { group in
        for index in 0..<200 {
          group.addTask {
            if index.isMultiple(of: 2) {
              DebugLogBuffer.shared = index.isMultiple(of: 4) ? bufferA : bufferB
            } else {
              _ = DebugLogBuffer.shared
            }
          }
        }
      }

      #expect(writeAndReadBack(bufferA))

      DebugLogBuffer.shared = nil
    }
  }

  private func pollForDebugLogEntries(
    _ store: RustDataStore,
    buffer: DebugLogBuffer,
    category: String,
    minimumCount: Int,
    attempts: Int = 30,
    delay: Duration = .milliseconds(30)
  ) async throws -> [DebugLogEntryDTO] {
    for _ in 0..<attempts {
      await buffer.flush()
      let matches = try await store.fetchDebugLogEntries(since: .distantPast, limit: 2000)
        .filter { $0.category == category }
      if matches.count >= minimumCount {
        return Array(matches.reversed())
      }
      try? await Task.sleep(for: delay)
    }
    let finalMatches = try await store.fetchDebugLogEntries(since: .distantPast, limit: 2000)
      .filter { $0.category == category }
    return Array(finalMatches.reversed())
  }

  @Test
  func `entries logged before shared is assigned are drained in order once a buffer is set`() async throws {
    try await DebugLogGlobalTestLock.withLock {
      let captured = enableCollectionForTesting()
      defer { restoreCollection(captured) }
      let (runtime, store, buffer) = try makeBuffer()
      defer { runtime.shutdown() }

      var entries: [DebugLogEntryDTO] = []
      for _ in 0..<Self.maxReadBackAttempts {
        let category = UUID().uuidString
        let logger = PersistentLogger(subsystem: "test.pending", category: category)
        await DebugLogGlobalTestLock.clearSharedPending()
        logger.info("first")
        logger.info("second")

        guard writeAndReadBack(buffer) else { continue }
        entries = try await pollForDebugLogEntries(store, buffer: buffer, category: category, minimumCount: 2)
        if entries.count >= 2 { break }
      }
      #expect(entries.map(\.message) == ["first", "second"])

      DebugLogBuffer.shared = nil
    }
  }

  @Test
  func `pending queue drops oldest entries once the bound is exceeded`() async throws {
    try await DebugLogGlobalTestLock.withLock {
      let captured = enableCollectionForTesting()
      defer { restoreCollection(captured) }
      let (runtime, store, buffer) = try makeBuffer()
      defer { runtime.shutdown() }
      let overflow = 3
      let total = DebugLogBuffer.maxPendingEntries + overflow

      var entries: [DebugLogEntryDTO] = []
      for _ in 0..<Self.maxReadBackAttempts {
        let category = UUID().uuidString
        await DebugLogGlobalTestLock.clearSharedPending()
        for index in 0..<total {
          DebugLogBuffer.record(
            DebugLogEntryDTO(level: .info, subsystem: "test", category: category, message: "\(index)")
          )
        }

        guard writeAndReadBack(buffer) else { continue }
        entries = try await pollForDebugLogEntries(
          store, buffer: buffer, category: category, minimumCount: DebugLogBuffer.maxPendingEntries
        )
        if entries.count >= DebugLogBuffer.maxPendingEntries { break }
      }
      #expect(entries.count == DebugLogBuffer.maxPendingEntries)
      #expect(entries.first?.message == "\(overflow)")
      #expect(entries.last?.message == "\(total - 1)")

      DebugLogBuffer.shared = nil
    }
  }

  private func accumulateDroppedBatch(
    store: SpyDebugLogPersister,
    buffer: DebugLogBuffer
  ) async throws {
    await store.setHoldSaves(true)
    for index in 0..<DebugLogBuffer.maxBufferSize {
      await buffer.append(DebugLogEntryDTO(level: .info, subsystem: "test", category: "a", message: "a\(index)"))
    }
    for index in 0..<DebugLogBuffer.maxBufferSize {
      await buffer.append(DebugLogEntryDTO(level: .info, subsystem: "test", category: "b", message: "b\(index)"))
    }

    try await waitUntil("both size-triggered flushes should park at the save gate") {
      await store.heldSaveCount >= 2
    }
    #expect(await store.heldSaveCount == 2)

    await store.setHoldSaves(false)
    await store.releaseHeldSaves(.fail)
    try await waitUntil("both failing flushes should settle and record dropped entries") {
      await buffer.droppedEntryCount > 0
    }
  }

  @Test
  func `dropped entries during save failures are reported once the store recovers`() async throws {
    try await DebugLogGlobalTestLock.withLock {
      let captured = enableCollectionForTesting()
      defer { restoreCollection(captured) }
      let store = SpyDebugLogPersister()
      let buffer = DebugLogBuffer(dataStore: store)

      try await accumulateDroppedBatch(store: store, buffer: buffer)

      try await waitUntil("recovery flush should write a dropped-count summary") {
        await buffer.flush()
        return await store.savedEntries.contains(where: { $0.level == .warning })
      }
      let saved = await store.savedEntries
      let realEntries = saved.filter { $0.level != .warning }
      #expect(realEntries.count == DebugLogBuffer.maxBufferSize)

      let summary = saved.first { $0.category == "DebugLogBuffer" && $0.level == .warning }
      #expect(summary != nil)
      #expect(summary?.message.contains("\(DebugLogBuffer.maxBufferSize)") == true)
    }
  }

  @Test
  func `a failed summary save carries the dropped count forward to the next successful save`() async throws {
    try await DebugLogGlobalTestLock.withLock {
      let captured = enableCollectionForTesting()
      defer { restoreCollection(captured) }
      let store = SpyDebugLogPersister()
      let buffer = DebugLogBuffer(dataStore: store)

      try await accumulateDroppedBatch(store: store, buffer: buffer)
      await store.setFailNextSingleEntrySave(true)

      try await waitUntil("first recovery flush should persist the surviving batch") {
        await buffer.flush()
        let entries = await store.savedEntries
        return entries.count(where: { $0.level != .warning }) >= DebugLogBuffer.maxBufferSize
      }
      #expect(await store.savedEntries.filter { $0.level == .warning }.isEmpty)

      await buffer.append(DebugLogEntryDTO(level: .info, subsystem: "test", category: "c", message: "post-recovery"))
      try await waitUntil("next successful save should report the carried-forward drop count") {
        await buffer.flush()
        return await store.savedEntries.contains(where: { $0.level == .warning })
      }
      let summary = await store.savedEntries.first { $0.category == "DebugLogBuffer" && $0.level == .warning }
      #expect(summary != nil)
      #expect(summary?.message.contains("\(DebugLogBuffer.maxBufferSize)") == true)
    }
  }

  private func expectWindowBackedPrune(_ store: SpyDebugLogPersister, at now: Date) async {
    #expect(await store.lastPruneKeepCount == DebugLogRetention.maxEntries)
    let cutoff = await store.lastPruneCutoff
    #expect(cutoff == now.addingTimeInterval(-DebugLogRetention.window))
  }

  @Test
  func `hourly prune is skipped when last prune is within pruneInterval`() async {
    await DebugLogGlobalTestLock.withLock {
      let captured = enableCollectionForTesting()
      defer { restoreCollection(captured) }
      let store = SpyDebugLogPersister()
      let fixedNow = Date(timeIntervalSince1970: 1_750_000_000)
      let buffer = DebugLogBuffer(dataStore: store, now: { fixedNow })
      await buffer.append(
        DebugLogEntryDTO(level: .info, subsystem: "test", category: "prune", message: "recent")
      )
      await buffer.flush()
      #expect(await store.pruneCallCount == 0)
      #expect(await store.lastPruneCutoff == nil)
      #expect(await store.lastPruneKeepCount == nil)
    }
  }

  @Test
  func `hourly prune runs when last prune is older than pruneInterval`() async {
    await DebugLogGlobalTestLock.withLock {
      let captured = enableCollectionForTesting()
      defer { restoreCollection(captured) }
      let store = SpyDebugLogPersister()
      let start = Date(timeIntervalSince1970: 1_750_000_000)
      let clock = OSAllocatedUnfairLock(initialState: start)
      let buffer = DebugLogBuffer(dataStore: store, now: { clock.withLock { $0 } })
      let advanced = start.addingTimeInterval(DebugLogRetention.pruneInterval)
      clock.withLock { $0 = advanced }
      await buffer.append(
        DebugLogEntryDTO(level: .info, subsystem: "test", category: "prune", message: "stale")
      )
      await buffer.flush()
      #expect(await store.pruneCallCount == 1)
      await expectWindowBackedPrune(store, at: advanced)
    }
  }

  @Test
  func `hourly prune retries on the next flush after a failed prune`() async {
    await DebugLogGlobalTestLock.withLock {
      let captured = enableCollectionForTesting()
      defer { restoreCollection(captured) }
      let store = SpyDebugLogPersister()
      await store.setPruneShouldFail(true)
      let start = Date(timeIntervalSince1970: 1_750_000_000)
      let clock = OSAllocatedUnfairLock(initialState: start)
      let buffer = DebugLogBuffer(dataStore: store, now: { clock.withLock { $0 } })
      let advanced = start.addingTimeInterval(DebugLogRetention.pruneInterval)
      clock.withLock { $0 = advanced }
      await buffer.append(
        DebugLogEntryDTO(level: .info, subsystem: "test", category: "prune", message: "first")
      )
      await buffer.flush()
      #expect(await store.pruneCallCount == 1)
      await expectWindowBackedPrune(store, at: advanced)

      await buffer.append(
        DebugLogEntryDTO(level: .info, subsystem: "test", category: "prune", message: "second")
      )
      await buffer.flush()
      #expect(await store.pruneCallCount == 2)
      await expectWindowBackedPrune(store, at: advanced)
    }
  }
}

actor SpyDebugLogPersister: DebugLogPersisting {
  enum ReleaseOutcome: Sendable {
    case succeed
    case fail
  }

  enum SpyError: Error {
    case saveFailed
    case pruneFailed
  }

  private(set) var savedEntries: [DebugLogEntryDTO] = []
  private(set) var pruneCallCount = 0
  private(set) var lastPruneCutoff: Date?
  private(set) var lastPruneKeepCount: Int?
  private(set) var clearCallCount = 0
  private var holdSaves = false
  private var failNextSingleEntrySave = false
  private var pruneShouldFail = false
  private var clearError: (any Error)?
  private var heldSaveWaiters: [CheckedContinuation<ReleaseOutcome, Never>] = []

  var heldSaveCount: Int {
    heldSaveWaiters.count
  }

  func seed(_ entry: DebugLogEntryDTO) {
    savedEntries.append(entry)
  }

  func setHoldSaves(_ value: Bool) {
    holdSaves = value
  }

  func setFailNextSingleEntrySave(_ value: Bool) {
    failNextSingleEntrySave = value
  }

  func setPruneShouldFail(_ value: Bool) {
    pruneShouldFail = value
  }

  func setClearError(_ error: (any Error)?) {
    clearError = error
  }

  func releaseHeldSaves(_ outcome: ReleaseOutcome) {
    let waiters = heldSaveWaiters
    heldSaveWaiters.removeAll()
    for waiter in waiters {
      waiter.resume(returning: outcome)
    }
  }

  func saveDebugLogEntries(_ dtos: [DebugLogEntryDTO]) async throws {
    if holdSaves {
      let outcome = await withCheckedContinuation { continuation in
        heldSaveWaiters.append(continuation)
      }
      if outcome == .fail {
        throw SpyError.saveFailed
      }
      savedEntries.append(contentsOf: dtos)
      return
    }
    if failNextSingleEntrySave, dtos.count == 1 {
      failNextSingleEntrySave = false
      throw SpyError.saveFailed
    }
    savedEntries.append(contentsOf: dtos)
  }

  func pruneDebugLogEntries(olderThan cutoff: Date, keepCount: Int) async throws {
    pruneCallCount += 1
    lastPruneCutoff = cutoff
    lastPruneKeepCount = keepCount
    if pruneShouldFail {
      throw SpyError.pruneFailed
    }
  }

  func clearDebugLogEntries() async throws {
    clearCallCount += 1
    if let clearError {
      throw clearError
    }
    savedEntries.removeAll()
  }
}

@Suite("RustDataStore debug log retention")
struct DebugLogRetentionPruneTests {
  private func createTestStore() throws -> (TestRustRuntime, RustDataStore) {
    let runtime = try TestRustRuntime()
    return (runtime, RustDataStore(host: runtime.host))
  }

  private func entry(age: TimeInterval) -> DebugLogEntryDTO {
    DebugLogEntryDTO(
      timestamp: Date().addingTimeInterval(-age),
      level: .info,
      subsystem: "test",
      category: "retention",
      message: "entry aged \(age)s"
    )
  }

  @Test
  func `prune keeps a recent entry and drops one older than the window`() async throws {
    let (runtime, store) = try createTestStore()
    defer { runtime.shutdown() }
    let recent = entry(age: 60)
    let stale = entry(age: DebugLogRetention.window + 3600)
    try await store.saveDebugLogEntries([recent, stale])

    try await store.pruneDebugLogEntries(
      olderThan: Date().addingTimeInterval(-DebugLogRetention.window),
      keepCount: DebugLogRetention.maxEntries
    )

    let remaining = try await store.fetchDebugLogEntries(since: .distantPast, limit: 10)
    #expect(remaining.map(\.id) == [recent.id])
  }

  @Test
  func `prune enforces the ceiling when the window alone exceeds it`() async throws {
    let (runtime, store) = try createTestStore()
    defer { runtime.shutdown() }
    let entries = (0..<10).map { entry(age: TimeInterval($0) * 60) }
    try await store.saveDebugLogEntries(entries)

    try await store.pruneDebugLogEntries(
      olderThan: Date().addingTimeInterval(-DebugLogRetention.window),
      keepCount: 4
    )

    let remaining = try await store.fetchDebugLogEntries(since: .distantPast, limit: 20)
    #expect(remaining.count == 4)
    #expect(Set(remaining.map(\.id)) == Set(entries.prefix(4).map(\.id)))
  }
}
