import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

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
