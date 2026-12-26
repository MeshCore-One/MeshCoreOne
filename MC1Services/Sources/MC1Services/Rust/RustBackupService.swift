import Darwin
import Foundation
internal import MC1FFIBindings
import os
import Synchronization

public enum RustBackupFailureReason: Error, LocalizedError, Sendable, Equatable {
  case diskFull
  case radioConnected
  case deviceLocked
  case radioErasePending
  case storageError(String)

  public var errorDescription: String? {
    switch self {
    case .diskFull:
      "Not enough storage space is available on this device."
    case .radioConnected:
      "Disconnect from the active radio before importing a backup."
    case .deviceLocked:
      "Unlock the device before exporting or importing a backup."
    case .radioErasePending:
      "Finish erasing the pending radio before exporting or importing a backup."
    case let .storageError(detail):
      detail
    }
  }
}

public struct RustBackupPreview: Sendable, Equatable {
  public let version: Int
  public let exportDate: Date
  public let appVersion: String
  public let appBuild: String
  public let manifest: BackupManifest
  public let userDefaults: BackupUserDefaults?

  public init(
    version: Int,
    exportDate: Date,
    appVersion: String,
    appBuild: String,
    manifest: BackupManifest,
    userDefaults: BackupUserDefaults?
  ) {
    self.version = version
    self.exportDate = exportDate
    self.appVersion = appVersion
    self.appBuild = appBuild
    self.manifest = manifest
    self.userDefaults = userDefaults
  }
}

public struct RustImportedDeviceSummary: Sendable, Equatable {
  public let radioID: UUID
  public let nodeName: String

  public init(radioID: UUID, nodeName: String) {
    self.radioID = radioID
    self.nodeName = nodeName
  }
}

public final class RustStagedBackup: Sendable {
  public let preview: RustBackupPreview
  private let handle: Mutex<FfiStagedBackup?>

  init(staged: FfiStagedBackup, preview: RustBackupPreview) {
    self.preview = preview
    handle = Mutex(staged)
  }

  deinit {
    discard()
  }

  public var isConsumed: Bool {
    handle.withLock { $0 == nil }
  }

  public func discard() {
    let staged = handle.withLock { current -> FfiStagedBackup? in
      defer { current = nil }
      return current
    }
    staged?.cancel()
  }

  func take() throws -> FfiStagedBackup {
    let staged = handle.withLock { current -> FfiStagedBackup? in
      defer { current = nil }
      return current
    }
    guard let staged else {
      throw AppBackupError.importFailed(
        underlying: RustBackupFailureReason.storageError("Staged backup has already been committed or discarded.")
      )
    }
    return staged
  }
}

public final class RustBackupService: Sendable {
  private static let ioChunkSize = 64 * 1024
  private let host: RustRuntimeHost
  private let logger = PersistentLogger(subsystem: "com.mc1", category: "RustBackupService")
  private let coordinationQueue = DispatchQueue(
    label: "com.mc1.rust.backup.coordinator",
    qos: .userInitiated
  )

  public init(host: RustRuntimeHost) {
    self.host = host
  }

  public nonisolated(nonsending) func export(
    defaults: UserDefaults = .standard,
    appVersion: String? = nil,
    appBuild: String? = nil,
    exportDate: Date = .now
  ) async throws -> ExportResult {
    nonisolated(unsafe) let threadSafeDefaults = defaults
    return try await withStagedExportFile(
      defaults: threadSafeDefaults,
      appVersion: appVersion,
      appBuild: appBuild,
      exportDate: exportDate
    ) { stagingURL, manifest in
      let data = try Data(contentsOf: stagingURL)
      logger.info("Rust backup exported: \(data.count) bytes compressed")
      return ExportResult(data: data, manifest: manifest)
    }
  }

  public func stageImport(from url: URL) async throws -> RustStagedBackup {
    let stagingCopyURL = host.paths.stagingDirectory
      .appendingPathComponent("import-\(UUID().uuidString).mc1backup")
    defer { try? FileManager.default.removeItem(at: stagingCopyURL) }

    do {
      try await host.withBackgroundCancelToken { [self] token in
        try await copySecurityScopedFileToStaging(
          from: url,
          to: stagingCopyURL,
          cancelToken: token
        )
      }
      return try await stageFromLocalStagingPath(stagingCopyURL.path)
    } catch is CancellationError {
      throw CancellationError()
    } catch {
      throw Self.mapImportError(error)
    }
  }

