import CryptoKit
import Darwin
import Foundation
internal import MC1FFIBindings
import os
import SQLite3
import SwiftData

public enum LegacyMigrationError: Error, Sendable, Equatable, LocalizedError {
  case legacyStoreNotFound(URL)
  case insufficientDiskSpace(requiredBytes: UInt64, availableBytes: UInt64)
  case cancelled
  case cloneFailed(String)
  case writerFailed(String)
  case textRulesMigrationFailed(String)

  public var errorDescription: String? {
    switch self {
    case let .legacyStoreNotFound(url):
      "Legacy store not found at \(url.path)."
    case let .insufficientDiskSpace(requiredBytes, availableBytes):
      "Insufficient disk space for migration (required \(requiredBytes) bytes, available \(availableBytes) bytes)."
    case .cancelled:
      "Migration was cancelled."
    case let .cloneFailed(detail):
      "Failed to clone legacy store: \(detail)"
    case let .writerFailed(detail):
      "Failed to write migrated database: \(detail)"
    case let .textRulesMigrationFailed(detail):
      "Failed to migrate Text Rules: \(detail)"
    }
  }
}

public enum LegacyMigrationPhase: String, Sendable, Equatable {
  case preflight
  case cloningStore
  case readingLegacyStore
  case migratingDevices
  case migratingContacts
  case migratingChannels
  case migratingMessages
  case migratingMetadata
  case migratingTextRules
  case finalizing
  case completed
}

public struct LegacyMigrationProgress: Sendable, Equatable {
  public let phase: LegacyMigrationPhase
  public let completedRows: Int
  public let totalRows: Int

  public var fractionCompleted: Double {
    guard totalRows > 0 else {
      return phase == .completed ? 1.0 : 0.0
    }
    return min(1.0, max(0.0, Double(completedRows) / Double(totalRows)))
  }

  public init(phase: LegacyMigrationPhase, completedRows: Int, totalRows: Int) {
    self.phase = phase
    self.completedRows = completedRows
    self.totalRows = totalRows
  }
}

public struct LegacyMigrationResult: Sendable, Equatable {
  public let fingerprint: String
  public let migratedTableCounts: [String: Int]
  public let migratedTextRulesCount: Int

  public init(
    fingerprint: String,
    migratedTableCounts: [String: Int],
    migratedTextRulesCount: Int
  ) {
    self.fingerprint = fingerprint
    self.migratedTableCounts = migratedTableCounts
    self.migratedTextRulesCount = migratedTextRulesCount
  }
}

public struct LegacyMigrationPaths: Sendable, Equatable {
  public let legacyStoreURL: URL
  public let dbDirectory: URL
  public let stagingDirectory: URL
  public let legacyTextRulesURL: URL

  public init(
    legacyStoreURL: URL,
    dbDirectory: URL,
    stagingDirectory: URL,
    legacyTextRulesURL: URL
  ) {
    self.legacyStoreURL = legacyStoreURL
    self.dbDirectory = dbDirectory
    self.stagingDirectory = stagingDirectory
    self.legacyTextRulesURL = legacyTextRulesURL
  }

  public static func defaultApplicationSupport(fileManager: FileManager = .default) throws -> LegacyMigrationPaths {
    guard let appSupport = fileManager.urls(for: .applicationSupportDirectory, in: .userDomainMask).first else {
      throw LegacyMigrationError.cloneFailed("Application Support directory unavailable.")
    }
    let rustRoot = appSupport.appendingPathComponent("mc1-rust", isDirectory: true)
    return LegacyMigrationPaths(
      legacyStoreURL: appSupport.appendingPathComponent("default.store", isDirectory: false),
      dbDirectory: rustRoot.appendingPathComponent("db", isDirectory: true),
      stagingDirectory: rustRoot.appendingPathComponent("staging", isDirectory: true),
      legacyTextRulesURL: appSupport.appendingPathComponent("TextRules.json", isDirectory: false)
    )
  }
}

public final class LegacyMigrationCancelHandle: Sendable {
  let token: FfiCancelToken

  public init() {
    token = FfiCancelToken()
  }

  public func cancel() {
    token.cancel()
  }

  public var isCancelled: Bool {
    token.isCancelled()
  }
}

public struct LegacySwiftDataMigrator: Sendable {
  public static let maxRowsPerBatch = 250
  public static let maxBlobBytesPerBatch = 512 * 1024
  public static let diskSpaceMultiplier = 1.2
  public static let minimumRequiredDiskSpaceBytes: UInt64 = 16 * 1024 * 1024

  private static let logger = Logger(subsystem: "com.mc1", category: "LegacySwiftDataMigrator")
  private static let staleClonePrefix = "swiftdata-clone-"
  private static let stagingSQLiteFileName = "mc1.sqlite.staging"
  private static let lastConnectedDeviceIDKey = "com.pocketmesh.lastConnectedDeviceID"
  private static let lastConnectedRadioIDKey = "com.pocketmesh.lastConnectedRadioID"
  private static let draftsStorageKey = "chat.drafts.v1"
  private static let draftsChannelIDMigrationKey = "chat.drafts.channelIDMigrated.v1"
  private static let zeroUUID = UUID(uuid: (0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0))
  private static let legacyRadioIDDerivationPrefix = "mc1-legacy-radio-id-v1:"
  private static let coreDataExternalStorageRefLength = 38
  private static let coreDataExternalStorageMarker: UInt8 = 0x02
  private static let asciiMaxExclusive: UInt8 = 0x80
  private static let swiftDistantPastMaxEpochSecs = -60_000_000_000.0
  private static let migrationQueue = DispatchQueue(
    label: "com.mc1.legacy-swiftdata-migration",
    qos: .userInitiated,
    autoreleaseFrequency: .workItem
  )

  private let availableDiskSpaceProvider: @Sendable (URL) throws -> UInt64
  private let copyItem: @Sendable (URL, URL) throws -> Void

  public init() {
    availableDiskSpaceProvider = Self.systemAvailableDiskSpace(at:)
    copyItem = { source, destination in
      try FileManager.default.copyItem(at: source, to: destination)
    }
  }

  init(
    availableDiskSpaceProvider: @escaping @Sendable (URL) throws -> UInt64,
    copyItem: @escaping @Sendable (URL, URL) throws -> Void = { source, destination in
      try FileManager.default.copyItem(at: source, to: destination)
    }
  ) {
    self.availableDiskSpaceProvider = availableDiskSpaceProvider
    self.copyItem = copyItem
  }

