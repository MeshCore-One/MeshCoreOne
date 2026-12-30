import Darwin
import Foundation
internal import MC1FFIBindings

public enum SwiftDataBootstrapProbe: Sendable, Equatable {
  case noLegacyStore
  case upToDateFastPath(fingerprint: String)
  case needsMigrationNoRustStore
  case protectedDataInaccessible
}

public enum SwiftDataFingerprintStatus: Sendable, Equatable {
  case noLegacyStore
  case upToDate(fingerprint: String)
  case needsMigration(fingerprint: String)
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
      if !isProtectedDataAvailable, isPathInaccessibleForRead(sqlitePath) {
        return .protectedDataInaccessible
      }
      if sqliteStat.st_size > 0 {
        switch probeMigrationStoreState(dbDir: dbDirectory.path) {
        case let .committed(fingerprint, pendingUserDefaultsRemapJson):
          if pendingUserDefaultsRemapJson != nil {
            return isProtectedDataAvailable ? .needsMigrationNoRustStore : .protectedDataInaccessible
          }
          return .upToDateFastPath(fingerprint: fingerprint)
        case .freshRuntimeStore:
          var legacyStat = stat()
          if stat(legacyStoreURL.path, &legacyStat) != 0 {
            let legacyErr = errno
            if legacyErr == ENOENT {
              return .upToDateFastPath(fingerprint: oneWayMigrationMarker)
            }
            if legacyErr == EPERM || legacyErr == EACCES {
              return .protectedDataInaccessible
            }
          }
        case .missingOrEmpty, .uncommittedOrInvalid:
          if !isProtectedDataAvailable {
            let walPath = sqlitePath + "-wal"
            var walStat = stat()
            if stat(walPath, &walStat) == 0, isPathInaccessibleForRead(walPath) {
              return .protectedDataInaccessible
            }
          }
        }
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
    dbDirectory: URL
  ) throws -> SwiftDataFingerprintStatus {
    let sqlitePath = dbDirectory.appendingPathComponent(sqliteFileName, isDirectory: false).path
    var sqliteStat = stat()
    if stat(sqlitePath, &sqliteStat) == 0, sqliteStat.st_size > 0 {
      switch probeMigrationStoreState(dbDir: dbDirectory.path) {
      case let .committed(fingerprint, pendingUserDefaultsRemapJson):
        if pendingUserDefaultsRemapJson != nil {
          return .needsMigration(fingerprint: fingerprint)
        }
        return .upToDate(fingerprint: fingerprint)
      case .freshRuntimeStore:
        var storeStat = stat()
        if stat(legacyStoreURL.path, &storeStat) != 0, errno == ENOENT {
          return .noLegacyStore
        }
      case .missingOrEmpty, .uncommittedOrInvalid:
        break
      }
    }
    var storeStat = stat()
    guard stat(legacyStoreURL.path, &storeStat) == 0 else {
      return .noLegacyStore
    }
    return .needsMigration(fingerprint: oneWayMigrationMarker)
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
