import Foundation

#if canImport(UIKit)
  import AccessorySetupKit
  import CoreBluetooth
  import os
  import UIKit

  /// Owns ASK session activation and native picker callbacks.
  @Observable
  @MainActor
  final class AccessorySetupKitService: DevicePairingService {
    private let logger = PersistentLogger(subsystem: "com.mc1", category: "AccessorySetupKit")

    private let requiresActiveSession: Bool
    private var session: ASAccessorySession?

    /// Previously paired accessories available after session activation
    private(set) var pairedAccessories: [ASAccessory] = []

    /// Whether the session is currently active
    private(set) var isSessionActive = false

    /// Delegate for accessory state changes
    weak var delegate: (any DevicePairingDelegate)?

    private var pickerState = AccessoryPickerState()

    private var activationWaiters: [CheckedContinuation<Void, Error>] = []

    /// Display items accumulated across `accessoryDiscovered` events and re-sent in full on
    /// each `updatePicker`. Keyed by the accessory, not `bluetoothIdentifier` (a discovery
    /// lacks one until it pairs); `AnyHashable` keeps the iOS 26.1 type off the property.
    private var discoveredDisplayItems: [AnyHashable: ASPickerDisplayItem] = [:]

    /// Product image rendered once per `showPicker` and reused by the discovery handler.
    private var currentProductImage: UIImage?

    /// Static label used on systems without filtered discovery and as the fallback when a
    /// discovered accessory advertises no local name. Mirrors `Settings.deviceInfo.defaultManufacturer`.
    private static let defaultAccessoryName = "MeshCore Device"

    init(requiresActiveSession: Bool = true) {
      self.requiresActiveSession = requiresActiveSession
    }

    // MARK: - DevicePairingService

    var registeredDeviceCount: Int {
      pairedAccessories.count
    }

    var hasSystemPairingRegistry: Bool {
      true
    }

    var supportsSystemRename: Bool {
      true
    }

    func activate() async throws {
      try await activateSession()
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
        if (error as? ASError)?.code == .userCancelled {
          throw DevicePairingError.cancelled
        }
        throw error
      }
    }

    func renameDevice(_ id: UUID) async throws {
      guard let accessory = accessory(for: id) else { return }
      try await renameAccessory(accessory)
    }

    func clearStaleRegistrations() async {
      for accessory in pairedAccessories {
        do {
          try await removeAccessory(accessory)
        } catch {
          logger.warning("Failed to remove stale accessory \(accessory.displayName): \(error.localizedDescription)")
        }
      }
    }

    // MARK: - Session Management

    func activateSession() async throws {
      if isSessionActive { return }

      try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
        activationWaiters.append(continuation)
        guard session == nil else { return }

        let newSession = ASAccessorySession()
        session = newSession

        newSession.activate(on: .main) { [weak self] event in
          guard let self, session === newSession else { return }
          handleEvent(event)

          if event.eventType == .activated {
            isSessionActive = true
            pairedAccessories = newSession.accessories
            logger.info("ASAccessorySession activated with \(pairedAccessories.count) accessories")
            resumeActivationWaiters(with: .success(()))
          } else if event.eventType == .invalidated {
            resumeActivationWaiters(with: .failure(AccessorySetupKitError.sessionInvalidated))
          }
        }
      }
    }

    private func resumeActivationWaiters(with result: Result<Void, Error>) {
      let waiters = activationWaiters
      activationWaiters.removeAll()
      for waiter in waiters {
        waiter.resume(with: result)
      }
    }

    /// Handle incoming ASK events
    /// Called directly from session's event handler closure
    private func handleEvent(_ event: ASAccessoryEvent) {
      switch event.eventType {
      case .activated:
        // Handled in activateSession continuation
        break

      case .invalidated:
        logger.error("ASAccessorySession invalidated")
        isSessionActive = false
        pairedAccessories = []
        // Release the invalidated session so the next activation can create a usable one.
        session = nil
        pickerState.invalidate()
        clearPickerDisplayItems()

      case .accessoryAdded:
        if let accessory = event.accessory {
          switch pickerState.accessoryAdded(bluetoothID: accessory.bluetoothIdentifier) {
          case .removeAccessory:
            logger.info("[ASK] Removing orphaned accessory after picker cancellation: \(accessory.displayName)")
            Task { [weak self] in
              guard let self else { return }
              do {
                try await removeAccessory(accessory)
              } catch {
                logger.warning("[ASK] Failed to remove orphaned accessory: \(error.localizedDescription)")
              }
            }
            return
          case .ignored:
            pairedAccessories = session?.accessories ?? []
            return
          case .selected, .unclaimed:
            break
          }

          pairedAccessories = session?.accessories ?? []
          logger.info("Accessory added: \(accessory.displayName)")
          logger.info(
            AccessorySetupKitLogFormatter.selectionMessage(
              accessoryName: accessory.displayName,
              bluetoothID: accessory.bluetoothIdentifier,
              elapsed: pickerElapsedTime
            )
          )
        }

      case .accessoryRemoved:
        if let accessory = event.accessory,
           let bluetoothID = accessory.bluetoothIdentifier {
          logger.info("Accessory removed: \(accessory.displayName)")
          pairedAccessories = session?.accessories ?? []
          // Notify delegate to clear stored state
          delegate?.devicePairing(self, didRemoveDeviceWithID: bluetoothID)
        }

      case .accessoryChanged:
        pairedAccessories = session?.accessories ?? []
        logger.info("Accessory changed")

      case .accessoryDiscovered:
        // Under filtered discovery (iOS 26.1+) the picker hands each match to us so we can
        // relabel it with the device's advertised name before it appears for selection.
        if #available(iOS 26.1, *), pickerState.attempt?.filteredDiscovery == true {
          handleDiscoveredAccessory(event.accessory)
        }

      case .pickerDidPresent:
        pickerState.didPresent()
        logger.info("Picker presented")

      case .pickerDidDismiss:
        let attempt = pickerState.dismiss()
        logger.info(
          AccessorySetupKitLogFormatter.dismissalMessage(
            outcome: attempt?.outcome?.rawValue ?? "cancelled",
            pairedCount: pairedAccessories.count,
            elapsed: attempt.map { Date().timeIntervalSince($0.presentedAt) },
            filteredDiscovery: attempt?.filteredDiscovery ?? false
          )
        )
        clearPickerDisplayItems()

      case .pickerSetupBridging:
        logger.info("Picker bridging...")

      case .pickerSetupPairing:
        logger.info("User entering PIN...")

      case .pickerSetupFailed:
        if let error = event.error {
          pickerState.didPresent()
          logger.error("Pairing failed: \(error.localizedDescription)")

          if let accessory = event.accessory,
             let bluetoothID = accessory.bluetoothIdentifier {
            logger.info("Cleaning up failed pairing for \(accessory.displayName)")

            delegate?.devicePairing(self, didFailPairingForDeviceWithID: bluetoothID)

            if pairedAccessories.contains(where: { $0.bluetoothIdentifier == bluetoothID }) {
              Task {
                do {
                  try await self.removeAccessory(accessory)
                  self.logger.info("Removed failed accessory from ASK")
                } catch {
                  self.logger.warning("Failed to remove accessory from ASK: \(error.localizedDescription)")
                }
              }
            }
          }

          if let attemptID = pickerState.attempt?.id {
            pickerState.fail(
              AccessorySetupKitError.pairingFailed(error.localizedDescription),
              attemptID: attemptID
            )
          }
        }

      case .pickerSetupRename:
        logger.info("Picker rename step")

      case .migrationComplete:
        logger.info("Migration complete")

      case .unknown:
        // Explicit handling per Apple sample code
        logger.info("Received unknown event type")

      @unknown default:
        // Reserve for future event types
        logger.warning("Received future event type: \(String(describing: event.eventType))")
      }
    }

    /// Show the accessory picker for new device pairing
    /// - Returns: The Bluetooth identifier (UUID) for the paired device
    func showPicker() async throws -> UUID {
      guard let session else {
        throw AccessorySetupKitError.sessionNotActive
      }

      guard !pickerState.isActive else {
        throw AccessorySetupKitError.pickerAlreadyActive
      }

      discoveredDisplayItems.removeAll()
      var usedFilteredDiscovery = false

      if #available(iOS 26.1, *), AccessorySetupKitDiscoveryCriteria.usesFilteredDiscovery {
        let settings = session.pickerDisplaySettings ?? ASPickerDisplaySettings()
        settings.options.insert(.filterDiscoveryResults)
        session.pickerDisplaySettings = settings
        usedFilteredDiscovery = true
      } else if #available(iOS 26.0, *) {
        if session.pickerDisplaySettings == nil {
          session.pickerDisplaySettings = ASPickerDisplaySettings()
        }
      }

      let productImage = createGenericProductImage()
      currentProductImage = productImage
      let displayItems = makePickerDisplayItems(productImage: productImage)
      let attemptID = UUID()
      logger.info(
        """
        [ASK] Presenting picker on iOS \(currentOSVersion), \
        sessionActive: \(isSessionActive), \
        pairedCount: \(pairedAccessories.count), \
        displayItems: \(displayItems.count), \
        filteredDiscovery: \(usedFilteredDiscovery), \
        serviceUUID: \(AccessorySetupKitDiscoveryCriteria.bluetoothServiceUUID)
        """
      )

      return try await withTaskCancellationHandler {
        try await withCheckedThrowingContinuation { continuation in
          guard !Task.isCancelled else {
            continuation.resume(throwing: CancellationError())
            return
          }
          guard pickerState.begin(
            id: attemptID,
            presentedAt: Date(),
            filteredDiscovery: usedFilteredDiscovery,
            continuation: continuation
          ) else { return }

          session.showPicker(for: displayItems) { [weak self] error in
            guard let error else { return }
            Task { @MainActor [weak self] in
              guard let self, self.pickerState.attempt?.id == attemptID else { return }
              self.handlePickerError(error, attemptID: attemptID)
            }
          }
        }
      } onCancel: { [weak self] in
        Task { @MainActor in
          self?.handlePickerCancellation(attemptID: attemptID)
        }
      }
    }

    private func handlePickerCancellation(attemptID: UUID) {
      guard pickerState.attempt?.id == attemptID else { return }
      pickerState.cancel(attemptID: attemptID)
      logger.warning("[ASK] Picker cancelled programmatically; awaiting Task unwound")
    }

    private func handlePickerError(_ error: Error?, attemptID: UUID) {
      guard let error, pickerState.attempt?.id == attemptID else { return }
      logger.error("Picker error: \(error.localizedDescription)")
      let mappedError: AccessorySetupKitError
      if let error = error as? ASError {
        switch error.code {
        case .pickerRestricted:
          mappedError = .pickerRestricted
        case .pickerAlreadyActive:
          mappedError = .pickerAlreadyActive
        case .userCancelled:
          return
        case .discoveryTimeout:
          mappedError = .discoveryTimeout
        case .connectionFailed:
          mappedError = .connectionFailed
        default:
          logger.error("Unexpected picker error code: \(error.code.rawValue)")
          mappedError = .connectionFailed
        }
      } else {
        mappedError = .pairingFailed(error.localizedDescription)
      }
      pickerState.fail(mappedError, attemptID: attemptID)
      if !pickerState.isActive {
        clearPickerDisplayItems()
      }
    }

    /// Remove an accessory from the system
    /// Note: iOS 26 shows a confirmation dialog to the user
    func removeAccessory(_ accessory: ASAccessory) async throws {
      guard let session else {
        throw AccessorySetupKitError.sessionNotActive
      }

      try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
        session.removeAccessory(accessory) { error in
          if let error {
            continuation.resume(throwing: error)
          } else {
            continuation.resume()
          }
        }
      }

      pairedAccessories = session.accessories
    }

    /// Shows the system rename sheet for an accessory
    /// - Parameter accessory: The accessory to rename
    func renameAccessory(_ accessory: ASAccessory) async throws {
      guard let session else {
        throw AccessorySetupKitError.sessionNotActive
      }

      try await session.renameAccessory(accessory)
      pairedAccessories = session.accessories
    }

    /// Find a paired accessory by its Bluetooth identifier
    func accessory(for bluetoothID: UUID) -> ASAccessory? {
      pairedAccessories.first { $0.bluetoothIdentifier == bluetoothID }
    }

    /// Invalidate the session
    func invalidateSession() {
      pickerState.invalidate()
      clearPickerDisplayItems()
      resumeActivationWaiters(with: .failure(AccessorySetupKitError.sessionInvalidated))
      session?.invalidate()
      session = nil
      isSessionActive = false
      pairedAccessories = []
    }

    // MARK: - Private Helpers

    private var currentOSVersion: String {
      let version = ProcessInfo.processInfo.operatingSystemVersion
      return "\(version.majorVersion).\(version.minorVersion).\(version.patchVersion)"
    }

    private var pickerElapsedTime: TimeInterval? {
      pickerState.attempt.map { Date().timeIntervalSince($0.presentedAt) }
    }

    private func clearPickerDisplayItems() {
      discoveredDisplayItems.removeAll()
      currentProductImage = nil
    }

    private func makePickerDisplayItems(productImage: UIImage) -> [ASPickerDisplayItem] {
      let descriptor = ASDiscoveryDescriptor()
      descriptor.bluetoothServiceUUID = CBUUID(
        string: AccessorySetupKitDiscoveryCriteria.bluetoothServiceUUID
      )

      return [
        ASPickerDisplayItem(
          name: Self.defaultAccessoryName,
          productImage: productImage,
          descriptor: descriptor
        )
      ]
    }

    /// Relabels a filtered-discovery match with its advertised BLE name, falling back to
    /// `defaultAccessoryName` when the advertisement carries no usable local name.
    @available(iOS 26.1, *)
    private func handleDiscoveredAccessory(_ accessory: ASAccessory?) {
      guard let session,
            let discovered = accessory as? ASDiscoveredAccessory else { return }

      let advertisedName = (discovered.bluetoothAdvertisementData?[CBAdvertisementDataLocalNameKey] as? String)?
        .trimmingCharacters(in: .whitespacesAndNewlines)
      let name = advertisedName.flatMap { $0.isEmpty ? nil : $0 } ?? Self.defaultAccessoryName
      let productImage = currentProductImage ?? createGenericProductImage()

      logger.info("[ASK] Discovered accessory '\(name)', RSSI: \(discovered.bluetoothRSSI.map(String.init) ?? "n/a")")

      discoveredDisplayItems[AnyHashable(discovered)] = ASDiscoveredDisplayItem(
        name: name,
        productImage: productImage,
        accessory: discovered
      )

      let items = discoveredDisplayItems.values.compactMap { $0 as? ASDiscoveredDisplayItem }
      logger.info("[ASK] updatePicker with \(items.count) discovered item(s)")
      session.updatePicker(showing: items) { [weak self] error in
        guard let error else { return }
        Task { @MainActor [weak self] in
          self?.logger.warning("[ASK] updatePicker failed: \(error.localizedDescription)")
        }
      }
    }

    /// Uses a generic image because the radio model is unknown until CMD_DEVICE_QUERY.
    private func createGenericProductImage() -> UIImage {
      let size = CGSize(width: 180, height: 120)
      let renderer = UIGraphicsImageRenderer(size: size)

      return renderer.image { context in
        // Transparent background (required for light/dark mode)
        UIColor.clear.setFill()
        context.fill(CGRect(origin: .zero, size: size))

        // Draw centered SF Symbol with padding for visual balance
        let config = UIImage.SymbolConfiguration(pointSize: 50, weight: .regular)
        guard let symbol = UIImage(systemName: "antenna.radiowaves.left.and.right", withConfiguration: config)?
          .withTintColor(.systemBlue, renderingMode: .alwaysOriginal) else { return }

        let symbolSize = symbol.size
        let origin = CGPoint(
          x: (size.width - symbolSize.width) / 2,
          y: (size.height - symbolSize.height) / 2
        )
        symbol.draw(at: origin)
      }
    }
  }

