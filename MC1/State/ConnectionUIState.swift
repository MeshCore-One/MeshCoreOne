import Accessibility
import Foundation
import MC1Services

/// Manages connection-related UI state: status pills, sync activity, alerts, and pairing state.
@Observable
@MainActor
final class ConnectionUIState {
  private static let readyToastDuration: Duration = .seconds(2)
  private static let syncFailedPillDuration: Duration = .seconds(7)
  private static let disconnectedPillDelay: Duration = .seconds(1)
  private static let messageSyncPillDelay: Duration = .milliseconds(500)

  private let clock: any Clock<Duration>

  init(clock: (any Clock<Duration>)? = nil) {
    self.clock = clock ?? ContinuousClock()
  }

  // MARK: - Ready Toast

  /// Whether the "Ready" toast pill is visible (shown briefly after connection completes)
  private(set) var showReadyToast = false

  /// Task managing the ready toast visibility timer
  private var readyToastTask: Task<Void, Never>?

  // MARK: - Sync Failed Pill

  /// Whether the "Sync Failed" pill is visible
  private(set) var syncFailedPillVisible = false

  /// Task managing the pill visibility timer
  private var syncFailedPillTask: Task<Void, Never>?

  // MARK: - Disconnected Pill

  /// Whether the "Disconnected" pill is visible (shown after 1s delay)
  private(set) var disconnectedPillVisible = false

  /// Task managing the disconnected pill delay
  private var disconnectedPillTask: Task<Void, Never>?

  // MARK: - Sync Activity

  /// Counter for sync/settings operations (on-demand) - shows pill
  var syncActivityCount: Int = 0

  /// Current sync phase reported by SyncCoordinator callbacks.
  /// Used to defer non-essential settings reads during connect/sync.
  var currentSyncPhase: SyncPhase?

  private(set) var showMessageSyncPill = false
  private var messageSyncPillTask: Task<Void, Never>?

  // MARK: - Connection Alerts & Pairing

  private(set) var connectionAlert: ConnectionAlertState = .none

  /// Device ID that triggered "connected to other app" warning - alert shown when non-nil
  var otherAppWarningDeviceID: UUID?

  /// User-initiated connect in flight (scan, retry, simulator).
  /// Distinct from `isPairingInProgress` and `isPairingFlowActive`.
  var isBusy = false
  private var connectionActionID: UUID?

  /// Whether the device's node storage is full (set by 0x90 push, cleared on delete/overwrite)
  var isNodeStorageFull = false

  /// Task consuming `AdvertisementService.events()` for storage-full state.
  /// Re-subscribed per connection in `wireCallbacks`; cancelled on disconnect.
  private var nodeStorageEventsTask: Task<Void, Never>?

  /// Task consuming `ContactService.events()` for node-deletion events.
  /// Re-subscribed per connection in `wireCallbacks`; cancelled on disconnect.
  private var nodeDeletedEventsTask: Task<Void, Never>?

  /// ASK-authorized radios with no `Device` row. Non-nil presents `SystemPairingSetupSheet`.
  var pendingSystemPairingSetup: SystemPairingSetupPrompt?

  /// ASK leftovers to present after `DeviceSelectionSheet` has left the hierarchy.
  var queuedSystemPairingSetup: SystemPairingSetupPrompt?

  /// Saved connection to start after device selection leaves the hierarchy.
  var queuedSavedDeviceConnection: (device: DeviceDTO, target: SavedDeviceConnectTarget)?

  /// When true, dismissing device selection starts a fresh scan instead of presenting queued setup.
  var queuedDeviceScanAfterSelectionDismiss = false

  /// When false, the app cannot drop the OS Bluetooth bond, so auth-failure
  /// copy tells the user to forget the radio in System Settings.
  var hasSystemPairingRegistry = true

  // MARK: - Device Selection Handoff

  func queueSavedDeviceConnection(_ device: DeviceDTO, target: SavedDeviceConnectTarget) {
    queuedDeviceScanAfterSelectionDismiss = false
    queuedSystemPairingSetup = nil
    queuedSavedDeviceConnection = (device, target)
  }

  func queueDeviceScan() {
    queuedSavedDeviceConnection = nil
    queuedSystemPairingSetup = nil
    queuedDeviceScanAfterSelectionDismiss = true
  }

