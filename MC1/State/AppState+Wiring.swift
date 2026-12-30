import Foundation
import MC1Services

private let discoverTraceLogger = PersistentLogger(subsystem: "com.mc1", category: "discover-trace")

// MARK: - Service Wiring Helpers

extension AppState {
  func wireChannelSlotOccupantChanges(host: RustRuntimeHost) {
    channelSlotOccupantsTask?.cancel()
    let changes = host.channelService.slotOccupantChanges()
    channelSlotOccupantsTask = Task { [weak self] in
      for await (radioID, indices) in changes {
        guard let self, !Task.isCancelled else { return }
        await handleChannelSlotOccupantChanged(radioID: radioID, indices: indices)
      }
    }
  }

  /// Consume the sync coordinator's data event stream for SwiftUI observation
  /// (actors don't participate in SwiftUI's observation system).
  /// Message events are ignored here; `MessageEventDispatcher` owns them.
  func wireSyncDataEvents(snapshot: ConnectionSnapshot) {
    let store = connectionManager.persistenceStore
    wireSyncDataEvents(snapshot: snapshot, nodesContactExists: { id in
      try await store.fetchContact(id: id) != nil
    })
  }

  func wireSyncDataEvents(
    snapshot: ConnectionSnapshot,
    nodesContactExists: @escaping @MainActor (UUID) async throws -> Bool
  ) {
    let context = ConnectionCallbackContext(snapshot)
    let services = snapshot.services
    guard context.isCurrent(connectionManager) else { return }
    syncDataEventsTask?.cancel()
    let events = services.syncCoordinator.dataEvents()
    let generation = snapshot.generation
    syncDataEventsTask = Task { [weak self] in
      for await event in events {
        guard let self, !Task.isCancelled, context.isCurrent(connectionManager) else { return }
        switch event {
        case .contactsChanged:
          noteContactsChanged()
          await invalidateMissingNodesContact(from: generation, contactExists: nodesContactExists)
        case .conversationsChanged:
          refreshConversations()
        case .directMessageReceived, .channelMessageReceived, .roomMessageReceived, .reactionReceived:
          break
        }
      }
    }
  }

  /// Consume settings service event stream.
  /// Updates connectedDevice when settings are changed via SettingsService.
  func wireSettingsEventStream(snapshot: ConnectionSnapshot) async {
    let context = ConnectionCallbackContext(snapshot)
    let services = snapshot.services
    guard context.isCurrent(connectionManager) else { return }
    let events = await services.host.settingsService.events()
    guard !Task.isCancelled, context.isCurrent(connectionManager) else { return }
    settingsEventsTask?.cancel()
    settingsEventsTask = Task { [weak self] in
      for await event in events {
        guard let self, !Task.isCancelled, context.isCurrent(connectionManager) else { return }
        switch event {
        case .nameUpdated, .coordinatesUpdated, .deviceObserved, .radioUpdated,
             .txPowerUpdated, .otherParamsUpdated, .clientRepeatUpdated,
             .pathHashModeUpdated, .defaultFloodScopeUpdated:
          await self.connectionManager.refreshPublishedDevice(from: services)
        case let .autoAddConfigUpdated(config):
          await self.connectionManager.refreshPublishedDevice(from: services)
          if config.bitmask & AutoAddConfig.overwriteOldestBit != 0 {
            self.connectionUI.isNodeStorageFull = false
          }
        }
      }
    }
  }

  /// Wire device update and contact change callbacks.
  /// Updates connectedDevice when local device settings (like OCV) are changed via DeviceService,
  /// and handles contact updates/deletions for real-time Discover page updates.
  func wireDeviceUpdateCallbacks(snapshot: ConnectionSnapshot) async {
    let context = ConnectionCallbackContext(snapshot)
    let services = snapshot.services
    guard context.isCurrent(connectionManager) else { return }
    await services.deviceService.setDeviceUpdateCallback { [weak self] deviceDTO in
      await MainActor.run {
        guard let self, context.isCurrent(self.connectionManager) else { return }
        self.connectionManager.updateDevice(with: deviceDTO)
      }
    }

    guard !Task.isCancelled, context.isCurrent(connectionManager) else { return }

    // Scope Discover updates and committed deletions to the current connection and radio.
    advertisementEventsTask?.cancel()
    let advertisementEvents = services.host.advertisementService.events(radioID: snapshot.device.radioID)
    let notificationService = services.notificationService
    advertisementEventsTask = Task { [weak self] in
      for await event in advertisementEvents {
        guard let self, !Task.isCancelled, context.isCurrent(connectionManager) else { return }
        switch event {
        case let .contactUpdated(contact, scope):
          if let contact, let scope {
            let store = connectionManager.persistenceStore
            guard await (try? store.currentDirectMessageContact(contact, scope: scope)) != nil,
                  scope.isCurrent else { continue }
            guard !Task.isCancelled, context.isCurrent(connectionManager) else { return }
          }
          noteContactsChanged()
          discoverTraceLogger.debug("B4 contactUpdated bump contactsVersion=\(contactsVersion)")
        case .conversationsChanged:
          refreshConversations()
        case let .contactDeletedCleanup(contactIDs):
          if let selected = navigation.nodesSelection?.contact, contactIDs.contains(selected.id) {
            navigation.clearSelectedContact(matching: selected.id)
          }
          if !contactIDs.isEmpty {
            notificationService.scheduleBadgeUpdate { [weak self] in
              guard let self else { return false }
              return context.isCurrent(connectionManager)
            }
          }
        case .newContactDiscovered, .nodeStorageFullChanged, .orphanDirectMessagesAdopted:
          // The paired .conversationsChanged already refreshes the list; the
          // banner and badge are handled by the SyncCoordinator consumer.
          break
        }
      }
    }
  }