#endif

// MARK: - Picker State

@MainActor
struct AccessoryPickerState {
  struct Attempt {
    let id: UUID
    let presentedAt: Date
    let filteredDiscovery: Bool
    var hasPresented = false
    var outcome: Outcome?
  }

  enum Outcome: String {
    case selected
    case cancelledAfterSelection
    case orphanedAfterCancellation
  }

  enum SelectionDisposition {
    case selected
    case removeAccessory
    case unclaimed
    case ignored
  }

  private enum Phase {
    case idle
    case awaitingSelection(Attempt, CheckedContinuation<UUID, Error>)
    case callerCancelled(Attempt)
    case awaitingDismissal(Attempt, Settlement)
  }

  private enum Settlement {
    case selected
    case failed
    case cleanupRequested
  }

  private var phase: Phase = .idle

  var attempt: Attempt? {
    switch phase {
    case .idle: nil
    case let .awaitingSelection(attempt, _), let .callerCancelled(attempt), let .awaitingDismissal(attempt, _): attempt
    }
  }

  var isActive: Bool {
    attempt != nil
  }

  @discardableResult
  mutating func begin(
    id: UUID,
    presentedAt: Date,
    filteredDiscovery: Bool,
    continuation: CheckedContinuation<UUID, Error>
  ) -> Bool {
    guard !isActive else {
      continuation.resume(throwing: AccessorySetupKitError.pickerAlreadyActive)
      return false
    }
    let attempt = Attempt(id: id, presentedAt: presentedAt, filteredDiscovery: filteredDiscovery)
    phase = .awaitingSelection(attempt, continuation)
    return true
  }