  func queueSystemPairingSetup(_ prompt: SystemPairingSetupPrompt) {
    queuedSavedDeviceConnection = nil
    queuedDeviceScanAfterSelectionDismiss = false
    queuedSystemPairingSetup = prompt
  }

  func beginConnectionAction() -> UUID {
    let id = UUID()
    connectionActionID = id
    isBusy = true
    return id
  }

  func isCurrentConnectionAction(_ id: UUID) -> Bool {
    connectionActionID == id
  }

  @discardableResult
  func finishConnectionAction(_ id: UUID) -> Bool {
    guard isCurrentConnectionAction(id) else { return false }
    connectionActionID = nil
    isBusy = false
    return true
  }

  // MARK: - Ready Toast Methods

  /// Shows "Ready" toast pill for 2 seconds
  func showReadyToastBriefly() {
    hideMessageSyncPill()
    readyToastTask?.cancel()
    showReadyToast = true

    readyToastTask = Task { [clock] in
      try? await clock.sleep(for: Self.readyToastDuration)
      guard !Task.isCancelled else { return }
      showReadyToast = false
    }
  }

  /// Hides the ready toast immediately (called on disconnect)
  func hideReadyToast() {
    readyToastTask?.cancel()
    readyToastTask = nil
    showReadyToast = false
  }

  // MARK: - Sync Failed Pill Methods

  /// Shows "Sync Failed" pill for 7 seconds with VoiceOver announcement
  func showSyncFailedPill() {
    hideMessageSyncPill()
    syncFailedPillTask?.cancel()
    syncFailedPillVisible = true

    announceConnectionState(L10n.Localizable.Accessibility.Connection.syncFailedDisconnecting)

    syncFailedPillTask = Task { [clock] in
      try? await clock.sleep(for: Self.syncFailedPillDuration)
      guard !Task.isCancelled else { return }
      syncFailedPillVisible = false
    }
  }

  /// Hides the sync failed pill immediately (called when resync succeeds)
  func hideSyncFailedPill() {
    syncFailedPillTask?.cancel()
    syncFailedPillTask = nil
    syncFailedPillVisible = false
  }

  // MARK: - Disconnected Pill Methods

  /// Updates disconnected pill visibility based on connection state.
  /// Called when connectionState changes or on app launch.
  func updateDisconnectedPillState(
    connectionState: MC1Services.DeviceConnectionState,
    lastConnectedDeviceID: UUID?,
    shouldSuppressDisconnectedPill: Bool
  ) {
    disconnectedPillTask?.cancel()

    guard connectionState == .disconnected,
          lastConnectedDeviceID != nil,
          !shouldSuppressDisconnectedPill else {
      disconnectedPillVisible = false
      return
    }

    disconnectedPillTask = Task { [clock] in
      try? await clock.sleep(for: Self.disconnectedPillDelay)
      guard !Task.isCancelled else { return }
      disconnectedPillVisible = true
    }
  }

  /// Hides disconnected pill immediately (called when connection starts)
  func hideDisconnectedPill() {
    disconnectedPillTask?.cancel()
    disconnectedPillTask = nil
    disconnectedPillVisible = false
  }

  // MARK: - Activity Tracking

  func beginSyncActivity() {
    syncActivityCount += 1
  }

  func resetSyncState() {
    syncActivityCount = 0
    currentSyncPhase = nil
    hideMessageSyncPill()
    hideReadyToast()
  }

  private func updateSyncPhase(
    _ phase: SyncPhase?,
    connectionManager: ConnectionManager,
    context: ConnectionCallbackContext
  ) {
    currentSyncPhase = phase
    guard phase == .messages, !syncFailedPillVisible,
          connectionManager.connectionState == .connected || connectionManager.connectionState == .syncing else {
      hideMessageSyncPill()
      return
    }
    // Repeated phase updates keep the original deadline so they cannot postpone the label.
    guard messageSyncPillTask == nil, !showMessageSyncPill else { return }
    messageSyncPillTask = Task { [weak self, weak connectionManager, clock] in
      try? await clock.sleep(for: Self.messageSyncPillDelay)
      guard !Task.isCancelled, let self, let connectionManager,
            context.isCurrent(connectionManager),
            currentSyncPhase == .messages, !syncFailedPillVisible,
            connectionManager.connectionState == .connected || connectionManager.connectionState == .syncing else { return }
      showMessageSyncPill = true
      messageSyncPillTask = nil
    }
  }

