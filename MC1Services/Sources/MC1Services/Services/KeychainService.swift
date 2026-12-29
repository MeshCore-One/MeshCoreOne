import Foundation
import Security

enum KeychainService {
  static var lockedScreenInaccessiblePolicy: String {
    kSecAttrAccessibleWhenUnlockedThisDeviceOnly as String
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
          kSecAttrAccount as String: account,
          kSecReturnData as String: returnData
        ]
        if returnData {
          query[kSecMatchLimit as String] = kSecMatchLimitOne
        }
        var result: AnyObject?
        let status = if returnData {
          SecItemCopyMatching(query as CFDictionary, &result)
        } else {
          SecItemCopyMatching(query as CFDictionary, nil)
        }
        return (status, result as? Data)
      },
      add: { service, account, data in
        let query: [String: Any] = [
          kSecClass as String: kSecClassGenericPassword,
          kSecAttrService as String: service,
          kSecAttrAccount as String: account,
          kSecValueData as String: data,
          kSecAttrAccessible as String: KeychainService.lockedScreenInaccessiblePolicy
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
          kSecValueData as String: data
        ]
        return SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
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