  public func stageImport(data: Data) async throws -> RustStagedBackup {
    guard data.count <= maxBackupCompressedBytes else {
      throw AppBackupError.fileTooLarge(
        actualBytes: data.count,
        maxBytes: maxBackupCompressedBytes
      )
    }
    let stagingCopyURL = host.paths.stagingDirectory
      .appendingPathComponent("import-data-\(UUID().uuidString).mc1backup")
    defer { try? FileManager.default.removeItem(at: stagingCopyURL) }

    do {
      try data.write(to: stagingCopyURL, options: .atomic)
      return try await stageFromLocalStagingPath(stagingCopyURL.path)
    } catch is CancellationError {
      throw CancellationError()
    } catch {
      throw Self.mapImportError(error)
    }
  }

  @discardableResult
  public nonisolated(nonsending) func commitImport(
    _ staged: RustStagedBackup,
    defaults: UserDefaults = .standard
  ) async throws -> (result: ImportResult, restoredDevices: [RustImportedDeviceSummary]) {
    let backupUserDefaults = staged.preview.userDefaults
    let localSnapshot = BackupUserDefaults.snapshot(from: defaults).ffiValue
    let nowUnix = host.clock.unixSeconds()

    do {
      let ffiStaged = try staged.take()
      defer { ffiStaged.cancel() }
      let ffiResult = try await host.runCancellableBackup { runtime, cancel in
        try runtime.commitStagedBackup(
          staged: ffiStaged,
          nowUnix: nowUnix,
          localUserDefaults: localSnapshot,
          cancel: cancel
        )
      }

      var result = ImportResult(ffi: ffiResult)
      if let backupUserDefaults {
        let addedKeys = backupUserDefaults.restore(to: defaults)
        result.userDefaultsRestored = !addedKeys.isEmpty
      } else {
        result.userDefaultsRestored = false
      }

      let restoredDevices = ffiResult.restoredDevices.compactMap(RustImportedDeviceSummary.init(ffi:))
      logger.info(
        "Rust backup import complete: \(result.totalInserted) inserted, \(result.totalMerged) merged, \(result.totalSkipped) skipped"
      )
      return (result, restoredDevices)
    } catch is CancellationError {
      throw CancellationError()
    } catch {
      throw Self.mapImportError(error)
    }
  }

  private func stageFromLocalStagingPath(_ path: String) async throws -> RustStagedBackup {
    let ffiStaged = try await host.runCancellableBackup { runtime, cancel in
      try runtime.stageBackupFromPath(path: path, cancel: cancel)
    }
    let preview = RustBackupPreview(ffi: ffiStaged.manifest())
    return RustStagedBackup(staged: ffiStaged, preview: preview)
  }

  private func withStagedExportFile<T: Sendable>(
    defaults: UserDefaults,
    appVersion: String?,
    appBuild: String?,
    exportDate: Date,
    consume: @Sendable (URL, BackupManifest) async throws -> T
  ) async throws -> T {
    let stagingURL = host.paths.stagingDirectory
      .appendingPathComponent("export-\(UUID().uuidString).mc1backup")
    defer { try? FileManager.default.removeItem(at: stagingURL) }

    let resolvedVersion = appVersion ?? Bundle.main.appVersion
    let resolvedBuild = appBuild ?? Bundle.main.appBuild
    let defaultsSnapshot = BackupUserDefaults.snapshot(from: defaults).ffiValue
    let exportEpoch = exportDate.timeIntervalSince1970

    do {
      let ffiManifest = try await host.runCancellableBackup { runtime, cancel in
        try runtime.exportBackupToPath(
          outputPath: stagingURL.path,
          exportDate: exportEpoch,
          appVersion: resolvedVersion,
          appBuild: resolvedBuild,
          userDefaults: defaultsSnapshot,
          cancel: cancel
        )
      }
      let manifest = BackupManifest(ffi: ffiManifest.manifest)
      return try await consume(stagingURL, manifest)
    } catch is CancellationError {
      throw CancellationError()
    } catch {
      throw Self.mapExportError(error)
    }
  }