  /// Wire the message event streams. Delegates to `MessageEventDispatcher`,
  /// which subscribes to the service event streams and fans them out to
  /// `messageEventStream` and `sessionStateChangeCount`.
  func wireMessageEvents(snapshot: ConnectionSnapshot) {
    guard connectionManager.isCurrent(snapshot) else { return }
    messageEventDispatcher.wire(snapshot: snapshot)
  }

  /// Wire Live Activity callbacks for RX freshness, battery, and connection lifecycle.
  func wireLiveActivityCallbacks(snapshot: ConnectionSnapshot) async {
    let context = ConnectionCallbackContext(snapshot)
    let services = snapshot.services
    guard context.isCurrent(connectionManager) else { return }

    batteryMonitor.onBatteryChanged = { [weak self] battery in
      Task { @MainActor [weak self] in
        guard let self, context.isCurrent(connectionManager) else { return }
        await liveActivityManager.handleBatteryChanged(battery: battery)
      }
    }

    let device = snapshot.device
    let ocvArray = batteryMonitor.activeBatteryOCVArray(for: device)

    guard !Task.isCancelled, context.isCurrent(connectionManager) else { return }
    await liveActivityManager.handleConnectionReady(
      device: device,
      ocvArray: ocvArray,
      unreadCount: { [weak self] in
        await self?.totalUnreadCount(from: services) ?? 0
      },
      failedSends: { [weak self] in
        await self?.unseenFailedSends(from: services)
      },
      isCurrent: { [weak self] in
        guard let self else { return false }
        return context.isCurrent(connectionManager)
      }
    )
    guard !Task.isCancelled, context.isCurrent(connectionManager) else { return }
  }

  func wireRxLogMonitor(snapshot: ConnectionSnapshot) {
    let context = ConnectionCallbackContext(snapshot)
    guard context.isCurrent(connectionManager) else { return }
    if rxLogEventsTask != nil, rxLogEventsSubscriptionGeneration == snapshot.generation {
      return
    }
    cancelRxLogLiveActivitySubscription()
    let services = snapshot.services
    let device = snapshot.device
    let liveActivityManager = liveActivityManager
    let batteryMonitor = batteryMonitor
    rxLogEventsSubscriptionGeneration = snapshot.generation
    let rxPulses = services.host.rxLogService.pulseStream()
    let performBatteryFetch: @MainActor @Sendable () async -> Void = {
      await batteryMonitor.fetchDeviceBattery(services: services, device: device)
    }
    rxLogEventsTask = Self.makeRxLogMonitorTask(
      rxPulses: rxPulses,
      liveActivityManager: liveActivityManager,
      batteryMonitor: batteryMonitor,
      performBatteryFetch: performBatteryFetch
    )
  }

  private nonisolated static func makeRxLogMonitorTask(
    rxPulses: AsyncStream<RxPacketPulse>,
    liveActivityManager: LiveActivityManager,
    batteryMonitor: BatteryMonitor,
    performBatteryFetch: @escaping @MainActor @Sendable () async -> Void
  ) -> Task<Void, Never> {
    Task(priority: .utility) {
      for await _ in rxPulses {
        guard !Task.isCancelled else { return }
        liveActivityManager.recordPacketFromRxLog()
        batteryMonitor.requestOverdueBackgroundFetch(perform: performBatteryFetch)
      }
    }
  }

  func cancelRxLogLiveActivitySubscription() {
    rxLogEventsTask?.cancel()
    rxLogEventsTask = nil
    rxLogEventsSubscriptionGeneration = nil
  }

  /// `Activity.request` only succeeds in the foreground, so a `startActivity`
  /// triggered from background (e.g. BLE auto-reconnect after the disconnect
  /// grace timer fired) throws and leaves `currentActivity` nil. iOS may also
  /// end an activity from background — 8-hour active cap, 12-hour total, or
  /// memory pressure — in which case the `.dismissed` branch in
  /// `validateActivityState` clears the reference without restarting. Both
  /// leave the radio connected with no LA on screen.
  func restartLiveActivityIfMissing() async {
    guard connectionState.isConnected,
          liveActivityManager.isEnabled,
          !liveActivityManager.hasActiveActivity,
          let snapshot = connectionManager.currentConnection,
          connectionManager.isCurrent(snapshot) else { return }
    let device = snapshot.device
    let services = snapshot.services
    let context = ConnectionCallbackContext(snapshot)

    let ocvArray = batteryMonitor.activeBatteryOCVArray(for: device)
    guard connectionManager.isCurrent(snapshot) else { return }
    await liveActivityManager.handleConnectionReady(
      device: device,
      ocvArray: ocvArray,
      unreadCount: { [weak self] in
        await self?.totalUnreadCount(from: services) ?? 0
      },
      failedSends: { [weak self] in
        await self?.unseenFailedSends(from: services)
      },
      isCurrent: { [weak self] in
        guard let self else { return false }
        return context.isCurrent(connectionManager)
      }
    )
  }

  func totalUnreadCount(from services: ServiceContainer) async -> Int {
    guard let radioID = currentRadioID else { return 0 }
    return await conversationUnreadOperations.read(services.dataStore, radioID)
  }

  func unseenFailedSends(from services: ServiceContainer) async -> FailedSendSummary? {
    guard let radioID = currentRadioID,
          let keys = try? await services.dataStore.fetchFailedSendConversationKeys(radioID: radioID),
          keys.unseenFailedDMCount > 0 else {
      return nil
    }
    return FailedSendSummary(
      count: keys.unseenFailedDMCount,
      repeatsHeard: keys.newestFailedDMRepeatsHeard,
      newestContactID: keys.newestFailedDMContactID
    )
  }
}