  private func hideMessageSyncPill() {
    messageSyncPillTask?.cancel()
    messageSyncPillTask = nil
    showMessageSyncPill = false
  }

  func endSyncActivity(succeeded: Bool = false, connectionState: DeviceConnectionState = .disconnected) {
    // Disconnect and the sync error path can both end the same activity.
    guard syncActivityCount > 0 else { return }
    syncActivityCount -= 1
    if syncActivityCount == 0, succeeded, connectionState == .ready {
      showReadyToastBriefly()
    }
  }

  // MARK: - Service Wiring

  /// Resets connection UI state when services become unavailable (disconnect).
  func handleDisconnect(
    connectionState: MC1Services.DeviceConnectionState,
    lastConnectedDeviceID: UUID?,
    shouldSuppressDisconnectedPill: Bool
  ) {
    announceConnectionState(L10n.Localizable.Accessibility.Connection.deviceConnectionLost)
    nodeStorageEventsTask?.cancel()
    nodeStorageEventsTask = nil
    nodeDeletedEventsTask?.cancel()
    nodeDeletedEventsTask = nil
    resetSyncState()
    isNodeStorageFull = false
    updateDisconnectedPillState(
      connectionState: connectionState,
      lastConnectedDeviceID: lastConnectedDeviceID,
      shouldSuppressDisconnectedPill: shouldSuppressDisconnectedPill
    )
  }

  /// Wires ConnectionUI-related callbacks on the sync coordinator and services.
  func wireCallbacks(
    snapshot: ConnectionSnapshot,
    connectionManager: ConnectionManager
  ) async {
    let context = ConnectionCallbackContext(snapshot)
    guard context.isCurrent(connectionManager) else { return }
    let syncCoordinator = snapshot.services.syncCoordinator
    let advertisementService = snapshot.services.advertisementService
    let contactService = snapshot.services.contactService
    hideDisconnectedPill()

    announceConnectionState(L10n.Localizable.Accessibility.Connection.deviceReconnected)

    // Activity tracks contacts/channels and on-demand work; phase identifies message catch-up.
    await syncCoordinator.setSyncActivityCallbacks(
      onStarted: { @MainActor [weak self, weak connectionManager] in
        guard let self, let connectionManager,
              context.isCurrent(connectionManager) else { return }
        beginSyncActivity()
      },
      onEnded: { @MainActor [weak self, weak connectionManager] succeeded in
        guard let self, let connectionManager,
              context.isCurrent(connectionManager) else { return }
        endSyncActivity(succeeded: succeeded, connectionState: connectionManager.connectionState)
      },
      onPhaseChanged: { @MainActor [weak self, weak connectionManager] phase in
        guard let self, let connectionManager,
              context.isCurrent(connectionManager) else { return }
        updateSyncPhase(phase, connectionManager: connectionManager, context: context)
      }
    )

    guard !Task.isCancelled, context.isCurrent(connectionManager) else { return }

    // Node storage full events (0x90 contactsFull or 0x8F contactDeleted push).
    // Subscribed synchronously so the registration is live before
    // onConnectionEstablished can emit storage events.
    nodeStorageEventsTask?.cancel()
    let advertisementEvents = advertisementService.events()
    nodeStorageEventsTask = Task { [weak self, weak connectionManager] in
      for await event in advertisementEvents {
        guard let self, let connectionManager, !Task.isCancelled, context.isCurrent(connectionManager) else { return }
        if case let .nodeStorageFullChanged(isFull) = event {
          isNodeStorageFull = isFull
        }
      }
    }

    // Node deleted events clear the storage-full flag when the user manually
    // deletes a node. Subscribed synchronously so the registration is live
    // before a delete can emit.
    nodeDeletedEventsTask?.cancel()
    let contactEvents = contactService.events()
    nodeDeletedEventsTask = Task { [weak self, weak connectionManager] in
      for await event in contactEvents {
        guard let self, let connectionManager, !Task.isCancelled, context.isCurrent(connectionManager) else { return }
        if case .nodeDeleted = event {
          isNodeStorageFull = false
        }
      }
    }
  }

  // MARK: - Accessibility

  /// Posts a VoiceOver announcement for connection state changes
  func announceConnectionState(_ message: String) {
    AccessibilityNotification.Announcement(message).post()
  }

  // MARK: - Connection Failure Routing

  func presentConnectionFailure(message: String?) {
    connectionAlert = .connectionFailed(message: message)
  }