  mutating func accessoryAdded(bluetoothID: UUID?) -> SelectionDisposition {
    switch phase {
    case .idle:
      return .unclaimed
    case let .awaitingSelection(attempt, continuation):
      var attempt = attempt
      attempt.outcome = .selected
      phase = .awaitingDismissal(attempt, .selected)
      if let bluetoothID {
        continuation.resume(returning: bluetoothID)
      } else {
        continuation.resume(throwing: AccessorySetupKitError.noBluetoothIdentifier)
      }
      return .selected
    case var .callerCancelled(attempt):
      attempt.outcome = .orphanedAfterCancellation
      phase = .awaitingDismissal(attempt, .cleanupRequested)
      return .removeAccessory
    case .awaitingDismissal:
      return .ignored
    }
  }

  mutating func cancel(attemptID: UUID) {
    guard attempt?.id == attemptID else { return }
    switch phase {
    case let .awaitingSelection(attempt, continuation):
      phase = .callerCancelled(attempt)
      continuation.resume(throwing: CancellationError())
    case let .awaitingDismissal(pending, settlement):
      var attempt = pending
      switch settlement {
      case .selected:
        attempt.outcome = .cancelledAfterSelection
        phase = .awaitingDismissal(attempt, .selected)
      case .cleanupRequested:
        break
      case .failed:
        phase = .callerCancelled(attempt)
      }
    case .idle, .callerCancelled:
      break
    }
  }