  public func migrate(
    paths: LegacyMigrationPaths,
    defaultsSuiteName: String? = nil,
    now: Date = Date(),
    cancelHandle: LegacyMigrationCancelHandle = LegacyMigrationCancelHandle(),
    onProgress: (@Sendable (LegacyMigrationProgress) -> Void)? = nil
  ) async throws -> LegacyMigrationResult {
    try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation { continuation in
        Self.migrationQueue.async {
          do {
            let defaults = defaultsSuiteName.flatMap { UserDefaults(suiteName: $0) } ?? .standard
            let result = try executeSync(
              paths: paths,
              defaults: defaults,
              now: now,
              cancelHandle: cancelHandle,
              onProgress: onProgress
            )
            continuation.resume(returning: result)
          } catch {
            continuation.resume(throwing: error)
          }
        }
      }
    } onCancel: {
      cancelHandle.cancel()
    }
  }

  private func executeSync(
    paths: LegacyMigrationPaths,
    defaults: UserDefaults,
    now: Date,
    cancelHandle: LegacyMigrationCancelHandle,
    onProgress: (@Sendable (LegacyMigrationProgress) -> Void)?
  ) throws -> LegacyMigrationResult {
    let cancel = cancelHandle.token
    try checkCancelled(cancel)
    onProgress?(LegacyMigrationProgress(phase: .preflight, completedRows: 0, totalRows: 0))

    if case let .committed(committedFingerprint, pendingRemapJSON?) = probeMigrationStoreState(
      dbDir: paths.dbDirectory.path
    ) {
      return try completePendingPostFinalizeRecovery(
        fingerprint: committedFingerprint,
        pendingRemapJSON: pendingRemapJSON,
        paths: paths,
        defaults: defaults,
        cancel: cancel,
        onProgress: onProgress
      )
    }

    let fileManager = FileManager.default
    guard fileManager.fileExists(atPath: paths.legacyStoreURL.path) else {
      throw LegacyMigrationError.legacyStoreNotFound(paths.legacyStoreURL)
    }

    sweepStaleCloneDirectories(in: paths.stagingDirectory, fileManager: fileManager)

    let requiredBytes = try preflightDiskSpace(paths: paths)
    try checkCancelled(cancel)

    let fingerprint = SwiftDataFingerprint.oneWayMigrationMarker

    onProgress?(LegacyMigrationProgress(phase: .cloningStore, completedRows: 0, totalRows: 0))
    do {
      try fileManager.createDirectory(
        at: paths.dbDirectory,
        withIntermediateDirectories: true,
        attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication]
      )
      try fileManager.createDirectory(
        at: paths.stagingDirectory,
        withIntermediateDirectories: true,
        attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication]
      )
      try SwiftDataFingerprint.applyStorageProtection(to: paths.dbDirectory)
      try SwiftDataFingerprint.applyStorageProtection(to: paths.stagingDirectory)
    } catch {
      if Self.isOutOfDiskSpaceError(error) {
        throw insufficientDiskSpaceError(requiredBytes: requiredBytes, targetURL: paths.dbDirectory)
      }
      throw error
    }

    let cloneDir = paths.stagingDirectory.appendingPathComponent(
      "\(Self.staleClonePrefix)\(UUID().uuidString)",
      isDirectory: true
    )
    defer { try? fileManager.removeItem(at: cloneDir) }
    let cloneStoreURL = try cloneLegacyStore(
      from: paths.legacyStoreURL,
      into: cloneDir,
      requiredBytes: requiredBytes
    )
    try checkCancelled(cancel)

    let nowSecs = now.timeIntervalSince1970
    let writer: FfiLocalMigrationWriter
    do {
      writer = try FfiLocalMigrationWriter.create(
        dbDir: paths.dbDirectory.path,
        stagingDir: paths.stagingDirectory.path,
        nowSecs: nowSecs
      )
    } catch {
      throw mapFfiError(error, requiredBytes: requiredBytes, targetURL: paths.dbDirectory)
    }

    var finalized = false
    defer {
      if !finalized {
        writer.abort()
      }
    }

    var state = MigrationTransformState(defaults: defaults)
    let deviceSchemaInspection: DeviceSchemaInspection? = if state.needsRadioIDMigration {
      try Self.inspectClonedDeviceSchema(at: cloneStoreURL)
    } else {
      nil
    }
    var counts: [String: Int] = [:]
    let totalRows: Int
    var completedRows = 0

    // Scope ModelContainer + ModelContext so all clone SQLite handles close before cloneDir cleanup.
    do {
      onProgress?(LegacyMigrationProgress(phase: .readingLegacyStore, completedRows: 0, totalRows: 0))
      let container: ModelContainer
      do {
        let config = ModelConfiguration(schema: LegacySchema.schema, url: cloneStoreURL, allowsSave: true)
        container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      } catch {
        if Self.isOutOfDiskSpaceError(error) {
          throw insufficientDiskSpaceError(requiredBytes: requiredBytes, targetURL: paths.stagingDirectory)
        }
        throw LegacyMigrationError.cloneFailed("Failed to open cloned SwiftData container: \(error.localizedDescription)")
      }
      let modelContext = ModelContext(container)
      modelContext.autosaveEnabled = false

      let estimatedTotal = estimateTotalRows(in: modelContext)
      totalRows = estimatedTotal
      let reportProgress: (LegacyMigrationPhase, Int) -> Void = { phase, delta in
        completedRows += delta
        onProgress?(LegacyMigrationProgress(phase: phase, completedRows: completedRows, totalRows: estimatedTotal))
      }

      let streamContext = BatchStreamContext(
        modelContext: modelContext,
        writer: writer,
        encoder: makeJSONEncoder(),
        cancel: cancel,
        requiredBytes: requiredBytes,
        dbDirectory: paths.dbDirectory
      )

      try migrateCoreEntities(
        context: streamContext,
        deviceSchemaInspection: deviceSchemaInspection,
        state: &state,
        counts: &counts,
        reportProgress: reportProgress
      )

      try migrateMessageEntities(
        context: streamContext,
        state: state,
        counts: &counts,
        reportProgress: reportProgress
      )

      try migrateDiagnosticsEntities(
        context: streamContext,
        state: state,
        counts: &counts,
        reportProgress: reportProgress
      )

      try migrateLocalStateEntities(
        context: streamContext,
        state: state,
        counts: &counts,
        reportProgress: reportProgress
      )
    }

    try checkCancelled(cancel)
    onProgress?(LegacyMigrationProgress(phase: .migratingTextRules, completedRows: completedRows, totalRows: totalRows))
    let migratedTextRulesCount = try migrateTextRules(
      from: paths.legacyTextRulesURL,
      writer: writer,
      encoder: makeJSONEncoder(),
      cancel: cancel,
      requiredBytes: requiredBytes,
      dbDirectory: paths.dbDirectory,
      state: state
    )

    try checkCancelled(cancel)
    onProgress?(LegacyMigrationProgress(phase: .finalizing, completedRows: completedRows, totalRows: totalRows))

    let remapPayload = state.makePersistedUserDefaultsRemapPayload(
      migratedTableCounts: counts,
      migratedTextRulesCount: migratedTextRulesCount
    )
    let remapJSON: String
    do {
      let encoded = try JSONEncoder().encode(remapPayload)
      remapJSON = String(decoding: encoded, as: UTF8.self)
      try writer.setPendingUserDefaultsRemap(remapJson: remapJSON)
    } catch {
      throw mapFfiError(error, requiredBytes: requiredBytes, targetURL: paths.dbDirectory)
    }

    let stagingSQLiteURL = paths.dbDirectory.appendingPathComponent(
      Self.stagingSQLiteFileName,
      isDirectory: false
    )
    if fileManager.fileExists(atPath: stagingSQLiteURL.path) {
      try? SwiftDataFingerprint.applyStorageProtection(to: stagingSQLiteURL)
    }

    let finalizedToken = try finalizeSqliteMigration(
      writer: writer,
      fingerprint: fingerprint,
      cancel: cancel,
      requiredBytes: requiredBytes,
      dbDirectory: paths.dbDirectory
    )
    finalized = true

    protectMigratedDatabaseFiles(in: paths.dbDirectory)
    commitPostFinalizeSideEffects(
      finalizedToken,
      payload: remapPayload,
      defaults: defaults
    )
    do {
      try clearMigrationPendingUserDefaultsRemap(dbDir: paths.dbDirectory.path)
    } catch {
      throw mapFfiError(error, requiredBytes: requiredBytes, targetURL: paths.dbDirectory)
    }
    protectMigratedDatabaseFiles(in: paths.dbDirectory)

    onProgress?(LegacyMigrationProgress(phase: .completed, completedRows: max(completedRows, totalRows), totalRows: totalRows))
    return LegacyMigrationResult(
      fingerprint: fingerprint,
      migratedTableCounts: counts,
      migratedTextRulesCount: migratedTextRulesCount
    )
  }

  private func completePendingPostFinalizeRecovery(
    fingerprint: String,
    pendingRemapJSON: String,
    paths: LegacyMigrationPaths,
    defaults: UserDefaults,
    cancel: FfiCancelToken,
    onProgress: (@Sendable (LegacyMigrationProgress) -> Void)?
  ) throws -> LegacyMigrationResult {
    try checkCancelled(cancel)
    onProgress?(LegacyMigrationProgress(phase: .finalizing, completedRows: 0, totalRows: 0))

    protectMigratedDatabaseFiles(in: paths.dbDirectory)
    let decodedPayload: PersistedUserDefaultsRemapPayload?
    do {
      decodedPayload = try JSONDecoder().decode(
        PersistedUserDefaultsRemapPayload.self,
        from: Data(pendingRemapJSON.utf8)
      )
    } catch {
      Self.logger.warning("Pending migration UserDefaults remap payload could not be decoded; clearing marker")
      decodedPayload = nil
    }

    if let decodedPayload {
      applyUserDefaultsBackfill(payload: decodedPayload, defaults: defaults)
    }

    do {
      try clearMigrationPendingUserDefaultsRemap(dbDir: paths.dbDirectory.path)
    } catch {
      throw mapFfiError(error, requiredBytes: 0, targetURL: paths.dbDirectory)
    }
    protectMigratedDatabaseFiles(in: paths.dbDirectory)

    onProgress?(LegacyMigrationProgress(phase: .completed, completedRows: 0, totalRows: 0))
    return LegacyMigrationResult(
      fingerprint: fingerprint,
      migratedTableCounts: decodedPayload?.migratedTableCounts ?? [:],
      migratedTextRulesCount: decodedPayload?.migratedTextRulesCount ?? 0
    )
  }

  private struct FinalizedSqliteMigration: ~Copyable {
    fileprivate init() {}
  }

  private func finalizeSqliteMigration(
    writer: FfiLocalMigrationWriter,
    fingerprint: String,
    cancel: FfiCancelToken,
    requiredBytes: UInt64,
    dbDirectory: URL
  ) throws -> FinalizedSqliteMigration {
    do {
      try writer.finalize(
        fingerprint: fingerprint,
        cancel: cancel
      )
      return FinalizedSqliteMigration()
    } catch {
      throw mapFfiError(error, requiredBytes: requiredBytes, targetURL: dbDirectory)
    }
  }

  private func commitPostFinalizeSideEffects(
    _ token: consuming FinalizedSqliteMigration,
    payload: PersistedUserDefaultsRemapPayload,
    defaults: UserDefaults
  ) {
    _ = consume token
    applyUserDefaultsBackfill(payload: payload, defaults: defaults)
  }

  // MARK: - Preflight & APFS Clone

  private func sweepStaleCloneDirectories(in stagingDirectory: URL, fileManager: FileManager) {
    guard let entries = try? fileManager.contentsOfDirectory(
      at: stagingDirectory,
      includingPropertiesForKeys: nil,
      options: []
    ) else {
      return
    }
    for entry in entries where entry.lastPathComponent.hasPrefix(Self.staleClonePrefix) {
      try? fileManager.removeItem(at: entry)
    }
  }

  private func preflightDiskSpace(paths: LegacyMigrationPaths) throws -> UInt64 {
    let requiredBytes = preflightRequiredDiskSpaceBytes(legacyStoreURL: paths.legacyStoreURL)
    let probeURL = existingAncestor(of: paths.dbDirectory)
    let availableBytes: UInt64
    do {
      availableBytes = try availableDiskSpaceProvider(probeURL)
    } catch {
      throw LegacyMigrationError.cloneFailed("Failed to query available disk space: \(error.localizedDescription)")
    }
    if availableBytes < requiredBytes {
      throw LegacyMigrationError.insufficientDiskSpace(
        requiredBytes: requiredBytes,
        availableBytes: availableBytes
      )
    }
    return requiredBytes
  }

  func preflightRequiredDiskSpaceBytes(legacyStoreURL: URL) -> UInt64 {
    let estimatedBytes = estimateMigratedPayloadBytes(legacyStoreURL: legacyStoreURL)
    let scaledBytes = UInt64(ceil(Double(estimatedBytes) * Self.diskSpaceMultiplier))
    return max(scaledBytes, Self.minimumRequiredDiskSpaceBytes)
  }

  func estimateMigratedPayloadBytes(legacyStoreURL: URL) -> UInt64 {
    let fileManager = FileManager.default
    let basePath = legacyStoreURL.path
    let walPath = basePath + "-wal"
    let shmPath = basePath + "-shm"
    let walBytes = fileSizeBytes(atPath: walPath, fileManager: fileManager)
    let hasShm = fileManager.fileExists(atPath: shmPath)
    let supportBytes = calculateExternalSupportTotalBytes(legacyStoreURL: legacyStoreURL, fileManager: fileManager)

    if let (migratedTableBytes, includedLiveWAL) = Self.queryMigratedSQLiteTableBytes(
      at: legacyStoreURL,
      canReadLiveWAL: walBytes > 0 && hasShm
    ) {
      if includedLiveWAL {
        return migratedTableBytes &+ supportBytes
      }
      return migratedTableBytes &+ walBytes &+ supportBytes
    }
    return calculateLegacyStoreTotalBytes(legacyStoreURL: legacyStoreURL)
  }

  private func fileSizeBytes(atPath path: String, fileManager: FileManager) -> UInt64 {
    guard let attrs = try? fileManager.attributesOfItem(atPath: path),
          let size = attrs[.size] as? NSNumber else {
      return 0
    }
    return size.uint64Value
  }

  private func calculateExternalSupportTotalBytes(legacyStoreURL: URL, fileManager: FileManager) -> UInt64 {
    let supportDir = externalSupportDirectoryURL(for: legacyStoreURL)
    var total: UInt64 = 0
    if fileManager.fileExists(atPath: supportDir.path),
       let enumerator = fileManager.enumerator(
         at: supportDir,
         includingPropertiesForKeys: [.isRegularFileKey, .fileSizeKey]
       ) {
      for case let fileURL as URL in enumerator {
        if let values = try? fileURL.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey]),
           values.isRegularFile == true,
           let size = values.fileSize {
          total &+= UInt64(max(0, size))
        }
      }
    }
    return total
  }

  private static func queryMigratedSQLiteTableBytes(
    at storeURL: URL,
    canReadLiveWAL: Bool
  ) -> (bytes: UInt64, includedLiveWAL: Bool)? {
    let openAndQuery: (String, Int32) -> UInt64? = { target, flags in
      var db: OpaquePointer?
      guard sqlite3_open_v2(target, &db, flags, nil) == SQLITE_OK, let handle = db else {
        if let handle = db { sqlite3_close_v2(handle) }
        return nil
      }
      defer { sqlite3_close_v2(handle) }
      sqlite3_busy_timeout(handle, 1000)
      guard sqlite3_exec(handle, "PRAGMA query_only = ON;", nil, nil, nil) == SQLITE_OK else {
        return nil
      }
      let sql = """
      SELECT COALESCE(SUM(d.pgsize), 0)
      FROM dbstat d
      INNER JOIN sqlite_master m ON m.name = d.name
      WHERE UPPER(m.tbl_name) NOT IN ('ZRXLOGENTRY', 'ZDEBUGLOGENTRY', 'ZRECENTLYBLOCKEDMESSAGE');
      """
      var stmt: OpaquePointer?
      guard sqlite3_prepare_v2(handle, sql, -1, &stmt, nil) == SQLITE_OK, let statement = stmt else {
        return nil
      }
      defer { sqlite3_finalize(statement) }
      guard sqlite3_step(statement) == SQLITE_ROW else {
        return nil
      }
      return UInt64(max(0, sqlite3_column_int64(statement, 0)))
    }

    if canReadLiveWAL,
       let bytes = openAndQuery(storeURL.path, SQLITE_OPEN_READONLY | SQLITE_OPEN_NOMUTEX) {
      return (bytes, true)
    }

    let encodedPath = storeURL.path
      .replacingOccurrences(of: "%", with: "%25")
      .replacingOccurrences(of: "?", with: "%3F")
      .replacingOccurrences(of: "#", with: "%23")
    let immutableURI = "file:\(encodedPath)?immutable=1"
    if let bytes = openAndQuery(immutableURI, SQLITE_OPEN_READONLY | SQLITE_OPEN_URI | SQLITE_OPEN_NOMUTEX) {
      return (bytes, false)
    }
    return nil
  }

  private func calculateLegacyStoreTotalBytes(legacyStoreURL: URL) -> UInt64 {
    let fileManager = FileManager.default
    let basePath = legacyStoreURL.path
    var total: UInt64 = 0

    for candidate in [basePath, basePath + "-wal", basePath + "-shm"] {
      total &+= fileSizeBytes(atPath: candidate, fileManager: fileManager)
    }

    total &+= calculateExternalSupportTotalBytes(legacyStoreURL: legacyStoreURL, fileManager: fileManager)
    return total
  }

  private func cloneLegacyStore(
    from legacyStoreURL: URL,
    into cloneDir: URL,
    requiredBytes: UInt64
  ) throws -> URL {
    let fileManager = FileManager.default
    do {
      try fileManager.createDirectory(
        at: cloneDir,
        withIntermediateDirectories: true,
        attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication]
      )
      try SwiftDataFingerprint.applyStorageProtection(to: cloneDir)
      let storeFileName = legacyStoreURL.lastPathComponent
      let clonedStoreURL = cloneDir.appendingPathComponent(storeFileName, isDirectory: false)
      try copyItem(legacyStoreURL, clonedStoreURL)

      for suffix in ["-wal", "-shm"] {
        let sourceSidecar = URL(fileURLWithPath: legacyStoreURL.path + suffix)
        if fileManager.fileExists(atPath: sourceSidecar.path) {
          let destSidecar = URL(fileURLWithPath: clonedStoreURL.path + suffix)
          try copyItem(sourceSidecar, destSidecar)
        }
      }

      let sourceSupportDir = externalSupportDirectoryURL(for: legacyStoreURL)
      if fileManager.fileExists(atPath: sourceSupportDir.path) {
        let destSupportDir = externalSupportDirectoryURL(for: clonedStoreURL)
        try copyItem(sourceSupportDir, destSupportDir)
      }
      return clonedStoreURL
    } catch {
      if Self.isOutOfDiskSpaceError(error) {
        throw insufficientDiskSpaceError(requiredBytes: requiredBytes, targetURL: cloneDir)
      }
      throw LegacyMigrationError.cloneFailed(error.localizedDescription)
    }
  }

  private func externalSupportDirectoryURL(for storeURL: URL) -> URL {
    let stem = storeURL.deletingPathExtension().lastPathComponent
    return storeURL.deletingLastPathComponent().appendingPathComponent(".\(stem)_SUPPORT", isDirectory: true)
  }

  private func existingAncestor(of url: URL) -> URL {
    let fileManager = FileManager.default
    var current = url
    while !fileManager.fileExists(atPath: current.path) {
      let parent = current.deletingLastPathComponent()
      if parent == current { break }
      current = parent
    }
    return current
  }

  static func resolveAvailableDiskSpace(
    importantUsage: Int64?,
    standardCapacity: Int?,
    systemFreeSize: UInt64?
  ) -> UInt64 {
    let important = importantUsage.flatMap { $0 > 0 ? UInt64($0) : nil }
    let standard = standardCapacity.flatMap { $0 >= 0 ? UInt64($0) : nil } ?? systemFreeSize
    switch (important, standard) {
    case let (important?, standard?):
      return max(important, standard)
    case let (important?, nil):
      return important
    case let (nil, standard?):
      return standard
    case (nil, nil):
      return 0
    }
  }

  private static func systemAvailableDiskSpace(at url: URL) throws -> UInt64 {
    let values = try url.resourceValues(
      forKeys: [.volumeAvailableCapacityForImportantUsageKey, .volumeAvailableCapacityKey]
    )
    let hasStandard = values.volumeAvailableCapacity.map { $0 >= 0 } ?? false
    let systemFreeSize: UInt64? = if hasStandard {
      nil
    } else if let important = values.volumeAvailableCapacityForImportantUsage, important > 0 {
      ((try? FileManager.default.attributesOfFileSystem(forPath: url.path))?[.systemFreeSize] as? NSNumber)?.uint64Value
    } else {
      try (FileManager.default.attributesOfFileSystem(forPath: url.path)[.systemFreeSize] as? NSNumber)?.uint64Value
    }
    return resolveAvailableDiskSpace(
      importantUsage: values.volumeAvailableCapacityForImportantUsage,
      standardCapacity: values.volumeAvailableCapacity,
      systemFreeSize: systemFreeSize
    )
  }

  // MARK: - Core Entity Migration (Devices, Avatars, Contacts, Channels, RemoteNodeSessions)

  private func migrateCoreEntities(
    context: BatchStreamContext,
    deviceSchemaInspection: DeviceSchemaInspection?,
    state: inout MigrationTransformState,
    counts: inout [String: Int],
    reportProgress: (LegacyMigrationPhase, Int) -> Void
  ) throws {
    try checkCancelled(context.cancel)
    let rawDevices = try context.modelContext.fetch(FetchDescriptor<Device>())
    let referencedChildRadioIDs: Set<UUID> = if state.needsRadioIDMigration {
      try collectReferencedChildRadioIDs(in: context.modelContext, cancel: context.cancel)
    } else {
      []
    }
    let dedupedDevices = try deduplicateDevices(
      rawDevices,
      deviceSchemaInspection: deviceSchemaInspection,
      referencedChildRadioIDs: referencedChildRadioIDs,
      state: &state
    )
    counts["devices"] = try streamRows(
      dedupedDevices,
      table: .devices,
      context: context,
      blobBytes: { _ in 0 }
    ) { delta in
      reportProgress(.migratingDevices, delta)
    }

    // Ingest explicit ContactAvatarRecord rows before Contacts so explicit avatars win over legacy blobs.
    counts["contact_avatars"] = try streamModelTable(
      ContactAvatarRecord.self,
      table: .contactAvatars,
      context: context,
      blobBytes: { $0.imageData.count },
      transform: { record -> ContactAvatarRowPayload? in
        guard let imageData = Self.sanitizeExternalStorageBlob(record.imageData) else {
          return nil
        }
        return ContactAvatarRowPayload(
          publicKeyHex: record.publicKeyHex,
          imageData: imageData,
          updatedAt: sanitizeFinite(record.updatedAt.timeIntervalSince1970)
        )
      }
    ) { delta in
      reportProgress(.migratingContacts, delta)
    }

    counts["contacts"] = try streamDeduplicatedContacts(
      context: context,
      state: &state
    ) { delta in
      reportProgress(.migratingContacts, delta)
    }

    let rawChannels = try context.modelContext.fetch(FetchDescriptor<Channel>())
    let dedupedChannels = try deduplicateChannels(rawChannels, state: &state)
    counts["channels"] = try streamRows(
      dedupedChannels,
      table: .channels,
      context: context,
      blobBytes: { _ in 0 }
    ) { delta in
      reportProgress(.migratingChannels, delta)
    }

    let rawSessions = try context.modelContext.fetch(FetchDescriptor<RemoteNodeSession>())
    let dedupedSessions = deduplicateRemoteNodeSessions(rawSessions, state: &state)
    counts["remote_node_sessions"] = try streamRows(
      dedupedSessions,
      table: .remoteNodeSessions,
      context: context,
      blobBytes: { _ in 0 }
    ) { delta in
      reportProgress(.migratingChannels, delta)
    }
  }

  // MARK: - Message Entity Migration (Messages, Repeats, Reactions, RoomMessages)

  private func migrateMessageEntities(
    context: BatchStreamContext,
    state: MigrationTransformState,
    counts: inout [String: Int],
    reportProgress: (LegacyMigrationPhase, Int) -> Void
  ) throws {
    counts["messages"] = try streamModelTable(
      Message.self,
      table: .messages,
      context: context,
      blobBytes: {
        ($0.linkPreviewImageData?.count ?? 0) + ($0.linkPreviewIconData?.count ?? 0)
      },
      transform: { msg in
        let createdAt = sanitizeFinite(msg.createdAt.timeIntervalSince1970)
        let rawSortDate = sanitizeFinite(msg.sortDate.timeIntervalSince1970)
        let effectiveSortDate = (state.shouldResetMessageSortDate || rawSortDate <= Self.swiftDistantPastMaxEpochSecs)
          ? createdAt
          : rawSortDate
        let preCollapseRadioID = state.preCollapseRadioID(for: msg.radioID)
        let canonicalRadioID = state.resolveRadioID(msg.radioID)
        let resolvedChannelID = msg.channelIndex.flatMap {
          state.resolveChannelID(originalRadioID: msg.radioID, channelIndex: $0)
        }
        return MessageRowPayload(
          id: msg.id,
          radioID: canonicalRadioID,
          legacyRadioID: preCollapseRadioID,
          contactID: msg.contactID.map { state.resolveContactID($0, originalRadioID: msg.radioID) },
          channelID: resolvedChannelID,
          channelIndex: msg.channelIndex,
          text: msg.text,
          timestamp: msg.timestamp,
          createdAt: createdAt,
          sortDate: effectiveSortDate,
          directionRawValue: Int64(msg.directionRawValue),
          statusRawValue: Int64(msg.statusRawValue),
          textTypeRawValue: Int64(msg.textTypeRawValue),
          ackCode: msg.ackCode,
          pathLength: msg.pathLength,
          snr: sanitizeOptionalFinite(msg.snr),
          rssi: msg.rssi.map(Int64.init),
          pathNodes: msg.pathNodes,
          senderKeyPrefix: msg.senderKeyPrefix,
          senderNodeName: msg.senderNodeName,
          isRead: msg.isRead,
          replyToID: msg.replyToID,
          roundTripTime: msg.roundTripTime,
          heardRepeats: Int64(msg.heardRepeats),
          sendCount: Int64(msg.sendCount),
          retryAttempt: Int64(msg.retryAttempt),
          maxRetryAttempts: Int64(msg.maxRetryAttempts),
          deduplicationKey: msg.deduplicationKey,
          linkPreviewURL: msg.linkPreviewURL,
          linkPreviewTitle: msg.linkPreviewTitle,
          linkPreviewImageData: Self.sanitizeExternalStorageBlob(msg.linkPreviewImageData),
          linkPreviewIconData: Self.sanitizeExternalStorageBlob(msg.linkPreviewIconData),
          linkPreviewFetched: msg.linkPreviewFetched,
          containsSelfMention: msg.containsSelfMention,
          mentionSeen: msg.mentionSeen,
          failureSeen: msg.failureSeen,
          timestampCorrected: msg.timestampCorrected,
          senderTimestamp: msg.senderTimestamp,
          reactionSummary: msg.reactionSummary,
          reactionTargetMessageID: msg.reactionTargetMessageID,
          reactionSenderName: msg.reactionSenderName,
          routeTypeRawValue: Int64(msg.routeTypeRawValue),
          regionScope: msg.regionScope,
          regionScopeMatches: msg.regionScopeMatches
        )
      }
    ) { delta in
      reportProgress(.migratingMessages, delta)
    }

    // MessageRepeats must follow Messages so outgoing vs incoming dedup queries see parent rows.
    counts["message_repeats"] = try streamModelTable(
      MessageRepeat.self,
      table: .messageRepeats,
      context: context,
      blobBytes: { $0.pathNodes.count },
      transform: { rep in
        MessageRepeatRowPayload(
          id: rep.id,
          messageID: rep.messageID,
          receivedAt: sanitizeFinite(rep.receivedAt.timeIntervalSince1970),
          pathNodes: rep.pathNodes,
          pathLength: rep.pathLength,
          snr: sanitizeOptionalFinite(rep.snr),
          rssi: rep.rssi.map(Int64.init),
          rxLogEntryID: rep.rxLogEntryID
        )
      }
    ) { delta in
      reportProgress(.migratingMessages, delta)
    }

    counts["reactions"] = try streamModelTable(
      Reaction.self,
      table: .reactions,
      context: context,
      blobBytes: { _ in 0 },
      transform: { reaction in
        let preCollapseRadioID = state.preCollapseRadioID(for: reaction.radioID)
        let canonicalRadioID = state.resolveRadioID(reaction.radioID)
        let resolvedChannelID = reaction.channelIndex.flatMap {
          state.resolveChannelID(originalRadioID: reaction.radioID, channelIndex: $0)
        }
        return ReactionRowPayload(
          id: reaction.id,
          messageID: reaction.messageID,
          emoji: reaction.emoji,
          senderName: reaction.senderName,
          messageHash: reaction.messageHash,
          rawText: reaction.rawText,
          receivedAt: sanitizeFinite(reaction.receivedAt.timeIntervalSince1970),
          channelIndex: reaction.channelIndex,
          channelID: resolvedChannelID,
          contactID: reaction.contactID.map { state.resolveContactID($0, originalRadioID: reaction.radioID) },
          radioID: canonicalRadioID,
          legacyRadioID: preCollapseRadioID
        )
      }
    ) { delta in
      reportProgress(.migratingMessages, delta)
    }

    counts["room_messages"] = try streamModelTable(
      RoomMessage.self,
      table: .roomMessages,
      context: context,
      blobBytes: { _ in 0 },
      transform: { roomMsg in
        RoomMessageRowPayload(
          id: roomMsg.id,
          sessionID: state.resolveSessionID(roomMsg.sessionID),
          authorKeyPrefix: roomMsg.authorKeyPrefix,
          authorName: roomMsg.authorName,
          text: roomMsg.text,
          timestamp: roomMsg.timestamp,
          createdAt: sanitizeFinite(roomMsg.createdAt.timeIntervalSince1970),
          isFromSelf: roomMsg.isFromSelf,
          deduplicationKey: roomMsg.deduplicationKey,
          statusRawValue: Int64(roomMsg.statusRawValue),
          ackCode: roomMsg.ackCode,
          roundTripTime: roomMsg.roundTripTime,
          retryAttempt: Int64(roomMsg.retryAttempt),
          maxRetryAttempts: Int64(roomMsg.maxRetryAttempts),
          failureSeen: roomMsg.failureSeen
        )
      }
    ) { delta in
      reportProgress(.migratingMessages, delta)
    }
  }

  // MARK: - Diagnostics & Discovery Entity Migration

  private func migrateDiagnosticsEntities(
    context: BatchStreamContext,
    state: MigrationTransformState,
    counts: inout [String: Int],
    reportProgress: (LegacyMigrationPhase, Int) -> Void
  ) throws {
    counts["saved_trace_paths"] = try streamModelTable(
      SavedTracePath.self,
      table: .savedTracePaths,
      context: context,
      blobBytes: { $0.pathBytes.count },
      transform: { path in
        SavedTracePathRowPayload(
          id: path.id,
          radioID: state.resolveRadioID(path.radioID),
          name: path.name,
          pathBytes: path.pathBytes,
          hashSize: Int64(path.hashSize),
          createdDate: sanitizeFinite(path.createdDate.timeIntervalSince1970)
        )
      }
    ) { delta in
      reportProgress(.migratingMetadata, delta)
    }

    let hopsDecoder = JSONDecoder()
    counts["trace_path_runs"] = try streamModelTable(
      TracePathRun.self,
      table: .tracePathRuns,
      context: context,
      blobBytes: { $0.hopsSNR.count * MemoryLayout<Double>.stride },
      transform: { run in
        let decodedHops = (try? hopsDecoder.decode([Double].self, from: run.hopsData)) ?? []
        return TracePathRunRowPayload(
          id: run.id,
          savedPathID: run.savedPath?.id,
          date: sanitizeFinite(run.date.timeIntervalSince1970),
          success: run.success,
          roundTripMs: Int64(run.roundTripMs),
          hopsSNR: decodedHops.map(sanitizeFinite)
        )
      }
    ) { delta in
      reportProgress(.migratingMetadata, delta)
    }

    let rawBlockedSenders = try context.modelContext.fetch(FetchDescriptor<BlockedChannelSender>())
    let dedupedBlocked = deduplicateBlockedChannelSenders(rawBlockedSenders, state: state)
    counts["blocked_channel_senders"] = try streamRows(
      dedupedBlocked,
      table: .blockedChannelSenders,
      context: context,
      blobBytes: { _ in 0 }
    ) { delta in
      reportProgress(.migratingMetadata, delta)
    }

    counts["node_status_snapshots"] = try streamModelTable(
      NodeStatusSnapshot.self,
      table: .nodeStatusSnapshots,
      context: context,
      blobBytes: { _ in 0 },
      transform: { snap in
        NodeStatusSnapshotRowPayload(
          id: snap.id,
          timestamp: sanitizeFinite(snap.timestamp.timeIntervalSince1970),
          nodePublicKey: snap.nodePublicKey,
          selfRadioID: snap.selfRadioID.map { state.resolveRadioID($0) },
          batteryMillivolts: snap.batteryMillivolts,
          lastSNR: sanitizeOptionalFinite(snap.lastSNR),
          lastRSSI: snap.lastRSSI.map(Int64.init),
          noiseFloor: snap.noiseFloor,
          uptimeSeconds: snap.uptimeSeconds,
          rxAirtimeSeconds: snap.rxAirtimeSeconds,
          packetsSent: snap.packetsSent,
          packetsReceived: snap.packetsReceived,
          receiveErrors: snap.receiveErrors,
          sentDirect: snap.sentDirect,
          sentFlood: snap.sentFlood,
          receivedDirect: snap.receivedDirect,
          receivedFlood: snap.receivedFlood,
          directDuplicates: snap.directDuplicates,
          floodDuplicates: snap.floodDuplicates,
          postedCount: snap.postedCount,
          postPushCount: snap.postPushCount,
          neighborSnapshots: snap.neighborSnapshots?.map {
            NeighborSnapshotEntryPayload(
              publicKeyPrefix: $0.publicKeyPrefix,
              secondsAgo: Int64($0.secondsAgo),
              snr: sanitizeFinite($0.snr)
            )
          },
          telemetryEntries: snap.telemetryEntries?.map {
            TelemetrySnapshotEntryPayload(
              channel: Int64($0.channel),
              type: $0.type,
              value: sanitizeFinite($0.value)
            )
          },
          latitude: sanitizeOptionalFinite(snap.latitude),
          longitude: sanitizeOptionalFinite(snap.longitude),
          altitude: sanitizeOptionalFinite(snap.altitude)
        )
      }
    ) { delta in
      reportProgress(.migratingMetadata, delta)
    }

    let rawDiscovered = try context.modelContext.fetch(FetchDescriptor<DiscoveredNode>())
    let dedupedDiscovered = deduplicateDiscoveredNodes(rawDiscovered, state: state)
    counts["discovered_nodes"] = try streamRows(
      dedupedDiscovered,
      table: .discoveredNodes,
      context: context,
      blobBytes: { $0.outPath.count }
    ) { delta in
      reportProgress(.migratingMetadata, delta)
    }
  }

  // MARK: - Local State Entity Migration

  private func migrateLocalStateEntities(
    context: BatchStreamContext,
    state: MigrationTransformState,
    counts: inout [String: Int],
    reportProgress: (LegacyMigrationPhase, Int) -> Void
  ) throws {
    counts["link_preview_data"] = try streamModelTable(
      LinkPreviewData.self,
      table: .linkPreviewData,
      context: context,
      blobBytes: { ($0.imageData?.count ?? 0) + ($0.iconData?.count ?? 0) },
      transform: { preview in
        LinkPreviewDataRowPayload(
          url: preview.url,
          title: preview.title,
          imageData: Self.sanitizeExternalStorageBlob(preview.imageData),
          iconData: Self.sanitizeExternalStorageBlob(preview.iconData),
          imageWidth: preview.imageWidth.map(Int64.init),
          imageHeight: preview.imageHeight.map(Int64.init),
          fetchedAt: sanitizeFinite(preview.fetchedAt.timeIntervalSince1970)
        )
      }
    ) { delta in
      reportProgress(.migratingMetadata, delta)
    }

    counts["pending_sends"] = try streamModelTable(
      PendingSend.self,
      table: .pendingSends,
      context: context,
      blobBytes: { _ in 0 },
      transform: { send in
        let preCollapseRadioID = state.preCollapseRadioID(for: send.radioID)
        let canonicalRadioID = state.resolveRadioID(send.radioID)
        let resolvedChannelID = send.channelIndex.flatMap {
          state.resolveChannelID(originalRadioID: send.radioID, channelIndex: $0)
        }
        return PendingSendRowPayload(
          id: send.id,
          radioID: canonicalRadioID,
          legacyRadioID: preCollapseRadioID,
          messageID: send.messageID,
          kindRawValue: Int64(send.kindRawValue),
          contactID: send.contactID.map { state.resolveContactID($0, originalRadioID: send.radioID) },
          channelID: resolvedChannelID,
          channelIndex: send.channelIndex,
          isResend: send.isResend,
          isSingleAttempt: send.isSingleAttempt,
          messageText: send.messageText,
          messageTimestamp: send.messageTimestamp,
          localNodeName: send.localNodeName,
          sequence: Int64(send.sequence),
          enqueuedAt: sanitizeFinite(send.enqueuedAt.timeIntervalSince1970),
          attemptCount: send.attemptCount.map(Int64.init),
          nextWireAttempt: send.nextWireAttempt,
          ackCodes: send.ackCodes,
          ackSentAt: sanitizeOptionalFinite(send.ackSentAt?.timeIntervalSince1970),
          ackDeadline: sanitizeOptionalFinite(send.ackDeadline?.timeIntervalSince1970)
        )
      }
    ) { delta in
      reportProgress(.migratingMetadata, delta)
    }

    counts["pending_radio_erases"] = try streamModelTable(
      PendingRadioErase.self,
      table: .pendingRadioErases,
      context: context,
      blobBytes: { _ in 0 },
      transform: { erase in
        let explicitPairingID = erase.pairingID == Self.zeroUUID ? nil : erase.pairingID
        if let canonicalRadioID = state.resolveMigratedDeviceRadioID(
          eraseRadioID: erase.radioID,
          eraseDeviceID: erase.deviceID
        ) {
          let fallbackPeripheralID = state.bluetoothPeripheralID(
            forCanonicalRadioID: canonicalRadioID,
            legacyRadioID: erase.radioID,
            deviceID: erase.deviceID
          )
          return PendingRadioEraseRowPayload(
            radioID: canonicalRadioID,
            bluetoothPeripheralID: explicitPairingID ?? fallbackPeripheralID,
            radioName: erase.radioName,
            isFactoryReset: erase.isFactoryReset
          )
        }
        return PendingRadioEraseRowPayload(
          radioID: erase.radioID,
          bluetoothPeripheralID: explicitPairingID,
          radioName: erase.radioName,
          isFactoryReset: erase.isFactoryReset
        )
      }
    ) { delta in
      reportProgress(.migratingMetadata, delta)
    }
  }

  // MARK: - Deterministic Deduplication

  private static func inspectClonedDeviceSchema(at cloneStoreURL: URL) throws -> DeviceSchemaInspection {
    var db: OpaquePointer?
    // Open read-write on the disposable clone so SQLite recovers an uncheckpointed -wal without -shm.
    let openRC = sqlite3_open_v2(cloneStoreURL.path, &db, SQLITE_OPEN_READWRITE | SQLITE_OPEN_NOMUTEX, nil)
    guard openRC == SQLITE_OK, let handle = db else {
      let msg = db.flatMap { sqlite3_errmsg($0) }.map { String(cString: $0) } ?? "SQLite open failed (\(openRC))"
      if let handle = db { sqlite3_close_v2(handle) }
      throw LegacyMigrationError.cloneFailed("Failed to inspect cloned store schema: \(msg)")
    }
    defer { sqlite3_close_v2(handle) }
    sqlite3_busy_timeout(handle, 5000)

    let queryOnlyRC = sqlite3_exec(handle, "PRAGMA query_only = ON;", nil, nil, nil)
    guard queryOnlyRC == SQLITE_OK else {
      let msg = sqlite3_errmsg(handle).map { String(cString: $0) } ?? "PRAGMA query_only failed (\(queryOnlyRC))"
      throw LegacyMigrationError.cloneFailed("Failed to lock cloned store schema inspection: \(msg)")
    }

    var hasDeviceTable = false
    var hasDeviceIDColumn = false
    var hasDeviceRadioIDColumn = false

    do {
      var pragmaStmt: OpaquePointer?
      let prepRC = sqlite3_prepare_v2(handle, "PRAGMA table_info(ZDEVICE);", -1, &pragmaStmt, nil)
      guard prepRC == SQLITE_OK, let statement = pragmaStmt else {
        let msg = sqlite3_errmsg(handle).map { String(cString: $0) } ?? "PRAGMA table_info failed (\(prepRC))"
        throw LegacyMigrationError.cloneFailed("Failed to inspect ZDEVICE columns: \(msg)")
      }
      defer { sqlite3_finalize(statement) }

      while true {
        let stepRC = sqlite3_step(statement)
        if stepRC == SQLITE_ROW {
          hasDeviceTable = true
          if let namePtr = sqlite3_column_text(statement, 1) {
            let columnName = String(cString: namePtr)
            if columnName.caseInsensitiveCompare("ZID") == .orderedSame {
              hasDeviceIDColumn = true
            } else if columnName.caseInsensitiveCompare("ZRADIOID") == .orderedSame {
              hasDeviceRadioIDColumn = true
            }
          }
        } else if stepRC == SQLITE_DONE {
          break
        } else {
          let msg = sqlite3_errmsg(handle).map { String(cString: $0) } ?? "PRAGMA table_info step failed (\(stepRC))"
          throw LegacyMigrationError.cloneFailed("Failed to read ZDEVICE columns: \(msg)")
        }
      }
    }

    guard hasDeviceTable, hasDeviceRadioIDColumn else {
      return DeviceSchemaInspection(hasDeviceRadioIDColumn: false, deviceIDsWithNullRadioID: [])
    }
    guard hasDeviceIDColumn else {
      return DeviceSchemaInspection(hasDeviceRadioIDColumn: true, deviceIDsWithNullRadioID: [])
    }

    var nullRadioIDDeviceIDs = Set<UUID>()
    var selectStmt: OpaquePointer?
    let prepRC = sqlite3_prepare_v2(
      handle,
      "SELECT ZID, ZRADIOID FROM ZDEVICE WHERE ZRADIOID IS NULL;",
      -1,
      &selectStmt,
      nil
    )
    guard prepRC == SQLITE_OK, let statement = selectStmt else {
      let msg = sqlite3_errmsg(handle).map { String(cString: $0) } ?? "ZDEVICE query failed (\(prepRC))"
      throw LegacyMigrationError.cloneFailed("Failed to inspect ZDEVICE radio IDs: \(msg)")
    }
    defer { sqlite3_finalize(statement) }

    while true {
      let stepRC = sqlite3_step(statement)
      if stepRC == SQLITE_ROW {
        if let deviceID = decodeSQLiteUUID(statement: statement, column: 0) {
          nullRadioIDDeviceIDs.insert(deviceID)
        }
      } else if stepRC == SQLITE_DONE {
        break
      } else {
        let msg = sqlite3_errmsg(handle).map { String(cString: $0) } ?? "ZDEVICE query step failed (\(stepRC))"
        throw LegacyMigrationError.cloneFailed("Failed to read ZDEVICE radio IDs: \(msg)")
      }
    }

    return DeviceSchemaInspection(
      hasDeviceRadioIDColumn: true,
      deviceIDsWithNullRadioID: nullRadioIDDeviceIDs
    )
  }

  private static func decodeSQLiteUUID(statement: OpaquePointer, column: Int32) -> UUID? {
    switch sqlite3_column_type(statement, column) {
    case SQLITE_BLOB:
      guard sqlite3_column_bytes(statement, column) == 16,
            let rawBytes = sqlite3_column_blob(statement, column) else {
        return nil
      }
      let bytes = rawBytes.assumingMemoryBound(to: UInt8.self)
      return UUID(uuid: (
        bytes[0], bytes[1], bytes[2], bytes[3],
        bytes[4], bytes[5], bytes[6], bytes[7],
        bytes[8], bytes[9], bytes[10], bytes[11],
        bytes[12], bytes[13], bytes[14], bytes[15]
      ))
    case SQLITE_TEXT:
      guard let text = sqlite3_column_text(statement, column) else { return nil }
      return UUID(uuidString: String(cString: text))
    default:
      return nil
    }
  }

  private func collectReferencedChildRadioIDs(
    in modelContext: ModelContext,
    cancel: FfiCancelToken
  ) throws -> Set<UUID> {
    var radioIDs = Set<UUID>()

    func collect<Model: PersistentModel>(_ type: Model.Type, extract: (Model) -> UUID?) throws {
      try checkCancelled(cancel)
      try autoreleasepool {
        try modelContext.enumerate(FetchDescriptor<Model>(), batchSize: Self.maxRowsPerBatch) { model in
          try autoreleasepool {
            try checkCancelled(cancel)
            if let radioID = extract(model) {
              radioIDs.insert(radioID)
            }
          }
        }
      }
    }

    try collect(Contact.self) { $0.radioID }
    try collect(Channel.self) { $0.radioID }
    try collect(Message.self) { $0.radioID }
    try collect(Reaction.self) { $0.radioID }
    try collect(RemoteNodeSession.self) { $0.radioID }
    try collect(SavedTracePath.self) { $0.radioID }
    try collect(DiscoveredNode.self) { $0.radioID }
    try collect(BlockedChannelSender.self) { $0.radioID }
    try collect(PendingSend.self) { $0.radioID }
    try collect(PendingRadioErase.self) { $0.radioID }
    try collect(NodeStatusSnapshot.self) { $0.selfRadioID }

    return radioIDs
  }

  private func deduplicateDevices(
    _ devices: [Device],
    deviceSchemaInspection: DeviceSchemaInspection?,
    referencedChildRadioIDs: Set<UUID>,
    state: inout MigrationTransformState
  ) throws -> [DeviceRowPayload] {
    var candidates: [DeviceRowPayload] = []
    candidates.reserveCapacity(devices.count)

    let hasDeviceRadioIDColumn = deviceSchemaInspection?.hasDeviceRadioIDColumn ?? true
    let deviceIDsWithNullRadioID = deviceSchemaInspection?.deviceIDsWithNullRadioID ?? []

    for device in devices {
      let deviceNeedsPreMigration = state.needsRadioIDMigration && (
        !hasDeviceRadioIDColumn
          || deviceIDsWithNullRadioID.contains(device.id)
          || device.radioID == device.id
          || (referencedChildRadioIDs.contains(device.id) && !referencedChildRadioIDs.contains(device.radioID))
      )
      let assignedRadioID: UUID
      if deviceNeedsPreMigration {
        assignedRadioID = Self.derivePreMigrationRadioID(forDeviceID: device.id)
        state.preMigrationDeviceIDToRadioID[device.id] = assignedRadioID
      } else {
        assignedRadioID = device.radioID
      }
      candidates.append(
        DeviceRowPayload(
          id: device.id,
          radioID: assignedRadioID,
          publicKey: device.publicKey,
          nodeName: device.nodeName,
          firmwareVersion: device.firmwareVersion,
          firmwareVersionString: device.firmwareVersionString,
          manufacturerName: device.manufacturerName,
          buildDate: device.buildDate,
          maxContacts: device.maxContacts,
          maxChannels: device.maxChannels,
          frequency: device.frequency,
          bandwidth: device.bandwidth,
          spreadingFactor: device.spreadingFactor,
          codingRate: device.codingRate,
          txPower: Int8(truncatingIfNeeded: device.txPower),
          maxTxPower: Int8(truncatingIfNeeded: device.maxTxPower),
          latitude: sanitizeFinite(device.latitude),
          longitude: sanitizeFinite(device.longitude),
          blePin: device.blePin,
          clientRepeat: device.clientRepeat,
          pathHashMode: device.pathHashMode,
          defaultFloodScopeName: device.defaultFloodScopeName,
          preRepeatFrequency: device.preRepeatFrequency,
          preRepeatBandwidth: device.preRepeatBandwidth,
          preRepeatSpreadingFactor: device.preRepeatSpreadingFactor,
          preRepeatCodingRate: device.preRepeatCodingRate,
          manualAddContacts: device.manualAddContacts,
          autoAddConfig: device.autoAddConfig,
          autoAddMaxHops: device.autoAddMaxHops,
          multiAcks: device.multiAcks,
          telemetryModeBase: device.telemetryModeBase,
          telemetryModeLoc: device.telemetryModeLoc,
          telemetryModeEnv: device.telemetryModeEnv,
          advertLocationPolicy: device.advertLocationPolicy,
          lastConnected: sanitizeFinite(device.lastConnected.timeIntervalSince1970),
          lastContactSync: device.lastContactSync,
          isActive: device.isActive,
          ocvPreset: device.ocvPreset,
          appliedRadioPresetID: device.appliedRadioPresetID,
          customOCVArrayString: device.customOCVArrayString,
          connectionMethods: device.connectionMethods.map(ConnectionMethodPayload.init),
          knownRegions: device.knownRegions
        )
      )
    }

    candidates.sort { lhs, rhs in
      if lhs.isActive != rhs.isActive { return lhs.isActive }
      if lhs.lastConnected != rhs.lastConnected { return lhs.lastConnected > rhs.lastConnected }
      if lhs.lastContactSync != rhs.lastContactSync { return lhs.lastContactSync > rhs.lastContactSync }
      if lhs.connectionMethods.count != rhs.connectionMethods.count {
        return lhs.connectionMethods.count > rhs.connectionMethods.count
      }
      if lhs.radioID.uuidString != rhs.radioID.uuidString {
        return lhs.radioID.uuidString < rhs.radioID.uuidString
      }
      return lhs.id.uuidString < rhs.id.uuidString
    }

    var survivors: [DeviceRowPayload] = []
    var survivorCanonicalRadioIDs: [UUID] = []
    var indexByRadioID: [UUID: Int] = [:]
    var indexByPublicKey: [Data: Int] = [:]
    var indexByDeviceID: [UUID: Int] = [:]
    var hasActiveSurvivor = false

    for var candidate in candidates {
      let existingIndex = indexByRadioID[candidate.radioID]
        ?? indexByPublicKey[candidate.publicKey]
        ?? indexByDeviceID[candidate.id]
      let candidateBluetoothID = candidate.connectionMethods.compactMap(\.bluetoothPeripheralUUID).first

      if let idx = existingIndex {
        let canonicalRadioID = survivorCanonicalRadioIDs[idx]
        state.recordRadioIDRemap(legacyRadioID: candidate.radioID, canonicalRadioID: canonicalRadioID)
        if state.preMigrationDeviceIDToRadioID[candidate.id] != nil {
          state.recordRadioIDRemap(legacyRadioID: candidate.id, canonicalRadioID: canonicalRadioID)
        }
        if candidate.id != survivors[idx].id {
          state.deviceIDRemap[candidate.id] = survivors[idx].id
        }
        state.deviceIDToCanonicalRadioID[candidate.id] = canonicalRadioID
        if let candidateBluetoothID {
          state.recordBluetoothPeripheral(
            candidateBluetoothID,
            canonicalRadioID: canonicalRadioID,
            legacyRadioID: candidate.radioID,
            deviceID: candidate.id
          )
        }
        survivors[idx].mergeAuxiliary(from: candidate)
      } else {
        let canonicalRadioID = try Self.deriveCanonicalRadioID(
          publicKey: candidate.publicKey,
          legacyRadioID: candidate.radioID
        )
        if candidate.isActive {
          if hasActiveSurvivor {
            candidate.isActive = false
          } else {
            hasActiveSurvivor = true
          }
        }
        let idx = survivors.count
        survivors.append(candidate)
        survivorCanonicalRadioIDs.append(canonicalRadioID)
        state.survivingRadioIDs.insert(canonicalRadioID)
        state.survivingLegacyRadioIDs.insert(candidate.radioID)
        state.recordRadioIDRemap(legacyRadioID: candidate.radioID, canonicalRadioID: canonicalRadioID)
        if state.preMigrationDeviceIDToRadioID[candidate.id] != nil {
          state.survivingLegacyRadioIDs.insert(candidate.id)
          state.recordRadioIDRemap(legacyRadioID: candidate.id, canonicalRadioID: canonicalRadioID)
        }
        state.deviceIDToCanonicalRadioID[candidate.id] = canonicalRadioID
        if let candidateBluetoothID {
          state.recordBluetoothPeripheral(
            candidateBluetoothID,
            canonicalRadioID: canonicalRadioID,
            legacyRadioID: candidate.radioID,
            deviceID: candidate.id
          )
        }
        indexByRadioID[candidate.radioID] = idx
        indexByPublicKey[candidate.publicKey] = idx
        indexByDeviceID[candidate.id] = idx
      }
    }

    return survivors
  }

  private struct ContactDedupeMetadata {
    let modelID: PersistentIdentifier
    let id: UUID
    let radioID: UUID
    let textRulesID: UUID?
    let textRulesOverrideRawValue: String
    let publicKey: Data
    let name: String
    let typeRawValue: UInt8
    let flags: UInt8
    let outPathLength: Int
    let outPath: Data
    let lastAdvertTimestamp: UInt32
    let latitude: Double
    let longitude: Double
    let lastModified: UInt32
    let lastHeardTimestamp: UInt32
    let nickname: String?
    let isBlocked: Bool
    let isMuted: Bool
    let isFavorite: Bool
    let isPinned: Bool
    let lastMessageDate: Date?
    let unreadCount: Int
    let unreadMentionCount: Int
    let ocvPreset: String?
    let customOCVArrayString: String?
    let isMyNode: Bool
    let myNodeFirmwareVersion: String?

    init(_ contact: Contact) {
      modelID = contact.persistentModelID
      id = contact.id
      radioID = contact.radioID
      textRulesID = contact.textRulesID
      textRulesOverrideRawValue = contact.textRulesOverrideRawValue
      publicKey = contact.publicKey
      name = contact.name
      typeRawValue = contact.typeRawValue
      flags = contact.flags
      outPathLength = contact.outPathLength
      outPath = contact.outPath
      lastAdvertTimestamp = contact.lastAdvertTimestamp
      latitude = contact.latitude
      longitude = contact.longitude
      lastModified = contact.lastModified
      lastHeardTimestamp = contact.lastHeardTimestamp
      nickname = contact.nickname
      isBlocked = contact.isBlocked
      isMuted = contact.isMuted
      isFavorite = contact.isFavorite
      isPinned = contact.isPinned
      lastMessageDate = contact.lastMessageDate
      unreadCount = contact.unreadCount
      unreadMentionCount = contact.unreadMentionCount
      ocvPreset = contact.ocvPreset
      customOCVArrayString = contact.customOCVArrayString
      isMyNode = contact.isMyNode
      myNodeFirmwareVersion = contact.myNodeFirmwareVersion
    }
  }

  private struct MergedContactPlan {
    let id: UUID
    let radioID: UUID
    let publicKey: Data
    let name: String
    let typeRawValue: UInt8
    let flags: UInt8
    let outPathLength: Int64
    let outPath: Data
    let lastAdvertTimestamp: UInt32
    let latitude: Double
    let longitude: Double
    let lastModified: UInt32
    let lastHeardTimestamp: UInt32
    let nickname: String?
    let isBlocked: Bool
    let isMuted: Bool
    let isFavorite: Bool
    let isPinned: Bool
    let lastMessageDate: Double?
    let unreadCount: Int64
    let unreadMentionCount: Int64
    let ocvPreset: String?
    let customOCVArrayString: String?
    let isMyNode: Bool
    let myNodeFirmwareVersion: String?
    let candidateAvatarModelIDs: [PersistentIdentifier]

    func makePayload(avatarImageData: Data?) -> ContactRowPayload {
      ContactRowPayload(
        id: id,
        radioID: radioID,
        publicKey: publicKey,
        name: name,
        typeRawValue: typeRawValue,
        flags: flags,
        outPathLength: outPathLength,
        outPath: outPath,
        lastAdvertTimestamp: lastAdvertTimestamp,
        latitude: latitude,
        longitude: longitude,
        lastModified: lastModified,
        lastHeardTimestamp: lastHeardTimestamp,
        nickname: nickname,
        isBlocked: isBlocked,
        isMuted: isMuted,
        isFavorite: isFavorite,
        isPinned: isPinned,
        lastMessageDate: lastMessageDate,
        unreadCount: unreadCount,
        unreadMentionCount: unreadMentionCount,
        ocvPreset: ocvPreset,
        customOCVArrayString: customOCVArrayString,
        isMyNode: isMyNode,
        myNodeFirmwareVersion: myNodeFirmwareVersion,
        avatarImageData: avatarImageData
      )
    }
  }

  private func streamDeduplicatedContacts(
    context: BatchStreamContext,
    state: inout MigrationTransformState,
    onBatchWritten: (Int) -> Void
  ) throws -> Int {
    var grouped: [RadioPublicKey: [ContactDedupeMetadata]] = [:]
    try autoreleasepool {
      try context.modelContext.enumerate(FetchDescriptor<Contact>(), batchSize: Self.maxRowsPerBatch) { contact in
        try autoreleasepool {
          try checkCancelled(context.cancel)
          let resolvedRadioID = state.resolveRadioID(contact.radioID)
          let key = RadioPublicKey(radioID: resolvedRadioID, publicKey: contact.publicKey)
          grouped[key, default: []].append(ContactDedupeMetadata(contact))
        }
      }
    }

    guard !grouped.isEmpty else { return 0 }

    var plans: [MergedContactPlan] = []
    plans.reserveCapacity(grouped.count)

    for (key, group) in grouped.sorted(by: { $0.key < $1.key }) {
      let sorted = group.sorted { lhs, rhs in
        let lDate = lhs.lastMessageDate ?? .distantPast
        let rDate = rhs.lastMessageDate ?? .distantPast
        if lDate != rDate { return lDate > rDate }
        let lRecency = max(lhs.lastModified, lhs.lastHeardTimestamp)
        let rRecency = max(rhs.lastModified, rhs.lastHeardTimestamp)
        if lRecency != rRecency { return lRecency > rRecency }
        if lhs.isFavorite != rhs.isFavorite { return lhs.isFavorite }
        if lhs.isPinned != rhs.isPinned { return lhs.isPinned }
        if lhs.isMyNode != rhs.isMyNode { return lhs.isMyNode }
        return lhs.id.uuidString < rhs.id.uuidString
      }

      guard let survivor = sorted.first else { continue }
      let canonicalContactID = try Self.deriveCanonicalContactID(
        canonicalRadioID: key.radioID,
        contactPublicKey: key.publicKey
      )
      var nickname = survivor.nickname
      var isBlocked = survivor.isBlocked
      var isMuted = survivor.isMuted
      var isFavorite = survivor.isFavorite
      var isPinned = survivor.isPinned || (state.shouldPromoteFavoriteToPinned && survivor.isFavorite)
      var lastMessageDate = survivor.lastMessageDate
      var unreadCount = survivor.unreadCount
      var unreadMentionCount = survivor.unreadMentionCount
      var lastHeardTimestamp = survivor.lastHeardTimestamp
      var ocvPreset = survivor.ocvPreset
      var customOCVArrayString = survivor.customOCVArrayString
      var isMyNode = survivor.isMyNode
      var myNodeFirmwareVersion = survivor.myNodeFirmwareVersion
      var textRulesOverride = survivor.textRulesOverrideRawValue

      for member in sorted {
        let preCollapseRadioID = state.preCollapseRadioID(for: member.radioID)
        state.contactIDRemap[member.id] = canonicalContactID
        state.perRadioContactIDRemap[LegacyContactKey(radioID: preCollapseRadioID, contactID: member.id)] = canonicalContactID
        if member.radioID != preCollapseRadioID {
          state.perRadioContactIDRemap[LegacyContactKey(radioID: member.radioID, contactID: member.id)] = canonicalContactID
        }
        state.registerTextRulesMapping(
          originalRadioID: member.radioID,
          preCollapseRadioID: preCollapseRadioID,
          resolvedRadioID: key.radioID,
          rowID: member.id,
          textRulesID: member.textRulesID,
          canonicalRowID: canonicalContactID
        )
      }

      for duplicate in sorted.dropFirst() {
        nickname = nickname ?? duplicate.nickname
        isBlocked = isBlocked || duplicate.isBlocked
        isMuted = isMuted || duplicate.isMuted
        isFavorite = isFavorite || duplicate.isFavorite
        isPinned = isPinned || duplicate.isPinned || (state.shouldPromoteFavoriteToPinned && duplicate.isFavorite)
        lastMessageDate = maxOptionalDate(lastMessageDate, duplicate.lastMessageDate)
        unreadCount = max(unreadCount, duplicate.unreadCount)
        unreadMentionCount = max(unreadMentionCount, duplicate.unreadMentionCount)
        lastHeardTimestamp = max(lastHeardTimestamp, duplicate.lastHeardTimestamp)
        ocvPreset = ocvPreset ?? duplicate.ocvPreset
        customOCVArrayString = customOCVArrayString ?? duplicate.customOCVArrayString
        isMyNode = isMyNode || duplicate.isMyNode
        myNodeFirmwareVersion = myNodeFirmwareVersion ?? duplicate.myNodeFirmwareVersion
        textRulesOverride = mergeTextRulesOverride(primary: textRulesOverride, secondary: duplicate.textRulesOverrideRawValue)
      }

      if survivor.typeRawValue == Self.chatContactTypeRawValue {
        state.recordTextRulesConversation(
          kind: .directMessage,
          key: LegacyTextRulesKey(radioID: key.radioID, conversationID: canonicalContactID),
          overrideRawValue: textRulesOverride
        )
      }

      plans.append(
        MergedContactPlan(
          id: canonicalContactID,
          radioID: key.radioID,
          publicKey: survivor.publicKey,
          name: survivor.name,
          typeRawValue: survivor.typeRawValue,
          flags: survivor.flags,
          outPathLength: Int64(survivor.outPathLength),
          outPath: survivor.outPath,
          lastAdvertTimestamp: survivor.lastAdvertTimestamp,
          latitude: sanitizeFinite(survivor.latitude),
          longitude: sanitizeFinite(survivor.longitude),
          lastModified: survivor.lastModified,
          lastHeardTimestamp: lastHeardTimestamp,
          nickname: nickname,
          isBlocked: isBlocked,
          isMuted: isMuted,
          isFavorite: isFavorite,
          isPinned: isPinned,
          lastMessageDate: sanitizeOptionalFinite(lastMessageDate?.timeIntervalSince1970),
          unreadCount: Int64(unreadCount),
          unreadMentionCount: Int64(unreadMentionCount),
          ocvPreset: ocvPreset,
          customOCVArrayString: customOCVArrayString,
          isMyNode: isMyNode,
          myNodeFirmwareVersion: myNodeFirmwareVersion,
          candidateAvatarModelIDs: sorted.map(\.modelID)
        )
      )
    }

    var writer = BatchWriter<ContactRowPayload>(
      migrator: self,
      table: .contacts,
      context: context,
      capacity: min(plans.count, Self.maxRowsPerBatch)
    )
    for plan in plans {
      try autoreleasepool {
        var avatarImageData: Data?
        for modelID in plan.candidateAvatarModelIDs {
          if let contact = context.modelContext.model(for: modelID) as? Contact,
             let sanitized = Self.sanitizeExternalStorageBlob(contact.avatarImageData) {
            avatarImageData = sanitized
            break
          }
        }
        let payload = plan.makePayload(avatarImageData: avatarImageData)
        try writer.append(
          blobBytes: avatarImageData?.count ?? 0,
          makeRow: { payload },
          onBatchWritten: onBatchWritten
        )
      }
    }
    try writer.flush(onBatchWritten: onBatchWritten)
    return writer.totalWritten
  }

  private struct RankedChannelEmission {
    let payload: ChannelRowPayload
    let slotRank: ChannelSlotRank
    let rawSlotRadioIDs: Set<UUID>
  }

  private struct ChannelSlotRank: Comparable {
    let isFromSurvivingLegacyRadio: Bool
    let isEnabled: Bool
    let lastMessageEpoch: Double
    let hasName: Bool
    let index: UInt8
    let idString: String

    init(channel: Channel, isFromSurvivingLegacyRadio: Bool) {
      self.isFromSurvivingLegacyRadio = isFromSurvivingLegacyRadio
      isEnabled = channel.isEnabled
      lastMessageEpoch = (channel.lastMessageDate ?? .distantPast).timeIntervalSince1970
      hasName = !channel.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
      index = channel.index
      idString = channel.id.uuidString
    }

    static func < (lhs: ChannelSlotRank, rhs: ChannelSlotRank) -> Bool {
      if lhs.isFromSurvivingLegacyRadio != rhs.isFromSurvivingLegacyRadio {
        return !lhs.isFromSurvivingLegacyRadio && rhs.isFromSurvivingLegacyRadio
      }
      if lhs.isEnabled != rhs.isEnabled { return !lhs.isEnabled && rhs.isEnabled }
      if lhs.lastMessageEpoch != rhs.lastMessageEpoch { return lhs.lastMessageEpoch < rhs.lastMessageEpoch }
      if lhs.hasName != rhs.hasName { return !lhs.hasName && rhs.hasName }
      if lhs.index != rhs.index { return lhs.index > rhs.index }
      return lhs.idString > rhs.idString
    }
  }

  private func deduplicateChannels(
    _ channels: [Channel],
    state: inout MigrationTransformState
  ) throws -> [ChannelRowPayload] {
    struct GroupedChannelEntry {
      let channel: Channel
      let preCollapseRadioID: UUID
      let canonicalChannelID: UUID
    }

    var grouped: [RadioChannelSecret: [GroupedChannelEntry]] = [:]
    for channel in channels {
      let preCollapseRadioID = state.preCollapseRadioID(for: channel.radioID)
      let resolvedRadioID = state.resolveRadioID(channel.radioID)
      guard let canonicalChannelID = try Self.deriveCanonicalChannelID(
        canonicalRadioID: resolvedRadioID,
        slotIndex: channel.index,
        name: channel.name,
        rawSecret: channel.secret
      ) else {
        state.registerPrunedTextRulesKey(
          originalRadioID: channel.radioID,
          preCollapseRadioID: preCollapseRadioID,
          resolvedRadioID: resolvedRadioID,
          conversationID: channel.id
        )
        if let textRulesID = channel.textRulesID {
          state.registerPrunedTextRulesKey(
            originalRadioID: channel.radioID,
            preCollapseRadioID: preCollapseRadioID,
            resolvedRadioID: resolvedRadioID,
            conversationID: textRulesID
          )
        }
        continue
      }
      let normalizedSecret = Self.normalizeLegacyChannelSecret(
        name: channel.name,
        secret: channel.secret,
        slotIndex: channel.index
      )
      let key = RadioChannelSecret(radioID: resolvedRadioID, secret: normalizedSecret)
      grouped[key, default: []].append(
        GroupedChannelEntry(
          channel: channel,
          preCollapseRadioID: preCollapseRadioID,
          canonicalChannelID: canonicalChannelID
        )
      )
    }

    var emissions: [RankedChannelEmission] = []
    emissions.reserveCapacity(grouped.count)

    for (key, group) in grouped.sorted(by: { $0.key < $1.key }) {
      let sorted = group.sorted {
        ChannelSlotRank(
          channel: $0.channel,
          isFromSurvivingLegacyRadio: state.survivingLegacyRadioIDs.contains($0.preCollapseRadioID)
        ) > ChannelSlotRank(
          channel: $1.channel,
          isFromSurvivingLegacyRadio: state.survivingLegacyRadioIDs.contains($1.preCollapseRadioID)
        )
      }
      guard let firstEntry = sorted.first else { continue }
      let survivor = firstEntry.channel
      let canonicalChannelID = firstEntry.canonicalChannelID

      var mergedName = survivor.name
      var isEnabled = survivor.isEnabled
      var isPinned = survivor.isPinned
      var lastMessageDate = survivor.lastMessageDate
      var unreadCount = survivor.unreadCount
      var unreadMentionCount = survivor.unreadMentionCount
      var notificationLevel = Self.normalizeNotificationLevel(
        raw: survivor.notificationLevelRawValue,
        legacyIsMuted: survivor.legacyIsMuted
      )
      var floodScope = Self.normalizeFloodScope(
        modeRawValue: survivor.floodScopeModeRawValue,
        regionScope: survivor.regionScope
      )
      var textRulesOverride = survivor.textRulesOverrideRawValue
      var bestByLegacySlot: [LegacyChannelSlotKey: (rank: ChannelSlotRank, rawRadioIDs: Set<UUID>)] = [:]

      for entry in sorted {
        let ch = entry.channel
        state.channelIDRemap[ch.id] = canonicalChannelID
        state.registerTextRulesMapping(
          originalRadioID: ch.radioID,
          preCollapseRadioID: entry.preCollapseRadioID,
          resolvedRadioID: key.radioID,
          rowID: ch.id,
          textRulesID: ch.textRulesID,
          canonicalRowID: canonicalChannelID
        )
        let slotKey = LegacyChannelSlotKey(radioID: entry.preCollapseRadioID, slotIndex: ch.index)
        let rank = ChannelSlotRank(
          channel: ch,
          isFromSurvivingLegacyRadio: state.survivingLegacyRadioIDs.contains(entry.preCollapseRadioID)
        )
        if var existing = bestByLegacySlot[slotKey] {
          existing.rawRadioIDs.insert(ch.radioID)
          if rank > existing.rank { existing.rank = rank }
          bestByLegacySlot[slotKey] = existing
        } else {
          bestByLegacySlot[slotKey] = (rank: rank, rawRadioIDs: [ch.radioID])
        }
      }

      for entry in sorted.dropFirst() {
        let duplicate = entry.channel
        if mergedName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
           !duplicate.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
          mergedName = duplicate.name
        }
        isEnabled = isEnabled || duplicate.isEnabled
        isPinned = isPinned || duplicate.isPinned
        lastMessageDate = maxOptionalDate(lastMessageDate, duplicate.lastMessageDate)
        unreadCount = max(unreadCount, duplicate.unreadCount)
        unreadMentionCount = max(unreadMentionCount, duplicate.unreadMentionCount)
        let dupNotif = Self.normalizeNotificationLevel(
          raw: duplicate.notificationLevelRawValue,
          legacyIsMuted: duplicate.legacyIsMuted
        )
        if notificationLevel == Self.notificationLevelAll, dupNotif != Self.notificationLevelAll {
          notificationLevel = dupNotif
        }
        if floodScope.mode == "inherit" {
          let dupScope = Self.normalizeFloodScope(
            modeRawValue: duplicate.floodScopeModeRawValue,
            regionScope: duplicate.regionScope
          )
          if dupScope.mode != "inherit" {
            floodScope = dupScope
          }
        }
        textRulesOverride = mergeTextRulesOverride(primary: textRulesOverride, secondary: duplicate.textRulesOverrideRawValue)
      }

      state.recordTextRulesConversation(
        kind: LegacyTextRulesPreference.Kind.forChannel(canonicalSecret: key.secret, name: mergedName),
        key: LegacyTextRulesKey(radioID: key.radioID, conversationID: canonicalChannelID),
        overrideRawValue: textRulesOverride
      )

      let sanitizedLastMessageDate = sanitizeOptionalFinite(lastMessageDate?.timeIntervalSince1970)
      for (slotKey, slotEntry) in bestByLegacySlot.sorted(by: { $0.key < $1.key }) {
        emissions.append(
          RankedChannelEmission(
            payload: ChannelRowPayload(
              id: canonicalChannelID,
              radioID: key.radioID,
              legacyRadioID: slotKey.radioID,
              channelIndex: slotKey.slotIndex,
              name: mergedName,
              secret: key.secret,
              isEnabled: isEnabled,
              lastMessageDate: sanitizedLastMessageDate,
              unreadCount: Int64(unreadCount),
              unreadMentionCount: Int64(unreadMentionCount),
              notificationLevel: notificationLevel,
              legacyIsMuted: nil,
              isPinned: isPinned,
              regionScope: floodScope.region,
              floodScopeModeRawValue: floodScope.mode
            ),
            slotRank: slotEntry.rank,
            rawSlotRadioIDs: slotEntry.rawRadioIDs
          )
        )
      }
    }

    // Emit lower-ranked slot claimants before higher-ranked ones so active slot replacement
    // and pre-collapse slot bindings consistently select the highest-ranked claimant.
    let sortedEmissions = emissions.sorted { lhs, rhs in
      if lhs.payload.radioID.uuidString != rhs.payload.radioID.uuidString {
        return lhs.payload.radioID.uuidString < rhs.payload.radioID.uuidString
      }
      if lhs.slotRank != rhs.slotRank {
        return lhs.slotRank < rhs.slotRank
      }
      if lhs.payload.channelIndex != rhs.payload.channelIndex {
        return lhs.payload.channelIndex < rhs.payload.channelIndex
      }
      if lhs.payload.id.uuidString != rhs.payload.id.uuidString {
        return lhs.payload.id.uuidString < rhs.payload.id.uuidString
      }
      return lhs.payload.legacyRadioID.uuidString < rhs.payload.legacyRadioID.uuidString
    }

    for emission in sortedEmissions {
      let legacySlotKey = LegacyChannelSlotKey(
        radioID: emission.payload.legacyRadioID,
        slotIndex: emission.payload.channelIndex
      )
      state.legacyChannelSlotRemap[legacySlotKey] = emission.payload.id
      for rawRadioID in emission.rawSlotRadioIDs where rawRadioID != emission.payload.legacyRadioID {
        state.legacyChannelSlotRemap[
          LegacyChannelSlotKey(radioID: rawRadioID, slotIndex: emission.payload.channelIndex)
        ] = emission.payload.id
      }
    }

    return sortedEmissions.map(\.payload)
  }

  private func deduplicateRemoteNodeSessions(
    _ sessions: [RemoteNodeSession],
    state: inout MigrationTransformState
  ) -> [RemoteNodeSessionRowPayload] {
    var grouped: [RadioPublicKey: [RemoteNodeSession]] = [:]
    for session in sessions {
      let resolvedRadioID = state.resolveRadioID(session.radioID)
      let key = RadioPublicKey(radioID: resolvedRadioID, publicKey: session.publicKey)
      grouped[key, default: []].append(session)
    }

    var results: [RemoteNodeSessionRowPayload] = []
    results.reserveCapacity(grouped.count)

    for (key, group) in grouped.sorted(by: { $0.key < $1.key }) {
      let sorted = group.sorted { lhs, rhs in
        let lMsg = lhs.lastMessageDate ?? .distantPast
        let rMsg = rhs.lastMessageDate ?? .distantPast
        if lMsg != rMsg { return lMsg > rMsg }
        let lConn = lhs.lastConnectedDate ?? .distantPast
        let rConn = rhs.lastConnectedDate ?? .distantPast
        if lConn != rConn { return lConn > rConn }
        if lhs.lastSyncTimestamp != rhs.lastSyncTimestamp { return lhs.lastSyncTimestamp > rhs.lastSyncTimestamp }
        if lhs.isPinned != rhs.isPinned { return lhs.isPinned }
        return lhs.id.uuidString < rhs.id.uuidString
      }

      guard let survivor = sorted.first else { continue }
      var isPinned = survivor.isPinned
      var lastConnectedDate = survivor.lastConnectedDate
      var lastBatteryMillivolts = survivor.lastBatteryMillivolts
      var lastUptimeSeconds = survivor.lastUptimeSeconds
      var lastNoiseFloor = survivor.lastNoiseFloor
      var unreadCount = survivor.unreadCount
      var lastRxAirtimeSeconds = survivor.lastRxAirtimeSeconds
      var neighborCount = survivor.neighborCount
      var lastSyncTimestamp = survivor.lastSyncTimestamp
      var lastMessageDate = survivor.lastMessageDate
      var textRulesOverride = survivor.textRulesOverrideRawValue

      let survivorPreCollapse = state.preCollapseRadioID(for: survivor.radioID)
      state.registerTextRulesMapping(
        originalRadioID: survivor.radioID,
        preCollapseRadioID: survivorPreCollapse,
        resolvedRadioID: key.radioID,
        rowID: nil,
        textRulesID: survivor.textRulesID,
        canonicalRowID: survivor.id
      )

      for duplicate in sorted.dropFirst() {
        let dupPreCollapse = state.preCollapseRadioID(for: duplicate.radioID)
        state.sessionIDRemap[duplicate.id] = survivor.id
        state.registerTextRulesMapping(
          originalRadioID: duplicate.radioID,
          preCollapseRadioID: dupPreCollapse,
          resolvedRadioID: key.radioID,
          rowID: duplicate.id,
          textRulesID: duplicate.textRulesID,
          canonicalRowID: survivor.id
        )
        isPinned = isPinned || duplicate.isPinned
        lastConnectedDate = maxOptionalDate(lastConnectedDate, duplicate.lastConnectedDate)
        lastBatteryMillivolts = lastBatteryMillivolts ?? duplicate.lastBatteryMillivolts
        lastUptimeSeconds = lastUptimeSeconds ?? duplicate.lastUptimeSeconds
        lastNoiseFloor = lastNoiseFloor ?? duplicate.lastNoiseFloor
        unreadCount = max(unreadCount, duplicate.unreadCount)
        lastRxAirtimeSeconds = lastRxAirtimeSeconds ?? duplicate.lastRxAirtimeSeconds
        neighborCount = max(neighborCount, duplicate.neighborCount)
        lastSyncTimestamp = max(lastSyncTimestamp, duplicate.lastSyncTimestamp)
        lastMessageDate = maxOptionalDate(lastMessageDate, duplicate.lastMessageDate)
        textRulesOverride = mergeTextRulesOverride(primary: textRulesOverride, secondary: duplicate.textRulesOverrideRawValue)
      }

      if survivor.roleRawValue == Self.roomServerRoleRawValue {
        state.recordTextRulesConversation(
          kind: .room,
          key: LegacyTextRulesKey(radioID: key.radioID, conversationID: survivor.id),
          overrideRawValue: textRulesOverride
        )
      }

      results.append(
        RemoteNodeSessionRowPayload(
          id: survivor.id,
          radioID: key.radioID,
          publicKey: survivor.publicKey,
          name: survivor.name,
          roleRawValue: survivor.roleRawValue,
          latitude: sanitizeFinite(survivor.latitude),
          longitude: sanitizeFinite(survivor.longitude),
          isConnected: survivor.isConnected,
          permissionLevelRawValue: survivor.permissionLevelRawValue,
          lastConnectedDate: sanitizeOptionalFinite(lastConnectedDate?.timeIntervalSince1970),
          lastBatteryMillivolts: lastBatteryMillivolts,
          lastUptimeSeconds: lastUptimeSeconds,
          lastNoiseFloor: lastNoiseFloor,
          unreadCount: Int64(unreadCount),
          notificationLevel: Int64(survivor.notificationLevelRawValue),
          legacyIsMuted: survivor.legacyIsMuted,
          isPinned: isPinned,
          lastRxAirtimeSeconds: lastRxAirtimeSeconds,
          neighborCount: Int64(neighborCount),
          lastSyncTimestamp: lastSyncTimestamp,
          lastMessageDate: sanitizeOptionalFinite(lastMessageDate?.timeIntervalSince1970)
        )
      )
    }

    return results
  }

  private func deduplicateBlockedChannelSenders(
    _ senders: [BlockedChannelSender],
    state: MigrationTransformState
  ) -> [BlockedChannelSenderRowPayload] {
    var grouped: [RadioSenderName: [BlockedChannelSender]] = [:]
    for sender in senders {
      let resolvedRadioID = state.resolveRadioID(sender.radioID)
      let key = RadioSenderName(radioID: resolvedRadioID, name: sender.name)
      grouped[key, default: []].append(sender)
    }
    var results: [BlockedChannelSenderRowPayload] = []
    results.reserveCapacity(grouped.count)
    for (key, group) in grouped.sorted(by: { $0.key < $1.key }) {
      let winner = group.sorted { lhs, rhs in
        if lhs.dateBlocked != rhs.dateBlocked { return lhs.dateBlocked > rhs.dateBlocked }
        return lhs.id.uuidString < rhs.id.uuidString
      }.first
      guard let winner else { continue }
      results.append(
        BlockedChannelSenderRowPayload(
          id: winner.id,
          name: winner.name,
          radioID: key.radioID,
          dateBlocked: sanitizeFinite(winner.dateBlocked.timeIntervalSince1970)
        )
      )
    }
    return results
  }

  private func deduplicateDiscoveredNodes(
    _ nodes: [DiscoveredNode],
    state: MigrationTransformState
  ) -> [DiscoveredNodeRowPayload] {
    var grouped: [RadioPublicKey: [DiscoveredNode]] = [:]
    for node in nodes {
      let resolvedRadioID = state.resolveRadioID(node.radioID)
      let key = RadioPublicKey(radioID: resolvedRadioID, publicKey: node.publicKey)
      grouped[key, default: []].append(node)
    }
    var results: [DiscoveredNodeRowPayload] = []
    results.reserveCapacity(grouped.count)
    for (key, group) in grouped.sorted(by: { $0.key < $1.key }) {
      let winner = group.sorted { lhs, rhs in
        if lhs.lastHeard != rhs.lastHeard { return lhs.lastHeard > rhs.lastHeard }
        return lhs.id.uuidString < rhs.id.uuidString
      }.first
      guard let winner else { continue }
      results.append(
        DiscoveredNodeRowPayload(
          id: winner.id,
          radioID: key.radioID,
          publicKey: winner.publicKey,
          name: winner.name,
          typeRawValue: winner.typeRawValue,
          lastHeard: sanitizeFinite(winner.lastHeard.timeIntervalSince1970),
          lastAdvertTimestamp: winner.lastAdvertTimestamp,
          latitude: sanitizeFinite(winner.latitude),
          longitude: sanitizeFinite(winner.longitude),
          outPathLength: Int64(winner.outPathLength),
          outPath: winner.outPath,
          inboundHopCount: winner.inboundHopCount.map(Int64.init),
          inboundHopAdvertTimestamp: winner.inboundHopAdvertTimestamp
        )
      )
    }
    return results
  }

  // MARK: - Streaming Batch Helpers

  private struct BatchWriter<Row: Encodable> {
    let migrator: LegacySwiftDataMigrator
    let table: FfiMigrationTable
    let context: BatchStreamContext
    var batch: [Row] = []
    var currentBlobBytes = 0
    var totalWritten = 0

    init(
      migrator: LegacySwiftDataMigrator,
      table: FfiMigrationTable,
      context: BatchStreamContext,
      capacity: Int
    ) {
      self.migrator = migrator
      self.table = table
      self.context = context
      batch.reserveCapacity(capacity)
    }

    mutating func append(blobBytes: Int, makeRow: () -> Row, onBatchWritten: (Int) -> Void) throws {
      try migrator.checkCancelled(context.cancel)
      if !batch.isEmpty,
         batch.count >= LegacySwiftDataMigrator.maxRowsPerBatch
         || currentBlobBytes + blobBytes > LegacySwiftDataMigrator.maxBlobBytesPerBatch {
        try flush(onBatchWritten: onBatchWritten)
      }
      batch.append(makeRow())
      currentBlobBytes += blobBytes
    }

    mutating func flush(onBatchWritten: (Int) -> Void) throws {
      guard !batch.isEmpty else { return }
      totalWritten += try migrator.flushBatch(batch, table: table, context: context)
      onBatchWritten(batch.count)
      batch.removeAll(keepingCapacity: true)
      currentBlobBytes = 0
    }
  }

  private func streamModelTable<Model: PersistentModel, Row: Encodable>(
    _ type: Model.Type,
    table: FfiMigrationTable,
    context: BatchStreamContext,
    blobBytes: (Row) -> Int,
    transform: (Model) -> Row?,
    onBatchWritten: (Int) -> Void
  ) throws -> Int {
    var writer = BatchWriter<Row>(migrator: self, table: table, context: context, capacity: Self.maxRowsPerBatch)
    try autoreleasepool {
      try context.modelContext.enumerate(FetchDescriptor<Model>(), batchSize: Self.maxRowsPerBatch) { model in
        try autoreleasepool {
          try checkCancelled(context.cancel)
          guard let row = transform(model) else { return }
          try writer.append(blobBytes: blobBytes(row), makeRow: { row }, onBatchWritten: onBatchWritten)
        }
      }
    }
    try writer.flush(onBatchWritten: onBatchWritten)
    return writer.totalWritten
  }

  private func streamRows<Row: Encodable>(
    _ rows: [Row],
    table: FfiMigrationTable,
    context: BatchStreamContext,
    blobBytes: (Row) -> Int,
    onBatchWritten: (Int) -> Void
  ) throws -> Int {
    guard !rows.isEmpty else { return 0 }
    var writer = BatchWriter<Row>(
      migrator: self,
      table: table,
      context: context,
      capacity: min(rows.count, Self.maxRowsPerBatch)
    )
    for row in rows {
      try writer.append(blobBytes: blobBytes(row), makeRow: { row }, onBatchWritten: onBatchWritten)
    }
    try writer.flush(onBatchWritten: onBatchWritten)
    return writer.totalWritten
  }

  private func flushBatch(
    _ batch: [some Encodable],
    table: FfiMigrationTable,
    context: BatchStreamContext
  ) throws -> Int {
    try checkCancelled(context.cancel)
    return try autoreleasepool {
      let jsonData: Data
      do {
        jsonData = try context.encoder.encode(batch)
      } catch {
        throw LegacyMigrationError.writerFailed("Failed to encode \(table) batch: \(error.localizedDescription)")
      }
      let jsonString = String(decoding: jsonData, as: UTF8.self)
      do {
        let written = try context.writer.ingestJsonBatch(table: table, rowsJson: jsonString, cancel: context.cancel)
        return Int(written)
      } catch {
        throw mapFfiError(error, requiredBytes: context.requiredBytes, targetURL: context.dbDirectory)
      }
    }
  }

  // MARK: - TextRules.json Migration & UserDefaults Backfill

  private func migrateTextRules(
    from legacyURL: URL,
    writer: FfiLocalMigrationWriter,
    encoder: JSONEncoder,
    cancel: FfiCancelToken,
    requiredBytes: UInt64,
    dbDirectory: URL,
    state: MigrationTransformState
  ) throws -> Int {
    let fileManager = FileManager.default
    guard fileManager.fileExists(atPath: legacyURL.path) else {
      return 0
    }

    let rawData: Data
    do {
      rawData = try Data(contentsOf: legacyURL)
    } catch {
      throw LegacyMigrationError.textRulesMigrationFailed(error.localizedDescription)
    }

    guard let decoded = try? JSONDecoder().decode(LegacyTextRulesPreference.self, from: rawData) else {
      Self.logger.warning("Legacy TextRules.json could not be decoded; skipping migration of corrupt file")
      return 0
    }
    let rewritten = decoded.rewritten(using: state)
    let payload = [TextRulesMigrationRowPayload(from: rewritten)]

    let jsonData: Data
    do {
      jsonData = try encoder.encode(payload)
    } catch {
      throw LegacyMigrationError.textRulesMigrationFailed(error.localizedDescription)
    }

    try checkCancelled(cancel)
    let jsonString = String(decoding: jsonData, as: UTF8.self)
    do {
      _ = try writer.ingestJsonBatch(table: .textRules, rowsJson: jsonString, cancel: cancel)
    } catch {
      throw mapFfiError(error, requiredBytes: requiredBytes, targetURL: dbDirectory)
    }
    return rewritten.rules.count
  }

  private func applyUserDefaultsBackfill(
    payload: PersistedUserDefaultsRemapPayload,
    defaults: UserDefaults
  ) {
    let radioIDRemap = payload.decodedRadioIDRemap()
    let deviceIDToCanonicalRadioID = payload.decodedDeviceIDToCanonicalRadioID()
    let deviceIDRemap = payload.decodedDeviceIDRemap()
    let survivingRadioIDs = payload.decodedSurvivingRadioIDs()
    let contactIDRemap = payload.decodedContactIDRemap()
    let perRadioContactIDRemap = payload.decodedPerRadioContactIDRemap()
    let channelSlotRemap = payload.decodedChannelSlotRemap()
    let channelIDRemap = payload.decodedChannelIDRemap()

    var orderedSourceRadioIDs = payload.orderedSourceRadioIDs
    var seenSources = Set(orderedSourceRadioIDs)
    for key in radioIDRemap.keys.sorted(by: { $0.uuidString < $1.uuidString }) where seenSources.insert(key).inserted {
      orderedSourceRadioIDs.append(key)
    }

    let currentLastRadioID = defaults.string(forKey: Self.lastConnectedRadioIDKey).flatMap(UUID.init(uuidString:))
    if let currentLastRadioID, let canonicalRadioID = radioIDRemap[currentLastRadioID] {
      if canonicalRadioID != currentLastRadioID {
        defaults.set(canonicalRadioID.uuidString, forKey: Self.lastConnectedRadioIDKey)
      }
    } else {
      let needsFallbackFromDeviceID = currentLastRadioID.map { !survivingRadioIDs.contains($0) } ?? true
      if needsFallbackFromDeviceID,
         let lastDeviceID = defaults.string(forKey: Self.lastConnectedDeviceIDKey).flatMap(UUID.init(uuidString:)),
         let resolvedRadioID = radioIDRemap[lastDeviceID] ?? deviceIDToCanonicalRadioID[lastDeviceID] {
        defaults.set(resolvedRadioID.uuidString, forKey: Self.lastConnectedRadioIDKey)
      }
    }

    if let rawLastDeviceID = defaults.string(forKey: Self.lastConnectedDeviceIDKey).flatMap(UUID.init(uuidString:)),
       let canonicalDeviceID = deviceIDRemap[rawLastDeviceID],
       canonicalDeviceID != rawLastDeviceID {
      defaults.set(canonicalDeviceID.uuidString, forKey: Self.lastConnectedDeviceIDKey)
    }

    let keySuffixes = ["autoUpdateLocation", "gpsSource"]
    var plannedWrites: [String: Any] = [:]
    var keysToRemove = Set<String>()
    var protectedCanonicalKeys = Set<String>()
    for canonicalID in survivingRadioIDs {
      for suffix in keySuffixes {
        protectedCanonicalKeys.insert("device.\(canonicalID.uuidString).\(suffix)")
      }
    }

    for oldID in orderedSourceRadioIDs {
      guard let canonicalID = radioIDRemap[oldID], oldID != canonicalID else { continue }
      for suffix in keySuffixes {
        let oldKey = "device.\(oldID.uuidString).\(suffix)"
        let newKey = "device.\(canonicalID.uuidString).\(suffix)"
        if let value = defaults.object(forKey: oldKey) {
          if defaults.object(forKey: newKey) == nil, plannedWrites[newKey] == nil {
            plannedWrites[newKey] = value
          }
          keysToRemove.insert(oldKey)
        }
      }
    }

    for (key, value) in plannedWrites {
      defaults.set(value, forKey: key)
    }
    for key in keysToRemove where !protectedCanonicalKeys.contains(key) && plannedWrites[key] == nil {
      defaults.removeObject(forKey: key)
    }

    remapDraftsInUserDefaults(
      defaults: defaults,
      radioIDRemap: radioIDRemap,
      contactIDRemap: contactIDRemap,
      perRadioContactIDRemap: perRadioContactIDRemap,
      channelSlotRemap: channelSlotRemap,
      channelIDRemap: channelIDRemap,
      orderedSourceRadioIDs: orderedSourceRadioIDs
    )
  }

  private func remapDraftsInUserDefaults(
    defaults: UserDefaults,
    radioIDRemap: [UUID: UUID],
    contactIDRemap: [UUID: UUID],
    perRadioContactIDRemap: [LegacyContactKey: UUID],
    channelSlotRemap: [LegacyChannelSlotKey: UUID],
    channelIDRemap: [UUID: UUID],
    orderedSourceRadioIDs: [UUID]
  ) {
    let existingDrafts = (defaults.dictionary(forKey: Self.draftsStorageKey) as? [String: String]) ?? [:]
    guard !existingDrafts.isEmpty else {
      defaults.set(true, forKey: Self.draftsChannelIDMigrationKey)
      return
    }

    var priorityByRadioID: [UUID: Int] = [:]
    priorityByRadioID.reserveCapacity(orderedSourceRadioIDs.count)
    for (index, radioID) in orderedSourceRadioIDs.enumerated() where priorityByRadioID[radioID] == nil {
      priorityByRadioID[radioID] = index
    }

    var knownCanonicalContactIDs = Set(contactIDRemap.values)
    knownCanonicalContactIDs.formUnion(perRadioContactIDRemap.values)

    var result: [String: String] = [:]
    result.reserveCapacity(existingDrafts.count)

    struct PendingDraftRewrite {
      let sourcePriority: Int
      let sourceKey: String
      let destinationKey: String
      let text: String
    }

    var pendingRewrites: [PendingDraftRewrite] = []
    var didChange = false

    for (key, text) in existingDrafts {
      let parts = key.split(separator: "|", omittingEmptySubsequences: false)
      guard parts.count == 3, let rawRadioID = UUID(uuidString: String(parts[0])) else {
        result[key] = text
        continue
      }

      switch parts[1] {
      case "dm":
        guard let rawContactID = UUID(uuidString: String(parts[2])) else {
          result[key] = text
          continue
        }
        guard let canonicalRadioID = radioIDRemap[rawRadioID] else {
          result[key] = text
          continue
        }
        let resolvedContactID = perRadioContactIDRemap[LegacyContactKey(radioID: rawRadioID, contactID: rawContactID)]
          ?? contactIDRemap[rawContactID]
        if let canonicalContactID = resolvedContactID {
          let targetKey = "\(canonicalRadioID.uuidString)|dm|\(canonicalContactID.uuidString)"
          if targetKey == key {
            result[key] = text
          } else {
            didChange = true
            pendingRewrites.append(
              PendingDraftRewrite(
                sourcePriority: priorityByRadioID[rawRadioID] ?? Int.max,
                sourceKey: key,
                destinationKey: targetKey,
                text: text
              )
            )
          }
        } else if rawRadioID == canonicalRadioID, knownCanonicalContactIDs.contains(rawContactID) {
          result[key] = text
        } else {
          didChange = true
        }

      case "ch":
        if let slotIndex = UInt8(parts[2]) {
          didChange = true
          if let canonicalChannelID = channelSlotRemap[LegacyChannelSlotKey(radioID: rawRadioID, slotIndex: slotIndex)] {
            let targetRadioID = radioIDRemap[rawRadioID] ?? rawRadioID
            let targetKey = "\(targetRadioID.uuidString)|ch|\(canonicalChannelID.uuidString)"
            pendingRewrites.append(
              PendingDraftRewrite(
                sourcePriority: priorityByRadioID[rawRadioID] ?? Int.max,
                sourceKey: key,
                destinationKey: targetKey,
                text: text
              )
            )
          }
        } else if let rawChannelID = UUID(uuidString: String(parts[2])) {
          let targetRadioID = radioIDRemap[rawRadioID] ?? rawRadioID
          let targetChannelID = channelIDRemap[rawChannelID] ?? rawChannelID
          let targetKey = "\(targetRadioID.uuidString)|ch|\(targetChannelID.uuidString)"
          if targetKey == key {
            result[key] = text
          } else {
            didChange = true
            pendingRewrites.append(
              PendingDraftRewrite(
                sourcePriority: priorityByRadioID[rawRadioID] ?? Int.max,
                sourceKey: key,
                destinationKey: targetKey,
                text: text
              )
            )
          }
        } else {
          result[key] = text
        }

      default:
        result[key] = text
      }
    }

    pendingRewrites.sort { lhs, rhs in
      if lhs.sourcePriority != rhs.sourcePriority {
        return lhs.sourcePriority < rhs.sourcePriority
      }
      return lhs.sourceKey < rhs.sourceKey
    }

    for rewrite in pendingRewrites where result[rewrite.destinationKey] == nil {
      result[rewrite.destinationKey] = rewrite.text
    }

    if didChange || result != existingDrafts {
      defaults.set(result, forKey: Self.draftsStorageKey)
    }
    defaults.set(true, forKey: Self.draftsChannelIDMigrationKey)
  }

  private func protectMigratedDatabaseFiles(in dbDirectory: URL) {
    try? SwiftDataFingerprint.applyStorageProtection(to: dbDirectory)
    for fileName in ["mc1.sqlite", "mc1.sqlite-wal", "mc1.sqlite-shm"] {
      let url = dbDirectory.appendingPathComponent(fileName, isDirectory: false)
      if FileManager.default.fileExists(atPath: url.path) {
        try? SwiftDataFingerprint.applyStorageProtection(to: url)
      }
    }
  }

  // MARK: - Utilities

  private func estimateTotalRows(in context: ModelContext) -> Int {
    let counts: [Int] = [
      (try? context.fetchCount(FetchDescriptor<Device>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<ContactAvatarRecord>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<Contact>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<Channel>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<RemoteNodeSession>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<Message>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<MessageRepeat>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<Reaction>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<RoomMessage>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<SavedTracePath>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<TracePathRun>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<BlockedChannelSender>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<NodeStatusSnapshot>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<DiscoveredNode>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<LinkPreviewData>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<PendingSend>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<PendingRadioErase>())) ?? 0
    ]
    return counts.reduce(0, +)
  }

  private func makeJSONEncoder() -> JSONEncoder {
    let encoder = JSONEncoder()
    encoder.dataEncodingStrategy = .base64
    encoder.dateEncodingStrategy = .secondsSince1970
    // Top-level migration row structs deserialize as snake_case in Rust, while nested backup DTOs keep camelCase keys.
    encoder.keyEncodingStrategy = .custom { codingPath in
      guard let last = codingPath.last else { return MigrationCodingKey(stringValue: "") }
      if last is any PreservesCamelCaseKey { return last }
      return MigrationCodingKey(stringValue: Self.camelToSnakeCase(last.stringValue))
    }
    return encoder
  }

  private static func camelToSnakeCase(_ key: String) -> String {
    let chars = Array(key)
    var result = ""
    result.reserveCapacity(chars.count + 4)
    for (index, char) in chars.enumerated() {
      if char.isUppercase {
        let prevIsLowerOrDigit = index > 0 && (chars[index - 1].isLowercase || chars[index - 1].isNumber)
        let nextIsLower = index + 1 < chars.count && chars[index + 1].isLowercase
        if index > 0, prevIsLowerOrDigit || nextIsLower {
          result.append("_")
        }
        result.append(char.lowercased())
      } else {
        result.append(char)
      }
    }
    return result
  }

  private func checkCancelled(_ cancel: FfiCancelToken) throws {
    if cancel.isCancelled() || Task.isCancelled {
      cancel.cancel()
      throw LegacyMigrationError.cancelled
    }
  }

  private func insufficientDiskSpaceError(requiredBytes: UInt64, targetURL: URL) -> LegacyMigrationError {
    let available = (try? availableDiskSpaceProvider(existingAncestor(of: targetURL))) ?? 0
    return .insufficientDiskSpace(requiredBytes: requiredBytes, availableBytes: available)
  }

  static func isOutOfDiskSpaceError(_ error: Error) -> Bool {
    isOutOfDiskSpaceError(error as NSError, depth: 0)
  }

  private static func isOutOfDiskSpaceError(_ nsError: NSError, depth: Int) -> Bool {
    guard depth < 8 else { return false }
    if nsError.domain == NSCocoaErrorDomain,
       nsError.code == CocoaError.Code.fileWriteOutOfSpace.rawValue {
      return true
    }
    if nsError.domain == NSPOSIXErrorDomain,
       nsError.code == Int(POSIXErrorCode.ENOSPC.rawValue) {
      return true
    }
    if let underlying = nsError.userInfo[NSUnderlyingErrorKey] as? Error,
       isOutOfDiskSpaceError(underlying as NSError, depth: depth + 1) {
      return true
    }
    if let multiple = nsError.userInfo[NSMultipleUnderlyingErrorsKey] as? [Error],
       multiple.contains(where: { isOutOfDiskSpaceError($0 as NSError, depth: depth + 1) }) {
      return true
    }
    return false
  }

  private func mapFfiError(_ error: Error, requiredBytes: UInt64, targetURL: URL) -> LegacyMigrationError {
    if let migrationError = error as? LegacyMigrationError {
      return migrationError
    }
    if let ffiError = error as? FfiError {
      switch ffiError {
      case .DiskFull:
        return insufficientDiskSpaceError(requiredBytes: requiredBytes, targetURL: targetURL)
      case .Cancelled:
        return .cancelled
      case let .Storage(detail),
           let .Io(detail),
           let .InvalidArgument(detail),
           let .InvalidState(detail),
           let .NotFound(detail):
        return .writerFailed(detail)
      case .DeviceLocked:
        return .writerFailed("Device storage is locked.")
      case .Closed:
        return .writerFailed("Storage runtime is closed.")
      case let .UnsupportedSchemaVersion(found, maxSupported):
        return .writerFailed("Unsupported database schema version \(found) (max supported \(maxSupported)).")
      default:
        return .writerFailed(ffiError.localizedDescription)
      }
    }
    return .writerFailed(error.localizedDescription)
  }

  private static func uuidBytes(_ uuid: UUID) -> Data {
    withUnsafeBytes(of: uuid.uuid) { Data($0) }
  }

  private static func uuid(fromBytes data: Data) throws -> UUID {
    guard data.count == 16 else {
      throw LegacyMigrationError.writerFailed("Expected 16 UUID bytes from migration helper, got \(data.count).")
    }
    return data.withUnsafeBytes { raw in
      let bytes = raw.bindMemory(to: UInt8.self)
      return UUID(uuid: (
        bytes[0], bytes[1], bytes[2], bytes[3],
        bytes[4], bytes[5], bytes[6], bytes[7],
        bytes[8], bytes[9], bytes[10], bytes[11],
        bytes[12], bytes[13], bytes[14], bytes[15]
      ))
    }
  }

  private static func deriveCanonicalRadioID(publicKey: Data, legacyRadioID: UUID) throws -> UUID {
    do {
      let derived = try migrationDeriveRadioId(
        publicKey: publicKey,
        legacyRadioId: uuidBytes(legacyRadioID)
      )
      return try uuid(fromBytes: derived)
    } catch let error as LegacyMigrationError {
      throw error
    } catch {
      throw LegacyMigrationError.writerFailed(error.localizedDescription)
    }
  }

  private static func deriveCanonicalContactID(canonicalRadioID: UUID, contactPublicKey: Data) throws -> UUID {
    do {
      let derived = try migrationDeriveContactId(
        canonicalRadioId: uuidBytes(canonicalRadioID),
        contactPublicKey: contactPublicKey
      )
      return try uuid(fromBytes: derived)
    } catch let error as LegacyMigrationError {
      throw error
    } catch {
      throw LegacyMigrationError.writerFailed(error.localizedDescription)
    }
  }

  private static func deriveCanonicalChannelID(
    canonicalRadioID: UUID,
    slotIndex: UInt8,
    name: String,
    rawSecret: Data
  ) throws -> UUID? {
    do {
      guard let derived = try migrationDeriveChannelId(
        canonicalRadioId: uuidBytes(canonicalRadioID),
        slotIndex: slotIndex,
        name: name,
        rawSecret: rawSecret
      ) else {
        return nil
      }
      return try uuid(fromBytes: derived)
    } catch let error as LegacyMigrationError {
      throw error
    } catch {
      throw LegacyMigrationError.writerFailed(error.localizedDescription)
    }
  }

  static func derivePreMigrationRadioID(forDeviceID deviceID: UUID) -> UUID {
    var input = Data(legacyRadioIDDerivationPrefix.utf8)
    withUnsafeBytes(of: deviceID.uuid) { input.append(contentsOf: $0) }
    var hashBytes = Array(SHA256.hash(data: input))
    hashBytes[6] = (hashBytes[6] & 0x0F) | 0x50
    hashBytes[8] = (hashBytes[8] & 0x3F) | 0x80
    return UUID(uuid: (
      hashBytes[0], hashBytes[1], hashBytes[2], hashBytes[3],
      hashBytes[4], hashBytes[5], hashBytes[6], hashBytes[7],
      hashBytes[8], hashBytes[9], hashBytes[10], hashBytes[11],
      hashBytes[12], hashBytes[13], hashBytes[14], hashBytes[15]
    ))
  }

  static func sanitizeExternalStorageBlob(_ data: Data?) -> Data? {
    guard let data else { return nil }
    return isCoreDataExternalStorageReference(data) ? nil : data
  }

  private static func isCoreDataExternalStorageReference(_ data: Data) -> Bool {
    guard data.count == coreDataExternalStorageRefLength else { return false }
    let start = data.startIndex
    guard data[start] == coreDataExternalStorageMarker,
          data[data.index(start, offsetBy: coreDataExternalStorageRefLength - 1)] == 0x00 else {
      return false
    }
    let uuidStart = data.index(start, offsetBy: 1)
    let uuidEnd = data.index(start, offsetBy: coreDataExternalStorageRefLength - 1)
    let uuidBytes = data[uuidStart..<uuidEnd]
    guard uuidBytes.allSatisfy({ $0 < asciiMaxExclusive }) else { return false }
    let uuidString = String(decoding: uuidBytes, as: UTF8.self)
    return UUID(uuidString: uuidString) != nil
  }

  private func sanitizeFinite(_ value: Double) -> Double {
    value.isFinite ? value : 0.0
  }

  private func sanitizeOptionalFinite(_ value: Double?) -> Double? {
    guard let value, value.isFinite else { return nil }
    return value
  }

  private func maxOptionalDate(_ lhs: Date?, _ rhs: Date?) -> Date? {
    switch (lhs, rhs) {
    case let (l?, r?): max(l, r)
    case let (l?, nil): l
    case let (nil, r?): r
    case (nil, nil): nil
    }
  }

  static let publicChannelSecret = Data([
    0x8B, 0x33, 0x87, 0xE9, 0xC5, 0xCD, 0xEA, 0x6A,
    0xC9, 0xE5, 0xED, 0xBA, 0xA1, 0x15, 0xCD, 0x72
  ])
  private static let zeroChannelSecret16 = Data(repeating: 0, count: 16)
  private static let channelSecretLength16 = 16
  private static let channelSecretPaddedLength32 = 32
  private static let notificationLevelMuted: Int64 = 0
  private static let notificationLevelMentionsOnly: Int64 = 1
  private static let notificationLevelAll: Int64 = 2
  private static let chatContactTypeRawValue: UInt8 = 1
  private static let roomServerRoleRawValue: UInt8 = 3

  private static func canonicalChannelSecret(_ secret: Data) -> Data {
    if secret.count == channelSecretPaddedLength32,
       secret.dropFirst(channelSecretLength16).allSatisfy({ $0 == 0 }) {
      return Data(secret.prefix(channelSecretLength16))
    }
    return secret
  }

  private static func normalizeLegacyChannelSecret(name: String, secret: Data, slotIndex: UInt8) -> Data {
    let canonical = canonicalChannelSecret(secret)
    if slotIndex == 0,
       canonical == zeroChannelSecret16,
       name.trimmingCharacters(in: .whitespacesAndNewlines).caseInsensitiveCompare("Public") == .orderedSame {
      return publicChannelSecret
    }
    return canonical
  }

  private static func normalizeNotificationLevel(raw: Int, legacyIsMuted: Bool?) -> Int64 {
    switch raw {
    case -1 where legacyIsMuted == true:
      notificationLevelMuted
    case 0:
      notificationLevelMuted
    case 1:
      notificationLevelMentionsOnly
    default:
      notificationLevelAll
    }
  }

  private static func normalizeFloodScope(modeRawValue: String, regionScope: String?) -> (mode: String, region: String?) {
    let baseMode = modeRawValue.isEmpty ? "inherit" : modeRawValue
    switch baseMode {
    case "allRegions":
      return ("allRegions", nil)
    case "specific":
      if let region = regionScope, !region.isEmpty {
        return ("specific", region)
      }
      return ("inherit", nil)
    default:
      if let region = regionScope, !region.isEmpty {
        return ("specific", region)
      }
      return ("inherit", nil)
    }
  }

  private func mergeTextRulesOverride(primary: String, secondary: String) -> String {
    let trimmedPrimary = primary.trimmingCharacters(in: .whitespacesAndNewlines)
    if !trimmedPrimary.isEmpty, trimmedPrimary != "inherit" {
      return trimmedPrimary
    }
    let trimmedSecondary = secondary.trimmingCharacters(in: .whitespacesAndNewlines)
    if !trimmedSecondary.isEmpty, trimmedSecondary != "inherit" {
      return trimmedSecondary
    }
    return trimmedPrimary.isEmpty ? "inherit" : trimmedPrimary
  }
}

