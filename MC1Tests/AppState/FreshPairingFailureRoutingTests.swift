import Foundation
@testable import MC1
@testable import MC1Services
import Testing

/// Covers the routing a fresh BLE pairing attempt takes when it throws. A
/// rejected PIN during first-time pairing must surface copy naming the PIN and
/// warning about the system removal prompt, distinct from an established radio's
/// dead-bond recovery.
@Suite("Fresh Pairing Failure Routing")
@MainActor
struct FreshPairingFailureRoutingTests {
  @Test
  func `rejected PIN surfaces the PIN-rejected recovery`() throws {
    let sut = ConnectionUIState()
    let deviceID = UUID()

    sut.presentFreshPairingFailure(.connectionFailed(deviceID: deviceID, underlying: BLEError.authenticationFailed))

    let failure = try #require(sut.connectionAlert.pairingFailure)
    #expect(failure.kind == .pinRejected)
    #expect(failure.deviceID == deviceID)
    #expect(sut.connectionAlert.title == L10n.Localizable.Alert.PairingFailed.title)
    #expect(sut.connectionAlert.message == L10n.Onboarding.DeviceScan.Error.pinRejected)
    #expect(sut.connectionAlert.isPresented == true)
    #expect(sut.otherAppWarningDeviceID == nil)
  }

  @Test
  func `macOS rejected PIN names System Settings Bluetooth forget`() {
    let sut = ConnectionUIState()
    sut.hasSystemPairingRegistry = false

    sut.presentFreshPairingFailure(.connectionFailed(deviceID: UUID(), underlying: BLEError.authenticationFailed))

    #expect(sut.connectionAlert.message == L10n.Onboarding.DeviceScan.Error.pinRejectedMac)
  }

  @Test
  func `saved-device authentication failure keeps the dead-bond recovery`() throws {
    let sut = ConnectionUIState()
    let deviceID = UUID()

    sut.presentSavedDeviceConnectFailure(deviceID: deviceID, error: BLEError.authenticationFailed)

    let failure = try #require(sut.connectionAlert.pairingFailure)
    #expect(failure.kind == .authentication)
    #expect(sut.connectionAlert.message == L10n.Onboarding.DeviceScan.Error.authenticationFailed)
    #expect(sut.connectionAlert.title == L10n.Localizable.Alert.PairingFailed.title)
  }

  @Test
  func `transient fresh-pair failure keeps the non-destructive retry`() throws {
    let sut = ConnectionUIState()
    let deviceID = UUID()

    sut.presentFreshPairingFailure(.connectionFailed(deviceID: deviceID, underlying: BLEError.connectionTimeout))

    let failure = try #require(sut.connectionAlert.pairingFailure)
    #expect(failure.kind == .transient)
    #expect(failure.deviceID == deviceID)
    #expect(sut.connectionAlert.title == L10n.Localizable.Alert.ConnectionFailed.title)
    #expect(sut.connectionAlert.message == L10n.Onboarding.DeviceScan.Error.connectionFailed)
    #expect(sut.connectionAlert.isPresented == true)
  }

  @Test
  func `ordinary connection failure after rejected PIN presents plain alert with no failed device`() throws {
    let sut = ConnectionUIState()
    let deviceID = UUID()

    sut.presentFreshPairingFailure(.connectionFailed(deviceID: deviceID, underlying: BLEError.authenticationFailed))
    let prior = try #require(sut.connectionAlert.pairingFailure)
    #expect(prior.kind == .pinRejected)
    #expect(prior.deviceID == deviceID)
    #expect(sut.connectionAlert.isPresented == true)

    sut.presentConnectionFailure(message: "timeout")

    #expect(sut.connectionAlert == .connectionFailed(message: "timeout"))
    #expect(sut.connectionAlert.isPresented == true)
    #expect(sut.connectionAlert.pairingFailure == nil)
    #expect(sut.connectionAlert.title == L10n.Localizable.Alert.ConnectionFailed.title)
    #expect(sut.connectionAlert.message == "timeout")

    sut.dismissConnectionAlert()
    #expect(sut.connectionAlert == .none)
  }
}