  mutating func didPresent() {
    guard var attempt else { return }
    attempt.hasPresented = true
    switch phase {
    case let .awaitingSelection(_, continuation):
      phase = .awaitingSelection(attempt, continuation)
    case .callerCancelled:
      phase = .callerCancelled(attempt)
    case let .awaitingDismissal(_, settlement):
      phase = .awaitingDismissal(attempt, settlement)
    case .idle:
      break
    }
  }

  mutating func fail(_ error: AccessorySetupKitError, attemptID: UUID) {
    guard let attempt, attempt.id == attemptID else { return }
    switch phase {
    case .awaitingDismissal(_, .selected), .awaitingDismissal(_, .cleanupRequested):
      return
    default:
      break
    }
    let presentationRejected = switch error {
    case .pickerRestricted, .pickerAlreadyActive: true
    default: false
    }
    let previousPhase = phase
    if presentationRejected || !attempt.hasPresented {
      phase = .idle
    } else if case .callerCancelled = previousPhase {
      phase = .callerCancelled(attempt)
    } else {
      phase = .awaitingDismissal(attempt, .failed)
    }
    if case let .awaitingSelection(_, continuation) = previousPhase {
      continuation.resume(throwing: error)
    }
  }

  @discardableResult
  mutating func dismiss() -> Attempt? {
    let dismissedAttempt = attempt
    let previousPhase = phase
    phase = .idle
    if case let .awaitingSelection(_, continuation) = previousPhase {
      continuation.resume(throwing: AccessorySetupKitError.pickerDismissed)
    }
    return dismissedAttempt
  }