// MARK: - Transform State & Dedup Keys

private struct DeviceSchemaInspection {
  let hasDeviceRadioIDColumn: Bool
  let deviceIDsWithNullRadioID: Set<UUID>
}

private struct BatchStreamContext {
  let modelContext: ModelContext
  let writer: FfiLocalMigrationWriter
  let encoder: JSONEncoder
  let cancel: FfiCancelToken
  let requiredBytes: UInt64
  let dbDirectory: URL
}

private struct LegacyChannelSlotKey: Hashable, Codable, Comparable {
  let radioID: UUID
  let slotIndex: UInt8

  static func < (lhs: LegacyChannelSlotKey, rhs: LegacyChannelSlotKey) -> Bool {
    if lhs.radioID.uuidString != rhs.radioID.uuidString {
      return lhs.radioID.uuidString < rhs.radioID.uuidString
    }
    return lhs.slotIndex < rhs.slotIndex
  }
}

private struct LegacyContactKey: Hashable, Codable {
  let radioID: UUID
  let contactID: UUID
}

private struct PersistedUserDefaultsRemapPayload: Codable {
  struct ContactEntry: Codable {
    let radioID: UUID
    let contactID: UUID
    let canonicalContactID: UUID
  }

  struct ChannelSlotEntry: Codable {
    let radioID: UUID
    let slotIndex: UInt8
    let channelID: UUID
  }

