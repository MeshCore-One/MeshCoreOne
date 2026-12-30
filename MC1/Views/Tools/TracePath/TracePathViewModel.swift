import CoreLocation
import MC1Services
import os.log
import SwiftUI
import UIKit

private let logger = Logger(subsystem: "com.mc1", category: "TracePath")

@Observable
@MainActor
final class TracePathViewModel {
  // MARK: - Path Building State

  var outboundPath: [PathHop] = []
  var availableRepeaters: [ContactDTO] = []
  var availableRooms: [ContactDTO] = []
  var autoReturnPath = true {
    didSet {
      if autoReturnPath != oldValue {
        clampOutboundPathIfNeeded()
      }
    }
  }

  private var allContacts: [ContactDTO] = []
  var discoveredRepeaters: [DiscoveredNodeDTO] = []
  private var nodeDirectory: MeshNodeDirectory?

  /// Recently added hop public keys, newest first. Source for the shared
  /// picker's "Recent" section; persisted per radio via ``RecentHopsStore``.
  var recentPublicKeys: [Data] = []
  private let recents: RecentHopsStore
  private let clock: any Clock<Duration>
  private var currentRadioID: UUID?

  init(defaults: UserDefaults = .standard, clock: (any Clock<Duration>)? = nil) {
    recents = RecentHopsStore(defaults: defaults)
    self.clock = clock ?? ContinuousClock()
  }

  /// Combined repeaters and rooms for resolution (hex codes, map pins, etc.)
  var availableNodes: [ContactDTO] {
    availableRepeaters + availableRooms
  }

  // MARK: - Execution State

  var isRunning = false
  var result: TraceResult?
  var resultID: UUID? // Set to new UUID only on successful trace
  private(set) var savedPathLoadVersion = 0
  var errorMessage: String?
  var errorAutoClearDelay: Duration = .seconds(4)
  private var errorAutoClearTask: Task<Void, Never>?
  var errorHapticTrigger = 0 // Incremented on each error for haptic feedback

  /// Buffer between consecutive batch traces to avoid network flooding.
  private static let interTraceBufferMs = 500

  // MARK: - Batch Trace State

  var batchEnabled = false {
    didSet {
      if !batchEnabled {
        clearBatchState()
      }
    }
  }

  var batchSize = 3
  var currentTraceIndex = 0
  var completedResults: [TraceResult] = []

  /// Flag to signal batch loop should stop (since we await in the calling context)
  private var batchCancelled = false

  var isBatchInProgress: Bool {
    batchEnabled && currentTraceIndex > 0 && currentTraceIndex <= batchSize
  }

  var isBatchComplete: Bool {
    batchEnabled && completedResults.count == batchSize
  }

  var successfulResults: [TraceResult] {
    completedResults.filter(\.success)
  }

  var successCount: Int {
    successfulResults.count
  }

  /// Clear batch execution state
  func clearBatchState() {
    currentTraceIndex = 0
    completedResults = []
  }

  // MARK: - Batch Aggregates

  var averageRTT: Int? {
    let rtts = successfulResults.map(\.durationMs)
    guard !rtts.isEmpty else { return nil }
    return rtts.reduce(0, +) / rtts.count
  }

  var minRTT: Int? {
    successfulResults.map(\.durationMs).min()
  }

  var maxRTT: Int? {
    successfulResults.map(\.durationMs).max()
  }

  /// Returns aggregate stats for a hop at the given index (0 = start node, 1+ = intermediate/end)
  /// Returns nil for start node (index 0) as it has no received SNR
  func hopStats(at index: Int) -> (avg: Double, min: Double, max: Double)? {
    guard index > 0 else { return nil } // Start node has no SNR

    let snrValues = successfulResults.compactMap { result -> Double? in
      guard index < result.hops.count else { return nil }
      let hop = result.hops[index]
      guard !hop.isStartNode else { return nil }
      return hop.snr
    }

    guard !snrValues.isEmpty else { return nil }

    let avg = snrValues.reduce(0, +) / Double(snrValues.count)
    let min = snrValues.min() ?? 0
    let max = snrValues.max() ?? 0

    return (avg, min, max)
  }

  /// Returns the SNR for a hop from the most recent successful result
  func latestHopSNR(at index: Int) -> Double? {
    guard let latest = successfulResults.last,
          index < latest.hops.count else { return nil }
    return latest.hops[index].snr
  }

  // MARK: - Saved Path State

  var activeSavedPath: SavedTracePathDTO?
  var isRunningSavedPath: Bool {
    activeSavedPath != nil
  }

  /// Returns the second-most-recent successful run for comparison display
  var previousRun: TracePathRunDTO? {
    let successfulRuns = activeSavedPath?.runs
      .filter(\.success)
      .sorted(by: { $0.date > $1.date }) ?? []
    return successfulRuns.count >= 2 ? successfulRuns[1] : nil
  }

  // MARK: - Trace Correlation

  private var executionTask: Task<Void, Never>?
  private var executionEpoch = Epoch()
  private var isWorkspaceVisible = false
  private var resultDismissedWhileVisible = false
  private var presentedSuccessID: UUID?

  func setWorkspaceVisible(_ visible: Bool) {
    isWorkspaceVisible = visible
    guard !visible else { return }
    errorAutoClearTask?.cancel()
    errorAutoClearTask = nil
  }

