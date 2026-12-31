import Foundation

/// `UserDefaults`-backed record of the last connected device (device ID,
/// radio ID, device name) plus the most recent disconnect diagnostic.
///
/// `ConnectionManager` owns the only production instance and exposes thin
/// forwarders (`lastConnectedDeviceID`, `lastConnectedRadioID`,
/// `lastDisconnectDiagnostic`) so callers never touch the keys directly.
/// `ConnectionIntent` persistence is deliberately separate: intent is the
/// "does the user want to be connected" axis, not last-device state.
///
/// `@unchecked Sendable`: the only stored property is a `UserDefaults`
/// reference, which Apple documents as thread-safe.
struct LastConnectionStore: @unchecked Sendable {
  private let defaults: UserDefaults

  init(defaults: UserDefaults) {
    self.defaults = defaults
  }

  /// The last connected Bluetooth peripheral ID (for auto-reconnect).
  /// Self-heals poisoned values where `radioID` was stored in place of a peripheral UUID.
  var deviceID: UUID? {
    guard let uuidString = defaults.string(forKey: PersistenceKeys.lastConnectedDeviceID),
          let parsed = UUID(uuidString: uuidString) else {
      return nil
    }
    if parsed != MockDataProvider.simulatorDeviceID, parsed == radioID {
      return nil
    }
    return parsed
  }

  /// The last connected radio ID (for offline data scoping).
  var radioID: UUID? {
    guard let uuidString = defaults.string(forKey: PersistenceKeys.lastConnectedRadioID) else {
      return nil
    }
    return UUID(uuidString: uuidString)
  }

  /// The last connected device name (for offline display when disconnected).
  var deviceName: String? {
    defaults.string(forKey: PersistenceKeys.lastConnectedDeviceName)
  }

  /// Records a successful connection for future restoration.
  /// Clears `lastConnectedDeviceID` when `deviceID` is nil (WiFi-only radio).
  func persist(deviceID: UUID?, radioID: UUID, deviceName: String) {
    if let deviceID {
      defaults.set(deviceID.uuidString, forKey: PersistenceKeys.lastConnectedDeviceID)
    } else {
      defaults.removeObject(forKey: PersistenceKeys.lastConnectedDeviceID)
    }
    defaults.set(radioID.uuidString, forKey: PersistenceKeys.lastConnectedRadioID)
    defaults.set(deviceName, forKey: PersistenceKeys.lastConnectedDeviceName)
  }

  /// Removes a poisoned `lastConnectedDeviceID` that equals `lastConnectedRadioID`.
  func healPoisonedDeviceIDIfNeeded() {
    guard let uuidString = defaults.string(forKey: PersistenceKeys.lastConnectedDeviceID),
          let rawDeviceID = UUID(uuidString: uuidString),
          rawDeviceID != MockDataProvider.simulatorDeviceID,
          rawDeviceID == radioID else {
      return
    }
    defaults.removeObject(forKey: PersistenceKeys.lastConnectedDeviceID)
  }

  /// Removes the last-connection slot when `deviceID` holds it.
  func clear(for deviceID: UUID) {
    if self.deviceID == deviceID {
      defaults.removeObject(forKey: PersistenceKeys.lastConnectedDeviceID)
      defaults.removeObject(forKey: PersistenceKeys.lastConnectedRadioID)
      defaults.removeObject(forKey: PersistenceKeys.lastConnectedDeviceName)
    }
  }

  /// Removes the last-connection slot when `radioID` holds it.
  func clear(forRadioID radioID: UUID) {
    if self.radioID == radioID {
      defaults.removeObject(forKey: PersistenceKeys.lastConnectedDeviceID)
      defaults.removeObject(forKey: PersistenceKeys.lastConnectedRadioID)
      defaults.removeObject(forKey: PersistenceKeys.lastConnectedDeviceName)
    }
  }

  /// Most recent disconnect diagnostic summary persisted across app launches.
  var disconnectDiagnostic: String? {
    defaults.string(forKey: PersistenceKeys.lastDisconnectDiagnostic)
  }

  /// Persists a disconnect diagnostic prefixed with the current ISO8601 timestamp.
  func persistDisconnectDiagnostic(_ summary: String) {
    let timestamp = Date().ISO8601Format()
    defaults.set("\(timestamp) \(summary)", forKey: PersistenceKeys.lastDisconnectDiagnostic)
  }
}