  func presentSavedDeviceConnectFailure(deviceID: UUID, error: Error) {
    switch error {
    case BLEError.deviceConnectedToOtherApp:
      otherAppWarningDeviceID = deviceID
    case BLEError.authenticationFailed:
      presentPairingFailure(.connectionFailed(deviceID: deviceID, underlying: error))
    default:
      presentConnectionFailure(message: error.userFacingMessage)
    }
  }

  func presentFreshPairingFailure(_ error: PairingError) {
    guard case let .connectionFailed(deviceID, _) = error, error.isAuthenticationFailure else {
      presentPairingFailure(error)
      return
    }
    connectionAlert = .pairingFailed(
      PairingFailureAlert(
        deviceID: deviceID,
        kind: .pinRejected,
        message: pinRejectedMessage,
        episodeID: UUID()
      )
    )
  }

  func clearPairingFailure() {
    connectionAlert = .none
  }

  func clearPairingFailure(matching episodeID: UUID) {
    guard connectionAlert.pairingFailure?.episodeID == episodeID else { return }
    connectionAlert = .none
  }

  func dismissConnectionAlert() {
    switch connectionAlert {
    case .none, .connectionFailed:
      connectionAlert = .none
    case let .pairingFailed(failure, _):
      // Keep the episode across SwiftUI button-triggered dismissal until cancel or completion.
      connectionAlert = .pairingFailed(failure, isPresented: false)
    }
  }

  func presentPairingRemovalFailure(episodeID: UUID, message: String) {
    guard let failure = connectionAlert.pairingFailure, failure.episodeID == episodeID else { return }
    connectionAlert = .pairingFailed(
      PairingFailureAlert(
        deviceID: failure.deviceID,
        kind: failure.kind,
        message: message,
        episodeID: failure.episodeID
      )
    )
  }

  func presentPairingFailure(_ error: PairingError) {
    switch error {
    case let .connectionFailed(deviceID, _):
      let kind: PairingFailureKind
      let message: String
      if error.isAuthenticationFailure {
        kind = .authentication
        message = authenticationFailedMessage
      } else {
        kind = .transient
        message = L10n.Onboarding.DeviceScan.Error.connectionFailed
      }
      connectionAlert = .pairingFailed(
        PairingFailureAlert(
          deviceID: deviceID,
          kind: kind,
          message: message,
          episodeID: UUID()
        )
      )
    }
  }

  private var authenticationFailedMessage: String {
    hasSystemPairingRegistry
      ? L10n.Onboarding.DeviceScan.Error.authenticationFailed
      : L10n.Onboarding.DeviceScan.Error.authenticationFailedMac
  }

  private var pinRejectedMessage: String {
    hasSystemPairingRegistry
      ? L10n.Onboarding.DeviceScan.Error.pinRejected
      : L10n.Onboarding.DeviceScan.Error.pinRejectedMac
  }
}

enum ConnectionAlertState: Equatable {
  case none
  case connectionFailed(message: String?)
  case pairingFailed(PairingFailureAlert, isPresented: Bool = true)

  var isPresented: Bool {
    switch self {
    case .none:
      false
    case .connectionFailed:
      true
    case let .pairingFailed(_, isPresented):
      isPresented
    }
  }

  var title: String {
    switch self {
    case .none, .connectionFailed:
      L10n.Localizable.Alert.ConnectionFailed.title
    case let .pairingFailed(failure, _):
      failure.title
    }
  }

  var message: String {
    switch self {
    case .none:
      L10n.Localizable.Alert.ConnectionFailed.defaultMessage
    case let .connectionFailed(message):
      message ?? L10n.Localizable.Alert.ConnectionFailed.defaultMessage
    case let .pairingFailed(failure, _):
      failure.message
    }
  }

  var pairingFailure: PairingFailureAlert? {
    guard case let .pairingFailed(failure, _) = self else { return nil }
    return failure
  }
}

struct PairingFailureAlert: Equatable {
  let deviceID: UUID
  let kind: PairingFailureKind
  let message: String
  let episodeID: UUID

  var title: String {
    switch kind {
    case .authentication, .pinRejected:
      L10n.Localizable.Alert.PairingFailed.title
    case .transient:
      L10n.Localizable.Alert.ConnectionFailed.title
    }
  }
}

enum PairingFailureKind: Equatable {
  case authentication
  case pinRejected
  case transient
}
