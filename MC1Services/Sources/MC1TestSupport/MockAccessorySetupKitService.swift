#if canImport(UIKit)
  import AccessorySetupKit
#endif
import Foundation
@testable import MC1Services

@MainActor
public final class MockAccessorySetupKitService: DevicePairingService {
  public struct PairedAccessory: Sendable, Equatable {
    public let bluetoothIdentifier: UUID
    public let displayName: String

    public init(bluetoothIdentifier: UUID, displayName: String) {
      self.bluetoothIdentifier = bluetoothIdentifier
      self.displayName = displayName
    }
  }

  private var storedPairedAccessories: [PairedAccessory] = []
  private var hasActivatedSession = false
  public var requiresActiveSession: Bool

  public var pairedAccessories: [PairedAccessory] {
    hasActivatedSession ? storedPairedAccessories : []
  }

  public var isSessionActive: Bool = true
  public weak var delegate: (any DevicePairingDelegate)?

  public private(set) var removeAccessoryCallCount = 0
  public private(set) var lastRemovedDeviceID: UUID?
  public private(set) var renameAccessoryCallCount = 0
  public private(set) var activateSessionCallCount = 0
  public private(set) var showPickerCallCount = 0
  public private(set) var invalidateSessionCallCount = 0

  public var pickerResult: Result<UUID, Error> = .failure(AccessorySetupKitError.sessionNotActive)
  public var pickerGate: AsyncStream<Void>?
  public var pickerEnteredSignal: AsyncStream<Void>.Continuation?
  public var removeAccessoryError: Error?
  public var removeAccessoryGate: AsyncStream<Void>?
  public var beforeRemovalResult: (@MainActor () async -> Void)?
  public var beforePickerResult: (@MainActor () -> Void)?
  public var beforePickerResultAsync: (@MainActor () async -> Void)?
  public var activateSessionError: Error?
  public var activatesSession = false
  public var emitAccessoryRemovedDuringRemoveDevice = false

  public init(requiresActiveSession: Bool = true) {
    self.requiresActiveSession = requiresActiveSession
  }

  public var registeredDeviceCount: Int {
    pairedAccessories.count
  }

  public var hasSystemPairingRegistry: Bool {
    true
  }

  public var supportsSystemRename: Bool {
    true
  }

  public func setPickerResult(_ result: Result<UUID, Error>) {
    pickerResult = result
  }

  public func setPairedAccessories(_ accessories: [PairedAccessory]) {
    storedPairedAccessories = accessories
  }

  #if canImport(UIKit)
    public func setPairedAccessories(_ accessories: [ASAccessory]) {
      storedPairedAccessories = accessories.compactMap { accessory in
        guard let id = accessory.bluetoothIdentifier else { return nil }
        return PairedAccessory(bluetoothIdentifier: id, displayName: accessory.displayName)
      }
    }
  #endif

  public func simulateAccessoryRemoved(_ bluetoothID: UUID) {
    storedPairedAccessories.removeAll { $0.bluetoothIdentifier == bluetoothID }
    delegate?.devicePairing(self, didRemoveDeviceWithID: bluetoothID)
  }

  public func activate() async throws {
    try await activateSession()
  }

  public func activateSession() async throws {
    activateSessionCallCount += 1
    if let activateSessionError {
      throw activateSessionError
    }
    hasActivatedSession = true
    if activatesSession {
      isSessionActive = true
    }
  }

  public func discoverDevice() async throws -> UUID {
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

  public func showPicker() async throws -> UUID {
    showPickerCallCount += 1
    pickerEnteredSignal?.yield()
    beforePickerResult?()
    await beforePickerResultAsync?()
    if let gate = pickerGate {
      for await _ in gate {
        break
      }
    }
    switch pickerResult {
    case let .success(id):
      return id
    case let .failure(error):
      throw error
    }
  }

  public func isDeviceConnectable(_ id: UUID) -> Bool {
    accessory(for: id) != nil
  }

  public func registeredDeviceInfos() -> [(id: UUID, name: String)] {
    pairedAccessories.map { (id: $0.bluetoothIdentifier, name: $0.displayName) }
  }

  @discardableResult
  public func removeDevice(_ id: UUID) async throws -> DevicePairingRemovalOutcome {
    if requiresActiveSession, !isSessionActive {
      try await activateSession()
      guard isSessionActive else {
        throw AccessorySetupKitError.sessionNotActive
      }
    }
    guard let accessory = accessory(for: id) else { return .notFound }
    removeAccessoryCallCount += 1
    lastRemovedDeviceID = accessory.bluetoothIdentifier
    if let gate = removeAccessoryGate {
      for await _ in gate {
        break
      }
    }
    await beforeRemovalResult?()
    if let removeAccessoryError {
      #if canImport(UIKit)
        if let asError = removeAccessoryError as? ASError, asError.code == .userCancelled {
          throw DevicePairingError.cancelled
        }
        let nsError = removeAccessoryError as NSError
        if nsError.domain == ASError.errorDomain,
           nsError.code == ASError.Code.userCancelled.rawValue {
          throw DevicePairingError.cancelled
        }
      #endif
      throw removeAccessoryError
    }
    storedPairedAccessories.removeAll { $0.bluetoothIdentifier == accessory.bluetoothIdentifier }
    if emitAccessoryRemovedDuringRemoveDevice {
      delegate?.devicePairing(self, didRemoveDeviceWithID: id)
    }
    return .removed
  }

  public func renameDevice(_ id: UUID) async throws {
    guard accessory(for: id) != nil else { return }
    renameAccessoryCallCount += 1
  }

  public func clearStaleRegistrations() async {
    for accessory in pairedAccessories {
      try? await removeDevice(accessory.bluetoothIdentifier)
    }
  }

  public func accessory(for bluetoothID: UUID) -> PairedAccessory? {
    storedPairedAccessories.first { $0.bluetoothIdentifier == bluetoothID }
  }

  public func invalidateSession() {
    invalidateSessionCallCount += 1
    hasActivatedSession = false
    isSessionActive = false
  }
}
