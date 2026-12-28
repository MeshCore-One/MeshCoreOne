import Foundation
import MC1Services

// MARK: - App Lifecycle

extension AppState {
  private enum BLELifecycleTransition {
    case enterBackground
    case becomeActive
  }

  @discardableResult
  private func enqueueBLELifecycleTransition(_ transition: BLELifecycleTransition) -> Task<Void, Never> {
    let priorTask = bleLifecycleTransitionTask
    let manager = connectionManager

    let transitionTask = Task { @MainActor in
      await priorTask?.value

      #if DEBUG
        switch transition {
        case .enterBackground:
          if let override = bleEnterBackgroundOverride {
            await override()
            return
          }
        case .becomeActive:
          if let override = bleBecomeActiveOverride {
            await override()
            return
          }
        }
      #endif

      switch transition {
      case .enterBackground:
        await manager.appDidEnterBackground()
      case .becomeActive:
        await manager.appDidBecomeActive()
      }
    }

    bleLifecycleTransitionTask = transitionTask
    return transitionTask
  }

  /// Called when app enters background
  func handleEnterBackground() {
    updateScenePhase(.background)
    meshSeqPlaybackController.stop()
    flushChatDrafts()
    chatPrewarmRefresher?.handleEnterBackground()

    liveActivityManager.handleEnterBackground()
    batteryMonitor.stop()
    if connectionState.isConnected {
      BatteryRefreshScheduler.scheduleIfNeeded()
    }

    // Stop room keepalives to save battery/bandwidth
    Task {
      await services?.remoteNodeService.stopAllKeepAlives()
    }

    // Queue BLE lifecycle transition so background/foreground hooks stay ordered.
    enqueueBLELifecycleTransition(.enterBackground)
  }

  /// Activates foreground-only services on cold active launch without running
  /// return-to-foreground transport reconciliation alongside `initialize()`.
  func prepareForegroundLaunch() async {
    updateScenePhase(.active)
    locationService.activateIfNeeded()
    offlineMapService.startNetworkMonitoringIfNeeded()
    activateStoreIfNeeded()
    offlineMapService.resumePendingPacksIfNeeded()
    await connectionManager.markAppActiveForLaunch()
  }

  /// Called when app returns to foreground
  func handleReturnToForeground() async {
    updateScenePhase(.active)
    locationService.activateIfNeeded()
    offlineMapService.startNetworkMonitoringIfNeeded()
    activateStoreIfNeeded()
    if storeState.service.loadState == .loaded {
      Task { await storeState.service.refreshEntitlements() }
    }
    connectionManager.clearSurfacedAuthenticationFailure()
    if let operation = freshPairingOperation,
       !connectionUI.isCurrentConnectionAction(operation.actionID)
       || (shouldCompleteFreshPairingOnForeground && operation.requestID != connectionManager.connectionRequestID) {
      finishFreshPairingOperation(operation.actionID)
    }
    await Task.yield()
    await DebugLogBuffer.shared?.flush()
    await connectionManager.rustHost?.appWillEnterForeground()

    // Refresh cached notification permission in case it changed in system Settings
    await services?.notificationService.checkAuthorizationStatus()

    // Update badge count from database
    services?.notificationService.scheduleBadgeUpdate()

    // Room keepalives are managed by RoomConversationView lifecycle
    // (started on view appear, stopped on disappear, restarted via scenePhase)

    // Reconcile transport state first (WiFi check + BLE lifecycle transition,
    // which internally fires checkBLEConnectionHealth) so any stale "connected"
    // state gets cleaned up via
    // handleConnectionLoss → onConnectionLost → liveActivityManager.handleConnectionLost
    // before the Live Activity tries to validate or restart.
    await connectionManager.checkWiFiConnectionHealth()
    await enqueueBLELifecycleTransition(.becomeActive).value

    resumeFreshPairingIfNeeded()

    tracePathViewModel?.expireWaitingRunIfDeadlinePassed()
    nodeDiscoveryViewModel?.expireScanIfDeadlinePassed()

    liveActivityManager.handleReturnToForeground()
    await liveActivityManager.validateActivityState()
    await restartLiveActivityIfMissing()

    // Check for missed battery thresholds and restart polling if connected
    if let services {
      await batteryMonitor.checkMissedBatteryThreshold(device: connectedDevice, services: services)
      batteryMonitor.startRefreshLoop(services: services, device: connectedDevice)
    }

    if connectionState == .ready, let currentServices = services {
      let shouldPublish = cleanRecipientServiceID == ObjectIdentifier(currentServices)
      performStaleNodeCleanup(publishRecipients: shouldPublish)
    }

    offlineMapService.resumePendingPacksIfNeeded()
  }

  func handleBackgroundBatteryRefresh() async {
    guard connectionState.isConnected,
          let snapshot = connectionManager.currentConnection,
          connectionManager.isCurrent(snapshot) else { return }
    if !isInForeground {
      BatteryRefreshScheduler.scheduleIfNeeded()
    }
    await batteryMonitor.fetchBatteryIfOverdue(
      services: snapshot.services,
      device: snapshot.device
    )
  }
}