  func noteResultSheetDismissed() {
    if isWorkspaceVisible {
      resultDismissedWhileVisible = true
      if isBatchInProgress {
        cancelBatchTrace()
      }
      return
    }
    presentedSuccessID = nil
  }

  func consumeStoredResultForPresentation() -> TraceResult? {
    guard isWorkspaceVisible, let result, result.success, let resultID, !resultDismissedWhileVisible, presentedSuccessID != resultID else { return nil }
    let batchStillSending = isBatchInProgress
    guard !isRunning || batchStillSending else { return nil }
    presentedSuccessID = resultID
    return result
  }

  func reset() {
    cancelExecution()
    outboundPath.removeAll()
    result = nil
    resultID = nil
    completedResults.removeAll()
    clearBatchState()
    activeSavedPath = nil
    presentedSuccessID = nil
    resultDismissedWhileVisible = false
    clearError()
  }

  // MARK: - Dependencies

  struct Dependencies {
    var dataStore: @MainActor () -> PersistenceStore?
    var services: @MainActor () -> ServiceContainer?
    var connectedDevice: @MainActor () -> DeviceDTO?
    var bestAvailableLocation: @MainActor () -> CLLocation?
    var executeTrace: (@MainActor (_ hashWidth: TraceHashWidth, _ path: Data) async throws -> TraceExecutionResult)?
  }

  private var deps = Dependencies(
    dataStore: { nil },
    services: { nil },
    connectedDevice: { nil },
    bestAvailableLocation: { nil }
  )

  private var dataStore: PersistenceStore? {
    deps.dataStore()
  }

  private var services: ServiceContainer? {
    deps.services()
  }

  private var connectedDevice: DeviceDTO? {
    deps.connectedDevice()
  }

  private var bestAvailableLocation: CLLocation? {
    deps.bestAvailableLocation()
  }

  // MARK: - Computed Properties

  /// Full path data: outbound + optional mirrored return (minus last hop to avoid duplicate)
  var fullPathData: Data {
    let outbound = outboundPath.map(\.hashBytes)
    guard !outbound.isEmpty else { return Data() }

    if autoReturnPath {
      return Data((outbound + SavedPathCodec.mirroredReturn(of: outbound)).flatMap(\.self))
    } else {
      return Data(outbound.flatMap(\.self))
    }
  }

  /// Full path as byte array for backward compatibility
  var fullPathBytes: [UInt8] {
    Array(fullPathData)
  }

  /// Per-trace hash width override. `nil` follows the radio's configured `pathHashMode`.
  var traceHashWidth: TraceHashWidth?

  /// Effective trace hash width. A 3-byte routing mode has no trace equivalent, so it falls back to 1 byte.
  var effectiveTraceHashWidth: TraceHashWidth {
    if let traceHashWidth { return traceHashWidth }
    guard let mode = connectedDevice?.pathHashMode,
          let routingWidth = RoutingHashWidth(pathHashMode: mode) else {
      return .oneByte
    }
    switch routingWidth {
    case .oneByte: return .oneByte
    case .twoByte: return .twoByte
    case .threeByte: return .oneByte
    }
  }

  var hashSize: Int {
    effectiveTraceHashWidth.byteCount
  }

  /// Comma-separated path string for display/copy, chunked by hash size
  var fullPathString: String {
    let data = fullPathData
    let size = outboundPath.first?.hashBytes.count ?? hashSize
    return stride(from: 0, to: data.count, by: size).map { start in
      let end = min(start + size, data.count)
      return data[start..<end].uppercaseHexString()
    }.joined(separator: ",")
  }

  /// Can run trace if path has at least one hop and not currently running
  var canRunTraceWhenConnected: Bool {
    !outboundPath.isEmpty && !isRunning
  }

  /// Can save path if result is successful and path hasn't changed since trace ran
  var canSavePath: Bool {
    if batchEnabled {
      guard !completedResults.isEmpty, let firstSuccess = successfulResults.first else { return false }
      return fullPathBytes == firstSuccess.tracedPathBytes && hashSize == firstSuccess.hashSize
    } else {
      guard let result, result.success else { return false }
      return fullPathBytes == result.tracedPathBytes && hashSize == result.hashSize
    }
  }

  // MARK: - Distance Calculation

  /// Total path distance in meters, using a priority cascade:
  /// 1. Full path (including device legs) if device has location
  /// 2. Intermediate repeaters only if device lacks location
  /// 3. Nil if fewer than 2 hops with valid location
  var totalPathDistance: Double? {
    guard let result, result.success, result.hops.count >= 2 else { return nil }

    // Priority 1: Full path including device legs
    if let fullDistance = calculateDistance(for: result.hops) {
      return fullDistance
    }

    // Priority 2: Intermediate repeaters only (device has no location)
    let repeaters = result.hops.filter { !$0.isStartNode && !$0.isEndNode }
    return calculateDistance(for: repeaters)
  }

