import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

// MARK: - Test Helpers

private func createTestSavedPath(runs: [TracePathRunDTO]) -> SavedTracePathDTO {
  SavedTracePathDTO(
    id: UUID(),
    radioID: UUID(),
    name: "Test Path",
    pathBytes: Data([0x01, 0x02, 0x01]),
    createdDate: Date(),
    runs: runs
  )
}

private func createTestRun(date: Date, roundTripMs: Int = 100, success: Bool = true) -> TracePathRunDTO {
  TracePathRunDTO(
    id: UUID(),
    date: date,
    success: success,
    roundTripMs: success ? roundTripMs : 0,
    hopsSNR: success ? [5.0, 3.0, -2.0] : []
  )
}

private func createTestContact() -> ContactDTO {
  ContactDTO(
    id: UUID(),
    radioID: UUID(),
    publicKey: Data([0xAB] + Array(repeating: UInt8(0x00), count: 31)),
    name: "Test Repeater",
    nodeType: .repeater,
    flags: 0,
    outPathLength: 0,
    outPath: Data(),
    lastAdvertTimestamp: 0,
    latitude: 0,
    longitude: 0,
    lastModified: 0,
    lastHeardTimestamp: 0,
    nickname: nil,
    isBlocked: false,
    isMuted: false,
    isFavorite: false,
    lastMessageDate: nil,
    unreadCount: 0
  )
}

// MARK: - Path Edit Clears Saved Path Tests

@Suite("Path Edit Clears Saved Path")
@MainActor
struct PathEditClearsSavedPathTests {
  @Test
  func `add, remove, and move clear activeSavedPath and errorMessage`() {
    let viewModel = TracePathViewModel()
    viewModel.activeSavedPath = createTestSavedPath(runs: [])
    viewModel.setError("Test error")
    viewModel.addNode(createTestContact())
    #expect(viewModel.activeSavedPath == nil)
    #expect(viewModel.errorMessage == nil)

    viewModel.addNode(createTestContact())
    viewModel.activeSavedPath = createTestSavedPath(runs: [])
    viewModel.setError("Test error")
    viewModel.moveRepeater(from: IndexSet(integer: 0), to: 2)
    #expect(viewModel.activeSavedPath == nil)
    #expect(viewModel.errorMessage == nil)

    viewModel.activeSavedPath = createTestSavedPath(runs: [])
    viewModel.setError("Test error")
    viewModel.removeRepeater(at: 0)
    #expect(viewModel.activeSavedPath == nil)
    #expect(viewModel.errorMessage == nil)
  }
}

// MARK: - Previous Run Comparison Tests

@Suite("Previous Run Comparison")
@MainActor
struct PreviousRunComparisonTests {
  struct RunSpec: Sendable {
    let success: Bool
    let rttMs: Int
  }

  @Test(arguments: [
    ([] as [RunSpec], nil as Int?),
    ([RunSpec(success: true, rttMs: 100)], nil),
    ([RunSpec(success: true, rttMs: 150), RunSpec(success: true, rttMs: 100)], 150),
    ([RunSpec(success: true, rttMs: 200), RunSpec(success: true, rttMs: 150), RunSpec(success: true, rttMs: 100)], 150),
    ([RunSpec(success: true, rttMs: 200), RunSpec(success: false, rttMs: 0), RunSpec(success: true, rttMs: 100)], 200),
    ([RunSpec(success: false, rttMs: 0), RunSpec(success: false, rttMs: 0), RunSpec(success: true, rttMs: 100)], nil)
  ])
  func `previousRun returns the second-most-recent successful run`(
    specs: [RunSpec],
    expectedRTT: Int?
  ) {
    let viewModel = TracePathViewModel()
    let base = Date()
    let runs = specs.enumerated().map { index, spec in
      createTestRun(
        date: base.addingTimeInterval(TimeInterval(index * 60)),
        roundTripMs: spec.rttMs,
        success: spec.success
      )
    }
    viewModel.activeSavedPath = createTestSavedPath(runs: runs)
    #expect(viewModel.previousRun?.roundTripMs == expectedRTT)
  }
}

// MARK: - Trace Response Hop Parsing Tests

@Suite("Trace Response Hop Parsing")
@MainActor
struct TraceResponseHopParsingTests {
  @Test
  func `buildTraceResult creates correct hops with receiver SNR attribution`() {
    let viewModel = TracePathViewModel()

    let traceInfo = TraceInfo(
      tag: 12345,
      authCode: 0,
      flags: 0,
      pathLength: 1,
      path: [
        .intermediate(hopHash: Data([0xAB]), snr: 5.0),
        .localReceiverSnr(snr: 3.0)
      ]
    )

    let result = viewModel.buildTraceResult(
      from: traceInfo,
      durationMs: 120,
      tracedPathBytes: [0xAB],
      hashSize: 1
    )

    #expect(result.success == true)
    #expect(result.hops.count == 3)
    #expect(result.hops[0].isStartNode == true)
    #expect(result.hops[0].hashBytes == nil)
    #expect(result.hops[0].snr == 0)
    #expect(result.hops[1].isStartNode == false)
    #expect(result.hops[1].isEndNode == false)
    #expect(result.hops[1].hashBytes == Data([0xAB]))
    #expect(result.hops[1].snr == 5.0)
    #expect(result.hops[2].isEndNode == true)
    #expect(result.hops[2].hashBytes == nil)
    #expect(result.hops[2].snr == 3.0)
  }

  @Test
  func `buildTraceResult creates correct hops for multi-hop trace with receiver SNR attribution`() {
    let viewModel = TracePathViewModel()

    let traceInfo = TraceInfo(
      tag: 12345,
      authCode: 0,
      flags: 0,
      pathLength: 3,
      path: [
        .intermediate(hopHash: Data([0xAA]), snr: 6.0),
        .intermediate(hopHash: Data([0xBB]), snr: 4.0),
        .intermediate(hopHash: Data([0xCC]), snr: 2.0),
        .localReceiverSnr(snr: -1.0)
      ]
    )

    let result = viewModel.buildTraceResult(
      from: traceInfo,
      durationMs: 240,
      tracedPathBytes: [0xAA, 0xBB, 0xCC],
      hashSize: 1
    )

    #expect(result.hops.count == 5)
    #expect(result.hops[0].snr == 0)
    #expect(result.hops[1].snr == 6.0)
    #expect(result.hops[2].snr == 4.0)
    #expect(result.hops[3].snr == 2.0)
    #expect(result.hops[4].snr == -1.0)
    #expect(result.hops[1].hashBytes == Data([0xAA]))
    #expect(result.hops[2].hashBytes == Data([0xBB]))
    #expect(result.hops[3].hashBytes == Data([0xCC]))
  }
}

// MARK: - Result ID Tests

@Suite("Result ID Behavior")
@MainActor
struct ResultIDBehaviorTests {
  private func makeConfiguredViewModel(response: TraceInfo) -> TracePathViewModel {
    let viewModel = TracePathViewModel()
    viewModel.configure(dependencies: .init(
      dataStore: { nil },
      services: { nil },
      connectedDevice: { nil },
      bestAvailableLocation: { nil },
      executeTrace: { _, _ in .traceData(trace: response, roundTripMs: 100) }
    ))
    viewModel.addNode(ContactDTO.testFixture(
      radioID: UUID(),
      publicKey: Data([0xAB] + Array(repeating: 0, count: 31)),
      name: "Tower",
      nodeType: .repeater
    ))
    return viewModel
  }

  @Test
  func `resultID is set on successful trace`() async {
    let traceInfo = TraceInfo(
      tag: 12345,
      authCode: 0,
      flags: 0,
      pathLength: 1,
      path: [
        .intermediate(hopHash: Data([0xAB]), snr: 5.0),
        .localReceiverSnr(snr: 3.0)
      ]
    )
    let viewModel = makeConfiguredViewModel(response: traceInfo)
    #expect(viewModel.resultID == nil)

    await viewModel.runTrace()

    #expect(viewModel.resultID != nil)
  }

