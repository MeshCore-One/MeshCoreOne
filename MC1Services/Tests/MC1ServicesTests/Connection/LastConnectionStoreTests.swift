import Foundation
@testable import MC1Services
import Testing

@Suite("LastConnectionStore Tests")
struct LastConnectionStoreTests {
  /// Runs `body` against a per-test isolated `UserDefaults` suite,
  /// removing the persistent domain afterwards so no state leaks.
  private func withIsolatedDefaults(_ body: (UserDefaults) throws -> Void) rethrows {
    let suiteName = "test.\(UUID().uuidString)"
    let defaults = UserDefaults(suiteName: suiteName)!
    defer { defaults.removePersistentDomain(forName: suiteName) }
    try body(defaults)
  }

  @Test
  func `persist then read round-trips deviceID, radioID, and deviceName`() {
    withIsolatedDefaults { defaults in
      let store = LastConnectionStore(defaults: defaults)
      let deviceID = UUID()
      let radioID = UUID()

      store.persist(deviceID: deviceID, radioID: radioID, deviceName: "Test Radio")

      #expect(store.deviceID == deviceID)
      #expect(store.radioID == radioID)
      #expect(defaults.string(forKey: PersistenceKeys.lastConnectedDeviceName) == "Test Radio")
    }
  }

  @Test
  func `clear removes all three persisted values for the holder`() {
    withIsolatedDefaults { defaults in
      let store = LastConnectionStore(defaults: defaults)
      let deviceID = UUID()
      store.persist(deviceID: deviceID, radioID: UUID(), deviceName: "Test Radio")

      store.clear(for: deviceID)

      #expect(store.deviceID == nil)
      #expect(store.radioID == nil)
      #expect(defaults.string(forKey: PersistenceKeys.lastConnectedDeviceName) == nil)
    }
  }

  @Test
  func `clear for a non-holder leaves last-connection keys intact`() {
    withIsolatedDefaults { defaults in
      let store = LastConnectionStore(defaults: defaults)
      let holder = UUID()
      store.persist(deviceID: holder, radioID: UUID(), deviceName: "Holder Radio")

      store.clear(for: UUID())

      #expect(store.deviceID == holder)
      #expect(defaults.string(forKey: PersistenceKeys.lastConnectedDeviceName) == "Holder Radio")
    }
  }

  @Test
  func `empty defaults read as nil`() {
    withIsolatedDefaults { defaults in
      let store = LastConnectionStore(defaults: defaults)

      #expect(store.deviceID == nil)
      #expect(store.radioID == nil)
      #expect(store.disconnectDiagnostic == nil)
    }
  }

  @Test
  func `malformed UUID strings read as nil`() {
    withIsolatedDefaults { defaults in
      defaults.set("not-a-uuid", forKey: PersistenceKeys.lastConnectedDeviceID)
      defaults.set("also-not-a-uuid", forKey: PersistenceKeys.lastConnectedRadioID)
      let store = LastConnectionStore(defaults: defaults)

      #expect(store.deviceID == nil)
      #expect(store.radioID == nil)
    }
  }

  @Test
  func `persistDisconnectDiagnostic prefixes a parseable ISO8601 timestamp`() throws {
    try withIsolatedDefaults { defaults in
      let store = LastConnectionStore(defaults: defaults)
      let summary = "source=unitTest, reason=verifyFormat"

      store.persistDisconnectDiagnostic(summary)

      let stored = try #require(store.disconnectDiagnostic)
      let separatorIndex = try #require(stored.firstIndex(of: " "))
      let timestampPart = String(stored[..<separatorIndex])
      #expect(throws: Never.self) {
        try Date(timestampPart, strategy: .iso8601)
      }
      #expect(String(stored[stored.index(after: separatorIndex)...]) == summary)
    }
  }

  @Test
  func `persist with nil deviceID clears lastConnectedDeviceID while preserving radioID and name`() {
    withIsolatedDefaults { defaults in
      let store = LastConnectionStore(defaults: defaults)
      let bleID = UUID()
      let radioID = UUID()

      store.persist(deviceID: bleID, radioID: radioID, deviceName: "BLE Radio")
      #expect(store.deviceID == bleID)

      store.persist(deviceID: nil, radioID: radioID, deviceName: "WiFi Radio")

      #expect(store.deviceID == nil)
      #expect(defaults.string(forKey: PersistenceKeys.lastConnectedDeviceID) == nil)
      #expect(store.radioID == radioID)
      #expect(store.deviceName == "WiFi Radio")
    }
  }

  @Test
  func `poisoned deviceID matching radioID reads as nil and self-heals while preserving simulator`() {
    withIsolatedDefaults { defaults in
      let radioID = UUID()
      defaults.set(radioID.uuidString, forKey: PersistenceKeys.lastConnectedDeviceID)
      defaults.set(radioID.uuidString, forKey: PersistenceKeys.lastConnectedRadioID)
      let store = LastConnectionStore(defaults: defaults)

      #expect(store.deviceID == nil)
      #expect(store.radioID == radioID)

      store.healPoisonedDeviceIDIfNeeded()
      #expect(defaults.string(forKey: PersistenceKeys.lastConnectedDeviceID) == nil)

      let simID = MockDataProvider.simulatorDeviceID
      store.persist(deviceID: simID, radioID: simID, deviceName: "Sim")
      store.healPoisonedDeviceIDIfNeeded()
      #expect(store.deviceID == simID)
    }
  }
}