  /// Calculate total distance for a sequence of hops, or nil if any lacks location
  private func calculateDistance(for hops: [TraceHop]) -> Double? {
    guard hops.count >= 2 else { return nil }

    var totalMeters: Double = 0

    for index in 0..<(hops.count - 1) {
      let current = hops[index]
      let next = hops[index + 1]

      guard current.hasLocation, next.hasLocation,
            let curLat = current.latitude, let curLon = current.longitude,
            let nextLat = next.latitude, let nextLon = next.longitude else {
        return nil
      }

      let from = CLLocation(latitude: curLat, longitude: curLon)
      let to = CLLocation(latitude: nextLat, longitude: nextLon)
      totalMeters += from.distance(from: to)
    }

    return totalMeters
  }

  /// Names of intermediate repeaters that lack location data
  var repeatersWithoutLocation: [String] {
    guard let result else { return [] }

    return result.hops
      .filter { !$0.isStartNode && !$0.isEndNode && !$0.hasLocation }
      .map { $0.resolvedName ?? $0.hashDisplayString ?? "Unknown" }
  }

  /// Whether the distance calculation used intermediate-only fallback (device has no location)
  var isDistanceUsingFallback: Bool {
    guard let result, result.success, totalPathDistance != nil, let startNode = result.hops.first, let endNode = result.hops.last else { return false }

    // If device nodes lack location, we used the intermediate-only fallback
    return !startNode.hasLocation || !endNode.hasLocation
  }

  // MARK: - Configuration

  /// Each provider is read live at its point of use; a provider returning
  /// `nil` mirrors a disconnected state, so unconfigured calls are no-ops.
  func configure(dependencies: Dependencies) {
    deps = dependencies
  }

  // MARK: - Error Handling

  func setError(_ message: String) {
    errorAutoClearTask?.cancel()
    errorAutoClearTask = nil

    errorMessage = message
    errorHapticTrigger += 1

    guard isWorkspaceVisible else { return }

    errorAutoClearTask = Task { @MainActor [weak self] in
      guard let self else { return }
      try? await clock.sleep(for: errorAutoClearDelay)
      guard !Task.isCancelled else { return }
      errorMessage = nil
    }
  }

  func clearError() {
    errorAutoClearTask?.cancel()
    errorAutoClearTask = nil
    errorMessage = nil
  }

  // MARK: - Hash Resolution

  /// Resolve hash bytes to the best matching node name (contacts first, then discovered)
  func resolveHashToName(_ hashBytes: Data) -> String? {
    resolveNode(for: hashBytes)?.resolvableName
  }

  private struct DirectoryResolvable: RepeaterResolvable {
    let entry: MeshNodeEntry
    var publicKey: Data {
      entry.publicKey
    }

    var latitude: Double {
      entry.coordinate?.latitude ?? 0
    }

    var longitude: Double {
      entry.coordinate?.longitude ?? 0
    }

    var hasLocation: Bool {
      entry.hasLocation
    }

    var lastAdvertTimestamp: UInt32 {
      entry.lastAdvertTimestamp
    }

    var recencyDate: Date {
      entry.lastHeard ?? .distantPast
    }

    var resolvableName: String {
      entry.displayName
    }
  }

  private func resolveNode(for hashBytes: Data) -> (any RepeaterResolvable)? {
    if let nodeDirectory,
       let match = RepeaterResolver.resolve(for: hashBytes, in: nodeDirectory, userLocation: bestAvailableLocation) {
      return DirectoryResolvable(entry: match.entry)
    }
    if let contact = RepeaterResolver.bestMatch(for: hashBytes, in: availableNodes, userLocation: bestAvailableLocation) {
      return contact
    }
    return RepeaterResolver.bestMatch(for: hashBytes, in: discoveredRepeaters, userLocation: bestAvailableLocation)
  }

  private func resolveNode(for hop: PathHop) -> (any RepeaterResolvable)? {
    if let nodeDirectory {
      if let key = hop.publicKey, let exact = nodeDirectory.entries.first(where: { $0.publicKey == key }) {
        return DirectoryResolvable(entry: exact)
      }
      if let match = RepeaterResolver.resolve(for: hop.hashBytes, in: nodeDirectory, userLocation: bestAvailableLocation) {
        return DirectoryResolvable(entry: match.entry)
      }
    }
    if let contact = RepeaterResolver.bestMatch(for: hop, in: availableNodes, userLocation: bestAvailableLocation) {
      return contact
    }
    return RepeaterResolver.bestMatch(for: hop, in: discoveredRepeaters, userLocation: bestAvailableLocation)
  }

  // MARK: - Data Loading

  /// Load contacts for name resolution and available repeaters
  func loadContacts(radioID: UUID) async {
    currentRadioID = radioID
    recentPublicKeys = recents.load(for: radioID)
    if connectedDevice?.supportsTraceHashSizeOverride != true {
      traceHashWidth = nil
    }
    clampOutboundPathIfNeeded()
    guard let dataStore else { return }
    do {
      let directory = try await dataStore.fetchMeshNodeDirectory(radioID: radioID)
      let contacts = try await dataStore.fetchContacts(radioID: radioID)
      nodeDirectory = directory
      allContacts = contacts
      availableRepeaters = contacts.filter { $0.nodeType == .repeater }
      availableRooms = contacts.filter { $0.nodeType == .room }
      discoveredRepeaters = directory.entries.compactMap { entry -> DiscoveredNodeDTO? in
        guard entry.nodeType == .repeater, let discoveredID = entry.discoveredNodeID else { return nil }
        return DiscoveredNodeDTO(
          id: discoveredID,
          radioID: entry.radioID,
          publicKey: entry.publicKey,
          name: entry.name,
          nodeType: entry.nodeType,
          lastHeard: entry.lastHeard ?? .distantPast,
          lastAdvertTimestamp: entry.lastAdvertTimestamp,
          latitude: entry.coordinate?.latitude ?? 0,
          longitude: entry.coordinate?.longitude ?? 0,
          outPathLength: entry.outPathLength,
          outPath: entry.outPath,
          inboundHopCount: entry.inboundHopCount,
          inboundHopAdvertTimestamp: entry.inboundHopAdvertTimestamp
        )
      }
    } catch {
      logger.error("Failed to load contacts: \(error.localizedDescription)")
      nodeDirectory = nil
      allContacts = []
      availableRepeaters = []
      availableRooms = []
      discoveredRepeaters = []
    }
  }

