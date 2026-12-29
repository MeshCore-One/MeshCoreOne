import Foundation
internal import MC1FFIBindings
import Security

final class KeychainFfiSecretStore: FfiSecretStore, Sendable {
  static let defaultService = "com.pocketmesh.nodepasswords"

  private let client: KeychainService.Client
  private let service: String

  init(
    client: KeychainService.Client = .live,
    service: String = KeychainFfiSecretStore.defaultService
  ) {
    self.client = client
    self.service = service
  }

  func loadSecret(publicKey: PublicKey) -> FfiSecretLoadResult {
    let account = publicKey.data.base64EncodedString()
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

  func saveSecret(publicKey: PublicKey, secretUtf8: Data) -> FfiSecretWriteResult {
    let account = publicKey.data.base64EncodedString()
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

  func deleteSecret(publicKey: PublicKey) -> FfiSecretWriteResult {
    let account = publicKey.data.base64EncodedString()
    let status = client.delete(service, account)
    return status == errSecItemNotFound ? .ok : mapWriteStatus(status, operation: "delete")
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

  func hasPassword(forNodeKey publicKey: Data) throws -> Bool {
    let account = publicKey.base64EncodedString()
    let status = client.copyMatching(service, account, false).status
    switch status {
    case errSecSuccess:
      return true
    case errSecItemNotFound:
      return false
    case errSecInteractionNotAllowed, errSecNotAvailable:
      throw KeychainError.deviceLocked(.retrieve)
    default:
      throw KeychainError.retrievalFailed(status)
    }
  }
}