  @Test
  func `resultID changes on each successful trace`() async {
    let traceInfo = TraceInfo(
      tag: 12345,
      authCode: 0,
      flags: 0,
      pathLength: 1,
      path: [
        .intermediate(hopHash: Data([0xAB]), snr: 5.0),
        .localReceiverSnr(snr: 3.0)
      ]
    )
    let viewModel = makeConfiguredViewModel(response: traceInfo)

    await viewModel.runTrace()
    let firstID = viewModel.resultID

    await viewModel.runTrace()

    #expect(viewModel.resultID != firstID)
  }
}

// MARK: - Error Handling Tests

@Suite("Error Handling")
@MainActor
struct ErrorHandlingTests {
  @Test
  func `error auto-clears after delay`() async throws {
    let clock = TestClock()
    let viewModel = TracePathViewModel(clock: clock)
    defer { viewModel.reset() }
    viewModel.setWorkspaceVisible(true)
    viewModel.errorAutoClearDelay = .seconds(1)

    viewModel.setError("Test error")
    try await waitUntil("error auto-clear should park") { clock.sleeperCount == 1 }

    clock.advance(by: .milliseconds(999))
    try #require(clock.sleeperCount == 1)
    #expect(viewModel.errorMessage == "Test error")
    clock.advance(by: .milliseconds(1))
    try await waitUntil("error message should auto-clear") { viewModel.errorMessage == nil }
    #expect(clock.sleeperCount == 0)
  }

  @Test
  func `clearError cancels pending auto-clear`() async throws {
    let clock = TestClock()
    let viewModel = TracePathViewModel(clock: clock)
    defer { viewModel.reset() }
    viewModel.setWorkspaceVisible(true)
    viewModel.errorAutoClearDelay = .seconds(1)

    viewModel.setError("Test error")
    try await waitUntil("error auto-clear should park before clearing") { clock.sleeperCount == 1 }

    viewModel.clearError()
    try await waitUntil("cancelled auto-clear sleeper should unwind") { clock.sleeperCount == 0 }

    clock.advance(by: .seconds(1))
    #expect(viewModel.errorMessage == nil)
  }

  @Test
  func `new setError cancels previous auto-clear timer`() async throws {
    let clock = TestClock()
    let viewModel = TracePathViewModel(clock: clock)
    defer { viewModel.reset() }
    viewModel.setWorkspaceVisible(true)
    viewModel.errorAutoClearDelay = .seconds(1)

    viewModel.setError("First error")
    try await waitUntil("first error auto-clear should park") { clock.sleeperCount == 1 }

    clock.advance(by: .milliseconds(100))
    viewModel.setError("Second error")
    try await waitUntil("replacement error auto-clear should park") { clock.sleeperCount == 1 }

    clock.advance(by: .milliseconds(900))
    try #require(clock.sleeperCount == 1)
    #expect(viewModel.errorMessage == "Second error")
    clock.advance(by: .milliseconds(99))
    try #require(clock.sleeperCount == 1)
    #expect(viewModel.errorMessage == "Second error")

    clock.advance(by: .milliseconds(1))
    try await waitUntil("second error should auto-clear") { viewModel.errorMessage == nil }
    #expect(clock.sleeperCount == 0)
  }
}

// MARK: - Multi-byte Hash Tests

@Suite("Multi-byte Hash Handling")
@MainActor
struct MultiByteHashTests {
  @Test
  func `multi-byte hash produces hop with full hashBytes and nil resolvedName`() {
    let viewModel = TracePathViewModel()

    let traceInfo = TraceInfo(
      tag: 12345,
      authCode: 0,
      flags: 0,
      pathLength: 1,
      path: [
        .intermediate(hopHash: Data([0xAB, 0xCD]), snr: 5.0),
        .localReceiverSnr(snr: 3.0)
      ]
    )

    let result = viewModel.buildTraceResult(
      from: traceInfo,
      durationMs: 100,
      tracedPathBytes: [0xAB, 0xCD],
      hashSize: 2
    )

    #expect(result.hops[1].hashBytes == Data([0xAB, 0xCD]))
    #expect(result.hops[1].resolvedName == nil)
    #expect(result.hops[1].hashDisplayString == "ABCD")
  }

  @Test
  func `single-byte hash still resolves to contact name`() {
    let viewModel = TracePathViewModel()

    let traceInfo = TraceInfo(
      tag: 12345,
      authCode: 0,
      flags: 0,
      pathLength: 1,
      path: [
        .intermediate(hopHash: Data([0xAB]), snr: 5.0),
        .localReceiverSnr(snr: 3.0)
      ]
    )

    let result = viewModel.buildTraceResult(
      from: traceInfo,
      durationMs: 100,
      tracedPathBytes: [0xAB],
      hashSize: 1
    )

    #expect(result.hops[1].hashBytes == Data([0xAB]))
    #expect(result.hops[1].hashDisplayString == "AB")
  }
}

// MARK: - Saved Path Hash Size Tests

@Suite("Saved Path Hash Size")
@MainActor
struct SavedPathHashSizeTests {
  @Test
  func `loadSavedPath uses stored hashSize, not device hashSize`() {
    // Path saved with 2-byte hashes: 4 bytes = 2 hops
    let savedPath = SavedTracePathDTO(
      id: UUID(),
      radioID: UUID(),
      name: "2-byte hash path",
      pathBytes: Data([0xAA, 0xBB, 0xCC, 0xDD]),
      hashWidth: .twoByte,
      isAutoReturn: false,
      createdDate: Date(),
      runs: []
    )

    let vm = TracePathViewModel()
    // Device hashSize defaults to 1 (no connected device),
    // but the saved path has hashSize=2
    vm.loadSavedPath(savedPath)

    #expect(vm.outboundPath.map(\.hashBytes) == [
      Data([0xAA, 0xBB]), Data([0xCC, 0xDD])
    ])
    #expect(!vm.autoReturnPath)
  }

  @Test
  func `fullPathString chunks by saved hash size, not device hash size`() {
    // Path saved with 2-byte hashes: 6 bytes = 3 total hops, outbound = 2 hops
    let savedPath = SavedTracePathDTO(
      id: UUID(),
      radioID: UUID(),
      name: "2-byte path",
      pathBytes: Data([0xAA, 0xBB, 0xCC, 0xDD, 0xAA, 0xBB]),
      hashWidth: .twoByte,
      isAutoReturn: false,
      createdDate: Date(),
      runs: []
    )

    let vm = TracePathViewModel()
    // No connected device → device hashSize defaults to 1
    vm.loadSavedPath(savedPath)

    // Should chunk as 2-byte groups from the outbound hops, not 1-byte
    let parts = vm.fullPathString.split(separator: ",")
    for part in parts {
      #expect(part.count == 4, "Each chunk should be 4 hex chars (2 bytes), got \(part)")
    }
  }

  @Test
  func `loadSavedPath with hashSize 1 produces correct hops`() {
    let savedPath = SavedTracePathDTO(
      id: UUID(),
      radioID: UUID(),
      name: "1-byte hash path",
      pathBytes: Data([0xAA, 0xBB, 0xCC]),
      hashWidth: .oneByte,
      isAutoReturn: false,
      createdDate: Date(),
      runs: []
    )

    let vm = TracePathViewModel()
    vm.loadSavedPath(savedPath)

    #expect(vm.outboundPath.map(\.hashBytes) == [
      Data([0xAA]), Data([0xBB]), Data([0xCC])
    ])
    #expect(!vm.autoReturnPath)
  }
}

// MARK: - Saved Path Load (auto-return)

@Suite("Saved Path Load")
@MainActor
struct SavedPathLoadTests {
  private func savedPath(bytes: [UInt8], hashSize: Int = 1, isAutoReturn: Bool = false) -> SavedTracePathDTO {
    SavedTracePathDTO(
      id: UUID(),
      radioID: UUID(),
      name: "Saved path",
      pathBytes: Data(bytes),
      hashWidth: TraceHashWidth(rawValue: UInt8(clamping: hashSize)) ?? .oneByte,
      isAutoReturn: isAutoReturn,
      createdDate: Date(),
      runs: []
    )
  }