  // MARK: - Path Manipulation

  /// Add a node to the outbound path
  func addNode(_ node: some RepeaterResolvable) {
    clearError()
    if let hopLimit, outboundPath.count >= hopLimit { return }
    let hashBytes = Data(node.publicKey.prefix(hashSize))
    let hop = PathHop(hashBytes: hashBytes, publicKey: node.publicKey, resolvedName: node.resolvableName)
    outboundPath.append(hop)
    activeSavedPath = nil
    result = nil
  }

  private func resolveUniqueNode(for hashBytes: Data, requiredPrefixLength: Int) -> (any RepeaterResolvable)? {
    guard !hashBytes.isEmpty else { return nil }
    let candidates: [any RepeaterResolvable] = if let nodeDirectory {
      nodeDirectory.entries.map { DirectoryResolvable(entry: $0) }
    } else {
      availableNodes + discoveredRepeaters
    }
    var matched: (any RepeaterResolvable)?
    for candidate in candidates {
      guard candidate.publicKey.count >= requiredPrefixLength,
            candidate.publicKey.prefix(hashBytes.count) == hashBytes else { continue }
      if let existing = matched, existing.publicKey != candidate.publicKey {
        return nil
      }
      matched = candidate
    }
    return matched
  }

  /// Apply a per-trace hash size override and rebuild every hop to a uniform
  /// width from authentic public-key prefixes. Key-less hops are resolved
  /// uniquely against known nodes first; if any hop still lacks enough authentic
  /// prefix bytes, the width change is refused rather than zero-padded.
  func setTraceHashWidth(_ width: TraceHashWidth) {
    let size = width.byteCount
    var updatedPath: [PathHop] = []
    updatedPath.reserveCapacity(outboundPath.count)

    for var hop in outboundPath {
      if hop.publicKey == nil, hop.hashBytes.count < size {
        if let match = resolveUniqueNode(for: hop.hashBytes, requiredPrefixLength: size) {
          hop.publicKey = match.publicKey
          hop.resolvedName = hop.resolvedName ?? match.resolvableName
        } else {
          setError(L10n.Contacts.Contacts.PathManagement.Error.hopResizeRequired)
          return
        }
      }
      let source = hop.publicKey ?? hop.hashBytes
      guard source.count >= size else {
        setError(L10n.Contacts.Contacts.PathManagement.Error.hopResizeRequired)
        return
      }
      hop.hashBytes = Data(source.prefix(size))
      updatedPath.append(hop)
    }

    clearError()
    traceHashWidth = width
    outboundPath = updatedPath
    clampOutboundPathIfNeeded()
    activeSavedPath = nil
    result = nil
  }

  /// Parse comma-separated hex codes and add matching repeaters to the path.
  /// Shares ``HopCodeParser`` with the bulk-add preview so the two never diverge.
  @discardableResult
  func addRepeatersFromCodes(_ input: String) -> CodeInputResult {
    var result = CodeInputResult()
    for entry in classifyCodes(input) {
      switch entry.status {
      case let .willAdd(hop):
        outboundPath.append(hop)
        if let publicKey = hop.publicKey { recordRecent(publicKey) }
        result.added.append(entry.code)
      case .alreadyInPath: result.alreadyInPath.append(entry.code)
      case .notFound: result.notFound.append(entry.code)
      case .invalidFormat: result.invalidFormat.append(entry.code)
      case .pathFull: break
      }
    }

    // Clear saved path reference if we added anything
    if !result.added.isEmpty {
      activeSavedPath = nil
      self.result = nil
      clearError()
    }

    return result
  }

  /// Remove a repeater from the path
  func removeRepeater(at index: Int) {
    clearError()
    guard outboundPath.indices.contains(index) else { return }
    outboundPath.remove(at: index)
    activeSavedPath = nil
    result = nil
  }

  /// Move a repeater within the path
  func moveRepeater(from source: IndexSet, to destination: Int) {
    clearError()
    outboundPath.move(fromOffsets: source, toOffset: destination)
    activeSavedPath = nil
    result = nil
  }

  /// Copy full path string to clipboard
  func copyPathToClipboard() {
    UIPasteboard.general.string = fullPathString
  }

