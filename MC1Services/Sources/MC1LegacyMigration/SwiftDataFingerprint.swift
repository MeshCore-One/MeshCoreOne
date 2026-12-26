import CryptoKit
import Darwin
import Foundation
internal import MC1FFIBindings
import SQLite3

public enum SwiftDataBootstrapProbe: Sendable, Equatable {
  case noLegacyStore
  case upToDateFastPath(fingerprint: String)
  case needsMigrationNoRustStore
  case protectedDataInaccessible
  case requiresSlowVerification
}

public enum SwiftDataFingerprintStatus: Sendable, Equatable {
  case noLegacyStore
  case upToDate(fingerprint: String, usedFastPath: Bool)
  case needsMigration(fingerprint: String, priorFingerprint: String?)
}

public enum SwiftDataFingerprintError: Error, Sendable, Equatable, LocalizedError {
  case storeNotFound(URL)
  case sqliteOpenFailed(code: Int32, message: String)
  case sqliteQueryFailed(code: Int32, message: String)
  case rustFingerprintReadFailed(String)

  public var errorDescription: String? {
    switch self {
    case let .storeNotFound(url):
      "Legacy store not found at \(url.path)."
    case let .sqliteOpenFailed(code, message):
      "Failed to open legacy SQLite store (code \(code)): \(message)"
    case let .sqliteQueryFailed(code, message):
      "Failed to query legacy SQLite store (code \(code)): \(message)"
    case let .rustFingerprintReadFailed(message):
      "Failed to read Rust migration fingerprint: \(message)"
    }
  }
}

struct StoreStatSnapshot: Sendable, Equatable {
  let storeSize: Int64
  let storeMtimeSec: Int64
  let storeMtimeNsec: Int64
  let walPresent: UInt8
  let walSize: Int64
  let walMtimeSec: Int64
  let walMtimeNsec: Int64

  init(storeStat: stat, walStat: stat?) {
    storeSize = Int64(storeStat.st_size)
    storeMtimeSec = Int64(storeStat.st_mtimespec.tv_sec)
    storeMtimeNsec = Int64(storeStat.st_mtimespec.tv_nsec)
    if let walStat {
      walPresent = 1
      walSize = Int64(walStat.st_size)
      walMtimeSec = Int64(walStat.st_mtimespec.tv_sec)
      walMtimeNsec = Int64(walStat.st_mtimespec.tv_nsec)
    } else {
      walPresent = 0
      walSize = 0
      walMtimeSec = 0
      walMtimeNsec = 0
    }
  }
}

func describeFfiError(_ error: FfiError) -> String {
  switch error {
  case let .InvalidArgument(detail),
       let .InvalidState(detail),
       let .NotFound(detail),
       let .Storage(detail),
       let .Crypto(detail),
       let .BackupInvalidFile(detail),
       let .Backup(detail),
       let .Session(detail),
       let .Keygen(detail),
       let .Io(detail):
    detail
  case let .MessageTooLong(max, actual):
    "Message is too long (\(actual) bytes, max \(max))."
  case .ChannelDataUnsupported:
    "Channel data is not supported."
  case .NotConnected:
    "Device is not connected."
  case .RadioConnected:
    "Disconnect the radio before continuing."
  case .DeviceLocked:
    "Device storage is locked."
  case .Closed:
    "Storage runtime is closed."
  case .Cancelled:
    "Operation was cancelled."
  case .DiskFull:
    "Not enough storage space available."
  case let .BackgroundDrainTimeout(activeReaders):
    "Background work timed out with \(activeReaders) active readers."
  case let .UnsupportedSchemaVersion(found, maxSupported):
    "Unsupported database schema version \(found) (max supported \(maxSupported))."
  case .RadioErasePending:
    "A radio erase operation is pending."
  case let .BackupFileTooLarge(actualBytes, maxBytes):
    "Backup file is too large (\(actualBytes) bytes, max \(maxBytes))."
  case let .BackupDecompressedTooLarge(maxBytes):
    "Backup exceeds maximum decompressed size (\(maxBytes) bytes)."
  case let .BackupUnsupportedVersion(found, maxSupported):
    "Unsupported backup version \(found) (max supported \(maxSupported))."
  case .BackupCorruptedManifest:
    "Backup manifest is corrupted."
  case .Op(error: .cancelled):
    "Operation was cancelled."
  case .Op(error: .deviceLocked):
    "Device storage is locked."
  case let .Op(error: .storageError(detail)):
    detail
  case .Op:
    "Storage operation failed."
  }
}