  private func copySecurityScopedFileToStaging(
    from sourceURL: URL,
    to stagingURL: URL,
    cancelToken: FfiCancelToken
  ) async throws {
    try await runOnCoordinationQueue {
      if cancelToken.isCancelled() {
        throw CancellationError()
      }

      let accessed = sourceURL.startAccessingSecurityScopedResource()
      defer {
        if accessed {
          sourceURL.stopAccessingSecurityScopedResource()
        }
      }

      let coordinator = NSFileCoordinator(filePresenter: nil)
      var coordinatorError: NSError?
      var copyError: (any Error)?

      coordinator.coordinate(
        readingItemAt: sourceURL,
        options: [],
        error: &coordinatorError
      ) { coordinatedURL in
        do {
          try Self.streamCopyImportToStaging(
            fromPath: coordinatedURL.path,
            toPath: stagingURL.path,
            cancelToken: cancelToken
          )
        } catch {
          copyError = error
        }
      }

      if let copyError {
        throw copyError
      }
      if let coordinatorError {
        throw coordinatorError
      }
    }
  }

  private func runOnCoordinationQueue<T: Sendable>(
    _ work: @escaping @Sendable () throws -> T
  ) async throws -> T {
    try await withCheckedThrowingContinuation { continuation in
      coordinationQueue.async {
        do {
          try continuation.resume(returning: work())
        } catch {
          continuation.resume(throwing: error)
        }
      }
    }
  }

  private static func streamCopyImportToStaging(
    fromPath: String,
    toPath: String,
    cancelToken: FfiCancelToken
  ) throws {
    let readFD = Darwin.open(fromPath, O_RDONLY | O_CLOEXEC)
    guard readFD >= 0 else {
      let code = errno
      if code == ENOENT || code == EISDIR {
        throw AppBackupError.invalidFile
      }
      throw POSIXError(POSIXErrorCode(rawValue: code) ?? .EIO)
    }
    defer { _ = Darwin.close(readFD) }

    var statInfo = Darwin.stat()
    guard Darwin.fstat(readFD, &statInfo) == 0 else {
      throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
    }
    if (statInfo.st_mode & S_IFMT) == S_IFDIR {
      throw AppBackupError.invalidFile
    }
    if (statInfo.st_mode & S_IFMT) == S_IFREG, statInfo.st_size > Int64(maxBackupCompressedBytes) {
      throw AppBackupError.fileTooLarge(
        actualBytes: Int(clamping: statInfo.st_size),
        maxBytes: maxBackupCompressedBytes
      )
    }

    let writeFD = Darwin.open(toPath, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0o600)
    guard writeFD >= 0 else {
      throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
    }
    defer { _ = Darwin.close(writeFD) }

    try pumpBytes(
      fromFD: readFD,
      toFD: writeFD,
      maxBytes: maxBackupCompressedBytes,
      cancelToken: cancelToken
    )
  }

  private static func pumpBytes(
    fromFD: Int32,
    toFD: Int32,
    maxBytes: Int?,
    cancelToken: FfiCancelToken
  ) throws {
    var buffer = [UInt8](repeating: 0, count: ioChunkSize)
    var totalBytes = 0

    while true {
      if cancelToken.isCancelled() {
        throw CancellationError()
      }
      let bytesRead = buffer.withUnsafeMutableBytes { rawBuffer -> Int in
        guard let base = rawBuffer.baseAddress else { return 0 }
        return Darwin.read(fromFD, base, rawBuffer.count)
      }
      if bytesRead == 0 {
        break
      }
      if bytesRead < 0 {
        let code = errno
        if code == EINTR { continue }
        throw POSIXError(POSIXErrorCode(rawValue: code) ?? .EIO)
      }

      totalBytes += bytesRead
      if let maxBytes, totalBytes > maxBytes {
        throw AppBackupError.fileTooLarge(actualBytes: totalBytes, maxBytes: maxBytes)
      }

      var writtenOffset = 0
      while writtenOffset < bytesRead {
        if cancelToken.isCancelled() {
          throw CancellationError()
        }
        let written = buffer.withUnsafeBytes { rawBuffer -> Int in
          guard let base = rawBuffer.baseAddress else { return -1 }
          return Darwin.write(toFD, base.advanced(by: writtenOffset), bytesRead - writtenOffset)
        }
        if written < 0 {
          let code = errno
          if code == EINTR { continue }
          throw POSIXError(POSIXErrorCode(rawValue: code) ?? .EIO)
        }
        writtenOffset += written
      }
    }
  }