  let version: Int
  let hasPopulatedRadioIDs: Bool
  let orderedSourceRadioIDs: [UUID]
  let radioIDRemap: [String: String]
  let deviceIDToCanonicalRadioID: [String: String]
  let deviceIDRemap: [String: String]
  let survivingRadioIDs: [String]
  let contactIDRemap: [String: String]
  let perRadioContactIDRemap: [ContactEntry]
  let channelSlotRemap: [ChannelSlotEntry]
  let channelIDRemap: [String: String]
  let migratedTableCounts: [String: Int]
  let migratedTextRulesCount: Int

  func decodedRadioIDRemap() -> [UUID: UUID] {
    Self.decodeUUIDMap(radioIDRemap)
  }

  func decodedDeviceIDToCanonicalRadioID() -> [UUID: UUID] {
    Self.decodeUUIDMap(deviceIDToCanonicalRadioID)
  }

  func decodedDeviceIDRemap() -> [UUID: UUID] {
    Self.decodeUUIDMap(deviceIDRemap)
  }

  func decodedSurvivingRadioIDs() -> Set<UUID> {
    Set(survivingRadioIDs.compactMap(UUID.init(uuidString:)))
  }

  func decodedContactIDRemap() -> [UUID: UUID] {
    Self.decodeUUIDMap(contactIDRemap)
  }