  /// Generate a default name from the path (e.g., "Tower → ... → Ridge")
  func generatePathName() -> String {
    let names = outboundPath.compactMap(\.resolvedName)
    switch names.count {
    case 0:
      return L10n.Contacts.Contacts.PathName.prefix(String(fullPathString.prefix(8)))
    case 1:
      return names[0]
    case 2:
      return L10n.Contacts.Contacts.PathName.twoEndpoints(names[0], names[1])
    default:
      return L10n.Contacts.Contacts.PathName.multipleEndpoints(names[0], names[names.count - 1])
    }
  }

  /// Extract SNR values from intermediate hops (excluding start and end nodes)
  private func extractHopsSNR(from result: TraceResult) -> [Double] {
    result.hops
      .filter { !$0.isStartNode && !$0.isEndNode }
      .map(\.snr)
  }

  /// Save the current path with the given name
  /// - Returns: `true` if save succeeded, `false` otherwise
  @discardableResult
  func savePath(name: String) async -> Bool {
    guard let radioID = connectedDevice?.radioID,
          let dataStore else { return false }

    // For batch mode, save all completed results
    if batchEnabled, !completedResults.isEmpty {
      guard let firstSuccess = successfulResults.first else { return false }

      // Create initial run from first successful result
      let initialRun = TracePathRunDTO(
        id: UUID(),
        date: Date(),
        success: true,
        roundTripMs: firstSuccess.durationMs,
        hopsSNR: extractHopsSNR(from: firstSuccess)
      )

      do {
        let savedPath = try await dataStore.createSavedTracePath(
          radioID: radioID,
          name: name,
          pathBytes: Data(firstSuccess.tracedPathBytes),
          hashWidth: firstSuccess.hashWidth,
          isAutoReturn: firstSuccess.isAutoReturn,
          initialRun: initialRun
        )

        // Append remaining results as additional runs
        for (index, batchResult) in completedResults.enumerated() {
          // Skip the first successful result (already saved as initial)
          if batchResult.id == firstSuccess.id { continue }

          let run = TracePathRunDTO(
            id: UUID(),
            date: Date().addingTimeInterval(Double(index)),
            success: batchResult.success,
            roundTripMs: batchResult.durationMs,
            hopsSNR: extractHopsSNR(from: batchResult)
          )
          try await dataStore.appendTracePathRun(pathID: savedPath.id, run: run)
        }

        // Refresh to get all runs
        if let updated = try await dataStore.fetchSavedTracePath(id: savedPath.id) {
          activeSavedPath = updated
        }
        logger.info("Saved batch path: \(name) with \(self.completedResults.count) runs")
        return true
      } catch {
        logger.error("Failed to save batch path: \(error.localizedDescription)")
        return false
      }
    }

    // Single trace mode (original behavior)
    guard let result, result.success else { return false }

    let initialRun = TracePathRunDTO(
      id: UUID(),
      date: Date(),
      success: true,
      roundTripMs: result.durationMs,
      hopsSNR: extractHopsSNR(from: result)
    )

    do {
      let savedPath = try await dataStore.createSavedTracePath(
        radioID: radioID,
        name: name,
        pathBytes: Data(result.tracedPathBytes),
        hashWidth: result.hashWidth,
        isAutoReturn: result.isAutoReturn,
        initialRun: initialRun
      )
      activeSavedPath = savedPath
      logger.info("Saved path: \(name)")
      return true
    } catch {
      logger.error("Failed to save path: \(error.localizedDescription)")
      return false
    }
  }

  private enum SavedPathCodec {
    static func mirroredReturn(of outbound: [Data]) -> [Data] {
      Array(outbound.reversed().dropFirst())
    }

    static func hopHashes(from pathBytes: Data, hashSize: Int) -> [Data] {
      stride(from: 0, to: pathBytes.count, by: hashSize).map { start in
        let end = min(start + hashSize, pathBytes.count)
        return Data(pathBytes[start..<end])
      }
    }
  }

  /// Load a saved path into the builder
  func loadSavedPath(_ savedPath: SavedTracePathDTO) {
    defer { savedPathLoadVersion += 1 }
    outboundPath.removeAll()
    result = nil

    let fullPath = savedPath.pathBytes
    let width = savedPath.hashWidth
    let size = width.byteCount
    guard !fullPath.isEmpty else { return }

    if connectedDevice?.supportsTraceHashSizeOverride == true {
      traceHashWidth = width
    } else {
      traceHashWidth = nil
    }

    let hops = SavedPathCodec.hopHashes(from: fullPath, hashSize: size)
    autoReturnPath = savedPath.isAutoReturn
    let outboundCount: Int = if savedPath.isAutoReturn, !hops.count.isMultiple(of: 2) {
      (hops.count + 1) / 2
    } else {
      hops.count
    }

    for hashBytes in hops.prefix(outboundCount) {
      let match = resolveNode(for: hashBytes)
      outboundPath.append(PathHop(
        hashBytes: hashBytes,
        publicKey: match?.publicKey,
        resolvedName: match?.resolvableName
      ))
    }

    activeSavedPath = savedPath
    clampOutboundPathIfNeeded()
    logger.info("Loaded saved path: \(savedPath.name) with \(self.outboundPath.count) hops")
  }

  /// Clear the path (resets to empty state)
  func clearPath() {
    clearError()
    activeSavedPath = nil
    outboundPath.removeAll()
    result = nil
    traceHashWidth = nil
  }