public enum SwiftDataFingerprint {
  public static let statCacheFileName = ".swiftdata-migration-stat-v1"
  public static let postFinalizePendingFileName = ".swiftdata-post-finalize-pending-v1"
  public static let sqliteFileName = "mc1.sqlite"

  private static let busyTimeoutMs: Int32 = 5000
  private static let digestVersionHeader = "mc1-swiftdata-fp-v1\n"
  private static let cacheMagic: [UInt8] = Array("MC1FP001".utf8)
  private static let expectedHexLength = 64
  private static let cachePayloadLength = 8 + 8 + 8 + 8 + 1 + 8 + 8 + 8 + 1 + 64

  private enum StatCacheReadResult {
    case match(String)
    case miss
    case inaccessible
  }

  public static func probeBootstrap(
    legacyStoreURL: URL,
    dbDirectory: URL,
    isProtectedDataAvailable: Bool
  ) -> SwiftDataBootstrapProbe {
    let storePath = legacyStoreURL.path
    let sqlitePath = dbDirectory.appendingPathComponent(sqliteFileName, isDirectory: false).path

    var storeStat = stat()
    if stat(storePath, &storeStat) != 0 {
      let err = errno
      if err == EPERM || err == EACCES {
        return .protectedDataInaccessible
      }
      if err == ENOENT || err == ENOTDIR {
        guard !isProtectedDataAvailable else {
          return .noLegacyStore
        }
        let fd = open(sqlitePath, O_RDONLY)
        if fd >= 0 {
          close(fd)
          return .noLegacyStore
        }
        return .protectedDataInaccessible
      }
      return isProtectedDataAvailable ? .requiresSlowVerification : .protectedDataInaccessible
    }

    var sqliteStat = stat()
    if stat(sqlitePath, &sqliteStat) != 0 {
      let err = errno
      if err == EPERM || err == EACCES {
        return .protectedDataInaccessible
      }
      if err == ENOENT || err == ENOTDIR {
        if !isProtectedDataAvailable, isPathInaccessibleForRead(storePath) {
          return .protectedDataInaccessible
        }
        return .needsMigrationNoRustStore
      }
      return isProtectedDataAvailable ? .requiresSlowVerification : .protectedDataInaccessible
    }
    if sqliteStat.st_size == 0 {
      if !isProtectedDataAvailable, isPathInaccessibleForRead(storePath) {
        return .protectedDataInaccessible
      }
      return .needsMigrationNoRustStore
    }

    let walPath = storePath + "-wal"
    var walStat = stat()
    let snapshot: StoreStatSnapshot
    if stat(walPath, &walStat) == 0 {
      snapshot = StoreStatSnapshot(storeStat: storeStat, walStat: walStat)
    } else {
      let walErr = errno
      if walErr == EPERM || walErr == EACCES {
        return .protectedDataInaccessible
      }
      snapshot = StoreStatSnapshot(storeStat: storeStat, walStat: nil)
    }

    let pendingMarkerPath = dbDirectory.appendingPathComponent(postFinalizePendingFileName, isDirectory: false).path
    var pendingMarkerStat = stat()
    let hasPendingPostFinalize: Bool
    if stat(pendingMarkerPath, &pendingMarkerStat) == 0 {
      hasPendingPostFinalize = true
    } else {
      let markerErr = errno
      if markerErr == EPERM || markerErr == EACCES {
        return .protectedDataInaccessible
      }
      hasPendingPostFinalize = !(markerErr == ENOENT || markerErr == ENOTDIR)
    }

    if !hasPendingPostFinalize {
      let cachePath = dbDirectory.appendingPathComponent(statCacheFileName, isDirectory: false).path
      switch readStatCache(atPath: cachePath, expected: snapshot) {
      case let .match(fingerprint):
        return .upToDateFastPath(fingerprint: fingerprint)
      case .inaccessible:
        return .protectedDataInaccessible
      case .miss:
        break
      }
    }

    if !isProtectedDataAvailable {
      if isPathInaccessibleForRead(storePath) || isPathInaccessibleForRead(sqlitePath) {
        return .protectedDataInaccessible
      }
    }

    return .requiresSlowVerification
  }