  func decodedPerRadioContactIDRemap() -> [LegacyContactKey: UUID] {
    var result: [LegacyContactKey: UUID] = [:]
    result.reserveCapacity(perRadioContactIDRemap.count)
    for entry in perRadioContactIDRemap {
      result[LegacyContactKey(radioID: entry.radioID, contactID: entry.contactID)] = entry.canonicalContactID
    }
    return result
  }

  func decodedChannelSlotRemap() -> [LegacyChannelSlotKey: UUID] {
    var result: [LegacyChannelSlotKey: UUID] = [:]
    result.reserveCapacity(channelSlotRemap.count)
    for entry in channelSlotRemap {
      result[LegacyChannelSlotKey(radioID: entry.radioID, slotIndex: entry.slotIndex)] = entry.channelID
    }
    return result
  }

  func decodedChannelIDRemap() -> [UUID: UUID] {
    Self.decodeUUIDMap(channelIDRemap)
  }

  private static func decodeUUIDMap(_ raw: [String: String]) -> [UUID: UUID] {
    var result: [UUID: UUID] = [:]
    result.reserveCapacity(raw.count)
    for (k, v) in raw {
      if let key = UUID(uuidString: k), let value = UUID(uuidString: v) {
        result[key] = value
      }
    }
    return result
  }