  @Test
  func `loadSavedPath restores an asymmetric loop and turns auto-return off`() {
    let vm = TracePathViewModel()
    vm.autoReturnPath = true
    vm.loadSavedPath(savedPath(bytes: [0x0A, 0x0B, 0x0C, 0x0A]))

    #expect(vm.outboundPath.map(\.hashBytes) == [
      Data([0x0A]), Data([0x0B]), Data([0x0C]), Data([0x0A])
    ])
    #expect(!vm.autoReturnPath)
    #expect(Array(vm.fullPathData) == [0x0A, 0x0B, 0x0C, 0x0A])
  }

  @Test
  func `loadSavedPath restores a symmetric path and turns auto-return on`() {
    let vm = TracePathViewModel()
    vm.autoReturnPath = false
    vm.loadSavedPath(savedPath(bytes: [0x0A, 0x0B, 0x0A], isAutoReturn: true))

    #expect(vm.outboundPath.map(\.hashBytes) == [Data([0x0A]), Data([0x0B])])
    #expect(vm.autoReturnPath)
    #expect(Array(vm.fullPathData) == [0x0A, 0x0B, 0x0A])
  }

  @Test
  func `loadSavedPath keeps palindrome as non-auto-return when flag is false`() {
    let vm = TracePathViewModel()
    vm.autoReturnPath = true
    vm.loadSavedPath(savedPath(bytes: [0x0A, 0x0B, 0x0A], isAutoReturn: false))

    #expect(vm.outboundPath.map(\.hashBytes) == [Data([0x0A]), Data([0x0B]), Data([0x0A])])
    #expect(!vm.autoReturnPath)
    #expect(Array(vm.fullPathData) == [0x0A, 0x0B, 0x0A])
  }

  @Test
  func `three-byte routing pathHashMode falls back to one-byte trace hash width`() {
    let device = DeviceDTO.testFixture(
      radioID: UUID(),
      publicKey: Data(repeating: 0x01, count: 32),
      nodeName: "Local",
      firmwareVersion: 10,
      pathHashMode: 2
    )
    let vm = TracePathViewModel()
    vm.configure(dependencies: .init(
      dataStore: { nil },
      services: { nil },
      connectedDevice: { device },
      bestAvailableLocation: { nil }
    ))

    #expect(vm.effectiveTraceHashWidth == .oneByte)
    #expect(vm.hashSize == 1)
  }

  @Test
  func `buildTraceResult preserves keyless intermediate hop distinct from local receiver SNR`() {
    let vm = TracePathViewModel()
    let traceInfo = TraceInfo(
      tag: 7,
      authCode: 0,
      flags: 0,
      pathLength: 1,
      path: [
        .intermediate(hopHash: nil, snr: 4.5),
        .localReceiverSnr(snr: -2.0)
      ]
    )

    let result = vm.buildTraceResult(from: traceInfo, durationMs: 90, tracedPathBytes: [0xAA], hashSize: 1)

    #expect(result.hops.count == 3)
    #expect(result.hops[0].isStartNode)
    #expect(!result.hops[1].isStartNode && !result.hops[1].isEndNode)
    #expect(result.hops[1].hashBytes == nil)
    #expect(result.hops[1].snr == 4.5)
    #expect(result.hops[2].isEndNode)
    #expect(result.hops[2].snr == -2.0)
  }
}

// MARK: - Path Capture Tests

@Suite("Path Capture in Result")
@MainActor
struct PathCaptureTests {
  @Test
  func `result contains original path even if outboundPath modified`() async {
    let viewModel = TracePathViewModel()
    let traceInfo = TraceInfo(
      tag: 12345,
      authCode: 0,
      flags: 0,
      pathLength: 1,
      path: [
        .intermediate(hopHash: Data([0xAA]), snr: 5.0),
        .localReceiverSnr(snr: 3.0)
      ]
    )
    viewModel.configure(dependencies: .init(
      dataStore: { nil },
      services: { nil },
      connectedDevice: { nil },
      bestAvailableLocation: { nil },
      executeTrace: { _, _ in .traceData(trace: traceInfo, roundTripMs: 100) }
    ))
    viewModel.addNode(ContactDTO.testFixture(
      radioID: UUID(),
      publicKey: Data([0xAA] + Array(repeating: 0, count: 31)),
      name: "A",
      nodeType: .repeater
    ))
    viewModel.addNode(ContactDTO.testFixture(
      radioID: UUID(),
      publicKey: Data([0xBB] + Array(repeating: 0, count: 31)),
      name: "B",
      nodeType: .repeater
    ))
    let originalPath: [UInt8] = [0xAA, 0xBB, 0xAA]
    #expect(viewModel.fullPathBytes == originalPath)

    await viewModel.runTrace()

    guard let result = viewModel.result else {
      Issue.record("Result should not be nil")
      return
    }

    #expect(result.tracedPathBytes == originalPath)
    #expect(result.tracedPathString == "AA,BB,AA")
  }

  @Test
  func `canSavePath is false when path modified after trace`() async {
    let viewModel = TracePathViewModel()
    let traceInfo = TraceInfo(
      tag: 12345,
      authCode: 0,
      flags: 0,
      pathLength: 1,
      path: [
        .intermediate(hopHash: Data([0xAA]), snr: 5.0),
        .localReceiverSnr(snr: 3.0)
      ]
    )
    viewModel.configure(dependencies: .init(
      dataStore: { nil },
      services: { nil },
      connectedDevice: { nil },
      bestAvailableLocation: { nil },
      executeTrace: { _, _ in .traceData(trace: traceInfo, roundTripMs: 100) }
    ))
    viewModel.addNode(ContactDTO.testFixture(
      radioID: UUID(),
      publicKey: Data([0xAA] + Array(repeating: 0, count: 31)),
      name: "Initial",
      nodeType: .repeater
    ))
    let originalPath = viewModel.fullPathBytes

    await viewModel.runTrace()

    #expect(viewModel.result?.tracedPathBytes == originalPath)

    let contact = ContactDTO(
      id: UUID(),
      radioID: UUID(),
      publicKey: Data([0xBB] + Array(repeating: UInt8(0x00), count: 31)),
      name: "Different",
      nodeType: .repeater,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: 0,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0
    )
    viewModel.addNode(contact)

    #expect(viewModel.canSavePath == false)
  }

  @Test
  func `canSavePath is true when path unchanged after trace`() async {
    let viewModel = TracePathViewModel()
    let traceInfo = TraceInfo(
      tag: 12345,
      authCode: 0,
      flags: 0,
      pathLength: 1,
      path: [
        .intermediate(hopHash: Data([0xAA]), snr: 5.0),
        .localReceiverSnr(snr: 3.0)
      ]
    )
    viewModel.configure(dependencies: .init(
      dataStore: { nil },
      services: { nil },
      connectedDevice: { nil },
      bestAvailableLocation: { nil },
      executeTrace: { _, _ in .traceData(trace: traceInfo, roundTripMs: 100) }
    ))

    let contact = ContactDTO(
      id: UUID(),
      radioID: UUID(),
      publicKey: Data([0xAA] + Array(repeating: UInt8(0x00), count: 31)),
      name: "Repeater",
      nodeType: .repeater,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: 0,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0
    )
    viewModel.addNode(contact)

    await viewModel.runTrace()

    #expect(viewModel.canSavePath == true)
  }
}

// MARK: - Location Resolution Tests

// MARK: - Failure Result Tests

@Suite("Failure Result Path Display")
@MainActor
struct FailureResultTests {
  @Test(arguments: [
    ([UInt8]([0xAA, 0xBB, 0xAA]), 1, "AA,BB,AA"),
    ([], 1, ""),
    ([0xAA, 0xBB, 0xCC, 0xDD, 0xAA, 0xBB], 2, "AABB,CCDD,AABB"),
    ([0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF, 0xAA, 0xBB, 0xCC], 3, "AABBCC,DDEEFF,AABBCC")
  ])
  func `timeout result chunks attempted path by hash size`(
    attemptedPath: [UInt8],
    hashSize: Int,
    expectedString: String
  ) {
    let result = TraceResult.timeout(attemptedPath: attemptedPath, hashSize: hashSize)
    #expect(!result.success)
    #expect(result.tracedPathBytes == attemptedPath)
    #expect(result.tracedPathString == expectedString)
  }

  @Test
  func `sendFailed result preserves error message and attempted path`() {
    let result = TraceResult.sendFailed("Connection lost", attemptedPath: [0xCC, 0xDD, 0xCC], hashSize: 1)
    #expect(!result.success)
    #expect(result.errorMessage == "Connection lost")
    #expect(result.tracedPathString == "CC,DD,CC")
  }
}