  public static func check(
    legacyStoreURL: URL,
    dbDirectory: URL,
    stagingDirectory: URL
  ) throws -> SwiftDataFingerprintStatus {
    let storePath = legacyStoreURL.path
    guard let snapshot = captureStatSnapshot(storePath: storePath) else {
      return .noLegacyStore
    }

    let pendingMarkerPath = dbDirectory.appendingPathComponent(postFinalizePendingFileName, isDirectory: false).path
    var pendingMarkerStat = stat()
    let hasPendingPostFinalize: Bool
    if stat(pendingMarkerPath, &pendingMarkerStat) == 0 {
      hasPendingPostFinalize = true
    } else {
      let markerErr = errno
      if markerErr == EPERM || markerErr == EACCES {
        throw SwiftDataFingerprintError.rustFingerprintReadFailed(
          "Post-finalize marker is inaccessible (errno \(markerErr))."
        )
      }
      hasPendingPostFinalize = !(markerErr == ENOENT || markerErr == ENOTDIR)
    }

    let sqlitePath = dbDirectory.appendingPathComponent(sqliteFileName, isDirectory: false).path
    var sqliteStat = stat()
    if !hasPendingPostFinalize, stat(sqlitePath, &sqliteStat) == 0, sqliteStat.st_size > 0 {
      let cachePath = dbDirectory.appendingPathComponent(statCacheFileName, isDirectory: false).path
      if case let .match(cachedFingerprint) = readStatCache(atPath: cachePath, expected: snapshot) {
        return .upToDate(fingerprint: cachedFingerprint, usedFastPath: true)
      }
    }

    let digest = try computeDigest(at: legacyStoreURL)
    let storedFingerprint: String?
    do {
      storedFingerprint = try readMigrationFingerprintAtPath(
        dbDir: dbDirectory.path,
        stagingDir: stagingDirectory.path
      )
    } catch let ffiError as FfiError {
      throw SwiftDataFingerprintError.rustFingerprintReadFailed(describeFfiError(ffiError))
    } catch {
      throw SwiftDataFingerprintError.rustFingerprintReadFailed(error.localizedDescription)
    }

    if !hasPendingPostFinalize, storedFingerprint == digest {
      if let postSnapshot = captureStatSnapshot(storePath: storePath) {
        try? writeStatCache(postSnapshot, fingerprint: digest, in: dbDirectory)
      }
      return .upToDate(fingerprint: digest, usedFastPath: false)
    }

    return .needsMigration(fingerprint: digest, priorFingerprint: storedFingerprint)
  }