  static func encodeUUIDMap(_ map: [UUID: UUID]) -> [String: String] {
    var result: [String: String] = [:]
    result.reserveCapacity(map.count)
    for (k, v) in map {
      result[k.uuidString] = v.uuidString
    }
    return result
  }
}

private struct MigrationTransformState {
  let needsRadioIDMigration: Bool
  let shouldPromoteFavoriteToPinned: Bool
  let shouldResetMessageSortDate: Bool

  var preMigrationDeviceIDToRadioID: [UUID: UUID] = [:]
  var orderedSourceRadioIDs: [UUID] = []
  var radioIDRemap: [UUID: UUID] = [:]
  var deviceIDRemap: [UUID: UUID] = [:]
  var deviceIDToCanonicalRadioID: [UUID: UUID] = [:]
  var survivingRadioIDs: Set<UUID> = []
  var survivingLegacyRadioIDs: Set<UUID> = []
  var bluetoothPeripheralByCanonicalRadioID: [UUID: UUID] = [:]
  var bluetoothPeripheralByLegacyRadioID: [UUID: UUID] = [:]
  var bluetoothPeripheralByDeviceID: [UUID: UUID] = [:]
  var contactIDRemap: [UUID: UUID] = [:]
  var perRadioContactIDRemap: [LegacyContactKey: UUID] = [:]
  var legacyChannelSlotRemap: [LegacyChannelSlotKey: UUID] = [:]
  var channelIDRemap: [UUID: UUID] = [:]
  var sessionIDRemap: [UUID: UUID] = [:]
  var textRulesIDMap: [LegacyTextRulesKey: UUID] = [:]
  var prunedTextRulesKeys: Set<LegacyTextRulesKey> = []
  var textRulesInventory: [LegacyTextRulesPreference.Kind: Set<LegacyTextRulesKey>] = [:]
  var textRulesOverrides: [LegacyTextRulesPreference.Kind: [LegacyTextRulesKey: String]] = [:]