  static func mapExportError(_ error: any Error) -> AppBackupError {
    if let appError = error as? AppBackupError {
      return appError
    }
    if isDiskFullError(error) {
      return .exportFailed(underlying: RustBackupFailureReason.diskFull)
    }
    if let ffiError = error as? FfiError {
      switch ffiError {
      case .DiskFull:
        return .exportFailed(underlying: RustBackupFailureReason.diskFull)
      case .DeviceLocked:
        return .exportFailed(underlying: RustBackupFailureReason.deviceLocked)
      case .RadioErasePending:
        return .exportFailed(underlying: RustBackupFailureReason.radioErasePending)
      case let .Storage(detail), let .Backup(detail), let .Io(detail):
        return .exportFailed(underlying: RustBackupFailureReason.storageError(detail))
      default:
        return .exportFailed(
          underlying: RustBackupFailureReason.storageError(RustErrorBridge.describeFfiError(ffiError))
        )
      }
    }
    return .exportFailed(underlying: error)
  }

  static func mapImportError(_ error: any Error) -> AppBackupError {
    if let appError = error as? AppBackupError {
      return appError
    }
    if isDiskFullError(error) {
      return .importFailed(underlying: RustBackupFailureReason.diskFull)
    }
    if let ffiError = error as? FfiError {
      switch ffiError {
      case let .BackupFileTooLarge(actualBytes, maxBytes):
        return .fileTooLarge(
          actualBytes: Int(clamping: actualBytes),
          maxBytes: Int(clamping: maxBytes)
        )
      case let .BackupDecompressedTooLarge(maxBytes):
        return .decompressedTooLarge(maxBytes: Int(clamping: maxBytes))
      case let .BackupUnsupportedVersion(found, maxSupported):
        return .unsupportedVersion(
          found: Int(clamping: found),
          maxSupported: Int(clamping: maxSupported)
        )
      case .BackupCorruptedManifest:
        return .corruptedManifest
      case .BackupInvalidFile:
        return .invalidFile
      case .DiskFull:
        return .importFailed(underlying: RustBackupFailureReason.diskFull)
      case .RadioConnected:
        return .importFailed(underlying: RustBackupFailureReason.radioConnected)
      case .DeviceLocked:
        return .importFailed(underlying: RustBackupFailureReason.deviceLocked)
      case .RadioErasePending:
        return .importFailed(underlying: RustBackupFailureReason.radioErasePending)
      case let .Storage(detail), let .Backup(detail), let .Io(detail):
        return .importFailed(underlying: RustBackupFailureReason.storageError(detail))
      default:
        return .importFailed(
          underlying: RustBackupFailureReason.storageError(RustErrorBridge.describeFfiError(ffiError))
        )
      }
    }
    let nsError = error as NSError
    if nsError.domain == NSCocoaErrorDomain,
       nsError.code == NSFileReadNoSuchFileError || nsError.code == NSFileReadCorruptFileError {
      return .invalidFile
    }
    return .importFailed(underlying: error)
  }

  private static func isDiskFullError(_ error: any Error) -> Bool {
    if let posix = error as? POSIXError, posix.code == .ENOSPC {
      return true
    }
    let nsError = error as NSError
    if nsError.domain == NSPOSIXErrorDomain, nsError.code == Int(ENOSPC) {
      return true
    }
    if nsError.domain == NSCocoaErrorDomain, nsError.code == NSFileWriteOutOfSpaceError {
      return true
    }
    return false
  }
}

extension BackupManifest {
  init(ffi: MC1FFIBindings.BackupManifest) {
    self.init(
      deviceCount: Int(clamping: ffi.deviceCount),
      contactCount: Int(clamping: ffi.contactCount),
      channelCount: Int(clamping: ffi.channelCount),
      messageCount: Int(clamping: ffi.messageCount),
      messageRepeatCount: Int(clamping: ffi.messageRepeatCount),
      reactionCount: Int(clamping: ffi.reactionCount),
      roomMessageCount: Int(clamping: ffi.roomMessageCount),
      remoteNodeSessionCount: Int(clamping: ffi.remoteNodeSessionCount),
      savedTracePathCount: Int(clamping: ffi.savedTracePathCount),
      blockedChannelSenderCount: Int(clamping: ffi.blockedChannelSenderCount),
      nodeStatusSnapshotCount: Int(clamping: ffi.nodeStatusSnapshotCount),
      discoveredNodeCount: Int(clamping: ffi.discoveredNodeCount)
    )
  }
}

