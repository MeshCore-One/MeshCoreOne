import Foundation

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

/// Generates Ed25519 keypairs compatible with MeshCore's 64-byte expanded format.
///
/// Generation delegates to ``RustKeyGenerationFacade`` to produce a 32-byte Ed25519
/// seed expanded with SHA-512 and RFC 8032 scalar clamping.
public enum KeyGenerationService: Sendable {
  /// Generates a new Ed25519 identity, optionally matching a vanity hex prefix.
  ///
  /// - Parameter hexPrefix: Optional 1–4 uppercase hex characters the public key should start with.
  ///   Pass `nil` to accept any valid key. Prefixes of 2+ characters starting with `"00"` or `"FF"`
  ///   are rejected as reserved by firmware.
  /// - Returns: A tuple of the 64-byte expanded private key and 32-byte public key.
  /// - Throws: ``KeyGenerationError/reservedPrefix`` if the prefix maps to a reserved byte,
  ///   ``KeyGenerationError/maxAttemptsExceeded`` if no matching key is found,
  ///   or `CancellationError` if the task is cancelled.
  public static func generateIdentity(
    hexPrefix: String?,
    host: RustRuntimeHost? = nil
  ) async throws -> (expandedPrivateKey: Data, publicKey: Data) {
    try await RustKeyGenerationFacade.generateIdentity(hexPrefix: hexPrefix, host: host)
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
