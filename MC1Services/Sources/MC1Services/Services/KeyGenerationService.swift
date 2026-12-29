import Foundation
internal import MC1FFIBindings
import Security

/// Errors that can occur during key generation.
public enum KeyGenerationError: Error, LocalizedError, Sendable {
  /// Generation loop exceeded the maximum number of attempts without finding a matching key.
  case maxAttemptsExceeded

  /// The requested prefix byte is reserved by firmware and cannot be used.
  case reservedPrefix

  /// The system random number generator failed to produce bytes.
  case randomGenerationFailed

  /// The provided key data is not a valid Ed25519 expanded private key.
  case invalidKey

  public var errorDescription: String? {
    switch self {
    case .maxAttemptsExceeded:
      "Could not generate a key with that prefix. Try a different one."
    case .reservedPrefix:
      "That prefix is reserved and cannot be used."
    case .randomGenerationFailed:
      "Secure random number generation failed. Please try again."
    case .invalidKey:
      "The key is not a valid Ed25519 private key."
    }
  }
}

public enum KeyGenerationService: Sendable {
  private static let seedByteCount = 32
  private static let keygenQueue = DispatchQueue(
    label: "com.mc1.rust.keygen",
    qos: .userInitiated,
    attributes: .concurrent
  )

  public static func generateIdentity(
    hexPrefix: String?,
    host: RustRuntimeHost? = nil
  ) async throws -> (expandedPrivateKey: Data, publicKey: Data) {
    let normalized = hexPrefix?.uppercased()
    if let normalized, normalized.count >= 2,
       normalized.hasPrefix("00") || normalized.hasPrefix("FF") {
      throw KeyGenerationError.reservedPrefix
    }

    var seed = Data(count: seedByteCount)
    let status = seed.withUnsafeMutableBytes { rawBuffer -> OSStatus in
      guard let base = rawBuffer.baseAddress else { return errSecParam }
      return SecRandomCopyBytes(kSecRandomDefault, seedByteCount, base)
    }
    guard status == errSecSuccess else {
      throw KeyGenerationError.randomGenerationFailed
    }
    let seedCopy = seed

    let run: (FfiCancelToken) async throws -> (expandedPrivateKey: Data, publicKey: Data) = { cancelToken in
      try await withCheckedThrowingContinuation { continuation in
        keygenQueue.async {
          do {
            let ffiSeed = try Seed32(data: seedCopy)
            let generated = try generateVanityKeypair(
              seed32: ffiSeed,
              prefixHex: normalized,
              cancel: cancelToken
            )
            continuation.resume(
              returning: (
                expandedPrivateKey: generated.expandedPrivateKey,
                publicKey: generated.publicKey.data
              )
            )
          } catch FfiError.Cancelled {
            continuation.resume(throwing: CancellationError())
          } catch FfiError.InvalidArgument {
            continuation.resume(throwing: KeyGenerationError.invalidKey)
          } catch FfiError.Keygen {
            continuation.resume(throwing: KeyGenerationError.maxAttemptsExceeded)
          } catch {
            continuation.resume(throwing: KeyGenerationError.maxAttemptsExceeded)
          }
        }
      }
    }

    if let host {
      return try await host.withBackgroundCancelToken(run)
    }
    return try await RustRuntimeHost.withCancelToken(run)
  }

  /// Validates that the given data is a properly clamped 64-byte Ed25519 expanded private key.
  ///
  /// Checks RFC 8032 bit clamping on the scalar half (first 32 bytes):
  /// - Byte 0: lowest 3 bits must be clear
  /// - Byte 31: highest bit must be clear, second-highest bit must be set
  ///
  /// - Parameter data: The key data to validate.
  /// - Throws: ``KeyGenerationError/invalidKey`` if the data is not a valid expanded key.
  public static func validateExpandedKey(_ data: Data) throws {
    guard data.count == ProtocolLimits.privateKeySize else {
      throw KeyGenerationError.invalidKey
    }
    // Index relative to startIndex so a non-zero-based slice validates the right bytes.
    let scalarFirst = data[data.startIndex]
    let scalarLast = data[data.index(data.startIndex, offsetBy: 31)]
    // RFC 8032 clamping: lowest 3 bits of byte 0 must be clear
    guard scalarFirst & 0x07 == 0 else {
      throw KeyGenerationError.invalidKey
    }
    // Byte 31: highest bit clear, second-highest set
    guard scalarLast & 0x80 == 0, scalarLast & 0x40 == 0x40 else {
      throw KeyGenerationError.invalidKey
    }
  }
}
