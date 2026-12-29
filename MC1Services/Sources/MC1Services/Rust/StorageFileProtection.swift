import Foundation

enum StorageFileProtection {
  static let backgroundAccessibleProtection = FileProtectionType.completeUntilFirstUserAuthentication

  static func applyBackgroundAccessibleNoBackup(
    to url: URL,
    fileManager: FileManager = .default
  ) throws {
    try fileManager.setAttributes(
      [.protectionKey: backgroundAccessibleProtection],
      ofItemAtPath: url.path
    )
    var resourceValues = URLResourceValues()
    resourceValues.isExcludedFromBackup = true
    var mutableURL = url
    try mutableURL.setResourceValues(resourceValues)
  }
}