  public static func computeDigest(at legacyStoreURL: URL) throws -> String {
    let storePath = legacyStoreURL.path
    var st = stat()
    guard stat(storePath, &st) == 0 else {
      throw SwiftDataFingerprintError.storeNotFound(legacyStoreURL)
    }

    let (db, openedReadWrite) = try openReadOnlyConnection(atPath: storePath)
    defer { closeWithoutCheckpointing(db, atPath: storePath, openedReadWrite: openedReadWrite) }

    sqlite3_busy_timeout(db, busyTimeoutMs)
    try execPragmaQueryOnly(on: db)

    let existingTables = try fetchTableNames(on: db)
    var hasher = SHA256()
    hasher.update(data: Data(digestVersionHeader.utf8))

    if existingTables.contains("Z_PRIMARYKEY") {
      try hashPrimaryKeyTable(on: db, into: &hasher)
    }

    for tableName in LegacySchema.coreDataTableNames {
      if existingTables.contains(tableName) {
        try hashEntityTable(named: tableName, on: db, into: &hasher)
      } else {
        hasher.update(data: Data("T:\(tableName):ABSENT\n".utf8))
      }
    }

    let digest = hasher.finalize()
    return digest.map { String(format: "%02x", $0) }.joined()
  }

  static func captureStatSnapshot(legacyStoreURL: URL) -> StoreStatSnapshot? {
    captureStatSnapshot(storePath: legacyStoreURL.path)
  }

  static func captureStatSnapshot(storePath: String) -> StoreStatSnapshot? {
    var storeStat = stat()
    guard stat(storePath, &storeStat) == 0 else {
      return nil
    }

    let walPath = storePath + "-wal"
    var walStat = stat()
    return StoreStatSnapshot(
      storeStat: storeStat,
      walStat: stat(walPath, &walStat) == 0 ? walStat : nil
    )
  }

  static func writeStatCache(
    _ snapshot: StoreStatSnapshot,
    fingerprint: String,
    in dbDirectory: URL
  ) throws {
    let fpBytes = Array(fingerprint.utf8)
    guard fpBytes.count == expectedHexLength else { return }

    try FileManager.default.createDirectory(
      at: dbDirectory,
      withIntermediateDirectories: true,
      attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication]
    )
    try applyStorageProtection(to: dbDirectory)

    var payload = Data()
    payload.reserveCapacity(cachePayloadLength)
    payload.append(contentsOf: cacheMagic)
    appendLittleEndian(snapshot.storeSize, to: &payload)
    appendLittleEndian(snapshot.storeMtimeSec, to: &payload)
    appendLittleEndian(snapshot.storeMtimeNsec, to: &payload)
    payload.append(snapshot.walPresent)
    appendLittleEndian(snapshot.walSize, to: &payload)
    appendLittleEndian(snapshot.walMtimeSec, to: &payload)
    appendLittleEndian(snapshot.walMtimeNsec, to: &payload)
    payload.append(UInt8(fpBytes.count))
    payload.append(contentsOf: fpBytes)

    let tempURL = dbDirectory.appendingPathComponent(
      "\(statCacheFileName).tmp-\(UUID().uuidString)",
      isDirectory: false
    )
    let targetURL = dbDirectory.appendingPathComponent(statCacheFileName, isDirectory: false)
    defer { try? FileManager.default.removeItem(at: tempURL) }

    try payload.write(to: tempURL, options: .completeFileProtectionUntilFirstUserAuthentication)
    try applyStorageProtection(to: tempURL)

    let fd = open(tempURL.path, O_RDONLY)
    if fd >= 0 {
      _ = fsync(fd)
      close(fd)
    }

