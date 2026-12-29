import Foundation

public enum DevicePairingRemovalOutcome: Sendable, Equatable {
  case removed
  case notFound
}

/// Platform-neutral seam for device discovery and system pairing-registry management.
@MainActor
public protocol DevicePairingService: AnyObject {
  var delegate: (any DevicePairingDelegate)? { get set }
  var isSessionActive: Bool { get }
  var registeredDeviceCount: Int { get }
  var hasSystemPairingRegistry: Bool { get }
  var supportsSystemRename: Bool { get }

  func activate() async throws
  func discoverDevice() async throws -> UUID
  func isDeviceConnectable(_ id: UUID) -> Bool
  func registeredDeviceInfos() -> [(id: UUID, name: String)]
  @discardableResult
  func removeDevice(_ id: UUID) async throws -> DevicePairingRemovalOutcome
  func renameDevice(_ id: UUID) async throws
  func clearStaleRegistrations() async
}

/// Callbacks from the system pairing registry.
@MainActor
public protocol DevicePairingDelegate: AnyObject {
  func devicePairing(_ service: any DevicePairingService, didRemoveDeviceWithID id: UUID)
  func devicePairing(_ service: any DevicePairingService, didFailPairingForDeviceWithID id: UUID)
}

/// Platform-neutral control-flow signals from the device-pairing seam.
public enum DevicePairingError: LocalizedError, Sendable {
  case cancelled
  case alreadyInProgress
  case pickerUnavailable

  public var errorDescription: String? {
    switch self {
    case .cancelled:
      "Device selection was cancelled."
    case .alreadyInProgress:
      "Device pairing is already in progress."
    case .pickerUnavailable:
      "Device picker is temporarily unavailable."
    }
  }
}

/// Selects the `DevicePairingService` implementation for the current runtime.
enum DevicePairingFactory {
  @MainActor
  static func make() -> any DevicePairingService {
    #if canImport(UIKit)
      if ProcessInfo.processInfo.isiOSAppOnMac {
        return BluetoothScanPairingService()
      }
      #if !targetEnvironment(simulator)
        return AccessorySetupKitService(requiresActiveSession: true)
      #else
        return AccessorySetupKitService(requiresActiveSession: false)
      #endif
    #else
      return BluetoothScanPairingService()
    #endif
  }
}