extension BackupModelKind {
  init(ffi: MC1FFIBindings.BackupModelKind) {
    switch ffi {
    case .messages: self = .messages
    case .contacts: self = .contacts
    case .channels: self = .channels
    case .devices: self = .devices
    case .roomMessages: self = .roomMessages
    case .reactions: self = .reactions
    case .messageRepeats: self = .messageRepeats
    case .savedTracePaths: self = .savedTracePaths
    case .remoteNodeSessions: self = .remoteNodeSessions
    case .blockedChannelSenders: self = .blockedChannelSenders
    case .nodeStatusSnapshots: self = .nodeStatusSnapshots
    case .discoveredNodes: self = .discoveredNodes
    }
  }
}

extension PerTypeCounts {
  init(ffi: MC1FFIBindings.PerTypeCounts) {
    self.init(
      inserted: Int(clamping: ffi.inserted),
      merged: Int(clamping: ffi.merged),
      skipped: Int(clamping: ffi.skipped),
      dropped: Int(clamping: ffi.dropped)
    )
  }
}

extension ImportResult {
  init(ffi: MC1FFIBindings.FfiImportResult) {
    self.init()
    for (ffiKind, ffiCounts) in ffi.countsByModel {
      counts[BackupModelKind(ffi: ffiKind)] = PerTypeCounts(ffi: ffiCounts)
    }
    userDefaultsRestored = ffi.userDefaultsRestored
    for affected in ffi.channelSlotsAffected {
      if let radioID = UUID(ffiBytes: affected.radioId), !affected.slots.isEmpty {
        channelSlotsAffectedByImport[radioID, default: []].formUnion(affected.slots)
      }
    }
  }
}

extension RustBackupPreview {
  init(ffi: MC1FFIBindings.FfiBackupManifest) {
    self.init(
      version: Int(clamping: ffi.version),
      exportDate: Date(timeIntervalSince1970: ffi.exportDate),
      appVersion: ffi.appVersion,
      appBuild: ffi.appBuild,
      manifest: BackupManifest(ffi: ffi.manifest),
      userDefaults: ffi.userDefaults.map(BackupUserDefaults.init(ffi:))
    )
  }
}

extension RustImportedDeviceSummary {
  init?(ffi: MC1FFIBindings.ImportedDeviceSummary) {
    guard let radioID = UUID(ffiBytes: ffi.radioId) else { return nil }
    self.init(radioID: radioID, nodeName: ffi.nodeName)
  }
}

extension RegionSelection.Source {
  init(ffi: MC1FFIBindings.RegionSelectionSourceDto) {
    switch ffi {
    case .location: self = .location
    case .manual: self = .manual
    }
  }

  var ffiValue: MC1FFIBindings.RegionSelectionSourceDto {
    switch self {
    case .location: .location
    case .manual: .manual
    }
  }
}

extension RegionSelection {
  init(ffi: MC1FFIBindings.RegionSelectionDto) {
    self.init(
      countryCode: ffi.countryCode,
      administrativeAreaCode: ffi.administrativeAreaCode,
      countyKey: ffi.countyKey,
      source: Source(ffi: ffi.source)
    )
  }

  var ffiValue: MC1FFIBindings.RegionSelectionDto {
    MC1FFIBindings.RegionSelectionDto(
      administrativeAreaCode: administrativeAreaCode,
      countryCode: countryCode,
      countyKey: countyKey,
      source: source.ffiValue
    )
  }
}

extension QuickReplyPathSeparator {
  init(ffi: MC1FFIBindings.QuickReplyPathSeparator) {
    switch ffi {
    case .comma: self = .comma
    case .arrow: self = .arrow
    case .space: self = .space
    case let .unknown(raw): self = QuickReplyPathSeparator(rawValue: raw) ?? .comma
    }
  }

  var ffiValue: MC1FFIBindings.QuickReplyPathSeparator {
    switch self {
    case .comma: .comma
    case .arrow: .arrow
    case .space: .space
    }
  }
}

