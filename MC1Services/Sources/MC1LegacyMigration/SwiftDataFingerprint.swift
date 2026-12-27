import Darwin
import Foundation
internal import MC1FFIBindings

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
  public static let sqliteFileName = "mc1.sqlite"
  static let oneWayMigrationMarker = "one-way-v1"

  public static func probeBootstrap(
    legacyStoreURL: URL,
    dbDirectory: URL,
    isProtectedDataAvailable: Bool
  ) -> SwiftDataBootstrapProbe {
    let sqlitePath = dbDirectory.appendingPathComponent(sqliteFileName, isDirectory: false).path
    var sqliteStat = stat()
    if stat(sqlitePath, &sqliteStat) == 0 {
      if sqliteStat.st_size > 0 {
        if !isProtectedDataAvailable, isPathInaccessibleForRead(sqlitePath) {
          return .protectedDataInaccessible
        }
        return .upToDateFastPath(fingerprint: oneWayMigrationMarker)
      }
    } else {
      let err = errno
      if err == EPERM || err == EACCES {
        return .protectedDataInaccessible
      }
    }

    let storePath = legacyStoreURL.path
    var storeStat = stat()
    if stat(storePath, &storeStat) == 0 {
      if !isProtectedDataAvailable, isPathInaccessibleForRead(storePath) {
        return .protectedDataInaccessible
      }
      return .needsMigrationNoRustStore
    }
    let err = errno
    if err == EPERM || err == EACCES {
      return .protectedDataInaccessible
    }
    return isProtectedDataAvailable ? .noLegacyStore : .protectedDataInaccessible
  }

  public static func check(
    legacyStoreURL: URL,
    dbDirectory: URL,
    stagingDirectory _: URL
  ) throws -> SwiftDataFingerprintStatus {
    let sqlitePath = dbDirectory.appendingPathComponent(sqliteFileName, isDirectory: false).path
    var sqliteStat = stat()
    if stat(sqlitePath, &sqliteStat) == 0, sqliteStat.st_size > 0 {
      return .upToDate(fingerprint: oneWayMigrationMarker, usedFastPath: true)
    }
    var storeStat = stat()
    guard stat(legacyStoreURL.path, &storeStat) == 0 else {
      return .noLegacyStore
    }
    return .needsMigration(fingerprint: oneWayMigrationMarker, priorFingerprint: nil)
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

  private static func isPathInaccessibleForRead(_ path: String) -> Bool {
    let fd = open(path, O_RDONLY)
    if fd >= 0 {
      close(fd)
      return false
    }
    let err = errno
    return err == EPERM || err == EACCES
  }
}
