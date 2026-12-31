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
      return writeAccount(scopedAccount, secretUtf8: secretUtf8)
    }
  }

  func deleteSecret(scope: SecretScope, publicKey: PublicKey) -> FfiSecretWriteResult {
    mutationLock.withLock { _ in
      let scopedAccount = Self.scopedAccount(scope: scope, for: publicKey.data)
      let scopedStatus = client.delete(service, scopedAccount)
      if scopedStatus != errSecSuccess, scopedStatus != errSecItemNotFound {
        return mapWriteStatus(scopedStatus, operation: "delete")
      }
      let legacyStatus = client.delete(service, Self.legacyAccount(for: publicKey.data))
      if legacyStatus == errSecItemNotFound {
        return .ok
      }
      return mapWriteStatus(legacyStatus, operation: "delete legacy")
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
