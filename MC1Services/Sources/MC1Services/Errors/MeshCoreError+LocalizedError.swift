import Foundation

public enum ErrorCode: UInt8, Sendable {
  case unsupportedCommand = 1
  case notFound = 2
  case tableFull = 3
  case badState = 4
  case fileIOError = 5
  case illegalArgument = 6
}

public enum MeshCoreError: Error, Sendable {
  case timeout
  case deviceError(code: UInt8)
  case parseError(String)
  case notConnected
  case commandFailed(UInt8, reason: String)
  case invalidResponse(expected: String, got: String)
  case contactNotFound(publicKeyPrefix: Data)
  case dataTooLarge(maxSize: Int, actualSize: Int)
  case signingFailed(reason: String)
  case invalidInput(String)
  case unknown(String)
  case bluetoothUnavailable
  case bluetoothUnauthorized
  case bluetoothPoweredOff
  case connectionLost(underlying: (any Error)?)
  case sessionNotStarted
  case featureDisabled
  case preempted(afterHandOff: Bool)

  public var deviceErrorCode: ErrorCode? {
    guard case let .deviceError(code) = self else { return nil }
    return ErrorCode(rawValue: code)
  }
}

extension MeshCoreError: LocalizedError {
  public var errorDescription: String? {
    switch self {
    case .timeout:
      "The operation timed out. Please try again."
    case let .deviceError(code):
      Self.deviceErrorDescription(code: code)
    case let .parseError(detail):
      "Failed to parse device response: \(detail)"
    case .notConnected:
      "Not connected to device."
    case let .commandFailed(_, reason):
      "Command failed: \(reason)"
    case let .invalidResponse(expected, got):
      "Unexpected response from device (expected \(expected), got \(got))."
    case .contactNotFound:
      "Contact not found on device."
    case let .dataTooLarge(maxSize, actualSize):
      "Data too large (\(actualSize) bytes, maximum is \(maxSize))."
    case let .signingFailed(reason):
      "Signing failed: \(reason)"
    case let .invalidInput(detail):
      "Invalid input: \(detail)"
    case let .unknown(detail):
      "An unknown error occurred: \(detail)"
    case .bluetoothUnavailable:
      "Bluetooth is not available on this device."
    case .bluetoothUnauthorized:
      "Bluetooth permission is required. Please enable it in Settings."
    case .bluetoothPoweredOff:
      "Bluetooth is turned off. Please enable Bluetooth to connect."
    case let .connectionLost(underlying):
      if let underlying {
        "Connection to device was lost: \(underlying.localizedDescription)"
      } else {
        "Connection to device was lost."
      }
    case .sessionNotStarted:
      "Session has not been started."
    case .featureDisabled:
      "This feature is disabled on the device."
    case .preempted:
      "The background request was preempted by a higher-priority operation."
    }
  }

  private static func deviceErrorDescription(code: UInt8) -> String {
    switch code {
    case 0x01: "Command not supported by device firmware."
    case 0x02: "Item not found on device."
    case 0x03: "Device storage is full."
    case 0x04: "Device is in an invalid state for this operation."
    case 0x05: "Device file system error."
    case 0x06: "Invalid parameter sent to device."
    default: "Device error (code \(code))."
    }
  }
}