// MARK: - Total Path Distance Tests

@Suite("Total Path Distance")
@MainActor
struct TotalPathDistanceTests {
  private static func hop(
    _ hash: UInt8? = nil,
    name: String? = "Device",
    lat: Double?,
    lon: Double?,
    start: Bool = false,
    end: Bool = false
  ) -> TraceHop {
    TraceHop(
      hashBytes: hash.map { Data([$0]) },
      resolvedName: name,
      snr: start ? 0 : 4.0,
      isStartNode: start,
      isEndNode: end,
      latitude: lat,
      longitude: lon
    )
  }

  @Test
  func `totalPathDistance calculates full path, falls back to intermediate hops, and rejects missing coordinates`() throws {
    let viewModel = TracePathViewModel()
    let sf = (37.7749, -122.4194)
    let oakland = (37.8044, -122.2712)
    let berkeley = (37.8716, -122.2727)

    viewModel.result = TraceResult(
      hops: [
        Self.hop(lat: sf.0, lon: sf.1, start: true),
        Self.hop(0x3F, name: "Oakland", lat: oakland.0, lon: oakland.1),
        Self.hop(0x4F, name: "Berkeley", lat: berkeley.0, lon: berkeley.1),
        Self.hop(lat: sf.0, lon: sf.1, end: true)
      ],
      durationMs: 100,
      success: true,
      errorMessage: nil,
      tracedPathBytes: [0x3F, 0x4F],
      hashSize: 1
    )
    let fullDistance = try #require(viewModel.totalPathDistance)
    #expect(fullDistance > 30000 && fullDistance < 50000)
    #expect(!viewModel.isDistanceUsingFallback)

    viewModel.result = TraceResult(
      hops: [
        Self.hop(lat: nil, lon: nil, start: true),
        Self.hop(0x3F, name: "Oakland", lat: oakland.0, lon: oakland.1),
        Self.hop(0x4F, name: "Berkeley", lat: berkeley.0, lon: berkeley.1),
        Self.hop(lat: nil, lon: nil, end: true)
      ],
      durationMs: 100,
      success: true,
      errorMessage: nil,
      tracedPathBytes: [0x3F, 0x4F],
      hashSize: 1
    )
    let fallbackDistance = try #require(viewModel.totalPathDistance)
    #expect(fallbackDistance > 7000 && fallbackDistance < 9000)
    #expect(viewModel.isDistanceUsingFallback)

    let nilCases: [[TraceHop]] = [
      [
        Self.hop(lat: sf.0, lon: sf.1, start: true),
        Self.hop(0x3F, name: "Unknown", lat: nil, lon: nil),
        Self.hop(lat: sf.0, lon: sf.1, end: true)
      ],
      [
        Self.hop(lat: sf.0, lon: sf.1, start: true),
        Self.hop(0x3F, name: "Zero", lat: 0, lon: 0),
        Self.hop(lat: sf.0, lon: sf.1, end: true)
      ],
      [
        Self.hop(lat: nil, lon: nil, start: true),
        Self.hop(0x3F, name: "Single", lat: 37.8, lon: -122.3),
        Self.hop(lat: nil, lon: nil, end: true)
      ]
    ]
    for hops in nilCases {
      viewModel.result = TraceResult(hops: hops, durationMs: 100, success: true, errorMessage: nil, tracedPathBytes: [0x3F], hashSize: 1)
      #expect(viewModel.totalPathDistance == nil)
      #expect(!viewModel.isDistanceUsingFallback)
    }

    viewModel.result = TraceResult(hops: [], durationMs: 0, success: false, errorMessage: "Timeout", tracedPathBytes: [], hashSize: 1)
    #expect(viewModel.totalPathDistance == nil)
  }

  @Test
  func `repeatersWithoutLocation lists missing intermediate hops by name or hex and ignores endpoints`() {
    let viewModel = TracePathViewModel()
    viewModel.result = TraceResult(
      hops: [
        Self.hop(lat: nil, lon: nil, start: true),
        Self.hop(0x3F, name: "Tower A", lat: nil, lon: nil),
        Self.hop(0x4F, name: "Tower B", lat: 37.8, lon: -122.3),
        Self.hop(0x5F, name: nil, lat: 0, lon: 0),
        Self.hop(lat: nil, lon: nil, end: true)
      ],
      durationMs: 100,
      success: true,
      errorMessage: nil,
      tracedPathBytes: [0x3F, 0x4F, 0x5F],
      hashSize: 1
    )
    #expect(viewModel.repeatersWithoutLocation == ["Tower A", "5F"])
  }
}

// MARK: - Code Input Parsing Tests

@Suite("Code Input Parsing")
@MainActor
struct CodeInputParsingTests {
  private func createContact(prefix: UInt8, name: String) -> ContactDTO {
    ContactDTO.testFixture(
      radioID: UUID(),
      publicKey: Data([prefix] + Array(repeating: UInt8(0x00), count: 31)),
      name: name,
      nodeType: .repeater
    )
  }

  struct CodeCase: Sendable {
    let input: String
    let preAdded: Bool
    let added: [String]
    let notFound: [String]
    let alreadyInPath: [String]
    let invalidFormat: [String]
    let hasErrors: Bool
  }

  @Test(arguments: [
    CodeCase(input: "A3, B7", preAdded: false, added: ["A3", "B7"], notFound: [], alreadyInPath: [], invalidFormat: [], hasErrors: false),
    CodeCase(input: "a3", preAdded: false, added: ["A3"], notFound: [], alreadyInPath: [], invalidFormat: [], hasErrors: false),
    CodeCase(input: "A3,B7", preAdded: false, added: ["A3", "B7"], notFound: [], alreadyInPath: [], invalidFormat: [], hasErrors: false),
    CodeCase(input: "A3, 11, FF", preAdded: false, added: ["A3"], notFound: ["11", "FF"], alreadyInPath: [], invalidFormat: [], hasErrors: true),
    CodeCase(input: "A3", preAdded: true, added: [], notFound: [], alreadyInPath: ["A3"], invalidFormat: [], hasErrors: true),
    CodeCase(input: "A3, A3, a3", preAdded: false, added: ["A3"], notFound: [], alreadyInPath: [], invalidFormat: [], hasErrors: false),
    CodeCase(input: "A3, ZZ, 123, X", preAdded: false, added: ["A3"], notFound: [], alreadyInPath: [], invalidFormat: ["ZZ", "123", "X"], hasErrors: true),
    CodeCase(input: "", preAdded: false, added: [], notFound: [], alreadyInPath: [], invalidFormat: [], hasErrors: false),
    CodeCase(input: "   ,  , ", preAdded: false, added: [], notFound: [], alreadyInPath: [], invalidFormat: [], hasErrors: false)
  ])
  func `addRepeatersFromCodes parses, deduplicates, and reports errors`(_ tc: CodeCase) {
    let viewModel = TracePathViewModel()
    let alpha = createContact(prefix: 0xA3, name: "Alpha")
    let bravo = createContact(prefix: 0xB7, name: "Bravo")
    viewModel.availableRepeaters = [alpha, bravo]
    if tc.preAdded {
      viewModel.addNode(alpha)
    }

    let result = viewModel.addRepeatersFromCodes(tc.input)

    #expect(result.added == tc.added)
    #expect(result.notFound == tc.notFound)
    #expect(result.alreadyInPath == tc.alreadyInPath)
    #expect(result.invalidFormat == tc.invalidFormat)
    #expect(result.hasErrors == tc.hasErrors)
  }

  @Test
  func `errorMessage combines multiple error types and adding codes clears saved path`() {
    let viewModel = TracePathViewModel()
    let alpha = createContact(prefix: 0xA3, name: "Alpha")
    let bravo = createContact(prefix: 0xB7, name: "Bravo")
    viewModel.availableRepeaters = [alpha, bravo]
    viewModel.addNode(alpha)
    viewModel.activeSavedPath = createTestSavedPath(runs: [])

    let result = viewModel.addRepeatersFromCodes("B7, ZZ, 11, A3")

    #expect(viewModel.activeSavedPath == nil)
    #expect(result.errorMessage?.contains("Invalid format: ZZ") == true)
    #expect(result.errorMessage?.contains("11 not found") == true)
    #expect(result.errorMessage?.contains("A3 already in path") == true)
  }
}