  init(defaults: UserDefaults) {
    needsRadioIDMigration = !defaults.bool(forKey: "hasPopulatedRadioIDs")
    shouldPromoteFavoriteToPinned = !defaults.bool(forKey: "hasSplitChatPins")
    shouldResetMessageSortDate = !defaults.bool(forKey: "hasResetMessageSortDate")
  }

  mutating func recordRadioIDRemap(legacyRadioID: UUID, canonicalRadioID: UUID) {
    if radioIDRemap[legacyRadioID] == nil {
      orderedSourceRadioIDs.append(legacyRadioID)
    }
    radioIDRemap[legacyRadioID] = canonicalRadioID
  }

  mutating func recordBluetoothPeripheral(
    _ peripheralUUID: UUID,
    canonicalRadioID: UUID,
    legacyRadioID: UUID,
    deviceID: UUID
  ) {
    if bluetoothPeripheralByCanonicalRadioID[canonicalRadioID] == nil {
      bluetoothPeripheralByCanonicalRadioID[canonicalRadioID] = peripheralUUID
    }
    if bluetoothPeripheralByLegacyRadioID[legacyRadioID] == nil {
      bluetoothPeripheralByLegacyRadioID[legacyRadioID] = peripheralUUID
    }
    if bluetoothPeripheralByDeviceID[deviceID] == nil {
      bluetoothPeripheralByDeviceID[deviceID] = peripheralUUID
    }
  }

  func preCollapseRadioID(for raw: UUID) -> UUID {
    preMigrationDeviceIDToRadioID[raw] ?? raw
  }

  func resolveRadioID(_ raw: UUID) -> UUID {
    let preCollapse = preCollapseRadioID(for: raw)
    return radioIDRemap[preCollapse] ?? radioIDRemap[raw] ?? preCollapse
  }

  func resolveMigratedDeviceRadioID(eraseRadioID: UUID, eraseDeviceID: UUID) -> UUID? {
    if let preMigration = preMigrationDeviceIDToRadioID[eraseRadioID],
       let canonical = radioIDRemap[preMigration] {
      return canonical
    }
    if let canonical = radioIDRemap[eraseRadioID] {
      return canonical
    }
    if let preMigration = preMigrationDeviceIDToRadioID[eraseDeviceID],
       let canonical = radioIDRemap[preMigration] {
      return canonical
    }
    return deviceIDToCanonicalRadioID[eraseDeviceID]
  }

  func bluetoothPeripheralID(
    forCanonicalRadioID canonicalRadioID: UUID,
    legacyRadioID: UUID,
    deviceID: UUID
  ) -> UUID? {
    bluetoothPeripheralByLegacyRadioID[legacyRadioID]
      ?? bluetoothPeripheralByDeviceID[deviceID]
      ?? bluetoothPeripheralByCanonicalRadioID[canonicalRadioID]
  }

  func resolveContactID(_ raw: UUID, originalRadioID: UUID) -> UUID {
    let preCollapse = preCollapseRadioID(for: originalRadioID)
    return perRadioContactIDRemap[LegacyContactKey(radioID: preCollapse, contactID: raw)]
      ?? perRadioContactIDRemap[LegacyContactKey(radioID: originalRadioID, contactID: raw)]
      ?? contactIDRemap[raw]
      ?? raw
  }

  func resolveChannelID(originalRadioID: UUID, channelIndex: UInt8) -> UUID? {
    let preCollapse = preCollapseRadioID(for: originalRadioID)
    return legacyChannelSlotRemap[LegacyChannelSlotKey(radioID: preCollapse, slotIndex: channelIndex)]
      ?? legacyChannelSlotRemap[LegacyChannelSlotKey(radioID: originalRadioID, slotIndex: channelIndex)]
  }

  func resolveSessionID(_ raw: UUID) -> UUID {
    sessionIDRemap[raw] ?? raw
  }

  mutating func registerTextRulesMapping(
    originalRadioID: UUID,
    preCollapseRadioID: UUID,
    resolvedRadioID: UUID,
    rowID: UUID?,
    textRulesID: UUID?,
    canonicalRowID: UUID
  ) {
    for sourceID in [rowID, textRulesID].compactMap(\.self) {
      textRulesIDMap[LegacyTextRulesKey(radioID: resolvedRadioID, conversationID: sourceID)] = canonicalRowID
      if preCollapseRadioID != resolvedRadioID {
        textRulesIDMap[LegacyTextRulesKey(radioID: preCollapseRadioID, conversationID: sourceID)] = canonicalRowID
      }
      if originalRadioID != resolvedRadioID, originalRadioID != preCollapseRadioID {
        textRulesIDMap[LegacyTextRulesKey(radioID: originalRadioID, conversationID: sourceID)] = canonicalRowID
      }
    }
  }

  mutating func recordTextRulesConversation(
    kind: LegacyTextRulesPreference.Kind,
    key: LegacyTextRulesKey,
    overrideRawValue: String
  ) {
    textRulesInventory[kind, default: []].insert(key)
    let normalized = overrideRawValue.trimmingCharacters(in: .whitespacesAndNewlines)
    if normalized == "on" || normalized == "off" {
      textRulesOverrides[kind, default: [:]][key] = normalized
    }
  }

  mutating func registerPrunedTextRulesKey(
    originalRadioID: UUID,
    preCollapseRadioID: UUID,
    resolvedRadioID: UUID,
    conversationID: UUID
  ) {
    prunedTextRulesKeys.insert(LegacyTextRulesKey(radioID: resolvedRadioID, conversationID: conversationID))
    if preCollapseRadioID != resolvedRadioID {
      prunedTextRulesKeys.insert(LegacyTextRulesKey(radioID: preCollapseRadioID, conversationID: conversationID))
    }
    if originalRadioID != resolvedRadioID, originalRadioID != preCollapseRadioID {
      prunedTextRulesKeys.insert(LegacyTextRulesKey(radioID: originalRadioID, conversationID: conversationID))
    }
  }

  func isPrunedTextRulesKey(
    originalRadioID: UUID,
    resolvedRadioID: UUID,
    conversationID: UUID
  ) -> Bool {
    let preCollapse = preCollapseRadioID(for: originalRadioID)
    if textRulesIDMap[LegacyTextRulesKey(radioID: resolvedRadioID, conversationID: conversationID)] != nil
      || textRulesIDMap[LegacyTextRulesKey(radioID: preCollapse, conversationID: conversationID)] != nil
      || textRulesIDMap[LegacyTextRulesKey(radioID: originalRadioID, conversationID: conversationID)] != nil {
      return false
    }
    return prunedTextRulesKeys.contains(LegacyTextRulesKey(radioID: resolvedRadioID, conversationID: conversationID))
      || prunedTextRulesKeys.contains(LegacyTextRulesKey(radioID: preCollapse, conversationID: conversationID))
      || prunedTextRulesKeys.contains(LegacyTextRulesKey(radioID: originalRadioID, conversationID: conversationID))
  }

  func resolveTextRulesConversationID(
    originalRadioID: UUID,
    resolvedRadioID: UUID,
    conversationID: UUID
  ) -> UUID {
    let preCollapse = preCollapseRadioID(for: originalRadioID)
    if let mapped = textRulesIDMap[LegacyTextRulesKey(radioID: resolvedRadioID, conversationID: conversationID)] {
      return mapped
    }
    if let mapped = textRulesIDMap[LegacyTextRulesKey(radioID: preCollapse, conversationID: conversationID)] {
      return mapped
    }
    if let mapped = textRulesIDMap[LegacyTextRulesKey(radioID: originalRadioID, conversationID: conversationID)] {
      return mapped
    }
    return conversationID
  }

  func makePersistedUserDefaultsRemapPayload(
    migratedTableCounts: [String: Int],
    migratedTextRulesCount: Int
  ) -> PersistedUserDefaultsRemapPayload {
    PersistedUserDefaultsRemapPayload(
      version: 1,
      hasPopulatedRadioIDs: !needsRadioIDMigration,
      orderedSourceRadioIDs: orderedSourceRadioIDs,
      radioIDRemap: PersistedUserDefaultsRemapPayload.encodeUUIDMap(radioIDRemap),
      deviceIDToCanonicalRadioID: PersistedUserDefaultsRemapPayload.encodeUUIDMap(deviceIDToCanonicalRadioID),
      deviceIDRemap: PersistedUserDefaultsRemapPayload.encodeUUIDMap(deviceIDRemap),
      survivingRadioIDs: survivingRadioIDs.map(\.uuidString).sorted(),
      contactIDRemap: PersistedUserDefaultsRemapPayload.encodeUUIDMap(contactIDRemap),
      perRadioContactIDRemap: perRadioContactIDRemap
        .sorted { lhs, rhs in
          if lhs.key.radioID.uuidString != rhs.key.radioID.uuidString {
            return lhs.key.radioID.uuidString < rhs.key.radioID.uuidString
          }
          return lhs.key.contactID.uuidString < rhs.key.contactID.uuidString
        }
        .map {
          PersistedUserDefaultsRemapPayload.ContactEntry(
            radioID: $0.key.radioID,
            contactID: $0.key.contactID,
            canonicalContactID: $0.value
          )
        },
      channelSlotRemap: legacyChannelSlotRemap
        .sorted { lhs, rhs in
          if lhs.key.radioID.uuidString != rhs.key.radioID.uuidString {
            return lhs.key.radioID.uuidString < rhs.key.radioID.uuidString
          }
          return lhs.key.slotIndex < rhs.key.slotIndex
        }
        .map {
          PersistedUserDefaultsRemapPayload.ChannelSlotEntry(
            radioID: $0.key.radioID,
            slotIndex: $0.key.slotIndex,
            channelID: $0.value
          )
        },
      channelIDRemap: PersistedUserDefaultsRemapPayload.encodeUUIDMap(channelIDRemap),
      migratedTableCounts: migratedTableCounts,
      migratedTextRulesCount: migratedTextRulesCount
    )
  }
}

private struct RadioPublicKey: Hashable, Comparable {
  let radioID: UUID
  let publicKey: Data

  static func < (lhs: RadioPublicKey, rhs: RadioPublicKey) -> Bool {
    if lhs.radioID.uuidString != rhs.radioID.uuidString {
      return lhs.radioID.uuidString < rhs.radioID.uuidString
    }
    return lhs.publicKey.lexicographicallyPrecedes(rhs.publicKey)
  }
}