  /// Clear active saved path reference if it matches the deleted path
  func handleSavedPathDeleted(id: UUID) {
    guard activeSavedPath?.id == id else { return }
    activeSavedPath = nil
    logger.info("Cleared active saved path reference after deletion")
  }

  /// Find a saved path matching the current path bytes
  /// Returns the most recently used match if multiple exist
  private func findMatchingSavedPath() async -> SavedTracePathDTO? {
    guard let radioID = connectedDevice?.radioID,
          let dataStore else { return nil }

    let pathBytes = fullPathBytes
    guard !pathBytes.isEmpty else { return nil }

    do {
      let savedPaths = try await dataStore.fetchSavedTracePaths(radioID: radioID)
      let matches = savedPaths.filter { $0.pathHashBytes == pathBytes }

      // Return most recently used (by latest run date)
      return matches.max { path1, path2 in
        let date1 = path1.runs.map(\.date).max() ?? .distantPast
        let date2 = path2.runs.map(\.date).max() ?? .distantPast
        return date1 < date2
      }
    } catch {
      logger.error("Failed to fetch saved paths for matching: \(error.localizedDescription)")
      return nil
    }
  }

  // MARK: - Trace Execution

  func startTrace() {
    cancelExecution()
    let ticket = executionEpoch.ticket()
    executionTask = Task { @MainActor [weak self] in
      guard let self else { return }
      if self.batchEnabled {
        await self.runBatchTrace(ticket: ticket)
      } else {
        await self.runTrace(ticket: ticket)
      }
      guard ticket.isCurrent(in: self.executionEpoch) else { return }
      self.executionTask = nil
    }
  }

  func runTrace() async {
    await runTrace(ticket: executionEpoch.ticket())
  }

  private func runTrace(ticket: Epoch.Ticket) async {
    guard isCurrent(ticket), canSendTrace, !outboundPath.isEmpty else { return }

    resultID = nil
    clearError()

    if activeSavedPath == nil, let matchedPath = await findMatchingSavedPath() {
      guard isCurrent(ticket) else { return }
      activeSavedPath = matchedPath
      logger.info("Matched path to saved path: \(matchedPath.name)")
    }
    guard isCurrent(ticket) else { return }

    isRunning = true
    result = nil
    await executeSingleTrace(ticket: ticket, isBatch: false)
  }

  // MARK: - Batch Trace Execution

  func runBatchTrace() async {
    await runBatchTrace(ticket: executionEpoch.ticket())
  }

  private func runBatchTrace(ticket: Epoch.Ticket) async {
    guard batchEnabled else {
      await runTrace(ticket: ticket)
      return
    }

    clearBatchState()
    batchCancelled = false
    resultID = nil
    clearError()

    guard isCurrent(ticket), canSendTrace, !outboundPath.isEmpty else { return }

    if activeSavedPath == nil, let matchedPath = await findMatchingSavedPath() {
      guard isCurrent(ticket) else { return }
      activeSavedPath = matchedPath
      logger.info("Matched path to saved path: \(matchedPath.name)")
    }
    guard isCurrent(ticket) else { return }

    isRunning = true
    result = nil

    for traceIndex in 1...batchSize {
      guard isCurrent(ticket), !batchCancelled else { break }

      currentTraceIndex = traceIndex
      await executeSingleTrace(ticket: ticket, isBatch: true)
      guard isCurrent(ticket) else { return }

      if let latestResult = completedResults.last, latestResult.success {
        if successCount == 1 {
          result = latestResult
          resultID = UUID()
          resultDismissedWhileVisible = false
          presentedSuccessID = nil
        } else {
          result = latestResult
        }
      }

      if traceIndex < batchSize {
        guard isCurrent(ticket), !batchCancelled else { break }
        try? await clock.sleep(for: .milliseconds(Self.interTraceBufferMs))
        guard isCurrent(ticket), !batchCancelled else { break }
      }
    }

    guard isCurrent(ticket) else { return }

    isRunning = false
    currentTraceIndex = 0

    if isBatchComplete, successCount == 0 {
      setError(L10n.Contacts.Contacts.Trace.Error.allFailed(batchSize))
    }
  }

  private func executeSingleTrace(ticket: Epoch.Ticket, isBatch: Bool) async {
    guard isCurrent(ticket) else { return }
    let path = fullPathBytes
    let width = effectiveTraceHashWidth
    let traceHashSize = width.byteCount
    let isAutoReturn = autoReturnPath

    do {
      let output = try await performExecuteTrace(hashWidth: width, path: Data(path))
      guard isCurrent(ticket) else { return }
      switch output {
      case let .traceData(traceInfo, roundTripMs):
        applyTraceSuccess(
          traceInfo,
          durationMs: roundTripMs,
          tracedPathBytes: path,
          hashSize: traceHashSize,
          isAutoReturn: isAutoReturn,
          isBatch: isBatch,
          ticket: ticket
        )
      case .snrObserved:
        applyTraceTimeout(path: path, hashSize: traceHashSize, isAutoReturn: isAutoReturn, isBatch: isBatch, ticket: ticket)
      }
    } catch is CancellationError {
      return
    } catch MeshCoreError.timeout {
      guard isCurrent(ticket) else { return }
      applyTraceTimeout(path: path, hashSize: traceHashSize, isAutoReturn: isAutoReturn, isBatch: isBatch, ticket: ticket)
    } catch MeshCoreError.notConnected {
      guard isCurrent(ticket) else { return }
      applyTraceError(
        message: MeshCoreError.notConnected.userFacingMessage,
        path: path,
        hashSize: traceHashSize,
        isAutoReturn: isAutoReturn,
        isBatch: isBatch,
        ticket: ticket
      )
    } catch {
      guard isCurrent(ticket) else { return }
      logger.error("Failed to send trace: \(error.localizedDescription)")
      applyTraceError(
        message: L10n.Contacts.Contacts.Trace.Error.sendFailed,
        path: path,
        hashSize: traceHashSize,
        isAutoReturn: isAutoReturn,
        isBatch: isBatch,
        ticket: ticket
      )
    }
  }