// MARK: - OutboundPath Name Resolution Tests

@Suite("OutboundPath Name Resolution")
@MainActor
struct OutboundPathNameResolutionTests {
  private func createContact(
    prefix: UInt8,
    name: String,
    radioID: UUID = UUID(),
    lat: Double = 0,
    lon: Double = 0
  ) -> ContactDTO {
    ContactDTO(
      id: UUID(),
      radioID: radioID,
      publicKey: Data([prefix] + Array(repeating: UInt8(0), count: 31)),
      name: name,
      nodeType: .repeater,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: lat,
      longitude: lon,
      lastModified: 0,
      lastHeardTimestamp: nil,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0
    )
  }

  private func loadContacts(_ contacts: [ContactDTO], radioID: UUID, into viewModel: TracePathViewModel) async throws {
    let container = try PersistenceStore.createContainer(inMemory: true)
    defer { container.shutdown() }
    let store = PersistenceStore(modelContainer: container)
    for contact in contacts {
      try await store.saveContact(contact)
    }
    viewModel.configure(dependencies: .init(
      dataStore: { store },
      services: { nil },
      connectedDevice: { nil },
      bestAvailableLocation: { nil }
    ))
    await viewModel.loadContacts(radioID: radioID)
  }

  @Test
  func `resolves name using best match when contact collision exists`() async throws {
    let viewModel = TracePathViewModel()
    let radioID = UUID()

    // Two contacts with same first byte (collision)
    let contact1 = createContact(prefix: 0x3F, name: "Flint Hill", radioID: radioID)
    let contact2 = createContact(prefix: 0x3F, name: "Other Tower", radioID: radioID)
    // Make contact2 have different second byte so they're distinct
    var contact2Key = contact2.publicKey
    contact2Key = Data([0x3F, 0x01] + Array(repeating: UInt8(0), count: 30))
    let contact1Modified = ContactDTO(
      id: contact1.id,
      radioID: contact1.radioID,
      publicKey: contact1.publicKey,
      name: contact1.name,
      nodeType: contact1.nodeType,
      flags: contact1.flags,
      outPathLength: contact1.outPathLength,
      outPath: contact1.outPath,
      lastAdvertTimestamp: 10,
      latitude: contact1.latitude,
      longitude: contact1.longitude,
      lastModified: contact1.lastModified,
      lastHeardTimestamp: nil,
      nickname: contact1.nickname,
      isBlocked: contact1.isBlocked,
      isMuted: contact1.isMuted,
      isFavorite: contact1.isFavorite,
      lastMessageDate: contact1.lastMessageDate,
      unreadCount: contact1.unreadCount
    )
    let contact2Modified = ContactDTO(
      id: contact2.id,
      radioID: contact2.radioID,
      publicKey: contact2Key,
      name: "Other Tower",
      nodeType: contact2.nodeType,
      flags: contact2.flags,
      outPathLength: contact2.outPathLength,
      outPath: contact2.outPath,
      lastAdvertTimestamp: 50,
      latitude: contact2.latitude,
      longitude: contact2.longitude,
      lastModified: contact2.lastModified,
      lastHeardTimestamp: nil,
      nickname: contact2.nickname,
      isBlocked: contact2.isBlocked,
      isMuted: contact2.isMuted,
      isFavorite: contact2.isFavorite,
      lastMessageDate: contact2.lastMessageDate,
      unreadCount: contact2.unreadCount
    )

    try await loadContacts([contact1Modified, contact2Modified], radioID: radioID, into: viewModel)

    // User selects contact1 for their path
    viewModel.addNode(contact1Modified)

    // Run trace
    let traceInfo = TraceInfo(
      tag: 12345,
      authCode: 0,
      flags: 0,
      pathLength: 1,
      path: [
        .intermediate(hopHash: Data([0x3F]), snr: 5.0),
        .localReceiverSnr(snr: 3.0)
      ]
    )

    let result = viewModel.buildTraceResult(
      from: traceInfo,
      durationMs: 100,
      tracedPathBytes: [0x3F],
      hashSize: 1
    )

    #expect(result.hops[1].resolvedName == "Flint Hill")
  }

  @Test
  func `addRepeater stores full public key in PathHop`() {
    let viewModel = TracePathViewModel()
    let key = Data([0x3F] + Array(repeating: UInt8(0), count: 31))
    let contact = createContact(prefix: 0x3F, name: "Tower")
    viewModel.addNode(contact)

    #expect(viewModel.outboundPath.count == 1)
    #expect(viewModel.outboundPath[0].publicKey == key)
    #expect(viewModel.outboundPath[0].hashBytes == Data([0x3F]))
  }

  @Test
  func `buildTraceResult resolves correct repeater when hash collision exists using stored key`() async throws {
    let viewModel = TracePathViewModel()
    let radioID = UUID()

    let nearRepeater = ContactDTO(
      id: UUID(),
      radioID: radioID,
      publicKey: Data([0x3F, 0x01] + Array(repeating: UInt8(0), count: 30)),
      name: "Near Tower",
      nodeType: .repeater,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 100,
      latitude: 37.0,
      longitude: -122.0,
      lastModified: 0,
      lastHeardTimestamp: nil,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0
    )
    let farRepeater = ContactDTO(
      id: UUID(),
      radioID: radioID,
      publicKey: Data([0x3F, 0x02] + Array(repeating: UInt8(0), count: 30)),
      name: "Far Tower",
      nodeType: .repeater,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 200,
      latitude: 38.0,
      longitude: -123.0,
      lastModified: 0,
      lastHeardTimestamp: nil,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0
    )

    try await loadContacts([nearRepeater, farRepeater], radioID: radioID, into: viewModel)
    viewModel.addNode(nearRepeater)

    let traceInfo = TraceInfo(
      tag: 42,
      authCode: 0,
      flags: 0,
      pathLength: 1,
      path: [
        .intermediate(hopHash: Data([0x3F]), snr: 5.0),
        .localReceiverSnr(snr: 3.0)
      ]
    )

    let result = viewModel.buildTraceResult(
      from: traceInfo,
      durationMs: 100,
      tracedPathBytes: [0x3F],
      hashSize: 1
    )

    #expect(result.hops[1].resolvedName == "Near Tower")
  }

  @Test
  func `falls back to contact lookup when hop not in outboundPath`() async throws {
    let viewModel = TracePathViewModel()
    let radioID = UUID()

    let contact = createContact(prefix: 0xAB, name: "Test Tower", radioID: radioID)
    try await loadContacts([contact], radioID: radioID, into: viewModel)

    let traceInfo = TraceInfo(
      tag: 12345,
      authCode: 0,
      flags: 0,
      pathLength: 1,
      path: [
        .intermediate(hopHash: Data([0xAB]), snr: 5.0),
        .localReceiverSnr(snr: 3.0)
      ]
    )

    let result = viewModel.buildTraceResult(
      from: traceInfo,
      durationMs: 100,
      tracedPathBytes: [0xAB],
      hashSize: 1
    )

    #expect(result.hops[1].resolvedName == "Test Tower")
  }
}

// MARK: - Room Support Tests

@Suite("Room Support")
@MainActor
struct RoomSupportTests {
  private func createContact(
    prefix: UInt8,
    name: String,
    type: ContactType = .repeater,
    radioID: UUID = UUID()
  ) -> ContactDTO {
    ContactDTO(
      id: UUID(),
      radioID: radioID,
      publicKey: Data([prefix] + Array(repeating: UInt8(0x00), count: 31)),
      name: name,
      nodeType: ContactNodeType(contactType: type),
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: 0,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0
    )
  }

  private func loadContacts(_ contacts: [ContactDTO], radioID: UUID, into viewModel: TracePathViewModel) async throws {
    let container = try PersistenceStore.createContainer(inMemory: true)
    defer { container.shutdown() }
    let store = PersistenceStore(modelContainer: container)
    for contact in contacts {
      try await store.saveContact(contact)
    }
    viewModel.configure(dependencies: .init(
      dataStore: { store },
      services: { nil },
      connectedDevice: { nil },
      bestAvailableLocation: { nil }
    ))
    await viewModel.loadContacts(radioID: radioID)
  }

