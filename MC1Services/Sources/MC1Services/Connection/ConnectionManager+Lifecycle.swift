import Foundation

private enum ConnectionManagerActivationRegistry {
  @MainActor static var inFlight: [ObjectIdentifier: Task<Void, Never>] = [:]
}

public extension ConnectionManager {
  internal var activeConnectionAttemptDeviceID: UUID? {
    desiredRequest?.attempt?.identity.bluetoothPeripheralID ?? desiredRequest?.target.deviceID ?? activeBLERecovery?.deviceID
  }

  // MARK: - App Lifecycle

  /// Called when the app enters background. Pauses foreground-only BLE operations.
  func appDidEnterBackground() async {
    let transportName = switch currentTransportType {
    case .bluetooth: "bluetooth"
    case .wifi: "wifi"
    case nil: "none"
    }
    logger.info(
      "[BLE] Lifecycle transition: entering background, " +
        "transport: \(transportName), " +
        "connectionIntent: \(connectionIntent), " +
        "connectionState: \(String(describing: connectionState))"
    )
    await stateMachine.appDidEnterBackground()
    stopReconnectionWatchdog()
    let diagnostics = await stateMachine.linkDiagnostics
    let bleState = diagnostics.centralState
    let blePhase = diagnostics.phase
    logger.info(
      "[BLE] Lifecycle transition complete: backgrounded, " +
        "bleState: \(bleState), " +
        "blePhase: \(blePhase)"
    )
  }

  /// Called when the app becomes active. Reconciles BLE state and restarts
  /// foreground operations.
  func appDidBecomeActive() async {
    let transportName = switch currentTransportType {
    case .bluetooth: "bluetooth"
    case .wifi: "wifi"
    case nil: "none"
    }
    logger.info(
      "[BLE] Lifecycle transition: becoming active, " +
        "transport: \(transportName), " +
        "connectionIntent: \(connectionIntent), " +
        "connectionState: \(String(describing: connectionState))"
    )
    await stateMachine.appDidBecomeActive()
    await checkBLEConnectionHealth()
    let diagnostics = await stateMachine.linkDiagnostics
    let bleState = diagnostics.centralState
    let blePhase = diagnostics.phase
    logger.info(
      "[BLE] Lifecycle transition complete: active health check finished, " +
        "connectionState: \(String(describing: connectionState)), " +
        "bleState: \(bleState), " +
        "blePhase: \(blePhase)"
    )

    guard currentTransportType == nil || currentTransportType == .bluetooth, connectionIntent.wantsConnection, connectionState == .disconnected else { return }

    if shouldDeferOpportunisticReconnect {
      logger.info("[BLE] ConnectionManager: not re-arming watchdog on foreground (pairing in progress)")
      return
    }

    if await stateMachine.isAutoReconnecting {
      logger.info("[BLE] ConnectionManager: not re-arming watchdog on foreground (iOS auto-reconnect in progress)")
      return
    }

    startReconnectionWatchdog()
    logger.info("[BLE] ConnectionManager: re-armed watchdog on foreground while disconnected")
  }

  func markAppActiveForLaunch() async {
    await stateMachine.appDidBecomeActive()
  }

  // MARK: - Activation

  func activate() async {
    let key = ObjectIdentifier(self)
    if let existing = ConnectionManagerActivationRegistry.inFlight[key] {
      await existing.value
      return
    }
    let task = Task { @MainActor in
      defer {
        ConnectionManagerActivationRegistry.inFlight.removeValue(forKey: key)
      }
      await performActivate()
    }
    ConnectionManagerActivationRegistry.inFlight[key] = task
    await task.value
  }

  private func performActivate() async {
    await persistenceStore.loadTextRules()
    if let host = rustHost {
      await pushRuntimePreferences(to: host, force: true)
    }

    let activationOwnerID = currentOwnerID
    await wireTransportHandlers()

    guard rustHost != nil else {
      logger.info("Deferring ConnectionManager activation until RustRuntimeHost is attached")
      return
    }

    let lastDeviceShort = lastConnectedDeviceID?.uuidString.prefix(8) ?? "none"
    let bleState = await stateMachine.linkDiagnostics.centralState
    logger.info("""
    Activating ConnectionManager - \
    connectionIntent: \(connectionIntent), \
    lastConnectedDeviceID: \(lastDeviceShort), \
    connectionState: \(String(describing: connectionState)), \
    bleState: \(bleState)
    """)

    guard currentOwnerID == activationOwnerID else { return }

    if desiredRequest != nil {
      guard connectionIntent.wantsConnection else { return }
      do {
        try await pairing.activate()
        Task { await resumePendingRadioErases(pairingReady: true) }
      } catch {
        logger.error("Failed to activate pairing session: \(RustErrorBridge.describeError(error))")
        await resumePendingRadioErases(pairingReady: false)
      }
      guard currentOwnerID == activationOwnerID else { return }
      await checkWiFiConnectionHealth()
      await checkBLEConnectionHealth()
      return
    }

    #if targetEnvironment(simulator)
      Task { await resumePendingRadioErases(pairingReady: true) }
      // Skip auto-reconnect if user explicitly disconnected
      if connectionIntent.isUserDisconnected {
        logger.info("Simulator: skipping auto-reconnect - user previously disconnected")
        return
      }
      // On simulator, skip ASK entirely and auto-reconnect to simulator device
      if let lastDeviceID = lastConnectedDeviceID,
         lastDeviceID == MockDataProvider.simulatorDeviceID {
        logger.info("Simulator: auto-reconnecting to mock device")
        connectionIntent = .wantsConnection
        do {
          try await simulatorConnect()
        } catch {
          logger.warning("Simulator auto-reconnect failed: \(RustErrorBridge.describeError(error))")
        }
        return
      }
      // Simulator doesn't support real BLE devices - show connection UI for simulator pairing
      return
    #else
      // Activate the pairing session early; on iOS this is AccessorySetupKit, required for
      // ASK events and iOS 26 state restoration. On macOS this is a no-op.
      do {
        try await pairing.activate()
        Task { await resumePendingRadioErases(pairingReady: true) }
      } catch {
        logger.error("Failed to activate pairing session: \(RustErrorBridge.describeError(error))")
        await resumePendingRadioErases(pairingReady: false)
      }

      // Skip auto-reconnect if user explicitly disconnected
      if connectionIntent.isUserDisconnected {
        logger.info("Skipping auto-reconnect: user previously disconnected")
        return
      }

      guard currentOwnerID == activationOwnerID else { return }

      // Auto-reconnect to last device if available
      healPoisonedLastDeviceIDIfNeeded()
      if lastConnectedRadioID != nil || lastConnectedDeviceID != nil {
        let lastDeviceID = lastConnectedDeviceID
        logger.info("Attempting auto-reconnect to last device: \(lastDeviceID?.uuidString ?? lastConnectedRadioID?.uuidString ?? "none")")
        connectionIntent = .wantsConnection
        let device: DeviceDTO? = if let lastRadioID = lastConnectedRadioID,
                                    let byRadio = try? await persistenceStore.fetchDevice(radioID: lastRadioID) {
          byRadio
        } else if let lastDeviceID {
          try? await persistenceStore.fetchDevice(bluetoothPeripheralID: lastDeviceID)
        } else {
          nil
        }
        guard currentOwnerID == activationOwnerID else { return }
        await reconnectLastUsedTransport(device: device, lastDeviceID: lastDeviceID)
      } else {
        logger.info("No last connected device - skipping auto-reconnect")
      }
    #endif
  }
}