extension QuickReplyZeroHopStyle {
  init(ffi: MC1FFIBindings.QuickReplyZeroHopStyle) {
    switch ffi {
    case .direct: self = .direct
    case .zeroHop: self = .zeroHop
    case let .unknown(raw): self = QuickReplyZeroHopStyle(rawValue: raw) ?? .direct
    }
  }

  var ffiValue: MC1FFIBindings.QuickReplyZeroHopStyle {
    switch self {
    case .direct: .direct
    case .zeroHop: .zeroHop
    }
  }
}

extension QuickReplyPathFormat {
  init(ffi: MC1FFIBindings.QuickReplyPathFormatDto) {
    self.init(
      separator: QuickReplyPathSeparator(ffi: ffi.separator),
      uppercaseHex: ffi.uppercaseHex,
      zeroHopStyle: QuickReplyZeroHopStyle(ffi: ffi.zeroHopStyle)
    )
  }

  var ffiValue: MC1FFIBindings.QuickReplyPathFormatDto {
    MC1FFIBindings.QuickReplyPathFormatDto(
      separator: separator.ffiValue,
      uppercaseHex: uppercaseHex,
      zeroHopStyle: zeroHopStyle.ffiValue
    )
  }
}

extension QuickReplyTemplateKind {
  init(ffi: MC1FFIBindings.QuickReplyTemplateKind) {
    switch ffi {
    case .messageReply: self = .messageReply
    case .quickMessage: self = .quickMessage
    }
  }

  var ffiValue: MC1FFIBindings.QuickReplyTemplateKind {
    switch self {
    case .messageReply: .messageReply
    case .quickMessage: .quickMessage
    }
  }
}

extension QuickReplyToken {
  init?(ffi: MC1FFIBindings.QuickReplyToken) {
    switch ffi {
    case .path: self = .path
    case .sender: self = .sender
    case .hops: self = .hops
    case .snr: self = .snr
    case .rssi: self = .rssi
    case .lastHop: self = .lastHop
    case .lastHopName: self = .lastHopName
    case .firstHop: self = .firstHop
    case .firstHopName: self = .firstHopName
    case .msgTime: self = .msgTime
    case .arrivals: self = .arrivals
    case .time: self = .time
    case .utc: self = .utc
    case .date: self = .date
    case .battery: self = .battery
    case .voltage: self = .voltage
    case .region: self = .region
    case .grid: self = .grid
    case .coords: self = .coords
    case .altitude: self = .altitude
    case let .unknown(raw):
      guard let decoded = QuickReplyToken(rawValue: raw) else { return nil }
      self = decoded
    }
  }

  var ffiValue: MC1FFIBindings.QuickReplyToken {
    switch self {
    case .path: .path
    case .sender: .sender
    case .hops: .hops
    case .snr: .snr
    case .rssi: .rssi
    case .lastHop: .lastHop
    case .lastHopName: .lastHopName
    case .firstHop: .firstHop
    case .firstHopName: .firstHopName
    case .msgTime: .msgTime
    case .arrivals: .arrivals
    case .time: .time
    case .utc: .utc
    case .date: .date
    case .battery: .battery
    case .voltage: .voltage
    case .region: .region
    case .grid: .grid
    case .coords: .coords
    case .altitude: .altitude
    }
  }
}

extension QuickReplySegment {
  init?(ffi: MC1FFIBindings.QuickReplySegmentDto) {
    switch ffi {
    case let .text(text):
      self = .text(text)
    case let .token(ffiToken):
      guard let token = QuickReplyToken(ffi: ffiToken) else { return nil }
      self = .token(token)
    }
  }

  var ffiValue: MC1FFIBindings.QuickReplySegmentDto {
    switch self {
    case let .text(text): .text(text)
    case let .token(token): .token(token.ffiValue)
    }
  }
}

extension QuickReplyTemplate {
  init?(ffi: MC1FFIBindings.QuickReplyTemplateDto) {
    guard let id = UUID(ffiBytes: ffi.id) else { return nil }
    var segments: [QuickReplySegment] = []
    segments.reserveCapacity(ffi.segments.count)
    for ffiSegment in ffi.segments {
      guard let segment = QuickReplySegment(ffi: ffiSegment) else {
        return nil
      }
      segments.append(segment)
    }
    self.init(id: id, kind: QuickReplyTemplateKind(ffi: ffi.kind), segments: segments)
  }