  @Test
  func `loadContacts populates both availableRepeaters and availableRooms`() async throws {
    let viewModel = TracePathViewModel()
    let radioID = UUID()
    let repeater = createContact(prefix: 0xA1, name: "Repeater", radioID: radioID)
    let room = createContact(prefix: 0xB2, name: "Room", type: .room, radioID: radioID)

    try await loadContacts([repeater, room], radioID: radioID, into: viewModel)

    #expect(viewModel.availableRepeaters.count == 1)
    #expect(viewModel.availableRepeaters[0].name == "Repeater")
    #expect(viewModel.availableRooms.count == 1)
    #expect(viewModel.availableRooms[0].name == "Room")
  }

  @Test
  func `availableNodes returns union of repeaters and rooms`() async throws {
    let viewModel = TracePathViewModel()
    let radioID = UUID()
    let repeater = createContact(prefix: 0xA1, name: "Repeater", radioID: radioID)
    let room = createContact(prefix: 0xB2, name: "Room", type: .room, radioID: radioID)

    try await loadContacts([repeater, room], radioID: radioID, into: viewModel)

    #expect(viewModel.availableNodes.count == 2)
    #expect(viewModel.availableNodes.contains { $0.name == "Repeater" })
    #expect(viewModel.availableNodes.contains { $0.name == "Room" })
  }

  @Test
  func `addRepeater works with a room contact`() {
    let viewModel = TracePathViewModel()
    let room = createContact(prefix: 0xB2, name: "Room Server", type: .room)

    viewModel.addNode(room)

    #expect(viewModel.outboundPath.count == 1)
    #expect(viewModel.outboundPath[0].resolvedName == "Room Server")
    #expect(viewModel.outboundPath[0].hashBytes == Data([0xB2]))
  }

  @Test
  func `addRepeatersFromCodes finds rooms via availableNodes`() async throws {
    let viewModel = TracePathViewModel()
    let radioID = UUID()
    let room = createContact(prefix: 0xB2, name: "Room Server", type: .room, radioID: radioID)

    try await loadContacts([room], radioID: radioID, into: viewModel)

    let result = viewModel.addRepeatersFromCodes("B2")

    #expect(result.added == ["B2"])
    #expect(result.notFound.isEmpty)
    #expect(viewModel.outboundPath.count == 1)
    #expect(viewModel.outboundPath[0].resolvedName == "Room Server")
  }
}

// MARK: - Trace Hash Size Override Tests

@Suite("Trace Hash Size Override")
@MainActor
struct TraceHashSizeOverrideTests {
  @Test
  func `setTraceHashMode rebuilds hop hash bytes from the public key prefix`() {
    let viewModel = TracePathViewModel()
    viewModel.addNode(createTestContact())

    // Default (no override, no appState) is mode 0 -> 1 byte per hop.
    #expect(viewModel.effectiveTraceHashWidth == .oneByte)
    #expect(viewModel.hashSize == 1)
    #expect(viewModel.outboundPath[0].hashBytes == Data([0xAB]))

    viewModel.setTraceHashWidth(.twoByte)
    #expect(viewModel.effectiveTraceHashWidth == .twoByte)
    #expect(viewModel.hashSize == 2)
    #expect(viewModel.outboundPath[0].hashBytes == Data([0xAB, 0x00]))

    viewModel.setTraceHashWidth(.fourByte)
    #expect(viewModel.hashSize == 4)
    #expect(viewModel.outboundPath[0].hashBytes.count == 4)
    #expect(viewModel.outboundPath[0].hashBytes == Data([0xAB, 0x00, 0x00, 0x00]))

    viewModel.setTraceHashWidth(.oneByte)
    #expect(viewModel.hashSize == 1)
    #expect(viewModel.outboundPath[0].hashBytes == Data([0xAB]))
  }

  @Test
  func `fullPathData width tracks the active hash mode`() {
    let viewModel = TracePathViewModel()
    viewModel.addNode(createTestContact())
    viewModel.addNode(createTestContact())

    // Two outbound hops with auto-return mirror -> 3 hops on the wire.
    #expect(viewModel.autoReturnPath)
    #expect(viewModel.fullPathData.count == 3 * 1)

    viewModel.setTraceHashWidth(.twoByte)
    #expect(viewModel.fullPathData.count == 3 * 2)

    viewModel.setTraceHashWidth(.fourByte)
    #expect(viewModel.fullPathData.count == 3 * 4)
  }

  @Test
  func `setTraceHashMode clears a stale result and saved-path reference`() {
    let viewModel = TracePathViewModel()
    viewModel.addNode(createTestContact())
    viewModel.activeSavedPath = createTestSavedPath(runs: [])

    viewModel.setTraceHashWidth(.fourByte)

    #expect(viewModel.activeSavedPath == nil)
    #expect(viewModel.result == nil)
  }

  @Test
  func `widening slices authentic prefixes for keyed and uniquely resolved hops`() {
    let viewModel = TracePathViewModel()
    let fullKey = Data([0x01, 0x23, 0x45, 0x67, 0x89, 0xAB, 0xCD, 0xEF] + Array(repeating: 0x11, count: 24))
    let contact = ContactDTO.testFixture(
      radioID: UUID(),
      publicKey: fullKey,
      name: "Unique",
      nodeType: .repeater
    )
    viewModel.availableRepeaters = [contact]
    viewModel.outboundPath = [PathHop(hashBytes: Data([0x01]), publicKey: nil, resolvedName: nil)]

    viewModel.setTraceHashWidth(.eightByte)

    #expect(viewModel.effectiveTraceHashWidth == .eightByte)
    #expect(viewModel.hashSize == 8)
    #expect(viewModel.outboundPath[0].publicKey == fullKey)
    #expect(viewModel.outboundPath[0].hashBytes == Data(fullKey.prefix(8)))
    #expect(viewModel.errorMessage == nil)
  }

  @Test(arguments: [TraceHashWidth.twoByte, .fourByte, .eightByte])
  func `widening refuses unresolvable key-less hops without zero padding`(targetWidth: TraceHashWidth) {
    let viewModel = TracePathViewModel()
    // Saved path bytes match no known contact, so every hop is key-less.
    let saved = createTestSavedPath(runs: [])
    viewModel.loadSavedPath(saved)
    let priorPath = viewModel.outboundPath
    let priorWidth = viewModel.effectiveTraceHashWidth
    #expect(!priorPath.isEmpty)
    #expect(priorPath.allSatisfy { $0.publicKey == nil })

    viewModel.setTraceHashWidth(targetWidth)

    #expect(viewModel.effectiveTraceHashWidth == priorWidth)
    #expect(viewModel.hashSize == priorWidth.byteCount)
    #expect(viewModel.outboundPath == priorPath)
    #expect(viewModel.outboundPath.allSatisfy { $0.hashBytes.count == 1 })
    #expect(viewModel.errorMessage == L10n.Contacts.Contacts.PathManagement.Error.hopResizeRequired)
    #expect(viewModel.activeSavedPath != nil)
  }

  @Test
  func `widening refuses ambiguous key-less hops without zero padding`() {
    let viewModel = TracePathViewModel()
    let radioID = UUID()
    viewModel.availableRepeaters = [
      ContactDTO.testFixture(
        radioID: radioID,
        publicKey: Data([0x42, 0xAA] + Array(repeating: 0x01, count: 30)),
        name: "Alpha",
        nodeType: .repeater
      ),
      ContactDTO.testFixture(
        radioID: radioID,
        publicKey: Data([0x42, 0xBB] + Array(repeating: 0x02, count: 30)),
        name: "Bravo",
        nodeType: .repeater
      )
    ]
    let priorPath = [PathHop(hashBytes: Data([0x42]), publicKey: nil, resolvedName: nil)]
    viewModel.outboundPath = priorPath

    viewModel.setTraceHashWidth(.twoByte)

    #expect(viewModel.effectiveTraceHashWidth == .oneByte)
    #expect(viewModel.outboundPath == priorPath)
    #expect(viewModel.errorMessage == L10n.Contacts.Contacts.PathManagement.Error.hopResizeRequired)
  }

