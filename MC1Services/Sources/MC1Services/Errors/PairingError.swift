import Foundation

/// Errors that can occur during device pairing
public enum PairingError: LocalizedError {
  case connectionFailed(deviceID: UUID, underlying: Error)

  public var errorDescription: String? {
    switch self {
    case let .connectionFailed(_, underlying):
      "Connection failed: \(underlying.localizedDescription)"
    }
  }

  public var deviceID: UUID? {
    switch self {
    case let .connectionFailed(deviceID, _):
      deviceID
    }
  }

  public var isAuthenticationFailure: Bool {
    guard case let .connectionFailed(_, underlying) = self else { return false }
    if case BLEError.authenticationFailed = underlying { return true }
    return false
  }
}