  var ffiValue: MC1FFIBindings.QuickReplyTemplateDto {
    MC1FFIBindings.QuickReplyTemplateDto(
      id: id.ffiBytes,
      kind: kind.ffiValue,
      segments: segments.map(\.ffiValue)
    )
  }
}

extension QuickRepliesPreferences {
  init(ffi: MC1FFIBindings.QuickRepliesPreferencesDto) {
    self.init(
      templates: ffi.templates.compactMap(QuickReplyTemplate.init(ffi:)),
      pathFormat: QuickReplyPathFormat(ffi: ffi.pathFormat)
    )
  }

  var ffiValue: MC1FFIBindings.QuickRepliesPreferencesDto {
    MC1FFIBindings.QuickRepliesPreferencesDto(
      pathFormat: pathFormat.ffiValue,
      templates: templates.map(\.ffiValue)
    )
  }
}

extension BackupUserDefaults {
  init(ffi: MC1FFIBindings.BackupUserDefaultsDto) {
    var snapshot = BackupUserDefaults()
    snapshot.appColorSchemePreference = ffi.appColorSchemePreference
    snapshot.autoDeleteStaleNodesDays = ffi.autoDeleteStaleNodesDays.map(Int.init)
    snapshot.autoPlayGIFs = ffi.autoPlayGifs
    snapshot.discoverySortOrder = ffi.discoverySortOrder
    snapshot.dmDirectAttempts = ffi.dmDirectAttempts.map(Int.init)
    snapshot.dmFloodAttempts = ffi.dmFloodAttempts.map(Int.init)
    snapshot.frequentEmojis = ffi.frequentEmojis
    snapshot.hasCompletedOnboarding = ffi.hasCompletedOnboarding
    snapshot.hasSeenRepeaterDragHint = ffi.hasSeenRepeaterDragHint
    snapshot.linkPreviewsAutoResolveChannels = ffi.linkPreviewsAutoResolveChannels
    snapshot.linkPreviewsAutoResolveDM = ffi.linkPreviewsAutoResolveDm
    snapshot.linkPreviewsEnabled = ffi.linkPreviewsEnabled
    snapshot.liveActivityEnabled = ffi.liveActivityEnabled
    snapshot.lowBatteryThreshold = ffi.lowBatteryThreshold.map(Int.init)
    snapshot.mapClusteringEnabled = ffi.mapClusteringEnabled
    snapshot.mapColorSchemePreference = ffi.mapColorSchemePreference
    snapshot.mapFilterMainMap = ffi.mapFilterMainMap
    snapshot.mapFilterNeighborSNR = ffi.mapFilterNeighborSnr
    snapshot.mapFilterTracePath = ffi.mapFilterTracePath
    snapshot.mapNorthLocked = ffi.mapNorthLocked
    snapshot.mapShowGrid = ffi.mapShowGrid
    snapshot.mapShowLabels = ffi.mapShowLabels
    snapshot.mapStyleSelection = ffi.mapStyleSelection
    snapshot.nodesSortOrder = ffi.nodesSortOrder
    snapshot.notificationBadgeEnabled = ffi.notificationBadgeEnabled
    snapshot.notificationSoundEnabled = ffi.notificationSoundEnabled
    snapshot.notifyChannelMessages = ffi.notifyChannelMessages
    snapshot.notifyContactMessages = ffi.notifyContactMessages
    snapshot.notifyLowBattery = ffi.notifyLowBattery
    snapshot.notifyNewContacts = ffi.notifyNewContacts
    snapshot.notifyNewContactsContact = ffi.notifyNewContactsContact
    snapshot.notifyNewContactsRepeater = ffi.notifyNewContactsRepeater
    snapshot.notifyNewContactsRoom = ffi.notifyNewContactsRoom
    snapshot.notifyReactions = ffi.notifyReactions
    snapshot.notifyRoomMessages = ffi.notifyRoomMessages
    snapshot.quickRepliesPreferences = ffi.quickRepliesPreferences.map(QuickRepliesPreferences.init(ffi:))
    snapshot.recentEmojis = ffi.recentEmojis
    snapshot.regionSelection = ffi.regionSelection.map(RegionSelection.init(ffi:))
    snapshot.remoteFloodFallback = ffi.remoteFloodFallback
    snapshot.replyWithQuote = ffi.replyWithQuote
    snapshot.rxLogFilter = ffi.rxLogFilter
    snapshot.selectedThemeID = ffi.selectedThemeId
    snapshot.showDiscoveredNodesOnMap = ffi.showDiscoveredNodesOnMap
    snapshot.showIncomingHeardCount = ffi.showIncomingHeardCount
    snapshot.showIncomingHopCount = ffi.showIncomingHopCount
    snapshot.showIncomingPath = ffi.showIncomingPath
    snapshot.showIncomingRegion = ffi.showIncomingRegion
    snapshot.showIncomingSendTime = ffi.showIncomingSendTime
    snapshot.showInlineImages = ffi.showInlineImages
    snapshot.showMapPreviewThumbnails = ffi.showMapPreviewThumbnails
    snapshot.tracePathViewMode = ffi.tracePathViewMode
    snapshot.translationOffersEnabled = ffi.translationOffersEnabled
    snapshot.translationTargetLanguage = ffi.translationTargetLanguage
    snapshot.useDefaultTranslationApp = ffi.useDefaultTranslationApp
    self = snapshot
  }

