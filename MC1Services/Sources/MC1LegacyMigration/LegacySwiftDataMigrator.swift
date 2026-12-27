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
  case fingerprintFailed(String)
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
    case let .fingerprintFailed(detail):
      "Failed to fingerprint legacy store: \(detail)"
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
  public let archivedPriorDatabaseName: String?
  public let migratedTableCounts: [String: Int]
  public let migratedTextRulesCount: Int

  public init(
    fingerprint: String,
    archivedPriorDatabaseName: String?,
    migratedTableCounts: [String: Int],
    migratedTextRulesCount: Int
  ) {
    self.fingerprint = fingerprint
    self.archivedPriorDatabaseName = archivedPriorDatabaseName
    self.migratedTableCounts = migratedTableCounts
    self.migratedTextRulesCount = migratedTextRulesCount
  }
}

public struct LegacyMigrationPaths: Sendable, Equatable {
  public let legacyStoreURL: URL
  public let dbDirectory: URL
  public let stagingDirectory: URL
  public let legacyTextRulesURL: URL
  public let rustTextRulesURL: URL

  public init(
    legacyStoreURL: URL,
    dbDirectory: URL,
    stagingDirectory: URL,
    legacyTextRulesURL: URL,
    rustTextRulesURL: URL
  ) {
    self.legacyStoreURL = legacyStoreURL
    self.dbDirectory = dbDirectory
    self.stagingDirectory = stagingDirectory
    self.legacyTextRulesURL = legacyTextRulesURL
    self.rustTextRulesURL = rustTextRulesURL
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
      legacyTextRulesURL: appSupport.appendingPathComponent("TextRules.json", isDirectory: false),
      rustTextRulesURL: rustRoot.appendingPathComponent("TextRules.json", isDirectory: false)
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
  public static let diskSpaceMultiplier = 2.5

  private static let logger = Logger(subsystem: "com.mc1", category: "LegacySwiftDataMigrator")
  private static let staleClonePrefix = "swiftdata-clone-"
  private static let lastConnectedDeviceIDKey = "com.pocketmesh.lastConnectedDeviceID"
  private static let lastConnectedRadioIDKey = "com.pocketmesh.lastConnectedRadioID"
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

    let fileManager = FileManager.default
    guard fileManager.fileExists(atPath: paths.legacyStoreURL.path) else {
      throw LegacyMigrationError.legacyStoreNotFound(paths.legacyStoreURL)
    }

    sweepStaleCloneDirectories(in: paths.stagingDirectory, fileManager: fileManager)

    let requiredBytes = try preflightDiskSpace(paths: paths)
    try checkCancelled(cancel)

    let preCloneStat = SwiftDataFingerprint.captureStatSnapshot(legacyStoreURL: paths.legacyStoreURL)
    let fingerprint: String
    do {
      fingerprint = try SwiftDataFingerprint.computeDigest(at: paths.legacyStoreURL)
    } catch {
      throw LegacyMigrationError.fingerprintFailed(error.localizedDescription)
    }
    try checkCancelled(cancel)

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
    let stagedTextRules = try stageTextRulesFile(
      from: paths.legacyTextRulesURL,
      stagingDirectory: paths.stagingDirectory,
      destinationURL: paths.rustTextRulesURL,
      state: state,
      requiredBytes: requiredBytes
    )
    defer {
      if let stagedTextRules {
        try? fileManager.removeItem(at: stagedTextRules.stagedURL)
      }
    }

    try checkCancelled(cancel)
    onProgress?(LegacyMigrationProgress(phase: .finalizing, completedRows: completedRows, totalRows: totalRows))
    try checkCancelled(cancel)

    let pendingMarkerPath = paths.dbDirectory.appendingPathComponent(
      SwiftDataFingerprint.postFinalizePendingFileName,
      isDirectory: false
    ).path
    let pendingMarkerExistedBeforeFinalize = fileManager.fileExists(atPath: pendingMarkerPath)
    var postFinalizeCompleted = false
    do {
      try SwiftDataFingerprint.writePostFinalizePendingMarker(in: paths.dbDirectory)
    } catch {
      if Self.isOutOfDiskSpaceError(error) {
        throw insufficientDiskSpaceError(requiredBytes: requiredBytes, targetURL: paths.dbDirectory)
      }
      throw LegacyMigrationError.writerFailed("Failed to write post-finalize marker: \(error.localizedDescription)")
    }
    defer {
      if (!finalized && !pendingMarkerExistedBeforeFinalize) || postFinalizeCompleted {
        SwiftDataFingerprint.removePostFinalizePendingMarker(in: paths.dbDirectory)
      }
    }

    let archivedName: String?
    do {
      archivedName = try writer.finalize(
        fingerprint: fingerprint,
        archivePriorEpochSecs: Int64(nowSecs),
        cancel: cancel
      )
      finalized = true
    } catch {
      throw mapFfiError(error, requiredBytes: requiredBytes, targetURL: paths.dbDirectory)
    }

    if let stagedTextRules {
      try commitStagedTextRulesFile(
        from: stagedTextRules.stagedURL,
        to: paths.rustTextRulesURL,
        requiredBytes: requiredBytes
      )
    }
    applyUserDefaultsBackfill(state: state, defaults: defaults)

    protectMigratedDatabaseFiles(in: paths.dbDirectory)

    SwiftDataFingerprint.removePostFinalizePendingMarker(in: paths.dbDirectory)
    postFinalizeCompleted = true

    if let preCloneStat,
       let postStat = SwiftDataFingerprint.captureStatSnapshot(legacyStoreURL: paths.legacyStoreURL),
       preCloneStat == postStat {
      try? SwiftDataFingerprint.writeStatCache(postStat, fingerprint: fingerprint, in: paths.dbDirectory)
    }

    onProgress?(LegacyMigrationProgress(phase: .completed, completedRows: max(completedRows, totalRows), totalRows: totalRows))
    return LegacyMigrationResult(
      fingerprint: fingerprint,
      archivedPriorDatabaseName: archivedName,
      migratedTableCounts: counts,
      migratedTextRulesCount: stagedTextRules?.ruleCount ?? 0
    )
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
    let sourceBytes = calculateLegacyStoreTotalBytes(legacyStoreURL: paths.legacyStoreURL)
    let requiredBytes = UInt64(ceil(Double(sourceBytes) * Self.diskSpaceMultiplier))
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

  private func calculateLegacyStoreTotalBytes(legacyStoreURL: URL) -> UInt64 {
    let fileManager = FileManager.default
    let basePath = legacyStoreURL.path
    var total: UInt64 = 0

    for candidate in [basePath, basePath + "-wal", basePath + "-shm"] {
      if let attrs = try? fileManager.attributesOfItem(atPath: candidate),
         let size = attrs[.size] as? NSNumber {
        total &+= size.uint64Value
      }
    }

    let supportDir = externalSupportDirectoryURL(for: legacyStoreURL)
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
    let dedupedDevices = deduplicateDevices(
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
      blobBytes: { Self.sanitizeExternalStorageBlob($0.imageData)?.count ?? 0 },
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

    let rawContacts = try context.modelContext.fetch(FetchDescriptor<Contact>())
    let dedupedContacts = deduplicateContacts(rawContacts, state: &state)
    counts["contacts"] = try streamRows(
      dedupedContacts,
      table: .contacts,
      context: context,
      blobBytes: { $0.avatarImageData?.count ?? 0 }
    ) { delta in
      reportProgress(.migratingContacts, delta)
    }

    let rawChannels = try context.modelContext.fetch(FetchDescriptor<Channel>())
    let dedupedChannels = deduplicateChannels(rawChannels, state: &state)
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
        (Self.sanitizeExternalStorageBlob($0.linkPreviewImageData)?.count ?? 0)
          + (Self.sanitizeExternalStorageBlob($0.linkPreviewIconData)?.count ?? 0)
      },
      transform: { msg in
        let createdAt = sanitizeFinite(msg.createdAt.timeIntervalSince1970)
        let rawSortDate = sanitizeFinite(msg.sortDate.timeIntervalSince1970)
        let effectiveSortDate = (state.shouldResetMessageSortDate || rawSortDate <= Self.swiftDistantPastMaxEpochSecs)
          ? createdAt
          : rawSortDate
        return MessageRowPayload(
          id: msg.id,
          radioID: state.resolveRadioID(msg.radioID),
          contactID: msg.contactID.map { state.resolveContactID($0) },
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
        ReactionRowPayload(
          id: reaction.id,
          messageID: reaction.messageID,
          emoji: reaction.emoji,
          senderName: reaction.senderName,
          messageHash: reaction.messageHash,
          rawText: reaction.rawText,
          receivedAt: sanitizeFinite(reaction.receivedAt.timeIntervalSince1970),
          channelIndex: reaction.channelIndex,
          contactID: reaction.contactID.map { state.resolveContactID($0) },
          radioID: state.resolveRadioID(reaction.radioID)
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
      blobBytes: { $0.hopsData.count },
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
    counts["rx_log_entries"] = try streamModelTable(
      RxLogEntry.self,
      table: .rxLogEntries,
      context: context,
      blobBytes: { $0.rawPayload.count + $0.packetPayload.count },
      transform: { entry in
        RxLogEntryRowPayload(
          id: entry.id,
          radioID: state.resolveRadioID(entry.radioID),
          receivedAt: sanitizeFinite(entry.receivedAt.timeIntervalSince1970),
          snr: sanitizeOptionalFinite(entry.snr),
          rssi: entry.rssi.map(Int64.init),
          routeType: Int64(entry.routeType),
          payloadType: Int64(entry.payloadType),
          payloadVersion: Int64(entry.payloadVersion),
          transportCode: entry.transportCode,
          pathLength: Int64(entry.pathLength),
          pathNodes: entry.pathNodes,
          packetPayload: entry.packetPayload,
          rawPayload: entry.rawPayload,
          packetHash: entry.packetHash,
          channelIndex: entry.channelIndex.map(Int64.init),
          channelName: entry.channelName,
          decryptStatus: Int64(entry.decryptStatus),
          fromContactName: entry.fromContactName,
          toContactName: entry.toContactName,
          senderTimestamp: entry.senderTimestamp.map(Int64.init),
          regionScope: entry.regionScope,
          regionScopeMatches: entry.regionScopeMatches,
          payloadTypeBits: Int64(entry.payloadTypeBits),
          decodedText: nil,
          datagramDataType: nil,
          datagramData: nil
        )
      }
    ) { delta in
      reportProgress(.migratingMetadata, delta)
    }

    counts["debug_log_entries"] = try streamModelTable(
      DebugLogEntry.self,
      table: .debugLogEntries,
      context: context,
      blobBytes: { _ in 0 },
      transform: { entry in
        DebugLogEntryRowPayload(
          id: entry.id,
          timestamp: sanitizeFinite(entry.timestamp.timeIntervalSince1970),
          level: Int64(entry.level),
          subsystem: entry.subsystem,
          category: entry.category,
          message: entry.message
        )
      }
    ) { delta in
      reportProgress(.migratingMetadata, delta)
    }

    counts["link_preview_data"] = try streamModelTable(
      LinkPreviewData.self,
      table: .linkPreviewData,
      context: context,
      blobBytes: {
        (Self.sanitizeExternalStorageBlob($0.imageData)?.count ?? 0)
          + (Self.sanitizeExternalStorageBlob($0.iconData)?.count ?? 0)
      },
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

    counts["pending_radio_erases"] = try streamModelTable(
      PendingRadioErase.self,
      table: .pendingRadioErases,
      context: context,
      blobBytes: { _ in 0 },
      transform: { erase in
        PendingRadioEraseRowPayload(
          radioID: state.resolveRadioID(erase.radioID),
          deviceID: state.resolveDeviceID(erase.deviceID),
          pairingID: erase.pairingID,
          radioName: erase.radioName,
          isFactoryReset: erase.isFactoryReset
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
        PendingSendRowPayload(
          id: send.id,
          radioID: state.resolveRadioID(send.radioID),
          messageID: send.messageID,
          kindRawValue: Int64(send.kindRawValue),
          contactID: send.contactID.map { state.resolveContactID($0) },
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

    counts["recently_blocked_messages"] = try streamModelTable(
      RecentlyBlockedMessage.self,
      table: .recentlyBlockedMessages,
      context: context,
      blobBytes: { $0.wireText.count + $0.matchData.count },
      transform: { blocked in
        let resolvedRadioID = state.resolveRadioID(blocked.radioID)
        let rewrittenConversationID = blocked.conversationID.map {
          state.resolveTextRulesConversationID(
            originalRadioID: blocked.radioID,
            resolvedRadioID: resolvedRadioID,
            conversationID: $0
          )
        }
        return RecentlyBlockedMessageRowPayload(
          id: blocked.id,
          radioID: resolvedRadioID,
          conversationID: rewrittenConversationID,
          senderPrefix: blocked.senderPrefix,
          senderTimestamp: blocked.senderTimestamp,
          textTypeRawValue: blocked.textTypeRawValue,
          wireText: blocked.wireText,
          arrivedAt: sanitizeFinite(blocked.arrivedAt.timeIntervalSince1970),
          body: blocked.body,
          sender: blocked.sender,
          conversationName: blocked.conversationName,
          radioName: blocked.radioName,
          matchData: blocked.matchData,
          contactID: blocked.contactID.map { state.resolveContactID($0) }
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
      try modelContext.enumerate(FetchDescriptor<Model>(), batchSize: Self.maxRowsPerBatch) { model in
        try checkCancelled(cancel)
        if let radioID = extract(model) {
          radioIDs.insert(radioID)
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
    try collect(RxLogEntry.self) { $0.radioID }
    try collect(PendingSend.self) { $0.radioID }
    try collect(PendingRadioErase.self) { $0.radioID }
    try collect(RecentlyBlockedMessage.self) { $0.radioID }
    try collect(NodeStatusSnapshot.self) { $0.selfRadioID }

    return radioIDs
  }

  private func deduplicateDevices(
    _ devices: [Device],
    deviceSchemaInspection: DeviceSchemaInspection?,
    referencedChildRadioIDs: Set<UUID>,
    state: inout MigrationTransformState
  ) -> [DeviceRowPayload] {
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

    state.orderedPreMigrationDeviceIDs = candidates
      .map(\.id)
      .filter { state.preMigrationDeviceIDToRadioID[$0] != nil }

    var survivors: [DeviceRowPayload] = []
    var indexByRadioID: [UUID: Int] = [:]
    var indexByPublicKey: [Data: Int] = [:]
    var indexByDeviceID: [UUID: Int] = [:]
    var hasActiveSurvivor = false

    for var candidate in candidates {
      let existingIndex = indexByRadioID[candidate.radioID]
        ?? indexByPublicKey[candidate.publicKey]
        ?? indexByDeviceID[candidate.id]

      if let idx = existingIndex {
        let canonicalRadioID = survivors[idx].radioID
        if candidate.radioID != canonicalRadioID, state.radioIDRemap[candidate.radioID] == nil {
          state.collapsedRadioIDOrder.append(candidate.radioID)
        }
        state.radioIDRemap[candidate.radioID] = canonicalRadioID
        if state.preMigrationDeviceIDToRadioID[candidate.id] != nil {
          state.radioIDRemap[candidate.id] = canonicalRadioID
        }
        if candidate.id != survivors[idx].id {
          state.deviceIDRemap[candidate.id] = survivors[idx].id
        }
        state.deviceIDToCanonicalRadioID[candidate.id] = canonicalRadioID
        survivors[idx].mergeAuxiliary(from: candidate)
      } else {
        if candidate.isActive {
          if hasActiveSurvivor {
            candidate.isActive = false
          } else {
            hasActiveSurvivor = true
          }
        }
        let idx = survivors.count
        survivors.append(candidate)
        state.survivingRadioIDs.insert(candidate.radioID)
        state.deviceIDToCanonicalRadioID[candidate.id] = candidate.radioID
        indexByRadioID[candidate.radioID] = idx
        indexByPublicKey[candidate.publicKey] = idx
        indexByDeviceID[candidate.id] = idx
      }
    }

    return survivors
  }

  private func deduplicateContacts(
    _ contacts: [Contact],
    state: inout MigrationTransformState
  ) -> [ContactRowPayload] {
    var grouped: [RadioPublicKey: [Contact]] = [:]
    for contact in contacts {
      let resolvedRadioID = state.resolveRadioID(contact.radioID)
      let key = RadioPublicKey(radioID: resolvedRadioID, publicKey: contact.publicKey)
      grouped[key, default: []].append(contact)
    }

    var results: [ContactRowPayload] = []
    results.reserveCapacity(grouped.count)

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
      var avatarImageData = Self.sanitizeExternalStorageBlob(survivor.avatarImageData)
      var textRulesOverride = survivor.textRulesOverrideRawValue

      state.registerTextRulesMapping(
        originalRadioID: survivor.radioID,
        resolvedRadioID: key.radioID,
        textRulesID: survivor.textRulesID,
        canonicalRowID: survivor.id
      )

      for duplicate in sorted.dropFirst() {
        state.contactIDRemap[duplicate.id] = survivor.id
        state.registerTextRulesMapping(
          originalRadioID: duplicate.radioID,
          resolvedRadioID: key.radioID,
          textRulesID: duplicate.textRulesID,
          canonicalRowID: survivor.id
        )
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
        avatarImageData = avatarImageData ?? Self.sanitizeExternalStorageBlob(duplicate.avatarImageData)
        textRulesOverride = mergeTextRulesOverride(primary: textRulesOverride, secondary: duplicate.textRulesOverrideRawValue)
      }

      results.append(
        ContactRowPayload(
          id: survivor.id,
          radioID: key.radioID,
          textRulesOverride: textRulesOverride,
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
          avatarImageData: avatarImageData
        )
      )
    }

    return results
  }

  private func deduplicateChannels(
    _ channels: [Channel],
    state: inout MigrationTransformState
  ) -> [ChannelRowPayload] {
    var grouped: [RadioChannelIndex: [Channel]] = [:]
    for channel in channels {
      let resolvedRadioID = state.resolveRadioID(channel.radioID)
      let key = RadioChannelIndex(radioID: resolvedRadioID, index: channel.index)
      grouped[key, default: []].append(channel)
    }

    var results: [ChannelRowPayload] = []
    results.reserveCapacity(grouped.count)

    for (key, group) in grouped.sorted(by: { $0.key < $1.key }) {
      let sorted = group.sorted { lhs, rhs in
        if lhs.isEnabled != rhs.isEnabled { return lhs.isEnabled }
        let lDate = lhs.lastMessageDate ?? .distantPast
        let rDate = rhs.lastMessageDate ?? .distantPast
        if lDate != rDate { return lDate > rDate }
        if lhs.name.isEmpty != rhs.name.isEmpty { return !lhs.name.isEmpty }
        return lhs.id.uuidString < rhs.id.uuidString
      }

      guard let survivor = sorted.first else { continue }
      var isPinned = survivor.isPinned
      var lastMessageDate = survivor.lastMessageDate
      var unreadCount = survivor.unreadCount
      var unreadMentionCount = survivor.unreadMentionCount
      var textRulesOverride = survivor.textRulesOverrideRawValue

      state.registerTextRulesMapping(
        originalRadioID: survivor.radioID,
        resolvedRadioID: key.radioID,
        textRulesID: survivor.textRulesID,
        canonicalRowID: survivor.id
      )

      for duplicate in sorted.dropFirst() {
        state.registerTextRulesMapping(
          originalRadioID: duplicate.radioID,
          resolvedRadioID: key.radioID,
          textRulesID: duplicate.textRulesID,
          canonicalRowID: survivor.id
        )
        isPinned = isPinned || duplicate.isPinned
        lastMessageDate = maxOptionalDate(lastMessageDate, duplicate.lastMessageDate)
        unreadCount = max(unreadCount, duplicate.unreadCount)
        unreadMentionCount = max(unreadMentionCount, duplicate.unreadMentionCount)
        textRulesOverride = mergeTextRulesOverride(primary: textRulesOverride, secondary: duplicate.textRulesOverrideRawValue)
      }

      results.append(
        ChannelRowPayload(
          id: survivor.id,
          radioID: key.radioID,
          textRulesOverride: textRulesOverride,
          channelIndex: survivor.index,
          name: survivor.name,
          secret: survivor.secret,
          isEnabled: survivor.isEnabled,
          lastMessageDate: sanitizeOptionalFinite(lastMessageDate?.timeIntervalSince1970),
          unreadCount: Int64(unreadCount),
          unreadMentionCount: Int64(unreadMentionCount),
          notificationLevel: Int64(survivor.notificationLevelRawValue),
          legacyIsMuted: survivor.legacyIsMuted,
          isPinned: isPinned,
          regionScope: survivor.regionScope,
          floodScopeModeRawValue: survivor.floodScopeModeRawValue
        )
      )
    }

    return results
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

      state.registerTextRulesMapping(
        originalRadioID: survivor.radioID,
        resolvedRadioID: key.radioID,
        textRulesID: survivor.textRulesID,
        canonicalRowID: survivor.id
      )

      for duplicate in sorted.dropFirst() {
        state.sessionIDRemap[duplicate.id] = survivor.id
        state.registerTextRulesMapping(
          originalRadioID: duplicate.radioID,
          resolvedRadioID: key.radioID,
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

      results.append(
        RemoteNodeSessionRowPayload(
          id: survivor.id,
          radioID: key.radioID,
          textRulesOverride: textRulesOverride,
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
    blobBytes: (Model) -> Int,
    transform: (Model) -> Row?,
    onBatchWritten: (Int) -> Void
  ) throws -> Int {
    var writer = BatchWriter<Row>(migrator: self, table: table, context: context, capacity: Self.maxRowsPerBatch)
    try context.modelContext.enumerate(FetchDescriptor<Model>(), batchSize: Self.maxRowsPerBatch) { model in
      try checkCancelled(context.cancel)
      guard let row = transform(model) else { return }
      try writer.append(blobBytes: blobBytes(model), makeRow: { row }, onBatchWritten: onBatchWritten)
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

  private struct StagedTextRules {
    let stagedURL: URL
    let ruleCount: Int
  }

  private func stageTextRulesFile(
    from legacyURL: URL,
    stagingDirectory: URL,
    destinationURL: URL,
    state: MigrationTransformState,
    requiredBytes: UInt64
  ) throws -> StagedTextRules? {
    let fileManager = FileManager.default
    guard fileManager.fileExists(atPath: legacyURL.path) else {
      return nil
    }

    let rawData: Data
    do {
      rawData = try Data(contentsOf: legacyURL)
    } catch {
      throw LegacyMigrationError.textRulesMigrationFailed(error.localizedDescription)
    }

    let parentDir = destinationURL.deletingLastPathComponent()
    var destinationIsDirectory: ObjCBool = false
    if fileManager.fileExists(atPath: destinationURL.path, isDirectory: &destinationIsDirectory),
       destinationIsDirectory.boolValue {
      throw LegacyMigrationError.textRulesMigrationFailed("Destination TextRules path is a directory.")
    }
    do {
      try fileManager.createDirectory(
        at: parentDir,
        withIntermediateDirectories: true,
        attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication]
      )
      try SwiftDataFingerprint.applyStorageProtection(to: parentDir)
    } catch {
      if Self.isOutOfDiskSpaceError(error) {
        throw insufficientDiskSpaceError(requiredBytes: requiredBytes, targetURL: parentDir)
      }
      throw LegacyMigrationError.textRulesMigrationFailed(error.localizedDescription)
    }

    guard let decoded = try? JSONDecoder().decode(LegacyTextRulesPreference.self, from: rawData) else {
      Self.logger.warning("Legacy TextRules.json could not be decoded; skipping migration of corrupt file")
      return nil
    }
    let rewritten = decoded.rewritten(using: state)
    let outputData: Data
    do {
      outputData = try JSONEncoder().encode(rewritten)
    } catch {
      throw LegacyMigrationError.textRulesMigrationFailed(error.localizedDescription)
    }
    let ruleCount = rewritten.rules.count

    let stagedURL = stagingDirectory.appendingPathComponent(
      "text-rules-\(UUID().uuidString).json.tmp",
      isDirectory: false
    )
    do {
      try outputData.write(to: stagedURL, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
      try SwiftDataFingerprint.applyStorageProtection(to: stagedURL)
      let fd = open(stagedURL.path, O_RDONLY)
      if fd >= 0 {
        _ = fsync(fd)
        close(fd)
      }
    } catch {
      try? fileManager.removeItem(at: stagedURL)
      if Self.isOutOfDiskSpaceError(error) {
        throw insufficientDiskSpaceError(requiredBytes: requiredBytes, targetURL: stagingDirectory)
      }
      throw LegacyMigrationError.textRulesMigrationFailed(error.localizedDescription)
    }
    return StagedTextRules(stagedURL: stagedURL, ruleCount: ruleCount)
  }

  private func commitStagedTextRulesFile(
    from stagedURL: URL,
    to rustURL: URL,
    requiredBytes: UInt64
  ) throws {
    let fileManager = FileManager.default
    do {
      if rename(stagedURL.path, rustURL.path) != 0 {
        let code = errno
        if code == EXDEV {
          if fileManager.fileExists(atPath: rustURL.path) {
            _ = try fileManager.replaceItemAt(rustURL, withItemAt: stagedURL)
          } else {
            try fileManager.moveItem(at: stagedURL, to: rustURL)
          }
        } else {
          throw POSIXError(POSIXErrorCode(rawValue: code) ?? .EIO)
        }
      }
      try SwiftDataFingerprint.applyStorageProtection(to: rustURL)
    } catch {
      if Self.isOutOfDiskSpaceError(error) {
        throw insufficientDiskSpaceError(
          requiredBytes: requiredBytes,
          targetURL: rustURL.deletingLastPathComponent()
        )
      }
      throw LegacyMigrationError.textRulesMigrationFailed(error.localizedDescription)
    }
  }

  private func applyUserDefaultsBackfill(
    state: MigrationTransformState,
    defaults: UserDefaults
  ) {
    // Copy per-device preference keys onto the new radioIDs without deleting the legacy keys
    // or flipping hasPopulatedRadioIDs so a 1.9.x rollback still operates on untouched default.store.
    for oldDeviceID in state.orderedPreMigrationDeviceIDs {
      guard let assignedRadioID = state.preMigrationDeviceIDToRadioID[oldDeviceID] else { continue }
      let canonicalRadioID = state.resolveRadioID(assignedRadioID)
      copyDevicePreferenceKeys(from: oldDeviceID, to: canonicalRadioID, in: defaults)
    }

    let currentLastRadioID = defaults.string(forKey: Self.lastConnectedRadioIDKey).flatMap(UUID.init(uuidString:))
    let needsLastRadioIDBackfill: Bool = if let currentLastRadioID {
      !state.survivingRadioIDs.contains(currentLastRadioID) && state.radioIDRemap[currentLastRadioID] == nil
    } else {
      true
    }
    if needsLastRadioIDBackfill,
       let lastDeviceIDString = defaults.string(forKey: Self.lastConnectedDeviceIDKey),
       let lastDeviceID = UUID(uuidString: lastDeviceIDString) {
      let resolvedRadioID: UUID? = if let mappedRadioID = state.preMigrationDeviceIDToRadioID[lastDeviceID] {
        state.resolveRadioID(mappedRadioID)
      } else {
        state.deviceIDToCanonicalRadioID[lastDeviceID]
      }
      if let resolvedRadioID {
        defaults.set(resolvedRadioID.uuidString, forKey: Self.lastConnectedRadioIDKey)
      }
    }

    if !state.radioIDRemap.isEmpty {
      for oldRadioID in state.collapsedRadioIDOrder {
        guard let canonicalRadioID = state.radioIDRemap[oldRadioID] else { continue }
        copyDevicePreferenceKeys(from: oldRadioID, to: canonicalRadioID, in: defaults)
      }

      if let lastRadioIDString = defaults.string(forKey: Self.lastConnectedRadioIDKey),
         let lastRadioID = UUID(uuidString: lastRadioIDString),
         let canonicalRadioID = state.radioIDRemap[lastRadioID],
         canonicalRadioID != lastRadioID {
        defaults.set(canonicalRadioID.uuidString, forKey: Self.lastConnectedRadioIDKey)
      }
    }

    if let lastDeviceIDString = defaults.string(forKey: Self.lastConnectedDeviceIDKey),
       let rawLastDeviceID = UUID(uuidString: lastDeviceIDString),
       let canonicalDeviceID = state.deviceIDRemap[rawLastDeviceID],
       canonicalDeviceID != rawLastDeviceID {
      defaults.set(canonicalDeviceID.uuidString, forKey: Self.lastConnectedDeviceIDKey)
    }
  }

  private func copyDevicePreferenceKeys(from oldDeviceID: UUID, to radioID: UUID, in defaults: UserDefaults) {
    guard oldDeviceID != radioID else { return }
    let keySuffixes = ["autoUpdateLocation", "gpsSource"]
    for suffix in keySuffixes {
      let oldKey = "device.\(oldDeviceID.uuidString).\(suffix)"
      let newKey = "device.\(radioID.uuidString).\(suffix)"
      if let value = defaults.object(forKey: oldKey), defaults.object(forKey: newKey) == nil {
        defaults.set(value, forKey: newKey)
      }
    }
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
      (try? context.fetchCount(FetchDescriptor<RxLogEntry>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<DebugLogEntry>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<LinkPreviewData>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<PendingRadioErase>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<PendingSend>())) ?? 0,
      (try? context.fetchCount(FetchDescriptor<RecentlyBlockedMessage>())) ?? 0
    ]
    return counts.reduce(0, +)
  }

  private func makeJSONEncoder() -> JSONEncoder {
    let encoder = JSONEncoder()
    encoder.dataEncodingStrategy = .base64
    encoder.dateEncodingStrategy = .secondsSince1970
    encoder.keyEncodingStrategy = .useDefaultKeys
    return encoder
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
      default:
        return .writerFailed(describeFfiError(ffiError))
      }
    }
    return .writerFailed(error.localizedDescription)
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

private struct MigrationTransformState {
  let needsRadioIDMigration: Bool
  let shouldPromoteFavoriteToPinned: Bool
  let shouldResetMessageSortDate: Bool

  var preMigrationDeviceIDToRadioID: [UUID: UUID] = [:]
  var orderedPreMigrationDeviceIDs: [UUID] = []
  var collapsedRadioIDOrder: [UUID] = []
  var radioIDRemap: [UUID: UUID] = [:]
  var deviceIDRemap: [UUID: UUID] = [:]
  var deviceIDToCanonicalRadioID: [UUID: UUID] = [:]
  var survivingRadioIDs: Set<UUID> = []
  var contactIDRemap: [UUID: UUID] = [:]
  var sessionIDRemap: [UUID: UUID] = [:]
  var textRulesIDMap: [LegacyTextRulesKey: UUID] = [:]

  init(defaults: UserDefaults) {
    needsRadioIDMigration = !defaults.bool(forKey: "hasPopulatedRadioIDs")
    shouldPromoteFavoriteToPinned = !defaults.bool(forKey: "hasSplitChatPins")
    shouldResetMessageSortDate = !defaults.bool(forKey: "hasResetMessageSortDate")
  }

  func resolveRadioID(_ raw: UUID) -> UUID {
    let afterPreMigration = preMigrationDeviceIDToRadioID[raw] ?? raw
    return radioIDRemap[afterPreMigration] ?? afterPreMigration
  }

  func resolveDeviceID(_ raw: UUID) -> UUID {
    deviceIDRemap[raw] ?? raw
  }

  func resolveContactID(_ raw: UUID) -> UUID {
    contactIDRemap[raw] ?? raw
  }

  func resolveSessionID(_ raw: UUID) -> UUID {
    sessionIDRemap[raw] ?? raw
  }

  mutating func registerTextRulesMapping(
    originalRadioID: UUID,
    resolvedRadioID: UUID,
    textRulesID: UUID?,
    canonicalRowID: UUID
  ) {
    guard let textRulesID else { return }
    textRulesIDMap[LegacyTextRulesKey(radioID: resolvedRadioID, conversationID: textRulesID)] = canonicalRowID
    if originalRadioID != resolvedRadioID {
      textRulesIDMap[LegacyTextRulesKey(radioID: originalRadioID, conversationID: textRulesID)] = canonicalRowID
    }
  }

  func resolveTextRulesConversationID(
    originalRadioID: UUID,
    resolvedRadioID: UUID,
    conversationID: UUID
  ) -> UUID {
    if let mapped = textRulesIDMap[LegacyTextRulesKey(radioID: resolvedRadioID, conversationID: conversationID)] {
      return mapped
    }
    if let mapped = textRulesIDMap[LegacyTextRulesKey(radioID: originalRadioID, conversationID: conversationID)] {
      return mapped
    }
    return conversationID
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

private struct RadioChannelIndex: Hashable, Comparable {
  let radioID: UUID
  let index: UInt8

  static func < (lhs: RadioChannelIndex, rhs: RadioChannelIndex) -> Bool {
    if lhs.radioID.uuidString != rhs.radioID.uuidString {
      return lhs.radioID.uuidString < rhs.radioID.uuidString
    }
    return lhs.index < rhs.index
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
  enum Kind: String, Codable, Hashable {
    case publicChannel = "publicChannel"
    case hashtagChannel = "hashtagChannel"
    case privateChannel = "privateChannel"
    case directMessage = "directMessage"
    case room = "room"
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
    var updatedSelections: [Kind: Selection] = [:]
    for (kind, selection) in selections {
      switch selection {
      case .off, .all:
        updatedSelections[kind] = selection
      case let .fixed(keys):
        var rewrittenKeys = Set<LegacyTextRulesKey>()
        rewrittenKeys.reserveCapacity(keys.count)
        for key in keys {
          let resolvedRadioID = state.resolveRadioID(key.radioID)
          let resolvedConversationID = state.resolveTextRulesConversationID(
            originalRadioID: key.radioID,
            resolvedRadioID: resolvedRadioID,
            conversationID: key.conversationID
          )
          rewrittenKeys.insert(LegacyTextRulesKey(radioID: resolvedRadioID, conversationID: resolvedConversationID))
        }
        updatedSelections[kind] = .fixed(rewrittenKeys)
      }
    }
    return LegacyTextRulesPreference(rules: rules, selections: updatedSelections)
  }
}

// swiftlint:enable redundant_string_enum_value
// swiftformat:enable redundantRawValues

// MARK: - Rust Migration JSON Row Payloads

private struct BluetoothMethodPayload: Encodable, Equatable {
  let peripheralUUID: UUID
  let displayName: String?
}

private struct WifiMethodPayload: Encodable, Equatable {
  let host: String
  let port: UInt16
  let displayName: String?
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
  let maxContacts: UInt16
  let maxChannels: UInt8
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

  private enum CodingKeys: String, CodingKey {
    case id
    case radioID = "radio_id"
    case publicKey = "public_key"
    case nodeName = "node_name"
    case firmwareVersion = "firmware_version"
    case firmwareVersionString = "firmware_version_string"
    case manufacturerName = "manufacturer_name"
    case buildDate = "build_date"
    case maxContacts = "max_contacts"
    case maxChannels = "max_channels"
    case frequency
    case bandwidth
    case spreadingFactor = "spreading_factor"
    case codingRate = "coding_rate"
    case txPower = "tx_power"
    case maxTxPower = "max_tx_power"
    case latitude
    case longitude
    case blePin = "ble_pin"
    case clientRepeat = "client_repeat"
    case pathHashMode = "path_hash_mode"
    case defaultFloodScopeName = "default_flood_scope_name"
    case preRepeatFrequency = "pre_repeat_frequency"
    case preRepeatBandwidth = "pre_repeat_bandwidth"
    case preRepeatSpreadingFactor = "pre_repeat_spreading_factor"
    case preRepeatCodingRate = "pre_repeat_coding_rate"
    case manualAddContacts = "manual_add_contacts"
    case autoAddConfig = "auto_add_config"
    case autoAddMaxHops = "auto_add_max_hops"
    case multiAcks = "multi_acks"
    case telemetryModeBase = "telemetry_mode_base"
    case telemetryModeLoc = "telemetry_mode_loc"
    case telemetryModeEnv = "telemetry_mode_env"
    case advertLocationPolicy = "advert_location_policy"
    case lastConnected = "last_connected"
    case lastContactSync = "last_contact_sync"
    case isActive = "is_active"
    case ocvPreset = "ocv_preset"
    case appliedRadioPresetID = "applied_radio_preset_id"
    case customOCVArrayString = "custom_ocv_array_string"
    case connectionMethods = "connection_methods"
    case knownRegions = "known_regions"
  }

  mutating func mergeAuxiliary(from duplicate: DeviceRowPayload) {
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

  private enum CodingKeys: String, CodingKey {
    case publicKeyHex = "public_key_hex"
    case imageData = "image_data"
    case updatedAt = "updated_at"
  }
}

private struct ContactRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let textRulesOverride: String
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

  private enum CodingKeys: String, CodingKey {
    case id
    case radioID = "radio_id"
    case textRulesOverride = "text_rules_override"
    case publicKey = "public_key"
    case name
    case typeRawValue = "type_raw_value"
    case flags
    case outPathLength = "out_path_length"
    case outPath = "out_path"
    case lastAdvertTimestamp = "last_advert_timestamp"
    case latitude
    case longitude
    case lastModified = "last_modified"
    case lastHeardTimestamp = "last_heard_timestamp"
    case nickname
    case isBlocked = "is_blocked"
    case isMuted = "is_muted"
    case isFavorite = "is_favorite"
    case isPinned = "is_pinned"
    case lastMessageDate = "last_message_date"
    case unreadCount = "unread_count"
    case unreadMentionCount = "unread_mention_count"
    case ocvPreset = "ocv_preset"
    case customOCVArrayString = "custom_ocv_array_string"
    case isMyNode = "is_my_node"
    case myNodeFirmwareVersion = "my_node_firmware_version"
    case avatarImageData = "avatar_image_data"
  }
}

private struct ChannelRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let textRulesOverride: String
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

  private enum CodingKeys: String, CodingKey {
    case id
    case radioID = "radio_id"
    case textRulesOverride = "text_rules_override"
    case channelIndex = "channel_index"
    case name
    case secret
    case isEnabled = "is_enabled"
    case lastMessageDate = "last_message_date"
    case unreadCount = "unread_count"
    case unreadMentionCount = "unread_mention_count"
    case notificationLevel = "notification_level"
    case legacyIsMuted = "legacy_is_muted"
    case isPinned = "is_pinned"
    case regionScope = "region_scope"
    case floodScopeModeRawValue = "flood_scope_mode_raw_value"
  }
}

private struct MessageRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let contactID: UUID?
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

  private enum CodingKeys: String, CodingKey {
    case id
    case radioID = "radio_id"
    case contactID = "contact_id"
    case channelIndex = "channel_index"
    case text
    case timestamp
    case createdAt = "created_at"
    case sortDate = "sort_date"
    case directionRawValue = "direction_raw_value"
    case statusRawValue = "status_raw_value"
    case textTypeRawValue = "text_type_raw_value"
    case ackCode = "ack_code"
    case pathLength = "path_length"
    case snr
    case rssi
    case pathNodes = "path_nodes"
    case senderKeyPrefix = "sender_key_prefix"
    case senderNodeName = "sender_node_name"
    case isRead = "is_read"
    case replyToID = "reply_to_id"
    case roundTripTime = "round_trip_time"
    case heardRepeats = "heard_repeats"
    case sendCount = "send_count"
    case retryAttempt = "retry_attempt"
    case maxRetryAttempts = "max_retry_attempts"
    case deduplicationKey = "deduplication_key"
    case linkPreviewURL = "link_preview_url"
    case linkPreviewTitle = "link_preview_title"
    case linkPreviewImageData = "link_preview_image_data"
    case linkPreviewIconData = "link_preview_icon_data"
    case linkPreviewFetched = "link_preview_fetched"
    case containsSelfMention = "contains_self_mention"
    case mentionSeen = "mention_seen"
    case failureSeen = "failure_seen"
    case timestampCorrected = "timestamp_corrected"
    case senderTimestamp = "sender_timestamp"
    case reactionSummary = "reaction_summary"
    case reactionTargetMessageID = "reaction_target_message_id"
    case reactionSenderName = "reaction_sender_name"
    case routeTypeRawValue = "route_type_raw_value"
    case regionScope = "region_scope"
    case regionScopeMatches = "region_scope_matches"
  }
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

  private enum CodingKeys: String, CodingKey {
    case id
    case messageID = "message_id"
    case receivedAt = "received_at"
    case pathNodes = "path_nodes"
    case pathLength = "path_length"
    case snr
    case rssi
    case rxLogEntryID = "rx_log_entry_id"
  }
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
  let contactID: UUID?
  let radioID: UUID

  private enum CodingKeys: String, CodingKey {
    case id
    case messageID = "message_id"
    case emoji
    case senderName = "sender_name"
    case messageHash = "message_hash"
    case rawText = "raw_text"
    case receivedAt = "received_at"
    case channelIndex = "channel_index"
    case contactID = "contact_id"
    case radioID = "radio_id"
  }
}

private struct RemoteNodeSessionRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let textRulesOverride: String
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

  private enum CodingKeys: String, CodingKey {
    case id
    case radioID = "radio_id"
    case textRulesOverride = "text_rules_override"
    case publicKey = "public_key"
    case name
    case roleRawValue = "role_raw_value"
    case latitude
    case longitude
    case isConnected = "is_connected"
    case permissionLevelRawValue = "permission_level_raw_value"
    case lastConnectedDate = "last_connected_date"
    case lastBatteryMillivolts = "last_battery_millivolts"
    case lastUptimeSeconds = "last_uptime_seconds"
    case lastNoiseFloor = "last_noise_floor"
    case unreadCount = "unread_count"
    case notificationLevel = "notification_level"
    case legacyIsMuted = "legacy_is_muted"
    case isPinned = "is_pinned"
    case lastRxAirtimeSeconds = "last_rx_airtime_seconds"
    case neighborCount = "neighbor_count"
    case lastSyncTimestamp = "last_sync_timestamp"
    case lastMessageDate = "last_message_date"
  }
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

  private enum CodingKeys: String, CodingKey {
    case id
    case sessionID = "session_id"
    case authorKeyPrefix = "author_key_prefix"
    case authorName = "author_name"
    case text
    case timestamp
    case createdAt = "created_at"
    case isFromSelf = "is_from_self"
    case deduplicationKey = "deduplication_key"
    case statusRawValue = "status_raw_value"
    case ackCode = "ack_code"
    case roundTripTime = "round_trip_time"
    case retryAttempt = "retry_attempt"
    case maxRetryAttempts = "max_retry_attempts"
    case failureSeen = "failure_seen"
  }
}

private struct SavedTracePathRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let name: String
  let pathBytes: Data
  let hashSize: Int64
  let createdDate: Double

  private enum CodingKeys: String, CodingKey {
    case id
    case radioID = "radio_id"
    case name
    case pathBytes = "path_bytes"
    case hashSize = "hash_size"
    case createdDate = "created_date"
  }
}

private struct TracePathRunRowPayload: Encodable {
  let id: UUID
  let savedPathID: UUID?
  let date: Double
  let success: Bool
  let roundTripMs: Int64
  let hopsSNR: [Double]

  private enum CodingKeys: String, CodingKey {
    case id
    case savedPathID = "saved_path_id"
    case date
    case success
    case roundTripMs = "round_trip_ms"
    case hopsSNR = "hops_snr"
  }
}

private struct BlockedChannelSenderRowPayload: Encodable {
  let id: UUID
  let name: String
  let radioID: UUID
  let dateBlocked: Double

  private enum CodingKeys: String, CodingKey {
    case id
    case name
    case radioID = "radio_id"
    case dateBlocked = "date_blocked"
  }
}

private struct NeighborSnapshotEntryPayload: Encodable {
  let publicKeyPrefix: Data
  let secondsAgo: Int64
  let snr: Double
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

  private enum CodingKeys: String, CodingKey {
    case id
    case timestamp
    case nodePublicKey = "node_public_key"
    case selfRadioID = "self_radio_id"
    case batteryMillivolts = "battery_millivolts"
    case lastSNR = "last_snr"
    case lastRSSI = "last_rssi"
    case noiseFloor = "noise_floor"
    case uptimeSeconds = "uptime_seconds"
    case rxAirtimeSeconds = "rx_airtime_seconds"
    case packetsSent = "packets_sent"
    case packetsReceived = "packets_received"
    case receiveErrors = "receive_errors"
    case sentDirect = "sent_direct"
    case sentFlood = "sent_flood"
    case receivedDirect = "received_direct"
    case receivedFlood = "received_flood"
    case directDuplicates = "direct_duplicates"
    case floodDuplicates = "flood_duplicates"
    case postedCount = "posted_count"
    case postPushCount = "post_push_count"
    case neighborSnapshots = "neighbor_snapshots"
    case telemetryEntries = "telemetry_entries"
    case latitude
    case longitude
    case altitude
  }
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

  private enum CodingKeys: String, CodingKey {
    case id
    case radioID = "radio_id"
    case publicKey = "public_key"
    case name
    case typeRawValue = "type_raw_value"
    case lastHeard = "last_heard"
    case lastAdvertTimestamp = "last_advert_timestamp"
    case latitude
    case longitude
    case outPathLength = "out_path_length"
    case outPath = "out_path"
    case inboundHopCount = "inbound_hop_count"
    case inboundHopAdvertTimestamp = "inbound_hop_advert_timestamp"
  }
}

private struct RxLogEntryRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let receivedAt: Double
  let snr: Double?
  let rssi: Int64?
  let routeType: Int64
  let payloadType: Int64
  let payloadVersion: Int64
  let transportCode: Data?
  let pathLength: Int64
  let pathNodes: Data
  let packetPayload: Data
  let rawPayload: Data
  let packetHash: String
  let channelIndex: Int64?
  let channelName: String?
  let decryptStatus: Int64
  let fromContactName: String?
  let toContactName: String?
  let senderTimestamp: Int64?
  let regionScope: String?
  let regionScopeMatches: [String]
  let payloadTypeBits: Int64
  let decodedText: String?
  let datagramDataType: UInt16?
  let datagramData: Data?

  private enum CodingKeys: String, CodingKey {
    case id
    case radioID = "radio_id"
    case receivedAt = "received_at"
    case snr
    case rssi
    case routeType = "route_type"
    case payloadType = "payload_type"
    case payloadVersion = "payload_version"
    case transportCode = "transport_code"
    case pathLength = "path_length"
    case pathNodes = "path_nodes"
    case packetPayload = "packet_payload"
    case rawPayload = "raw_payload"
    case packetHash = "packet_hash"
    case channelIndex = "channel_index"
    case channelName = "channel_name"
    case decryptStatus = "decrypt_status"
    case fromContactName = "from_contact_name"
    case toContactName = "to_contact_name"
    case senderTimestamp = "sender_timestamp"
    case regionScope = "region_scope"
    case regionScopeMatches = "region_scope_matches"
    case payloadTypeBits = "payload_type_bits"
    case decodedText = "decoded_text"
    case datagramDataType = "datagram_data_type"
    case datagramData = "datagram_data"
  }
}

private struct DebugLogEntryRowPayload: Encodable {
  let id: UUID
  let timestamp: Double
  let level: Int64
  let subsystem: String
  let category: String
  let message: String
}

private struct LinkPreviewDataRowPayload: Encodable {
  let url: String
  let title: String?
  let imageData: Data?
  let iconData: Data?
  let imageWidth: Int64?
  let imageHeight: Int64?
  let fetchedAt: Double

  private enum CodingKeys: String, CodingKey {
    case url
    case title
    case imageData = "image_data"
    case iconData = "icon_data"
    case imageWidth = "image_width"
    case imageHeight = "image_height"
    case fetchedAt = "fetched_at"
  }
}

private struct PendingRadioEraseRowPayload: Encodable {
  let radioID: UUID
  let deviceID: UUID
  let pairingID: UUID
  let radioName: String
  let isFactoryReset: Bool?

  private enum CodingKeys: String, CodingKey {
    case radioID = "radio_id"
    case deviceID = "device_id"
    case pairingID = "pairing_id"
    case radioName = "radio_name"
    case isFactoryReset = "is_factory_reset"
  }
}

private struct PendingSendRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let messageID: UUID
  let kindRawValue: Int64
  let contactID: UUID?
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

  private enum CodingKeys: String, CodingKey {
    case id
    case radioID = "radio_id"
    case messageID = "message_id"
    case kindRawValue = "kind_raw_value"
    case contactID = "contact_id"
    case channelIndex = "channel_index"
    case isResend = "is_resend"
    case isSingleAttempt = "is_single_attempt"
    case messageText = "message_text"
    case messageTimestamp = "message_timestamp"
    case localNodeName = "local_node_name"
    case sequence
    case enqueuedAt = "enqueued_at"
    case attemptCount = "attempt_count"
    case nextWireAttempt = "next_wire_attempt"
    case ackCodes = "ack_codes"
    case ackSentAt = "ack_sent_at"
    case ackDeadline = "ack_deadline"
  }
}

private struct RecentlyBlockedMessageRowPayload: Encodable {
  let id: UUID
  let radioID: UUID
  let conversationID: UUID?
  let senderPrefix: Data?
  let senderTimestamp: UInt32
  let textTypeRawValue: UInt8?
  let wireText: Data
  let arrivedAt: Double
  let body: String
  let sender: String?
  let conversationName: String?
  let radioName: String?
  let matchData: Data
  let contactID: UUID?

  private enum CodingKeys: String, CodingKey {
    case id
    case radioID = "radio_id"
    case conversationID = "conversation_id"
    case senderPrefix = "sender_prefix"
    case senderTimestamp = "sender_timestamp"
    case textTypeRawValue = "text_type_raw_value"
    case wireText = "wire_text"
    case arrivedAt = "arrived_at"
    case body
    case sender
    case conversationName = "conversation_name"
    case radioName = "radio_name"
    case matchData = "match_data"
    case contactID = "contact_id"
  }
}
