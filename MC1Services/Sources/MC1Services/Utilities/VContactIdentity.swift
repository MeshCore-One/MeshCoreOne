import Foundation
internal import MC1FFIBindings

public enum VContactIdentity {
  public static let salt = Data("zc-vcontact".utf8)

  public static func publicKey(forSelfPublicKey selfPublicKey: Data) -> Data? {
    zcVcontactPublicKey(selfPublicKey: selfPublicKey)?.data
  }

  public static func isVContact(publicKey: Data, selfPublicKey: Data) -> Bool {
    guard publicKey.count == ProtocolLimits.publicKeySize else { return false }
    return publicKey == Self.publicKey(forSelfPublicKey: selfPublicKey)
  }

  public static func isVContact(publicKeyHex: String, selfPublicKeys: [Data]) -> Bool {
    guard let publicKey = Data(hexString: publicKeyHex),
          publicKey.count == ProtocolLimits.publicKeySize else {
      return false
    }
    return selfPublicKeys.contains { isVContact(publicKey: publicKey, selfPublicKey: $0) }
  }
}