  var ffiValue: MC1FFIBindings.BackupUserDefaultsDto {
    MC1FFIBindings.BackupUserDefaultsDto(
      appColorSchemePreference: appColorSchemePreference,
      autoDeleteStaleNodesDays: autoDeleteStaleNodesDays.map(Int64.init),
      autoPlayGifs: autoPlayGIFs,
      discoverySortOrder: discoverySortOrder,
      dmDirectAttempts: dmDirectAttempts.map(Int64.init),
      dmFloodAttempts: dmFloodAttempts.map(Int64.init),
      frequentEmojis: frequentEmojis,
      hasCompletedOnboarding: hasCompletedOnboarding,
      hasSeenRepeaterDragHint: hasSeenRepeaterDragHint,
      linkPreviewsAutoResolveChannels: linkPreviewsAutoResolveChannels,
      linkPreviewsAutoResolveDm: linkPreviewsAutoResolveDM,
      linkPreviewsEnabled: linkPreviewsEnabled,
      liveActivityEnabled: liveActivityEnabled,
      lowBatteryThreshold: lowBatteryThreshold.map(Int64.init),
      mapClusteringEnabled: mapClusteringEnabled,
      mapColorSchemePreference: mapColorSchemePreference,
      mapFilterMainMap: mapFilterMainMap,
      mapFilterNeighborSnr: mapFilterNeighborSNR,
      mapFilterTracePath: mapFilterTracePath,
      mapNorthLocked: mapNorthLocked,
      mapShowGrid: mapShowGrid,
      mapShowLabels: mapShowLabels,
      mapStyleSelection: mapStyleSelection,
      nodesSortOrder: nodesSortOrder,
      notificationBadgeEnabled: notificationBadgeEnabled,
      notificationSoundEnabled: notificationSoundEnabled,
      notifyChannelMessages: notifyChannelMessages,
      notifyContactMessages: notifyContactMessages,
      notifyLowBattery: notifyLowBattery,
      notifyNewContacts: notifyNewContacts,
      notifyNewContactsContact: notifyNewContactsContact,
      notifyNewContactsRepeater: notifyNewContactsRepeater,
      notifyNewContactsRoom: notifyNewContactsRoom,
      notifyReactions: notifyReactions,
      notifyRoomMessages: notifyRoomMessages,
      quickRepliesPreferences: quickRepliesPreferences?.ffiValue,
      recentEmojis: recentEmojis,
      regionSelection: regionSelection?.ffiValue,
      remoteFloodFallback: remoteFloodFallback,
      replyWithQuote: replyWithQuote,
      rxLogFilter: rxLogFilter,
      selectedThemeId: selectedThemeID,
      showDiscoveredNodesOnMap: showDiscoveredNodesOnMap,
      showIncomingHeardCount: showIncomingHeardCount,
      showIncomingHopCount: showIncomingHopCount,
      showIncomingPath: showIncomingPath,
      showIncomingRegion: showIncomingRegion,
      showIncomingSendTime: showIncomingSendTime,
      showInlineImages: showInlineImages,
      showMapPreviewThumbnails: showMapPreviewThumbnails,
      tracePathViewMode: tracePathViewMode,
      translationOffersEnabled: translationOffersEnabled,
      translationTargetLanguage: translationTargetLanguage,
      useDefaultTranslationApp: useDefaultTranslationApp
    )
  }
}
