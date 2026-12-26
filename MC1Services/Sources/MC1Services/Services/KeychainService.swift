import Foundation
import os
import Security

// MARK: - KeychainService

/// Secure password storage for remote node authentication.
/// Passwords are stored device-only (not synced to iCloud).
actor KeychainService {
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
          kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly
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

  static let shared = KeychainService()

  private let service = "com.pocketmesh.nodepasswords"
  private let logger = PersistentLogger(subsystem: "com.mc1", category: "Keychain")
  private let maxRetries = 3
  private let retryDelay: Duration = .milliseconds(100)
  private let client: Client
  private let sleep: @Sendable (Duration) async throws -> Void

  init(
    client: Client = .live,
    sleep: @escaping @Sendable (Duration) async throws -> Void = { try await Task.sleep(for: $0) }
  ) {
    self.client = client
    self.sleep = sleep
  }

  /// Store a password for a remote node.
  /// - Parameters:
  ///   - password: The password to store
  ///   - publicKey: The 32-byte public key of the remote node
  func storePassword(_ password: String, forNodeKey publicKey: Data) async throws {
    let account = publicKey.base64EncodedString()
    guard let passwordData = password.data(using: .utf8) else {
      throw KeychainError.encodingFailed
    }

    let updateStatus = client.update(service, account, passwordData)
    switch updateStatus {
    case errSecSuccess:
      logger.debug("Password stored for node")
      return
    case errSecInteractionNotAllowed:
      throw KeychainError.deviceLocked(.store)
    case errSecItemNotFound:
      break
    default:
      throw KeychainError.storageFailed(updateStatus)
    }

    var lastStatus: OSStatus = errSecSuccess
    for attempt in 1...maxRetries {
      lastStatus = client.add(service, account, passwordData)
      if lastStatus == errSecSuccess {
        logger.debug("Password stored for node")
        return
      }
      if lastStatus == errSecInteractionNotAllowed {
        throw KeychainError.deviceLocked(.store)
      }
      if lastStatus == errSecDuplicateItem {
        let retryStatus = client.update(service, account, passwordData)
        if retryStatus == errSecSuccess {
          logger.debug("Password stored for node")
          return
        }
        if retryStatus == errSecInteractionNotAllowed {
          throw KeychainError.deviceLocked(.store)
        }
        lastStatus = retryStatus
      }
      if attempt < maxRetries {
        try await sleep(retryDelay)
      }
    }

    throw KeychainError.storageFailed(lastStatus)
  }

  /// Retrieve a stored password for a remote node.
  /// - Parameter publicKey: The 32-byte public key of the remote node
  /// - Returns: The stored password, or nil if not found
  func retrievePassword(forNodeKey publicKey: Data) async throws -> String? {
    let account = publicKey.base64EncodedString()
    let (status, data) = client.copyMatching(service, account, true)

    if status == errSecItemNotFound {
      return nil
    }
    if status == errSecInteractionNotAllowed {
      throw KeychainError.deviceLocked(.retrieve)
    }

    guard status == errSecSuccess,
          let data,
          let password = String(data: data, encoding: .utf8) else {
      throw KeychainError.retrievalFailed(status)
    }

    return password
  }

  /// Delete a stored password for a remote node.
  /// - Parameter publicKey: The 32-byte public key of the remote node
  func deletePassword(forNodeKey publicKey: Data) async throws {
    let account = publicKey.base64EncodedString()
    let status = client.delete(service, account)
    if status == errSecInteractionNotAllowed {
      throw KeychainError.deviceLocked(.delete)
    }
    if status != errSecSuccess, status != errSecItemNotFound {
      throw KeychainError.deletionFailed(status)
    }
  }

  /// Check if a password exists for a remote node.
  /// - Parameter publicKey: The 32-byte public key of the remote node
  /// - Returns: True if a password is stored
  func hasPassword(forNodeKey publicKey: Data) async throws -> Bool {
    let account = publicKey.base64EncodedString()
    let status = client.copyMatching(service, account, false).status
    switch status {
    case errSecSuccess:
      return true
    case errSecItemNotFound:
      return false
    case errSecInteractionNotAllowed:
      throw KeychainError.deviceLocked(.retrieve)
    default:
      throw KeychainError.retrievalFailed(status)
    }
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
