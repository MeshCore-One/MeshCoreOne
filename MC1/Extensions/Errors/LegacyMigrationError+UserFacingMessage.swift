import Foundation
import MC1LegacyMigration

extension LegacyMigrationError {
  var userFacingMessage: String {
    switch self {
    case .insufficientDiskSpace:
      L10n.Settings.Settings.Backup.Migration.Error.insufficientStorage
    case .cancelled:
      L10n.Settings.Settings.Backup.Migration.Error.cancelled
    case let .legacyStoreNotFound(url):
      L10n.Settings.Settings.Backup.Migration.Error.failed(url.lastPathComponent)
    case let .cloneFailed(detail),
         let .fingerprintFailed(detail),
         let .writerFailed(detail),
         let .textRulesMigrationFailed(detail):
      L10n.Settings.Settings.Backup.Migration.Error.failed(detail)
    }
  }
}

extension SwiftDataFingerprintError {
  var userFacingMessage: String {
    switch self {
    case let .storeNotFound(url):
      L10n.Settings.Settings.Backup.Migration.Error.failed(url.lastPathComponent)
    case let .sqliteOpenFailed(_, message),
         let .sqliteQueryFailed(_, message),
         let .rustFingerprintReadFailed(message):
      L10n.Settings.Settings.Backup.Migration.Error.failed(message)
    }
  }
}
