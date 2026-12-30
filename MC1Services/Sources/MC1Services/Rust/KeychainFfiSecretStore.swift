import Foundation
internal import MC1FFIBindings
import Security
import Synchronization

final class KeychainFfiSecretStore: FfiSecretStore, Sendable {
  static let defaultService = "com.pocketmesh.nodepasswords"

  private let client: KeychainService.Client
  private let service: String
  private let mutationLock = Mutex(())

  init(
    client: KeychainService.Client = .live,
    service: String = KeychainFfiSecretStore.defaultService
  ) {
    self.client = client
    self.service = service
  }

  func loadSecret(scope: SecretScope, publicKey: PublicKey) -> FfiSecretLoadResult {
    let scopedAccount = Self.scopedAccount(scope: scope, for: publicKey.data)
    let scopedResult = loadAccount(scopedAccount)
    if case .notFound = scopedResult {
      return loadAccount(Self.legacyAccount(for: publicKey.data))
    }
    return scopedResult
  }

  func saveSecret(scope: SecretScope, publicKey: PublicKey, secretUtf8: Data) -> FfiSecretWriteResult {
    mutationLock.withLock { _ in
      let scopedAccount = Self.scopedAccount(scope: scope, for: publicKey.data)
      let writeResult = writeAccount(scopedAccount, secretUtf8: secretUtf8)
      guard case .ok = writeResult else { return writeResult }
      return migrateLegacyToSiblingAndDelete(
        sibling: Self.siblingScope(of: scope),
        publicKey: publicKey.data
      )
    }
  }

  func deleteSecret(scope: SecretScope, publicKey: PublicKey) -> FfiSecretWriteResult {
    mutationLock.withLock { _ in
      let migrationResult = migrateLegacyToSiblingAndDelete(
        sibling: Self.siblingScope(of: scope),
        publicKey: publicKey.data
      )
      guard case .ok = migrationResult else { return migrationResult }

      let scopedAccount = Self.scopedAccount(scope: scope, for: publicKey.data)
      let status = client.delete(service, scopedAccount)
      return status == errSecItemNotFound ? .ok : mapWriteStatus(status, operation: "delete")
    }
  }

  func hasPassword(forNodeKey publicKey: Data, scope: SecretScope = .remoteAdmin) throws -> Bool {
    let scopedAccount = Self.scopedAccount(scope: scope, for: publicKey)
    let scopedStatus = client.copyMatching(service, scopedAccount, false).status
    switch scopedStatus {
    case errSecSuccess:
      return true
    case errSecItemNotFound:
      break
    case errSecInteractionNotAllowed, errSecNotAvailable:
      throw KeychainError.deviceLocked(.retrieve)
    default:
      throw KeychainError.retrievalFailed(scopedStatus)
    }

    let legacyStatus = client.copyMatching(service, Self.legacyAccount(for: publicKey), false).status
    switch legacyStatus {
    case errSecSuccess:
      return true
    case errSecItemNotFound:
      return false
    case errSecInteractionNotAllowed, errSecNotAvailable:
      throw KeychainError.deviceLocked(.retrieve)
    default:
      throw KeychainError.retrievalFailed(legacyStatus)
    }
  }

  static func legacyAccount(for publicKey: Data) -> String {
    publicKey.base64EncodedString()
  }

  static func scopedAccount(scope: SecretScope, for publicKey: Data) -> String {
    let prefix = switch scope {
    case .roomMember: "roomMember"
    case .remoteAdmin: "remoteAdmin"
    }
    return "\(prefix):\(publicKey.base64EncodedString())"
  }

  private static func siblingScope(of scope: SecretScope) -> SecretScope {
    switch scope {
    case .roomMember: .remoteAdmin
    case .remoteAdmin: .roomMember
    }
  }

  private func loadAccount(_ account: String) -> FfiSecretLoadResult {
    let (status, data) = client.copyMatching(service, account, true)
    switch status {
    case errSecItemNotFound:
      return .notFound
    case errSecInteractionNotAllowed, errSecNotAvailable:
      return .deviceLocked
    case errSecSuccess:
      guard let data, String(data: data, encoding: .utf8) != nil else {
        return .ioError(message: "Keychain item contained non-UTF8 data")
      }
      return .found(secretUtf8: data)
    default:
      return .ioError(message: "Keychain copyMatching failed (OSStatus \(status))")
    }
  }

  private func writeAccount(_ account: String, secretUtf8: Data) -> FfiSecretWriteResult {
    let updateStatus = client.update(service, account, secretUtf8)
    if updateStatus != errSecItemNotFound {
      return mapWriteStatus(updateStatus, operation: "update")
    }

    let addStatus = client.add(service, account, secretUtf8)
    if addStatus == errSecDuplicateItem {
      return mapWriteStatus(client.update(service, account, secretUtf8), operation: "retry update")
    }
    return mapWriteStatus(addStatus, operation: "add")
  }

  private func migrateLegacyToSiblingAndDelete(
    sibling: SecretScope,
    publicKey: Data
  ) -> FfiSecretWriteResult {
    let legacyAccount = Self.legacyAccount(for: publicKey)
    let (legacyStatus, legacyData) = client.copyMatching(service, legacyAccount, true)
    switch legacyStatus {
    case errSecItemNotFound:
      return .ok
    case errSecInteractionNotAllowed, errSecNotAvailable:
      return .deviceLocked
    case errSecSuccess:
      guard let legacyData else {
        return .ioError(message: "Keychain legacy item returned empty data")
      }
      let siblingAccount = Self.scopedAccount(scope: sibling, for: publicKey)
      let siblingStatus = client.copyMatching(service, siblingAccount, false).status
      switch siblingStatus {
      case errSecSuccess:
        break
      case errSecItemNotFound:
        let addStatus = client.add(service, siblingAccount, legacyData)
        if addStatus != errSecSuccess, addStatus != errSecDuplicateItem {
          return mapWriteStatus(addStatus, operation: "migrate legacy secret")
        }
      case errSecInteractionNotAllowed, errSecNotAvailable:
        return .deviceLocked
      default:
        return .ioError(message: "Keychain sibling check failed (OSStatus \(siblingStatus))")
      }
      let deleteStatus = client.delete(service, legacyAccount)
      return deleteStatus == errSecItemNotFound
        ? .ok
        : mapWriteStatus(deleteStatus, operation: "delete legacy secret")
    default:
      return .ioError(message: "Keychain legacy copyMatching failed (OSStatus \(legacyStatus))")
    }
  }

  private func mapWriteStatus(_ status: OSStatus, operation: String) -> FfiSecretWriteResult {
    switch status {
    case errSecSuccess:
      .ok
    case errSecInteractionNotAllowed, errSecNotAvailable:
      .deviceLocked
    default:
      .ioError(message: "Keychain \(operation) failed (OSStatus \(status))")
    }
  }
}
