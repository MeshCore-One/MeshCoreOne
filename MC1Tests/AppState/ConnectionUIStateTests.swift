import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Connection UI State Tests")
@MainActor
struct ConnectionUIStateTests {
  private func waitForClockPark(_ clock: TestClock) async throws {
    try await waitUntil("delay should park on the injected clock") {
      clock.sleeperCount == 1
    }
  }

  // MARK: - statusPillState Priority

  @Test
  func `statusPillState is hidden by default`() {
    let appState = AppState()
    #expect(appState.statusPillState == .hidden)
  }

  @Test
  func `Failed state takes priority over syncing`() {
    let appState = AppState()
    appState.connectionUI.beginSyncActivity()
    appState.connectionUI.showSyncFailedPill()

    #expect(appState.statusPillState == .failed(message: "Sync failed"))
  }

  @Test
  func `Ready toast takes priority over sync activity when usable`() async throws {
    let harness = try await ConnectedAppTestHarness()
    defer { Task { await harness.close() } }
    _ = try await harness.connect()
    let appState = harness.appState
    appState.connectionUI.showReadyToastBriefly()
    appState.connectionUI.beginSyncActivity()

    #expect(appState.statusPillState == .ready)
  }

  @Test
  func `Ready toast cannot show while disconnected`() {
    let appState = AppState()
    appState.connectionUI.showReadyToastBriefly()

    #expect(appState.statusPillState == .hidden)
  }

  @Test
  func `Multiple sync activities keep syncing state until all end`() {
    let appState = AppState()

    appState.connectionUI.beginSyncActivity()
    appState.connectionUI.beginSyncActivity()
    #expect(appState.statusPillState == .syncing)

    appState.connectionUI.endSyncActivity()
    #expect(appState.statusPillState == .syncing)

    appState.connectionUI.endSyncActivity()
    // After all sync activity ends, should not be syncing
    #expect(appState.statusPillState != .syncing)
  }

  // MARK: - Ready Toast

  @Test
  func `showReadyToastBriefly sets showReadyToast to true`() async throws {
    let harness = try await ConnectedAppTestHarness()
    defer { Task { await harness.close() } }
    _ = try await harness.connect()
    let appState = harness.appState

    appState.connectionUI.showReadyToastBriefly()

    #expect(appState.connectionUI.showReadyToast == true)
    #expect(appState.statusPillState == .ready)
  }

  @Test
  func `hideReadyToast immediately clears toast`() {
    let appState = AppState()
    appState.connectionUI.showReadyToastBriefly()
    #expect(appState.connectionUI.showReadyToast == true)

    appState.connectionUI.hideReadyToast()

    #expect(appState.connectionUI.showReadyToast == false)
    #expect(appState.statusPillState == .hidden)
  }

  @Test
  func `showReadyToastBriefly auto-hides after delay`() async throws {
    let clock = TestClock()
    let sut = ConnectionUIState(clock: clock)

    sut.showReadyToastBriefly()
    #expect(sut.showReadyToast == true)

    try await waitForClockPark(clock)
    clock.advance(by: .seconds(2))
    try await waitUntil("ready toast should hide after the delay") {
      sut.showReadyToast == false
    }
  }

  @Test
  func `Calling showReadyToastBriefly again resets the timer`() async throws {
    let clock = TestClock()
    let sut = ConnectionUIState(clock: clock)

    sut.showReadyToastBriefly()
    try await waitForClockPark(clock)
    clock.advance(by: .seconds(1.5))
    #expect(sut.showReadyToast == true)

    sut.showReadyToastBriefly()
    #expect(sut.showReadyToast == true)
    try await waitForClockPark(clock)
    clock.advance(by: .seconds(1))
    #expect(sut.showReadyToast == true)

    clock.advance(by: .seconds(1))
    try await waitUntil("reset toast delay should hide after the full duration") {
      sut.showReadyToast == false
    }
  }

  // MARK: - Sync Failed Pill

  @Test
  func `showSyncFailedPill sets visible flag`() {
    let appState = AppState()

    appState.connectionUI.showSyncFailedPill()

    #expect(appState.connectionUI.syncFailedPillVisible == true)
    #expect(appState.statusPillState == .failed(message: "Sync failed"))
  }

  @Test
  func `hideSyncFailedPill immediately clears pill`() {
    let appState = AppState()
    appState.connectionUI.showSyncFailedPill()

    appState.connectionUI.hideSyncFailedPill()

    #expect(appState.connectionUI.syncFailedPillVisible == false)
  }

  @Test
  func `showSyncFailedPill auto-hides after delay`() async throws {
    let clock = TestClock()
    let sut = ConnectionUIState(clock: clock)

    sut.showSyncFailedPill()
    #expect(sut.syncFailedPillVisible == true)

    try await waitForClockPark(clock)
    clock.advance(by: .seconds(7))
    try await waitUntil("sync-failed pill should hide after the delay") {
      sut.syncFailedPillVisible == false
    }
  }

  // MARK: - Disconnected Pill

  @Test
  func `disconnectedPillVisible is false by default`() {
    let appState = AppState()
    #expect(appState.connectionUI.disconnectedPillVisible == false)
  }

