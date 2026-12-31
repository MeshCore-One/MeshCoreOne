import Foundation
import Security

enum KeychainService {
  static var backgroundAccessiblePolicy: String {
    kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String
  }

  private static func replaceItemWithBackgroundPolicy(
    service: String,
    account: String,
    data: Data
  ) -> OSStatus {
    let deleteQuery: [String: Any] = [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: service,
      kSecAttrAccount as String: account
    ]
    let deleteStatus = SecItemDelete(deleteQuery as CFDictionary)
    if deleteStatus != errSecSuccess, deleteStatus != errSecItemNotFound {
      return deleteStatus
    }
    let addQuery: [String: Any] = [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: service,
      kSecAttrAccount as String: account,
      kSecValueData as String: data,
      kSecAttrAccessible as String: backgroundAccessiblePolicy
    ]
    return SecItemAdd(addQuery as CFDictionary, nil)
  }

  private static func migrateAccessibilityIfNeeded(
    service: String,
    account: String,
    data: Data,
    currentAccessible: String?
  ) {
    guard currentAccessible != backgroundAccessiblePolicy else { return }
    let query: [String: Any] = [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: service,
      kSecAttrAccount as String: account
    ]
    let attributes: [String: Any] = [
      kSecAttrAccessible as String: backgroundAccessiblePolicy
    ]
    let status = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
    if status == errSecSuccess
      || status == errSecInteractionNotAllowed
      || status == errSecNotAvailable
      || status == errSecAuthFailed {
      return
    }
    _ = replaceItemWithBackgroundPolicy(service: service, account: account, data: data)
  }

  struct Client: Sendable {
    var copyMatching: @Sendable (_ service: String, _ account: String, _ returnData: Bool) -> (status: OSStatus, data: Data?)
    var add: @Sendable (_ service: String, _ account: String, _ data: Data) -> OSStatus
    var update: @Sendable (_ service: String, _ account: String, _ data: Data) -> OSStatus
    var delete: @Sendable (_ service: String, _ account: String) -> OSStatus

    static let live = Client(
      copyMatching: { service, account, returnData in
        var query: [String: Any] = [
          kSecClass as String: kSecClassGenericPassword,
          kSecAttrService as String: service,
          kSecAttrAccount as String: account
        ]
        if returnData {
          query[kSecReturnData as String] = true
          query[kSecReturnAttributes as String] = true
          query[kSecMatchLimit as String] = kSecMatchLimitOne
          var result: AnyObject?
          let status = SecItemCopyMatching(query as CFDictionary, &result)
          guard status == errSecSuccess,
                let item = result as? [String: Any],
                let data = item[kSecValueData as String] as? Data else {
            return (status, nil)
          }
          let accessible = item[kSecAttrAccessible as String] as? String
          KeychainService.migrateAccessibilityIfNeeded(
            service: service,
            account: account,
            data: data,
            currentAccessible: accessible
          )
          return (status, data)
        }
        query[kSecReturnData as String] = false
        let status = SecItemCopyMatching(query as CFDictionary, nil)
        return (status, nil)
      },
      add: { service, account, data in
        let query: [String: Any] = [
          kSecClass as String: kSecClassGenericPassword,
          kSecAttrService as String: service,
          kSecAttrAccount as String: account,
          kSecValueData as String: data,
          kSecAttrAccessible as String: KeychainService.backgroundAccessiblePolicy
        ]
        return SecItemAdd(query as CFDictionary, nil)
      },
      update: { service, account, data in
        let query: [String: Any] = [
          kSecClass as String: kSecClassGenericPassword,
          kSecAttrService as String: service,
          kSecAttrAccount as String: account
        ]
        let attributes: [String: Any] = [
          kSecValueData as String: data,
          kSecAttrAccessible as String: KeychainService.backgroundAccessiblePolicy
        ]
        let status = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        if status == errSecSuccess
          || status == errSecItemNotFound
          || status == errSecInteractionNotAllowed
          || status == errSecNotAvailable {
          return status
        }
        return KeychainService.replaceItemWithBackgroundPolicy(
          service: service,
          account: account,
          data: data
        )
      },
      delete: { service, account in
        let query: [String: Any] = [
          kSecClass as String: kSecClassGenericPassword,
          kSecAttrService as String: service,
          kSecAttrAccount as String: account
        ]
        return SecItemDelete(query as CFDictionary)
      }
    )
  }
}

// MARK: - KeychainError

public enum KeychainError: Error, LocalizedError, Sendable, Equatable {
  public enum Operation: Sendable, Equatable {
    case store
    case retrieve
    case delete
  }

  case encodingFailed
  case deviceLocked(Operation)
  case storageFailed(OSStatus)
  case retrievalFailed(OSStatus)
  case deletionFailed(OSStatus)

  public var errorDescription: String? {
    switch self {
    case .encodingFailed:
      "Failed to encode password"
    case .deviceLocked:
      "Keychain unavailable while device is locked"
    case let .storageFailed(status):
      "Failed to store password (error \(status))"
    case let .retrievalFailed(status):
      "Failed to retrieve password (error \(status))"
    case let .deletionFailed(status):
      "Failed to delete password (error \(status))"
    }
  }
}