  private var canSendTrace: Bool {
    deps.executeTrace != nil || services != nil
  }

  private func isCurrent(_ ticket: Epoch.Ticket) -> Bool {
    ticket.isCurrent(in: executionEpoch) && !Task.isCancelled
  }

  private func performExecuteTrace(hashWidth: TraceHashWidth, path: Data) async throws -> TraceExecutionResult {
    if let executeTrace = deps.executeTrace {
      return try await executeTrace(hashWidth, path)
    }
    guard let services else {
      throw MeshCoreError.notConnected
    }
    return try await services.executeTrace(hashWidth: hashWidth, path: path, mode: .pathTrace)
  }

  private func applyTraceTimeout(path: [UInt8], hashSize: Int, isAutoReturn: Bool, isBatch: Bool, ticket: Epoch.Ticket) {
    if isBatch {
      logger.warning("Batch trace timeout")
      completedResults.append(TraceResult.timeout(attemptedPath: path, hashSize: hashSize, isAutoReturn: isAutoReturn))
    } else {
      logger.warning("Trace timeout")
      setError(L10n.Contacts.Contacts.Trace.Error.noResponse)
      isRunning = false
    }
    recordFailedRun(ticket: ticket)
  }

  private func applyTraceError(
    message: String,
    path: [UInt8],
    hashSize: Int,
    isAutoReturn: Bool,
    isBatch: Bool,
    ticket: Epoch.Ticket
  ) {
    if isBatch {
      completedResults.append(
        TraceResult.sendFailed(
          L10n.Contacts.Contacts.Trace.Error.sendFailed,
          attemptedPath: path,
          hashSize: hashSize,
          isAutoReturn: isAutoReturn
        )
      )
    } else {
      setError(message)
      isRunning = false
    }
    recordFailedRun(ticket: ticket)
  }

  private func recordFailedRun(ticket: Epoch.Ticket) {
    guard ticket.isCurrent(in: executionEpoch), let savedPath = activeSavedPath else { return }

    let failedRun = TracePathRunDTO(
      id: UUID(),
      date: Date(),
      success: false,
      roundTripMs: 0,
      hopsSNR: []
    )
    appendRunIfCurrent(ticket: ticket, pathID: savedPath.id, run: failedRun)
  }

  private func appendRunIfCurrent(ticket: Epoch.Ticket, pathID: UUID, run: TracePathRunDTO) {
    guard ticket.isCurrent(in: executionEpoch), dataStore != nil else { return }
    Task { @MainActor [weak self] in
      guard let self, ticket.isCurrent(in: self.executionEpoch), let dataStore = self.dataStore else { return }
      do {
        try await dataStore.appendTracePathRun(pathID: pathID, run: run)
        guard ticket.isCurrent(in: self.executionEpoch) else { return }
        if let updated = try await dataStore.fetchSavedTracePath(id: pathID) {
          self.activeSavedPath = updated
        }
      } catch {
        logger.error("Failed to record run: \(error.localizedDescription)")
      }
    }
  }

  func cancelBatchTrace() {
    cancelExecution()
  }

  func cancelExecution() {
    executionEpoch.bump()
    batchCancelled = true
    executionTask?.cancel()
    executionTask = nil
    isRunning = false
    currentTraceIndex = 0
  }

  func buildTraceResult(
    from traceInfo: TraceInfo,
    durationMs: Int,
    tracedPathBytes: [UInt8],
    hashSize: Int,
    isAutoReturn: Bool = false
  ) -> TraceResult {
    var hops: [TraceHop] = []
    let deviceName = connectedDevice?.nodeName ?? L10n.Contacts.Contacts.Results.Hop.myDevice
    let path = traceInfo.path

    let deviceLocation = bestAvailableLocation
    let deviceLat = deviceLocation?.coordinate.latitude
    let deviceLon = deviceLocation?.coordinate.longitude

    hops.append(TraceHop(
      hashBytes: nil,
      resolvedName: deviceName,
      snr: 0,
      isStartNode: true,
      isEndNode: false,
      latitude: deviceLat,
      longitude: deviceLon
    ))

    var endSnr: Double = 0
    for entry in path {
      switch entry {
      case let .intermediate(hopHash, snr):
        let resolvedName: String?
        var latitude: Double?
        var longitude: Double?

        if let bytes = hopHash, !bytes.isEmpty {
          let matchingHop = outboundPath.first(where: { $0.hashBytes == bytes })
          let match = matchingHop.flatMap { resolveNode(for: $0) } ?? resolveNode(for: bytes)

          if let match {
            resolvedName = match.resolvableName
            if match.hasLocation {
              latitude = match.latitude
              longitude = match.longitude
            }
          } else {
            resolvedName = matchingHop?.resolvedName
          }
        } else {
          resolvedName = nil
        }

        hops.append(TraceHop(
          hashBytes: hopHash,
          resolvedName: resolvedName,
          snr: snr,
          isStartNode: false,
          isEndNode: false,
          latitude: latitude,
          longitude: longitude
        ))
      case let .localReceiverSnr(snr):
        endSnr = snr
      }
    }

    hops.append(TraceHop(
      hashBytes: nil,
      resolvedName: deviceName,
      snr: endSnr,
      isStartNode: false,
      isEndNode: true,
      latitude: deviceLat,
      longitude: deviceLon
    ))

    return TraceResult(
      hops: hops,
      durationMs: durationMs,
      success: true,
      errorMessage: nil,
      tracedPathBytes: tracedPathBytes,
      hashSize: hashSize,
      isAutoReturn: isAutoReturn
    )
  }