    if rename(tempURL.path, targetURL.path) != 0 {
      throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
    }
    try applyStorageProtection(to: targetURL)
  }

  static func writePostFinalizePendingMarker(in dbDirectory: URL) throws {
    try FileManager.default.createDirectory(
      at: dbDirectory,
      withIntermediateDirectories: true,
      attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication]
    )
    try applyStorageProtection(to: dbDirectory)

    let tempURL = dbDirectory.appendingPathComponent(
      "\(postFinalizePendingFileName).tmp-\(UUID().uuidString)",
      isDirectory: false
    )
    let targetURL = dbDirectory.appendingPathComponent(postFinalizePendingFileName, isDirectory: false)
    defer { try? FileManager.default.removeItem(at: tempURL) }

    try Data("pending\n".utf8).write(to: tempURL, options: .completeFileProtectionUntilFirstUserAuthentication)
    try applyStorageProtection(to: tempURL)

    let fd = open(tempURL.path, O_RDONLY)
    if fd >= 0 {
      _ = fsync(fd)
      close(fd)
    }

    if rename(tempURL.path, targetURL.path) != 0 {
      throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
    }
    try applyStorageProtection(to: targetURL)
    fsyncDirectory(at: dbDirectory)
  }

  static func removePostFinalizePendingMarker(in dbDirectory: URL) {
    let markerPath = dbDirectory.appendingPathComponent(postFinalizePendingFileName, isDirectory: false).path
    let result = unlink(markerPath)
    if result == 0 || errno == ENOENT {
      fsyncDirectory(at: dbDirectory)
    }
  }

  static func applyStorageProtection(to url: URL) throws {
    try FileManager.default.setAttributes(
      [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
      ofItemAtPath: url.path
    )
    var mutableURL = url
    var values = URLResourceValues()
    values.isExcludedFromBackup = true
    try mutableURL.setResourceValues(values)
  }

  private static func fsyncDirectory(at directoryURL: URL) {
    let dirFd = open(directoryURL.path, O_RDONLY)
    guard dirFd >= 0 else { return }
    _ = fsync(dirFd)
    close(dirFd)
  }

  private static func isPathInaccessibleForRead(_ path: String) -> Bool {
    let fd = open(path, O_RDONLY)
    if fd >= 0 {
      close(fd)
      return false
    }
    let err = errno
    return err == EPERM || err == EACCES
  }

  private static func readStatCache(
    atPath cachePath: String,
    expected: StoreStatSnapshot
  ) -> StatCacheReadResult {
    let fd = open(cachePath, O_RDONLY)
    guard fd >= 0 else {
      let err = errno
      return (err == EPERM || err == EACCES) ? .inaccessible : .miss
    }
    defer { close(fd) }

    var buffer = [UInt8](repeating: 0, count: cachePayloadLength + 1)
    let bytesRead = read(fd, &buffer, buffer.count)
    if bytesRead < 0 {
      let err = errno
      return (err == EPERM || err == EACCES) ? .inaccessible : .miss
    }
    guard bytesRead == cachePayloadLength else { return .miss }

    for index in 0..<cacheMagic.count where buffer[index] != cacheMagic[index] {
      return .miss
    }

    let storeSize = readLittleEndianInt64(buffer, offset: 8)
    let storeMtimeSec = readLittleEndianInt64(buffer, offset: 16)
    let storeMtimeNsec = readLittleEndianInt64(buffer, offset: 24)
    let walPresent = buffer[32]
    let walSize = readLittleEndianInt64(buffer, offset: 33)
    let walMtimeSec = readLittleEndianInt64(buffer, offset: 41)
    let walMtimeNsec = readLittleEndianInt64(buffer, offset: 49)

    guard storeSize == expected.storeSize,
          storeMtimeSec == expected.storeMtimeSec,
          storeMtimeNsec == expected.storeMtimeNsec,
          walPresent == expected.walPresent,
          walSize == expected.walSize,
          walMtimeSec == expected.walMtimeSec,
          walMtimeNsec == expected.walMtimeNsec else {
      return .miss
    }

    let fpLength = Int(buffer[57])
    guard fpLength == expectedHexLength else { return .miss }
    let fpSlice = buffer[58..<(58 + fpLength)]
    guard fpSlice.allSatisfy(isLowercaseHexByte) else { return .miss }
    return .match(String(decoding: fpSlice, as: UTF8.self))
  }

  private static func openReadOnlyConnection(atPath path: String) throws -> (OpaquePointer, Bool) {
    var db: OpaquePointer?
    // Open read-write first so SQLite recovers an uncheckpointed -wal without -shm, then lock writes via query_only.
    let rwFlags = SQLITE_OPEN_READWRITE | SQLITE_OPEN_NOMUTEX
    let rwCode = sqlite3_open_v2(path, &db, rwFlags, nil)
    if rwCode == SQLITE_OK, let handle = db {
      return (handle, true)
    }
    let rwErr = db.flatMap { sqlite3_errmsg($0) }.map { String(cString: $0) } ?? "unknown error"
    let rwErrno = errno
    if let handle = db {
      sqlite3_close_v2(handle)
      db = nil
    }

    let canFallbackToReadOnly = rwCode == SQLITE_READONLY
      || rwCode == SQLITE_PERM
      || rwCode == SQLITE_CANTOPEN
      || rwErrno == EACCES
      || rwErrno == EROFS
    guard canFallbackToReadOnly else {
      throw SwiftDataFingerprintError.sqliteOpenFailed(code: rwCode, message: rwErr)
    }

    let roFlags = SQLITE_OPEN_READONLY | SQLITE_OPEN_NOMUTEX
    let roCode = sqlite3_open_v2(path, &db, roFlags, nil)
    if roCode == SQLITE_OK, let handle = db {
      return (handle, false)
    }
    let roErr = db.flatMap { sqlite3_errmsg($0) }.map { String(cString: $0) } ?? rwErr
    if let handle = db {
      sqlite3_close_v2(handle)
    }
    throw SwiftDataFingerprintError.sqliteOpenFailed(code: roCode, message: roErr)
  }

  private static func closeWithoutCheckpointing(
    _ db: OpaquePointer,
    atPath path: String,
    openedReadWrite: Bool
  ) {
    guard openedReadWrite else {
      sqlite3_close_v2(db)
      return
    }
    var walStat = stat()
    guard stat(path + "-wal", &walStat) == 0 else {
      sqlite3_close_v2(db)
      return
    }
    // Hold a shared WAL read lock on a read-only handle while closing the read-write handle
    // so SQLite skips its close-time checkpoint and leaves default.store and -wal untouched.
    var roGuard: OpaquePointer?
    let roFlags = SQLITE_OPEN_READONLY | SQLITE_OPEN_NOMUTEX
    if sqlite3_open_v2(path, &roGuard, roFlags, nil) == SQLITE_OK, let guardHandle = roGuard {
      _ = sqlite3_exec(guardHandle, "BEGIN DEFERRED; SELECT 1 FROM sqlite_master LIMIT 1;", nil, nil, nil)
      sqlite3_close_v2(db)
      sqlite3_close_v2(guardHandle)
    } else {
      if let guardHandle = roGuard {
        sqlite3_close_v2(guardHandle)
      }
      sqlite3_close_v2(db)
    }
  }

  private static func execPragmaQueryOnly(on db: OpaquePointer) throws {
    let rc = sqlite3_exec(db, "PRAGMA query_only = ON;", nil, nil, nil)
    guard rc == SQLITE_OK else {
      let msg = sqlite3_errmsg(db).map { String(cString: $0) } ?? "PRAGMA query_only failed"
      throw SwiftDataFingerprintError.sqliteQueryFailed(code: rc, message: msg)
    }
  }

  private static func fetchTableNames(on db: OpaquePointer) throws -> Set<String> {
    let sql = "SELECT name FROM sqlite_master WHERE type = 'table';"
    var stmt: OpaquePointer?
    let prepCode = sqlite3_prepare_v2(db, sql, -1, &stmt, nil)
    guard prepCode == SQLITE_OK, let statement = stmt else {
      let msg = sqlite3_errmsg(db).map { String(cString: $0) } ?? "prepare failed"
      throw SwiftDataFingerprintError.sqliteQueryFailed(code: prepCode, message: msg)
    }
    defer { sqlite3_finalize(statement) }

    var tables = Set<String>()
    while true {
      let stepCode = sqlite3_step(statement)
      if stepCode == SQLITE_ROW {
        if let text = sqlite3_column_text(statement, 0) {
          tables.insert(String(cString: text))
        }
      } else if stepCode == SQLITE_DONE {
        break
      } else {
        let msg = sqlite3_errmsg(db).map { String(cString: $0) } ?? "step failed"
        throw SwiftDataFingerprintError.sqliteQueryFailed(code: stepCode, message: msg)
      }
    }
    return tables
  }

  private static func hashPrimaryKeyTable(on db: OpaquePointer, into hasher: inout SHA256) throws {
    let sql = "SELECT COALESCE(Z_ENT, 0), COALESCE(Z_NAME, ''), COALESCE(Z_MAX, 0) FROM Z_PRIMARYKEY ORDER BY Z_ENT ASC;"
    var stmt: OpaquePointer?
    let prepCode = sqlite3_prepare_v2(db, sql, -1, &stmt, nil)
    guard prepCode == SQLITE_OK, let statement = stmt else {
      let msg = sqlite3_errmsg(db).map { String(cString: $0) } ?? "prepare failed"
      throw SwiftDataFingerprintError.sqliteQueryFailed(code: prepCode, message: msg)
    }
    defer { sqlite3_finalize(statement) }

    while true {
      let stepCode = sqlite3_step(statement)
      if stepCode == SQLITE_ROW {
        let ent = sqlite3_column_int64(statement, 0)
        let name = sqlite3_column_text(statement, 1).map { String(cString: $0) } ?? ""
        let maxVal = sqlite3_column_int64(statement, 2)
        hasher.update(data: Data("PK:\(ent):\(name):\(maxVal)\n".utf8))
      } else if stepCode == SQLITE_DONE {
        break
      } else {
        let msg = sqlite3_errmsg(db).map { String(cString: $0) } ?? "step failed"
        throw SwiftDataFingerprintError.sqliteQueryFailed(code: stepCode, message: msg)
      }
    }
  }

  private static func hashEntityTable(
    named tableName: String,
    on db: OpaquePointer,
    into hasher: inout SHA256
  ) throws {
    let sql = "SELECT COUNT(*), COALESCE(SUM(Z_OPT), 0), COALESCE(MAX(Z_PK), 0) FROM \"\(tableName)\";"
    var stmt: OpaquePointer?
    let prepCode = sqlite3_prepare_v2(db, sql, -1, &stmt, nil)
    guard prepCode == SQLITE_OK, let statement = stmt else {
      let msg = sqlite3_errmsg(db).map { String(cString: $0) } ?? "prepare failed"
      throw SwiftDataFingerprintError.sqliteQueryFailed(code: prepCode, message: msg)
    }
    defer { sqlite3_finalize(statement) }

    let stepCode = sqlite3_step(statement)
    guard stepCode == SQLITE_ROW else {
      let msg = sqlite3_errmsg(db).map { String(cString: $0) } ?? "step failed"
      throw SwiftDataFingerprintError.sqliteQueryFailed(code: stepCode, message: msg)
    }
    let count = sqlite3_column_int64(statement, 0)
    let sumOpt = sqlite3_column_int64(statement, 1)
    let maxPk = sqlite3_column_int64(statement, 2)
    hasher.update(data: Data("T:\(tableName):\(count):\(sumOpt):\(maxPk)\n".utf8))
  }

  private static func appendLittleEndian(_ value: Int64, to data: inout Data) {
    var le = value.littleEndian
    withUnsafeBytes(of: &le) { data.append(contentsOf: $0) }
  }

  private static func readLittleEndianInt64(_ buffer: [UInt8], offset: Int) -> Int64 {
    var value: UInt64 = 0
    for byteIndex in 0..<8 {
      value |= UInt64(buffer[offset + byteIndex]) << (byteIndex * 8)
    }
    return Int64(bitPattern: value)
  }

  private static func isLowercaseHexByte(_ byte: UInt8) -> Bool {
    (byte >= 0x30 && byte <= 0x39) || (byte >= 0x61 && byte <= 0x66)
  }
}