  mutating func invalidate() {
    let previousPhase = phase
    phase = .idle
    if case let .awaitingSelection(_, continuation) = previousPhase {
      continuation.resume(throwing: AccessorySetupKitError.sessionInvalidated)
    }
  }
}

// MARK: - Errors

public enum AccessorySetupKitError: LocalizedError, Sendable {
  case sessionNotActive
  case sessionInvalidated
  case pickerDismissed
  case pickerRestricted
  case pickerAlreadyActive
  case pairingFailed(String)
  case noBluetoothIdentifier
  case discoveryTimeout
  case connectionFailed

  public var errorDescription: String? {
    switch self {
    case .sessionNotActive:
      "Bluetooth is not ready. Please ensure Bluetooth is enabled and try again."
    case .sessionInvalidated:
      "Bluetooth session ended unexpectedly. Please restart the app."
    case .pickerDismissed:
      "Device selection was cancelled."
    case .pickerRestricted:
      "Cannot show device picker. Please check that Bluetooth is enabled, wait a moment, and try again."
    case .pickerAlreadyActive:
      "Device picker is already showing."
    case let .pairingFailed(reason):
      "Pairing failed: \(reason)"
    case .noBluetoothIdentifier:
      "Selected device does not support Bluetooth connection."
    case .discoveryTimeout:
      "No devices found. Make sure your device is powered on and nearby."
    case .connectionFailed:
      "Could not connect to the device. Please try again."
    }
  }
}

enum AccessorySetupKitDiscoveryCriteria {
  static let usesFilteredDiscovery = true
  static let bluetoothServiceUUID = BLEServiceUUID.nordicUART
}

enum AccessorySetupKitLogFormatter {
  static func selectionMessage(
    accessoryName: String,
    bluetoothID: UUID?,
    elapsed: TimeInterval?
  ) -> String {
    let identifier = bluetoothID?.uuidString ?? "none"
    return "[ASK] Selected accessory '\(accessoryName)' (id: \(identifier)) after \(durationSummary(elapsed))"
  }

  static func dismissalMessage(
    outcome: String,
    pairedCount: Int,
    elapsed: TimeInterval?,
    filteredDiscovery: Bool
  ) -> String {
    "[ASK] Picker dismissed after \(durationSummary(elapsed)) (outcome: \(outcome), filteredDiscovery: \(filteredDiscovery), pairedCount: \(pairedCount))"
  }

  private static func durationSummary(_ elapsed: TimeInterval?) -> String {
    guard let elapsed else { return "unknown" }
    return "\(elapsed.formatted(.number.precision(.fractionLength(1))))s"
  }
}