  @Test
  func `clearPath resets the per-trace hash mode override`() {
    let viewModel = TracePathViewModel()
    viewModel.addNode(createTestContact())
    viewModel.setTraceHashWidth(.fourByte)
    #expect(viewModel.effectiveTraceHashWidth == .fourByte)

    viewModel.clearPath()

    #expect(viewModel.effectiveTraceHashWidth == .oneByte)
    #expect(viewModel.outboundPath.isEmpty)
  }

  @Test
  func `loadSavedPath sets no override when the radio can't honor it`() {
    let viewModel = TracePathViewModel()
    // No appState configured, so supportsTraceHashSizeOverride is not true.
    viewModel.loadSavedPath(createTestSavedPath(runs: []))

    #expect(viewModel.effectiveTraceHashWidth == .oneByte)
  }
}

// MARK: - Inferred Trace Hash Mode Tests

@Suite("Inferred Trace Hash Mode")
@MainActor
struct InferredTraceHashModeTests {
  @Test(arguments: [
    ("1A,2B", TraceHashWidth.oneByte as TraceHashWidth?),
    ("1A2B,3C4D", .twoByte),
    ("AABBCCDD,11223344", .fourByte),
    ("0011223344556677,8899AABBCCDDEEFF", .eightByte),
    (" 1A , 2B ", .oneByte),
    ("1A,2B3C", nil),
    ("1A,2", nil),
    ("1A,ZZ", nil),
    ("1A2B3C,4D5E6F", nil),
    ("", nil),
    (",", nil)
  ])
  func `inferredTraceHashWidth infers uniform power-of-two hex widths`(
    input: String,
    expectedWidth: TraceHashWidth?
  ) {
    #expect(TracePathViewModel.inferredTraceHashWidth(from: input) == expectedWidth)
  }
}

// MARK: - Adopt Hash Size From Paste Tests

@Suite("Adopt Hash Size From Paste")
@MainActor
struct AdoptHashSizeFromPasteTests {
  private func makeViewModel(supportsOverride: Bool) -> TracePathViewModel {
    let device = DeviceDTO(
      radioID: UUID(),
      publicKey: Data(repeating: 0x01, count: 32),
      nodeName: "TestDevice",
      firmwareVersion: 8,
      firmwareVersionString: supportsOverride ? "v1.11.0" : "v1.10.0",
      manufacturerName: "TestMfg",
      buildDate: "01 Jan 2025",
      maxContacts: 100,
      maxChannels: 8,
      frequency: 915_000,
      bandwidth: 250_000,
      spreadingFactor: 10,
      codingRate: 5,
      txPower: 20,
      maxTxPower: 20,
      latitude: 0,
      longitude: 0,
      blePin: 0,
      manualAddContacts: false,
      multiAcks: 2,
      telemetryModeBase: 2,
      telemetryModeLoc: 0,
      telemetryModeEnv: 0,
      advertLocationPolicy: 0,
      lastConnected: Date(),
      lastContactSync: 0,
      pairingState: .paired,
      ocvPreset: nil,
      customOCVArrayString: nil,
      connectionMethods: []
    )
    let viewModel = TracePathViewModel()
    viewModel.configure(dependencies: TracePathViewModel.Dependencies(
      dataStore: { nil },
      services: { nil },
      connectedDevice: { device },
      bestAvailableLocation: { nil }
    ))
    return viewModel
  }

  @Test
  func `Pasting narrower codes switches the active hash size down`() {
    let viewModel = makeViewModel(supportsOverride: true)
    viewModel.addNode(createTestContact())
    viewModel.setTraceHashWidth(.twoByte)
    #expect(viewModel.hashSize == 2)

    viewModel.adoptHashSize(forPastedCodes: "1A,2B")

    #expect(viewModel.effectiveTraceHashWidth == .oneByte)
    #expect(viewModel.hashSize == 1)
  }

  @Test
  func `Pasting the active width leaves a stale saved-path reference intact`() {
    let viewModel = makeViewModel(supportsOverride: true)
    viewModel.addNode(createTestContact())
    viewModel.setTraceHashWidth(.twoByte)
    viewModel.activeSavedPath = createTestSavedPath(runs: [])

    viewModel.adoptHashSize(forPastedCodes: "1A2B,3C4D")

    #expect(viewModel.effectiveTraceHashWidth == .twoByte)
    #expect(viewModel.activeSavedPath != nil)
  }

  @Test
  func `Mixed-width paste leaves the active hash size unchanged`() {
    let viewModel = makeViewModel(supportsOverride: true)
    viewModel.setTraceHashWidth(.twoByte)

    viewModel.adoptHashSize(forPastedCodes: "1A,2B3C")

    #expect(viewModel.effectiveTraceHashWidth == .twoByte)
  }

  @Test
  func `Unsupported firmware ignores the pasted width`() {
    let viewModel = makeViewModel(supportsOverride: false)
    viewModel.setTraceHashWidth(.twoByte)

    viewModel.adoptHashSize(forPastedCodes: "1A,2B")

    #expect(viewModel.effectiveTraceHashWidth == .twoByte)
  }
}

// MARK: - Trace Hash Size Capability Gate Tests

@Suite("Trace Hash Size Capability Gate")
struct TraceHashSizeCapabilityGateTests {
  private func makeDevice(firmwareVersion: UInt8, firmwareVersionString: String) -> DeviceDTO {
    DeviceDTO(
      radioID: UUID(),
      publicKey: Data(repeating: 0x01, count: 32),
      nodeName: "TestDevice",
      firmwareVersion: firmwareVersion,
      firmwareVersionString: firmwareVersionString,
      manufacturerName: "TestMfg",
      buildDate: "01 Jan 2025",
      maxContacts: 100,
      maxChannels: 8,
      frequency: 915_000,
      bandwidth: 250_000,
      spreadingFactor: 10,
      codingRate: 5,
      txPower: 20,
      maxTxPower: 20,
      latitude: 0,
      longitude: 0,
      blePin: 0,
      manualAddContacts: false,
      multiAcks: 2,
      telemetryModeBase: 2,
      telemetryModeLoc: 0,
      telemetryModeEnv: 0,
      advertLocationPolicy: 0,
      lastConnected: Date(),
      lastContactSync: 0,
      pairingState: .paired,
      ocvPreset: nil,
      customOCVArrayString: nil,
      connectionMethods: []
    )
  }

  @Test
  func `VER_CODE 8 disambiguates v1.10 (off) from v1.11/v1.12 (on)`() {
    // VER_CODE stayed 8 across v1.10.0 (no feature) through v1.12.0 (feature).
    #expect(makeDevice(firmwareVersion: 8, firmwareVersionString: "v1.10.0").supportsTraceHashSizeOverride == false)
    #expect(makeDevice(firmwareVersion: 8, firmwareVersionString: "v1.11.0").supportsTraceHashSizeOverride == true)
    #expect(makeDevice(firmwareVersion: 8, firmwareVersionString: "v1.12.0").supportsTraceHashSizeOverride == true)
  }

  @Test
  func `VER_CODE >= 9 enables the override even without a usable version string`() {
    #expect(makeDevice(firmwareVersion: 9, firmwareVersionString: "").supportsTraceHashSizeOverride == true)
  }

  @Test
  func `older firmware does not support the override`() {
    #expect(makeDevice(firmwareVersion: 7, firmwareVersionString: "v1.9.0").supportsTraceHashSizeOverride == false)
  }

  @MainActor
  @Test(arguments: [false, true])
  func `executeTrace error fails immediately without waiting for timeout`(isBatch: Bool) async {
    let clock = TestClock()
    let viewModel = TracePathViewModel(clock: clock)
    defer { viewModel.reset() }
    viewModel.configure(dependencies: .init(
      dataStore: { nil },
      services: { nil },
      connectedDevice: { nil },
      bestAvailableLocation: { nil },
      executeTrace: { _, _ in
        throw MeshCoreError.deviceError(code: ErrorCode.illegalArgument.rawValue)
      }
    ))
    let repeater = ContactDTO.testFixture(
      radioID: UUID(),
      publicKey: Data([0xAA] + Array(repeating: 0, count: 31)),
      name: "Tower",
      nodeType: .repeater
    )
    viewModel.addNode(repeater)
    viewModel.batchEnabled = isBatch
    viewModel.batchSize = 1

    if isBatch {
      await viewModel.runBatchTrace()
      #expect(viewModel.completedResults.count == 1)
      #expect(viewModel.completedResults.first?.success == false)
      #expect(viewModel.completedResults.first?.errorMessage == L10n.Contacts.Contacts.Trace.Error.sendFailed)
    } else {
      await viewModel.runTrace()
      #expect(viewModel.errorMessage == L10n.Contacts.Contacts.Trace.Error.sendFailed)
    }
    #expect(!viewModel.isRunning)
    #expect(clock.sleeperCount == 0)
  }