  // MARK: - canRunSettingsStartupReads

  @Test
  func `canRunSettingsStartupReads is false when disconnected`() {
    let appState = AppState()
    #expect(appState.canRunSettingsStartupReads == false)
  }

  // MARK: - UI State Defaults

  @Test
  func `Connection alert state defaults`() {
    let appState = AppState()
    #expect(appState.connectionUI.connectionAlert == .none)
    #expect(appState.connectionUI.otherAppWarningDeviceID == nil)
    #expect(appState.connectionUI.isBusy == false)
    #expect(appState.connectionUI.isNodeStorageFull == false)
  }

  // MARK: - presentPairingFailure / presentConnectionFailure

  @Test
  func `presentPairingFailure(auth) sets pairingFailureKind to .authentication`() throws {
    let sut = ConnectionUIState()
    let deviceID = UUID()
    sut.presentPairingFailure(.connectionFailed(deviceID: deviceID, underlying: BLEError.authenticationFailed))

    let failure = try #require(sut.connectionAlert.pairingFailure)
    #expect(failure.deviceID == deviceID)
    #expect(failure.kind == .authentication)
    #expect(sut.connectionAlert.title == L10n.Localizable.Alert.PairingFailed.title)
    #expect(sut.connectionAlert.isPresented == true)
  }

  @Test
  func `presentPairingFailure(transient) sets pairingFailureKind to .transient`() throws {
    let sut = ConnectionUIState()
    let deviceID = UUID()
    sut.presentPairingFailure(.connectionFailed(deviceID: deviceID, underlying: BLEError.connectionFailed("timeout")))

    let failure = try #require(sut.connectionAlert.pairingFailure)
    #expect(failure.deviceID == deviceID)
    #expect(failure.kind == .transient)
    #expect(sut.connectionAlert.title == L10n.Localizable.Alert.ConnectionFailed.title)
    #expect(sut.connectionAlert.isPresented == true)
  }

  @Test
  func `presentConnectionFailure clears pairingFailureKind set by a prior pairing failure`() throws {
    let sut = ConnectionUIState()
    let deviceID = UUID()
    sut.presentPairingFailure(.connectionFailed(deviceID: deviceID, underlying: BLEError.authenticationFailed))
    let prior = try #require(sut.connectionAlert.pairingFailure)
    #expect(prior.kind == .authentication)
    #expect(prior.deviceID == deviceID)
    #expect(sut.connectionAlert.isPresented == true)

    sut.presentConnectionFailure(message: "generic")

    #expect(sut.connectionAlert == .connectionFailed(message: "generic"))
    #expect(sut.connectionAlert.isPresented == true)
    #expect(sut.connectionAlert.pairingFailure == nil)
    #expect(sut.connectionAlert.title == L10n.Localizable.Alert.ConnectionFailed.title)
    #expect(sut.connectionAlert.message == "generic")

    sut.presentPairingRemovalFailure(episodeID: prior.episodeID, message: "removal error")
    #expect(sut.connectionAlert == .connectionFailed(message: "generic"))
    #expect(sut.connectionAlert.pairingFailure == nil)
  }

  // MARK: - handleDisconnect

  @Test
  func `handleDisconnect shows disconnected pill when device was paired`() async throws {
    let clock = TestClock()
    let sut = ConnectionUIState(clock: clock)

    sut.handleDisconnect(
      connectionState: .disconnected,
      lastConnectedDeviceID: UUID(),
      shouldSuppressDisconnectedPill: false
    )

    try await waitForClockPark(clock)
    #expect(sut.disconnectedPillVisible == false)
    clock.advance(by: .seconds(1))
    try await waitUntil("disconnected pill should show after the delay") {
      sut.disconnectedPillVisible == true
    }
  }

  @Test
  func `handleDisconnect does not show disconnected pill when suppressed`() {
    let sut = ConnectionUIState()

    sut.handleDisconnect(
      connectionState: .disconnected,
      lastConnectedDeviceID: UUID(),
      shouldSuppressDisconnectedPill: true
    )

    #expect(sut.disconnectedPillVisible == false)
  }

  @Test
  func `handleDisconnect does not show disconnected pill without paired device`() {
    let sut = ConnectionUIState()

    sut.handleDisconnect(
      connectionState: .disconnected,
      lastConnectedDeviceID: nil,
      shouldSuppressDisconnectedPill: false
    )

    #expect(sut.disconnectedPillVisible == false)
  }

  @Test
  func `handleDisconnect resets all state in a single call`() {
    let sut = ConnectionUIState()

    // Set up various dirty state
    sut.beginSyncActivity()
    sut.beginSyncActivity()
    sut.currentSyncPhase = .channels
    sut.isNodeStorageFull = true
    sut.showReadyToastBriefly()

    sut.handleDisconnect(
      connectionState: .disconnected,
      lastConnectedDeviceID: nil,
      shouldSuppressDisconnectedPill: false
    )

    #expect(sut.syncActivityCount == 0)
    #expect(sut.currentSyncPhase == nil)
    #expect(sut.isNodeStorageFull == false)
    #expect(sut.showReadyToast == false)
  }
}
