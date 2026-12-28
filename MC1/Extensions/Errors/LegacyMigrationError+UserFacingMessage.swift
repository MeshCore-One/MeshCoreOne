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
         let .writerFailed(detail),
         let .textRulesMigrationFailed(detail):
      L10n.Settings.Settings.Backup.Migration.Error.failed(detail)
    }
  }
}
