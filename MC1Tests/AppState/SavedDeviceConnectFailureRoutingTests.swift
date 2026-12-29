import Foundation
@testable import MC1
@testable import MC1Services
import Testing

/// Covers the routing a user-initiated connect to an already-paired radio takes
/// when the attempt throws. A dead bond surfaces as `authenticationFailed`, which
/// must reach the guided re-pair recovery, not the OK-only "check your PIN" alert.
@Suite("Saved Device Connect Failure Routing")
@MainActor
struct SavedDeviceConnectFailureRoutingTests {
  @Test
  func `authentication failure surfaces guided re-pair recovery`() throws {
    let sut = ConnectionUIState()
    let deviceID = UUID()

    sut.presentSavedDeviceConnectFailure(deviceID: deviceID, error: BLEError.authenticationFailed)

    let failure = try #require(sut.connectionAlert.pairingFailure)
    #expect(failure.deviceID == deviceID)
    #expect(failure.kind == .authentication)
    #expect(sut.connectionAlert.title == L10n.Localizable.Alert.PairingFailed.title)
    #expect(sut.connectionAlert.message == L10n.Onboarding.DeviceScan.Error.authenticationFailed)
    #expect(sut.connectionAlert.isPresented == true)
    #expect(sut.otherAppWarningDeviceID == nil)
  }

  @Test
  func `macOS authentication failure names System Settings Bluetooth forget`() {
    let sut = ConnectionUIState()
    sut.hasSystemPairingRegistry = false

    sut.presentSavedDeviceConnectFailure(deviceID: UUID(), error: BLEError.authenticationFailed)

    #expect(sut.connectionAlert.message == L10n.Onboarding.DeviceScan.Error.authenticationFailedMac)
  }

  @Test
  func `other-app failure routes to the other-app warning`() {
    let sut = ConnectionUIState()
    let deviceID = UUID()

    sut.presentSavedDeviceConnectFailure(deviceID: deviceID, error: BLEError.deviceConnectedToOtherApp)

    #expect(sut.otherAppWarningDeviceID == deviceID)
    #expect(sut.connectionAlert == .none)
  }

  @Test
  func `non-auth failure routes to the generic connection-failed alert`() {
    let sut = ConnectionUIState()

    sut.presentSavedDeviceConnectFailure(deviceID: UUID(), error: BLEError.connectionTimeout)

    #expect(sut.connectionAlert.isPresented == true)
    #expect(sut.connectionAlert.pairingFailure == nil)
    #expect(sut.connectionAlert.title == L10n.Localizable.Alert.ConnectionFailed.title)
    #expect(sut.otherAppWarningDeviceID == nil)
  }

  @Test
  func `generic failure clears a stale failed-pairing device id`() {
    let sut = ConnectionUIState()
    sut.presentPairingFailure(.connectionFailed(deviceID: UUID(), underlying: BLEError.authenticationFailed))
    #expect(sut.connectionAlert.pairingFailure != nil)

    sut.presentSavedDeviceConnectFailure(deviceID: UUID(), error: BLEError.connectionTimeout)

    #expect(sut.connectionAlert.pairingFailure == nil)
  }
}