  @MainActor
  @Test(arguments: [
    (TraceHashWidth.oneByte, false, 63),
    (.twoByte, false, 54),
    (.fourByte, false, 32),
    (.eightByte, false, 18),
    (.oneByte, true, 32),
    (.twoByte, true, 27),
    (.fourByte, true, 16),
    (.eightByte, true, 9)
  ])
  func `hopLimit enforces firmware payload byte and SNR caps`(
    width: TraceHashWidth,
    autoReturnPath: Bool,
    expectedLimit: Int
  ) {
    let viewModel = TracePathViewModel()
    viewModel.setTraceHashWidth(width)
    viewModel.autoReturnPath = autoReturnPath
    #expect(viewModel.hopLimit == expectedLimit)

    let radioID = UUID()
    let contacts = (0..<(expectedLimit + 2)).map { index in
      var key = Data(repeating: 0, count: 32)
      key[0] = UInt8(index & 0xFF)
      key[1] = UInt8((index >> 8) & 0xFF)
      key[2] = 0x55
      key[3] = 0xAA
      return ContactDTO.testFixture(
        radioID: radioID,
        publicKey: key,
        name: "R\(index)",
        nodeType: .repeater
      )
    }
    for contact in contacts {
      viewModel.addNode(contact)
    }
    #expect(viewModel.outboundPath.count == expectedLimit)
    #expect(viewModel.isPathFull)
    let totalHops = viewModel.fullPathData.count / viewModel.hashSize
    #expect(totalHops <= 63)
    #expect(13 + totalHops * (viewModel.hashSize + 1) <= ProtocolLimits.maxFrameSize)
  }

  @MainActor
  @Test
  func `widening trace hash mode and enabling autoReturnPath clamp outboundPath`() {
    let viewModel = TracePathViewModel()
    viewModel.autoReturnPath = false
    viewModel.setTraceHashWidth(.oneByte)
    let radioID = UUID()
    for index in 0..<63 {
      var key = Data(repeating: 0, count: 32)
      key[0] = UInt8(index)
      key[1] = 0xAA
      viewModel.addNode(ContactDTO.testFixture(
        radioID: radioID,
        publicKey: key,
        name: "R\(index)",
        nodeType: .repeater
      ))
    }
    #expect(viewModel.outboundPath.count == 63)

    let saved = SavedTracePathDTO(
      id: UUID(),
      radioID: radioID,
      name: "Long",
      pathBytes: viewModel.fullPathData,
      hashWidth: viewModel.effectiveTraceHashWidth,
      isAutoReturn: viewModel.autoReturnPath,
      createdDate: Date(),
      runs: []
    )
    viewModel.activeSavedPath = saved
    viewModel.result = TraceResult.timeout(attemptedPath: viewModel.fullPathBytes, hashSize: viewModel.hashSize)

    viewModel.setTraceHashWidth(.fourByte)
    #expect(viewModel.outboundPath.count == 32)
    #expect(viewModel.activeSavedPath == nil)
    #expect(viewModel.result == nil)

    viewModel.activeSavedPath = saved
    viewModel.result = TraceResult.timeout(attemptedPath: viewModel.fullPathBytes, hashSize: viewModel.hashSize)

    viewModel.autoReturnPath = true
    #expect(viewModel.outboundPath.count == 16)
    #expect(viewModel.activeSavedPath == nil)
    #expect(viewModel.result == nil)
  }
}

@Suite("Trace Path saved request snapshot", .timeLimit(.minutes(1)))
@MainActor
struct TracePathSaveSnapshotTests {
  @Test(arguments: [false, true])
  func `equal path bytes with different hop widths cannot change the saved trace`(isBatch: Bool) async throws {
    let store = try PersistenceStore(modelContainer: PersistenceStore.createContainer(inMemory: true))
    let radioID = UUID()
    let device = DeviceDTO.testFixture(
      radioID: radioID,
      publicKey: Data(repeating: 0x01, count: 32),
      nodeName: "Local radio",
      firmwareVersion: 9
    )
    try await store.saveDevice(device)
    let originalPath = Data([0xAB, 0xCD])
    let original = makeContact(prefix: [0xAB, 0xCD], radioID: radioID)
    let additional = makeContact(prefix: [0xCD], radioID: radioID)
    let clock = TestClock()
    let viewModel = TracePathViewModel(clock: clock)
    defer { viewModel.reset() }
    var submissions: [(hashWidth: TraceHashWidth, path: Data)] = []
    var traceContinuation: CheckedContinuation<TraceExecutionResult, any Error>?
    let originalTraceResponse = response(tag: 12345)
    viewModel.configure(dependencies: .init(
      dataStore: { store },
      services: { nil },
      connectedDevice: { device },
      bestAvailableLocation: { nil },
      executeTrace: { hashWidth, path in
        submissions.append((hashWidth, path))
        return try await withCheckedThrowingContinuation { continuation in
          traceContinuation = continuation
        }
      }
    ))
    try await store.saveContact(original)
    try await store.saveContact(additional)
    await viewModel.loadContacts(radioID: radioID)
    viewModel.setTraceHashWidth(.twoByte)
    viewModel.addNode(original)
    viewModel.batchEnabled = isBatch
    viewModel.batchSize = 1

    viewModel.startTrace()
    try await waitUntil("the original trace should be waiting") { traceContinuation != nil }
    let submitted = try #require(submissions.first)
    #expect(submitted.hashWidth == .twoByte)
    #expect(submitted.path == originalPath)

    viewModel.setTraceHashWidth(.oneByte)
    viewModel.autoReturnPath = false
    viewModel.addNode(additional)
    #expect(viewModel.fullPathData == originalPath)
    #expect(viewModel.outboundPath.map(\.hashBytes) == [Data([0xAB]), Data([0xCD])])

    traceContinuation?.resume(returning: .traceData(trace: originalTraceResponse, roundTripMs: 120))
    try await waitUntil("the trace should finish after receiving a response") {
      !viewModel.isRunning && viewModel.result != nil
    }
    let result = try #require(viewModel.result)
    #expect(result.success)
    #expect(result.tracedPathBytes == Array(originalPath))
    #expect(result.hashSize == 2)
    #expect(viewModel.hashSize == 1)
    #expect(viewModel.canSavePath == false)

    // Exercise persistence independently of the UI's save-availability guard.
    #expect(await viewModel.savePath(name: "Original trace"))
    let savedPaths = try await store.fetchSavedTracePaths(radioID: radioID)
    #expect(savedPaths.count == 1)
    let saved = try #require(savedPaths.first)
    #expect(saved.pathBytes == originalPath)
    #expect(saved.hashSize == 2)
    #expect(saved.runs.count == 1)
    #expect(saved.runs.first?.success == true)

    viewModel.loadSavedPath(saved)
    #expect(viewModel.fullPathData == originalPath)
    #expect(viewModel.outboundPath.map(\.hashBytes) == [originalPath])
    #expect(viewModel.hashSize == 2)
    #expect(viewModel.effectiveTraceHashWidth == .twoByte)
  }

  private func makeContact(prefix: [UInt8], radioID: UUID) -> ContactDTO {
    ContactDTO(
      id: UUID(),
      radioID: radioID,
      publicKey: Data(prefix + Array(repeating: 0, count: 32 - prefix.count)),
      name: "Repeater",
      nodeType: .repeater,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: 0,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0
    )
  }

  private func response(tag: UInt32) -> TraceInfo {
    TraceInfo(
      tag: tag,
      authCode: 0,
      flags: 1,
      pathLength: 1,
      path: [
        .intermediate(hopHash: Data([0xAB, 0xCD]), snr: 5),
        .localReceiverSnr(snr: 3)
      ]
    )
  }
}