private struct RadioChannelSecret: Hashable, Comparable {
  let radioID: UUID
  let secret: Data

  static func < (lhs: RadioChannelSecret, rhs: RadioChannelSecret) -> Bool {
    if lhs.radioID.uuidString != rhs.radioID.uuidString {
      return lhs.radioID.uuidString < rhs.radioID.uuidString
    }
    return lhs.secret.lexicographicallyPrecedes(rhs.secret)
  }
}

private struct RadioSenderName: Hashable, Comparable {
  let radioID: UUID
  let name: String

  static func < (lhs: RadioSenderName, rhs: RadioSenderName) -> Bool {
    if lhs.radioID.uuidString != rhs.radioID.uuidString {
      return lhs.radioID.uuidString < rhs.radioID.uuidString
    }
    return lhs.name < rhs.name
  }
}

// MARK: - TextRules.json Wire Format

private struct LegacyTextRulesKey: Hashable, Codable {
  let radioID: UUID
  let conversationID: UUID
}

// swiftformat:disable redundantRawValues
// swiftlint:disable redundant_string_enum_value
private struct LegacyTextRulesPreference: Codable {
  enum Kind: String, CaseIterable, Codable, Hashable {
    case publicChannel = "publicChannel"
    case hashtagChannel = "hashtagChannel"
    case privateChannel = "privateChannel"
    case directMessage = "directMessage"
    case room = "room"

    static func forChannel(canonicalSecret: Data, name: String) -> Kind {
      if canonicalSecret == LegacySwiftDataMigrator.publicChannelSecret { return .publicChannel }
      if name.hasPrefix("#"), name.count > 1 {
        let exact = Data(SHA256.hash(data: Data(name.utf8)).prefix(16))
        if canonicalSecret == exact { return .hashtagChannel }
        let lower = name.lowercased()
        if lower != name, canonicalSecret == Data(SHA256.hash(data: Data(lower.utf8)).prefix(16)) {
          return .hashtagChannel
        }
      }
      return .privateChannel
    }
  }

  enum Selection: Codable {
    case off
    case all
    case fixed(Set<LegacyTextRulesKey>)

    private enum CodingKeys: String, CodingKey {
      case off = "off"
      case all = "all"
      case fixed = "fixed"
    }
  }

  struct Rule: Codable {
    enum LookIn: String, Codable {
      case message = "message"
      case sender = "sender"
      case messageOrSender = "messageOrSender"
    }

    enum Match: String, Codable {
      case contains = "contains"
      case wholeField = "wholeField"
    }

    let id: UUID
    let phrase: String
    let lookIn: LookIn
    let match: Match
  }

  var rules: [Rule]
  var selections: [Kind: Selection]

  func rewritten(using state: MigrationTransformState) -> LegacyTextRulesPreference {
    var updatedSelections = selections.mapValues { Self.rewrittenSelection($0, using: state) }
    for kind in Kind.allCases {
      guard let overrides = state.textRulesOverrides[kind], !overrides.isEmpty else { continue }
      updatedSelections[kind] = Self.foldedSelection(
        updatedSelections[kind] ?? .off,
        inventory: state.textRulesInventory[kind] ?? [],
        overrides: overrides
      )
    }
    return LegacyTextRulesPreference(rules: rules, selections: updatedSelections)
  }

  private static func rewrittenSelection(
    _ selection: Selection,
    using state: MigrationTransformState
  ) -> Selection {
    guard case let .fixed(keys) = selection else { return selection }
    var rewrittenKeys = Set<LegacyTextRulesKey>()
    rewrittenKeys.reserveCapacity(keys.count)
    for key in keys {
      let resolvedRadioID = state.resolveRadioID(key.radioID)
      if state.isPrunedTextRulesKey(
        originalRadioID: key.radioID,
        resolvedRadioID: resolvedRadioID,
        conversationID: key.conversationID
      ) {
        continue
      }
      let resolvedConversationID = state.resolveTextRulesConversationID(
        originalRadioID: key.radioID,
        resolvedRadioID: resolvedRadioID,
        conversationID: key.conversationID
      )
      rewrittenKeys.insert(LegacyTextRulesKey(radioID: resolvedRadioID, conversationID: resolvedConversationID))
    }
    return .fixed(rewrittenKeys)
  }

  private static func foldedSelection(
    _ selection: Selection,
    inventory: Set<LegacyTextRulesKey>,
    overrides: [LegacyTextRulesKey: String]
  ) -> Selection {
    let onKeys = Set(overrides.compactMap { $0.value == "on" ? $0.key : nil })
    let offKeys = Set(overrides.compactMap { $0.value == "off" ? $0.key : nil })
    switch selection {
    case .off:
      return onKeys.isEmpty ? .off : .fixed(onKeys)
    case .all:
      return offKeys.isEmpty ? .all : .fixed(inventory.subtracting(offKeys))
    case var .fixed(keys):
      keys.formUnion(onKeys)
      keys.subtract(offKeys)
      return .fixed(keys)
    }
  }
}

// swiftlint:enable redundant_string_enum_value
// swiftformat:enable redundantRawValues

// MARK: - Rust Migration JSON Row Payloads

private protocol PreservesCamelCaseKey: CodingKey {}

private struct MigrationCodingKey: CodingKey {
  let stringValue: String
  let intValue: Int?

  init(stringValue: String) {
    self.stringValue = stringValue
    intValue = nil
  }

  init?(intValue: Int) {
    stringValue = String(intValue)
    self.intValue = intValue
  }
}

private struct BluetoothMethodPayload: Encodable, Equatable {
  let peripheralUUID: UUID
  let displayName: String?

  private enum CodingKeys: String, PreservesCamelCaseKey {
    case peripheralUUID, displayName
  }
}

private struct WifiMethodPayload: Encodable, Equatable {
  let host: String
  let port: UInt16
  let displayName: String?

  private enum CodingKeys: String, PreservesCamelCaseKey {
    case host, port, displayName
  }
}

private enum ConnectionMethodPayload: Encodable, Equatable {
  case bluetooth(BluetoothMethodPayload)
  case wifi(WifiMethodPayload)

  private enum CodingKeys: String, CodingKey {
    case bluetooth
    case wifi
  }

  init(_ method: ConnectionMethod) {
    switch method {
    case let .bluetooth(peripheralUUID, displayName):
      self = .bluetooth(BluetoothMethodPayload(peripheralUUID: peripheralUUID, displayName: displayName))
    case let .wifi(host, port, displayName):
      self = .wifi(WifiMethodPayload(host: host, port: port, displayName: displayName))
    }
  }

  var isBluetooth: Bool {
    if case .bluetooth = self { return true }
    return false
  }

  var bluetoothPeripheralUUID: UUID? {
    if case let .bluetooth(payload) = self {
      return payload.peripheralUUID
    }
    return nil
  }

  func encode(to encoder: Encoder) throws {
    var container = encoder.container(keyedBy: CodingKeys.self)
    switch self {
    case let .bluetooth(payload):
      try container.encode(payload, forKey: .bluetooth)
    case let .wifi(payload):
      try container.encode(payload, forKey: .wifi)
    }
  }
}

private struct DeviceRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let publicKey: Data
  let nodeName: String
  let firmwareVersion: UInt8
  let firmwareVersionString: String
  let manufacturerName: String
  let buildDate: String
  var maxContacts: UInt16
  var maxChannels: UInt8
  let frequency: UInt32
  let bandwidth: UInt32
  let spreadingFactor: UInt8
  let codingRate: UInt8
  let txPower: Int8
  let maxTxPower: Int8
  let latitude: Double
  let longitude: Double
  let blePin: UInt32
  let clientRepeat: Bool
  let pathHashMode: UInt8
  let defaultFloodScopeName: String?
  let preRepeatFrequency: UInt32?
  let preRepeatBandwidth: UInt32?
  let preRepeatSpreadingFactor: UInt8?
  let preRepeatCodingRate: UInt8?
  let manualAddContacts: Bool
  let autoAddConfig: UInt8
  let autoAddMaxHops: UInt8
  let multiAcks: UInt8
  let telemetryModeBase: UInt8
  let telemetryModeLoc: UInt8
  let telemetryModeEnv: UInt8
  let advertLocationPolicy: UInt8
  let lastConnected: Double
  let lastContactSync: UInt32
  var isActive: Bool
  let ocvPreset: String?
  let appliedRadioPresetID: String?
  let customOCVArrayString: String?
  var connectionMethods: [ConnectionMethodPayload]
  var knownRegions: [String]

  mutating func mergeAuxiliary(from duplicate: DeviceRowPayload) {
    maxContacts = max(maxContacts, duplicate.maxContacts)
    maxChannels = max(maxChannels, duplicate.maxChannels)
    for region in duplicate.knownRegions where !knownRegions.contains(region) {
      knownRegions.append(region)
    }
    for method in duplicate.connectionMethods {
      switch method {
      case .bluetooth:
        if !connectionMethods.contains(where: \.isBluetooth) {
          connectionMethods.append(method)
        }
      case let .wifi(wifi):
        let alreadyExists = connectionMethods.contains { existing in
          if case let .wifi(other) = existing {
            return other.host.lowercased() == wifi.host.lowercased() && other.port == wifi.port
          }
          return false
        }
        if !alreadyExists {
          connectionMethods.append(method)
        }
      }
    }
  }
}

private struct ContactAvatarRowPayload: Encodable {
  let publicKeyHex: String
  let imageData: Data
  let updatedAt: Double
}

private struct ContactRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let publicKey: Data
  let name: String
  let typeRawValue: UInt8
  let flags: UInt8
  let outPathLength: Int64
  let outPath: Data
  let lastAdvertTimestamp: UInt32
  let latitude: Double
  let longitude: Double
  let lastModified: UInt32
  let lastHeardTimestamp: UInt32
  let nickname: String?
  let isBlocked: Bool
  let isMuted: Bool
  let isFavorite: Bool
  let isPinned: Bool
  let lastMessageDate: Double?
  let unreadCount: Int64
  let unreadMentionCount: Int64
  let ocvPreset: String?
  let customOCVArrayString: String?
  let isMyNode: Bool
  let myNodeFirmwareVersion: String?
  let avatarImageData: Data?
}

private struct ChannelRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let legacyRadioID: UUID
  let channelIndex: UInt8
  let name: String
  let secret: Data
  let isEnabled: Bool
  let lastMessageDate: Double?
  let unreadCount: Int64
  let unreadMentionCount: Int64
  let notificationLevel: Int64
  let legacyIsMuted: Bool?
  let isPinned: Bool
  let regionScope: String?
  let floodScopeModeRawValue: String
}

private struct MessageRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let legacyRadioID: UUID
  let contactID: UUID?
  let channelID: UUID?
  let channelIndex: UInt8?
  let text: String
  let timestamp: UInt32
  let createdAt: Double
  let sortDate: Double
  let directionRawValue: Int64
  let statusRawValue: Int64
  let textTypeRawValue: Int64
  let ackCode: UInt32?
  let pathLength: UInt8
  let snr: Double?
  let rssi: Int64?
  let pathNodes: Data?
  let senderKeyPrefix: Data?
  let senderNodeName: String?
  let isRead: Bool
  let replyToID: UUID?
  let roundTripTime: UInt32?
  let heardRepeats: Int64
  let sendCount: Int64
  let retryAttempt: Int64
  let maxRetryAttempts: Int64
  let deduplicationKey: String?
  let linkPreviewURL: String?
  let linkPreviewTitle: String?
  let linkPreviewImageData: Data?
  let linkPreviewIconData: Data?
  let linkPreviewFetched: Bool
  let containsSelfMention: Bool
  let mentionSeen: Bool
  let failureSeen: Bool
  let timestampCorrected: Bool
  let senderTimestamp: UInt32?
  let reactionSummary: String?
  let reactionTargetMessageID: UUID?
  let reactionSenderName: String?
  let routeTypeRawValue: Int64
  let regionScope: String?
  let regionScopeMatches: [String]
}

private struct MessageRepeatRowPayload: Encodable {
  let id: UUID
  let messageID: UUID
  let receivedAt: Double
  let pathNodes: Data
  let pathLength: UInt8
  let snr: Double?
  let rssi: Int64?
  let rxLogEntryID: UUID?
}

private struct ReactionRowPayload: Encodable {
  let id: UUID
  let messageID: UUID
  let emoji: String
  let senderName: String
  let messageHash: String
  let rawText: String
  let receivedAt: Double
  let channelIndex: UInt8?
  let channelID: UUID?
  let contactID: UUID?
  let radioID: UUID
  let legacyRadioID: UUID
}

private struct RemoteNodeSessionRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let publicKey: Data
  let name: String
  let roleRawValue: UInt8
  let latitude: Double
  let longitude: Double
  let isConnected: Bool
  let permissionLevelRawValue: UInt8
  let lastConnectedDate: Double?
  let lastBatteryMillivolts: UInt16?
  let lastUptimeSeconds: UInt32?
  let lastNoiseFloor: Int16?
  let unreadCount: Int64
  let notificationLevel: Int64
  let legacyIsMuted: Bool?
  let isPinned: Bool
  let lastRxAirtimeSeconds: UInt32?
  let neighborCount: Int64
  let lastSyncTimestamp: UInt32
  let lastMessageDate: Double?
}

private struct RoomMessageRowPayload: Encodable {
  let id: UUID
  let sessionID: UUID
  let authorKeyPrefix: Data
  let authorName: String?
  let text: String
  let timestamp: UInt32
  let createdAt: Double
  let isFromSelf: Bool
  let deduplicationKey: String
  let statusRawValue: Int64
  let ackCode: UInt32?
  let roundTripTime: UInt32?
  let retryAttempt: Int64
  let maxRetryAttempts: Int64
  let failureSeen: Bool
}

private struct SavedTracePathRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let name: String
  let pathBytes: Data
  let hashSize: Int64
  let createdDate: Double
}

private struct TracePathRunRowPayload: Encodable {
  let id: UUID
  let savedPathID: UUID?
  let date: Double
  let success: Bool
  let roundTripMs: Int64
  let hopsSNR: [Double]
}

private struct BlockedChannelSenderRowPayload: Encodable {
  let id: UUID
  let name: String
  let radioID: UUID
  let dateBlocked: Double
}

private struct NeighborSnapshotEntryPayload: Encodable {
  let publicKeyPrefix: Data
  let secondsAgo: Int64
  let snr: Double

  private enum CodingKeys: String, PreservesCamelCaseKey {
    case publicKeyPrefix, secondsAgo, snr
  }
}

private struct TelemetrySnapshotEntryPayload: Encodable {
  let channel: Int64
  let type: String
  let value: Double
}

private struct NodeStatusSnapshotRowPayload: Encodable {
  let id: UUID
  let timestamp: Double
  let nodePublicKey: Data
  let selfRadioID: UUID?
  let batteryMillivolts: UInt16?
  let lastSNR: Double?
  let lastRSSI: Int64?
  let noiseFloor: Int16?
  let uptimeSeconds: UInt32?
  let rxAirtimeSeconds: UInt32?
  let packetsSent: UInt32?
  let packetsReceived: UInt32?
  let receiveErrors: UInt32?
  let sentDirect: UInt32?
  let sentFlood: UInt32?
  let receivedDirect: UInt32?
  let receivedFlood: UInt32?
  let directDuplicates: UInt32?
  let floodDuplicates: UInt32?
  let postedCount: UInt16?
  let postPushCount: UInt16?
  let neighborSnapshots: [NeighborSnapshotEntryPayload]?
  let telemetryEntries: [TelemetrySnapshotEntryPayload]?
  let latitude: Double?
  let longitude: Double?
  let altitude: Double?
}

private struct DiscoveredNodeRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let publicKey: Data
  let name: String
  let typeRawValue: UInt8
  let lastHeard: Double
  let lastAdvertTimestamp: UInt32
  let latitude: Double
  let longitude: Double
  let outPathLength: Int64
  let outPath: Data
  let inboundHopCount: Int64?
  let inboundHopAdvertTimestamp: UInt32?
}

private struct LinkPreviewDataRowPayload: Encodable {
  let url: String
  let title: String?
  let imageData: Data?
  let iconData: Data?
  let imageWidth: Int64?
  let imageHeight: Int64?
  let fetchedAt: Double
}

private struct PendingSendRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let legacyRadioID: UUID
  let messageID: UUID
  let kindRawValue: Int64
  let contactID: UUID?
  let channelID: UUID?
  let channelIndex: UInt8?
  let isResend: Bool
  let isSingleAttempt: Bool
  let messageText: String
  let messageTimestamp: UInt32
  let localNodeName: String?
  let sequence: Int64
  let enqueuedAt: Double
  let attemptCount: Int64?
  let nextWireAttempt: UInt8
  let ackCodes: [Data]?
  let ackSentAt: Double?
  let ackDeadline: Double?
}

private struct PendingRadioEraseRowPayload: Encodable {
  let radioID: UUID
  let bluetoothPeripheralID: UUID?
  let radioName: String
  let isFactoryReset: Bool?
}

private struct TextRuleMigrationEntryPayload: Encodable {
  let id: UUID
  let phrase: String
  let lookIn: String
  let matchKind: String
}

private struct TextRulesKeyMigrationEntryPayload: Encodable {
  let radioID: UUID
  let conversationID: UUID
}

private struct TextRulesSelectionMigrationEntryPayload: Encodable {
  let kind: String
  let mode: String
  let fixedKeys: [TextRulesKeyMigrationEntryPayload]
}

private struct TextRulesMigrationRowPayload: Encodable {
  let rules: [TextRuleMigrationEntryPayload]
  let selections: [TextRulesSelectionMigrationEntryPayload]

  init(from preference: LegacyTextRulesPreference) {
    rules = preference.rules.map { rule in
      TextRuleMigrationEntryPayload(
        id: rule.id,
        phrase: rule.phrase,
        lookIn: rule.lookIn.rawValue,
        matchKind: rule.match.rawValue
      )
    }
    selections = LegacyTextRulesPreference.Kind.allCases.map { kind in
      switch preference.selections[kind] ?? .off {
      case .off:
        TextRulesSelectionMigrationEntryPayload(kind: kind.rawValue, mode: "off", fixedKeys: [])
      case .all:
        TextRulesSelectionMigrationEntryPayload(kind: kind.rawValue, mode: "all", fixedKeys: [])
      case let .fixed(keys):
        TextRulesSelectionMigrationEntryPayload(
          kind: kind.rawValue,
          mode: "fixed",
          fixedKeys: keys
            .sorted { lhs, rhs in
              if lhs.radioID != rhs.radioID {
                return lhs.radioID.uuidString < rhs.radioID.uuidString
              }
              return lhs.conversationID.uuidString < rhs.conversationID.uuidString
            }
            .map { TextRulesKeyMigrationEntryPayload(radioID: $0.radioID, conversationID: $0.conversationID) }
        )
      }
    }
  }
}