  private func applyTraceSuccess(
    _ traceInfo: TraceInfo,
    durationMs: Int,
    tracedPathBytes: [UInt8],
    hashSize: Int,
    isAutoReturn: Bool,
    isBatch: Bool,
    ticket: Epoch.Ticket
  ) {
    let traceResult = buildTraceResult(
      from: traceInfo,
      durationMs: durationMs,
      tracedPathBytes: tracedPathBytes,
      hashSize: hashSize,
      isAutoReturn: isAutoReturn
    )
    result = traceResult

    if isBatch {
      completedResults.append(traceResult)
    } else {
      resultID = UUID()
      resultDismissedWhileVisible = false
      presentedSuccessID = nil
      isRunning = false
    }

    if let savedPath = activeSavedPath, dataStore != nil {
      let hopsSNR = traceResult.hops
        .filter { !$0.isStartNode && !$0.isEndNode }
        .map(\.snr)
      let runDTO = TracePathRunDTO(
        id: UUID(),
        date: Date(),
        success: true,
        roundTripMs: durationMs,
        hopsSNR: hopsSNR
      )

      appendRunIfCurrent(ticket: ticket, pathID: savedPath.id, run: runDTO)
    }

    logger.info("Trace completed: \(traceResult.hops.count) hops, \(durationMs)ms")
  }
}

// MARK: - HopPickerSource

extension TracePathViewModel: HopPickerSource {
  private static let maxTotalHops = 63
  private static let traceReplyHeaderBytes = 13

  var currentHopCount: Int {
    outboundPath.count
  }

  /// Caps trace hops at 63 and fits `onTraceRecv` (`13 + hops * (hashSize + 1)`) within `ProtocolLimits.maxFrameSize`.
  var hopLimit: Int? {
    let maxTotal = min(Self.maxTotalHops, (ProtocolLimits.maxFrameSize - Self.traceReplyHeaderBytes) / (hashSize + 1))
    return autoReturnPath ? (maxTotal + 1) / 2 : maxTotal
  }

  private func clampOutboundPathIfNeeded() {
    guard let hopLimit, outboundPath.count > hopLimit else { return }
    outboundPath = Array(outboundPath.prefix(hopLimit))
    activeSavedPath = nil
    result = nil
  }

  func appendHop(_ node: some RepeaterResolvable) {
    addNode(node)
    recordRecent(node.publicKey)
  }

  func addCodes(_ input: String) -> CodeInputResult {
    addRepeatersFromCodes(input)
  }

  func classifyCodes(_ input: String) -> [HopCodeClassification] {
    let existing = Set(outboundPath.map(\.hashBytes))
    let remaining = hopLimit.map { max(0, $0 - outboundPath.count) }
    return HopCodeParser.classify(
      input: input,
      hashSize: hashSize,
      existingHashes: existing,
      remainingCapacity: remaining
    ) { hash in
      guard let match = resolveNode(for: hash) else { return nil }
      return (match.publicKey, match.resolvableName)
    }
  }

  func adoptHashSize(forPastedCodes input: String) {
    guard connectedDevice?.supportsTraceHashSizeOverride == true,
          let width = Self.inferredTraceHashWidth(from: input),
          width != effectiveTraceHashWidth else { return }
    setTraceHashWidth(width)
  }

  static func inferredTraceHashWidth(from input: String) -> TraceHashWidth? {
    let tokens = input
      .split(separator: ",")
      .map { $0.trimmingCharacters(in: .whitespaces) }
      .filter { !$0.isEmpty }
    guard !tokens.isEmpty else { return nil }

    var width: Int?
    for token in tokens {
      guard token.count.isMultiple(of: 2), token.allSatisfy(\.isHexDigit) else { return nil }
      let bytes = token.count / 2
      if let width, width != bytes { return nil }
      width = bytes
    }
    guard let bytes = width else { return nil }
    return TraceHashWidth(rawValue: UInt8(clamping: bytes))
  }

  func recordRecent(_ publicKey: Data) {
    guard let radioID = currentRadioID else { return }
    recentPublicKeys = recents.record(publicKey, into: recentPublicKeys, for: radioID)
  }
}
