import Foundation

public enum SettingsServiceError: Error, LocalizedError, Sendable {
  case notConnected
  case sendFailed
  case invalidResponse
  case radioCLIRejected(String)
  case powerOffUnsupported
  case sessionError(MeshCoreError)
  case verificationFailed(expected: String, actual: String)

  public var errorDescription: String? {
    switch self {
    case .notConnected: "Device not connected"
    case .sendFailed: "Failed to send command"
    case .invalidResponse: "Invalid response from device"
    case let .radioCLIRejected(text): "The radio returned an error: \(text)"
    case .powerOffUnsupported:
      "This radio can't turn itself off. It is still on and connected."
    case let .sessionError(error): error.localizedDescription
    case let .verificationFailed(expected, actual):
      "Setting was not saved. Expected '\(expected)' but device reports '\(actual)'."
    }
  }

  /// Whether this error suggests a connection issue that might be resolved by retrying
  public var isRetryable: Bool {
    switch self {
    case .sendFailed, .notConnected:
      return true
    case let .sessionError(error):
      if case .timeout = error { return true }
      return false
    default:
      return false
    }
  }
}
