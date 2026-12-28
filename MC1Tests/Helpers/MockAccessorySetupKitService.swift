#if canImport(UIKit)
  import AccessorySetupKit
#endif
import Foundation
@testable import MC1Services

/// In-memory `DevicePairingService` for app-layer pairing tests.
@MainActor
final class MockAccessorySetupKitService: DevicePairingService {
  private var storedPairedAccessories: [ASAccessory] = []
  private var hasActivatedSession = false
  var requiresActiveSession: Bool

  /// Empty until `activate`. Lookup uses the backing store so `removeDevice` works without activate.
  var pairedAccessories: [ASAccessory] {
    hasActivatedSession ? storedPairedAccessories : []
  }

  var isSessionActive: Bool = true
  weak var delegate: (any DevicePairingDelegate)?

  private(set) var removeAccessoryCallCount = 0
  private(set) var lastRemovedDeviceID: UUID?
  private(set) var activateSessionCallCount = 0
  private(set) var showPickerCallCount = 0

  var pickerResult: Result<UUID, Error> = .failure(AccessorySetupKitError.sessionNotActive)
  var removeAccessoryError: Error?
  var beforeRemovalResult: (@MainActor () async -> Void)?
  var beforePickerResult: (@MainActor () -> Void)?
  var beforePickerResultAsync: (@MainActor () async -> Void)?
  var activateSessionError: Error?
  var activatesSession = false
  var emitAccessoryRemovedDuringRemoveDevice = false

  init(requiresActiveSession: Bool = true) {
    self.requiresActiveSession = requiresActiveSession
  }

  var registeredDeviceCount: Int {
    pairedAccessories.count
  }

  var hasSystemPairingRegistry: Bool {
    true
  }

  var supportsSystemRename: Bool {
    true
  }

  func setPickerResult(_ result: Result<UUID, Error>) {
    pickerResult = result
  }

  func setPairedAccessories(_ accessories: [ASAccessory]) {
    storedPairedAccessories = accessories
  }

  func simulateAccessoryRemoved(_ bluetoothID: UUID) {
    storedPairedAccessories.removeAll { $0.bluetoothIdentifier == bluetoothID }
    delegate?.devicePairing(self, didRemoveDeviceWithID: bluetoothID)
  }

  func activate() async throws {
    try await activateSession()
  }

  func activateSession() async throws {
    activateSessionCallCount += 1
    if let activateSessionError {
      throw activateSessionError
    }
    hasActivatedSession = true
    if activatesSession {
      isSessionActive = true
    }
  }

  func discoverDevice() async throws -> UUID {
    do {
      return try await showPicker()
    } catch AccessorySetupKitError.pickerDismissed {
      throw DevicePairingError.cancelled
    } catch AccessorySetupKitError.pickerAlreadyActive {
      throw DevicePairingError.alreadyInProgress
    } catch AccessorySetupKitError.pickerRestricted, AccessorySetupKitError.sessionNotActive {
      throw DevicePairingError.pickerUnavailable
    }
  }

  func showPicker() async throws -> UUID {
    showPickerCallCount += 1
    beforePickerResult?()
    await beforePickerResultAsync?()
    switch pickerResult {
    case let .success(id):
      return id
    case let .failure(error):
      throw error
    }
  }

  func isDeviceConnectable(_ id: UUID) -> Bool {
    accessory(for: id) != nil
  }

  func registeredDeviceInfos() -> [(id: UUID, name: String)] {
    pairedAccessories.compactMap { accessory in
      guard let id = accessory.bluetoothIdentifier else { return nil }
      return (id: id, name: accessory.displayName)
    }
  }

  func removeDevice(_ id: UUID) async throws {
    if requiresActiveSession, !isSessionActive {
      try await activateSession()
      guard isSessionActive else {
        throw AccessorySetupKitError.sessionNotActive
      }
    }
    guard let accessory = accessory(for: id) else { return }
    do {
      try await removeAccessory(accessory)
    } catch {
      #if canImport(UIKit)
        if let asError = error as? ASError, asError.code == .userCancelled {
          throw DevicePairingError.cancelled
        }
        let nsError = error as NSError
        if nsError.domain == ASError.errorDomain,
           nsError.code == ASError.Code.userCancelled.rawValue {
          throw DevicePairingError.cancelled
        }
      #endif
      throw error
    }
  }

  func removeAccessory(_ accessory: ASAccessory) async throws {
    removeAccessoryCallCount += 1
    lastRemovedDeviceID = accessory.bluetoothIdentifier
    await beforeRemovalResult?()
    if let removeAccessoryError {
      throw removeAccessoryError
    }
    storedPairedAccessories.removeAll { $0.bluetoothIdentifier == accessory.bluetoothIdentifier }
    if emitAccessoryRemovedDuringRemoveDevice, let id = accessory.bluetoothIdentifier {
      delegate?.devicePairing(self, didRemoveDeviceWithID: id)
    }
  }

  func renameDevice(_ id: UUID) async throws {
    guard let accessory = accessory(for: id) else { return }
    try await renameAccessory(accessory)
  }

  func renameAccessory(_ accessory: ASAccessory) async throws {}

  func clearStaleRegistrations() async {
    for accessory in pairedAccessories {
      try? await removeAccessory(accessory)
    }
  }

  func accessory(for bluetoothID: UUID) -> ASAccessory? {
    storedPairedAccessories.first { $0.bluetoothIdentifier == bluetoothID }
  }

  func invalidateSession() {
    hasActivatedSession = false
    isSessionActive = false
  }
}
