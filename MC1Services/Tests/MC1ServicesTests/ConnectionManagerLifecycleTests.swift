import Foundation
import MC1FFIBindings
@testable import MC1Services
import Synchronization
import Testing

@Suite("ConnectionManager Lifecycle & Transport Establishment", .timeLimit(.minutes(1)))
@MainActor
struct ConnectionManagerLifecycleTests {
  private enum LifecycleStep: Equatable, Sendable {
    case state(DeviceConnectionState)
    case connectionReady(UUID)
    case becameUsable(UUID)
    case deviceSynced(UUID, clean: Bool)
    case connectionLost(UUID?)
  }

  @Test
  func `deferred runtime attachment rejects premature connects then binds host preferences and establishes ready session`() async throws {
    try await ConnectionManagerTestHarness.withHarness(attachRuntimeImmediately: false) { harness in
      let manager = harness.manager
      #expect(manager.rustHost == nil)
      #expect(manager.isTextRulesLoading)

      await manager.activate()
      #expect(!manager.isTextRulesLoading)
      #expect(manager.connectionState == .disconnected)

      var bleFailure: ConnectionRequestFailure?
      let bleTask = Task { @MainActor in
        do {
          _ = try await harness.connectBLE()
        } catch let error as ConnectionRequestFailure {
          bleFailure = error
        }
      }
      try await waitUntilClockAdvances(harness.reconnectionClock, "unattached BLE connect should exhaust") {
        bleFailure != nil
      }
      try await bleTask.value
      if case ConnectionError.notConnected? = bleFailure?.underlying {} else {
        Issue.record("Expected underlying ConnectionError.notConnected, got \(String(describing: bleFailure?.underlying))")
      }
      #expect(await harness.bleTransport.connectInvocations.isEmpty)

      await #expect(throws: ConnectionRequestFailure.self) {
        _ = try await manager.simulatorConnect()
      }

      harness.defaults.set(2, forKey: AppStorageKey.dmDirectAttempts.rawValue)
      harness.defaults.set(1, forKey: AppStorageKey.dmFloodAttempts.rawValue)
      harness.defaults.set(false, forKey: AppStorageKey.remoteFloodFallback.rawValue)

      manager.attachRuntime(harness.runtime.host)
      #expect(manager.rustHost === harness.runtime.host)

      try await waitUntil("deferred attachRuntime should push preferences") {
        manager.lastPushedDMSendBudget == DMSendBudget(directAttempts: 2, floodAttempts: 1)
          && manager.lastPushedRemoteFloodFallback == false
      }

      let result = try await harness.connectBLE()
      guard case let .operational(snapshot) = result else {
        Issue.record("Expected operational BLE snapshot after attachRuntime, got \(result)")
        return
      }
      #expect(manager.isCurrent(snapshot))
      #expect(manager.connectionState == .ready)
      #expect(manager.connectedDevice?.id == harness.peripheralID)
      let storedDevices = try await manager.persistenceStore.fetchDevices()
      #expect(storedDevices.map(\.radioID) == [snapshot.device.radioID])
    }
  }

  @Test(arguments: [TransportType.bluetooth, .wifi])
  func `establishment drives connecting connected syncing ready in strict callback order and disconnect retires cleanly`(
    transportType: TransportType
  ) async throws {
    let manufacturer = transportType == .bluetooth ? "Heltec V3" : "CustomWiFiBoard"
    try await ConnectionManagerTestHarness.withHarness(manufacturerName: manufacturer) { harness in
      let manager = harness.manager
      let timeline = Mutex<[LifecycleStep]>([])
      let stateStream = manager.subscribeToConnectionState()
      let stateObserver = Task {
        for await state in stateStream {
          timeline.withLock { $0.append(.state(state)) }
        }
      }
      defer { stateObserver.cancel() }

      var sawNonNilServicesOnReadyCallback = false
      manager.onConnectionReady = { snapshot in
        sawNonNilServicesOnReadyCallback = manager.services === snapshot.services && manager.connectedDevice != nil
        timeline.withLock { $0.append(.connectionReady(snapshot.generation)) }
      }
      manager.onConnectionBecameUsable = { snapshot in
        timeline.withLock { $0.append(.becameUsable(snapshot.generation)) }
      }
      manager.onDeviceSynced = { snapshot, hasCleanRecipientData in
        timeline.withLock { $0.append(.deviceSynced(snapshot.generation, clean: hasCleanRecipientData)) }
      }
      manager.onConnectionLost = { receipt in
        timeline.withLock { $0.append(.connectionLost(receipt.retiredGeneration)) }
      }

      if transportType == .wifi {
        await #expect(throws: WiFiTransportError.invalidHost) {
          _ = try await manager.connectViaWiFi(host: "   \n ", port: 5000)
        }
      }

      let result: ConnectionResult = if transportType == .bluetooth {
        try await harness.connectBLE()
      } else {
        try await harness.connectWiFi(host: "  192.168.1.50 \n", port: 5000)
      }

      guard case let .operational(snapshot) = result else {
        Issue.record("Expected operational result, got \(result)")
        return
      }

      try await waitUntil("state stream should observe .ready") {
        timeline.withLock { $0.contains(.state(.ready)) }
      }

      #expect(sawNonNilServicesOnReadyCallback)
      #expect(manager.connectionState == .ready)
      #expect(manager.currentTransportType == transportType)
      #expect(manager.lastConnectedDeviceID == snapshot.device.id)
      #expect(manager.lastConnectedRadioID == snapshot.device.radioID)

      if transportType == .wifi {
        #expect(await harness.wifiTransport.connectionInfo?.host == "192.168.1.50")
        #expect(await harness.wifiTransport.connectionInfo?.port == 5000)
      }

      let establishedSteps = timeline.withLock { $0 }
      let rawStates = establishedSteps.compactMap { step -> DeviceConnectionState? in
        if case let .state(value) = step { return value }
        return nil
      }
      let distinctStates = rawStates.reduce(into: [DeviceConnectionState]()) { acc, next in
        if acc.last != next { acc.append(next) }
      }
      #expect(distinctStates == [.connecting, .connected, .syncing, .ready])

      let readyCallbackIndex = try #require(establishedSteps.firstIndex(of: .connectionReady(snapshot.generation)))
      let usableIndex = try #require(establishedSteps.firstIndex(of: .becameUsable(snapshot.generation)))
      let syncedIndex = try #require(establishedSteps.firstIndex(of: .deviceSynced(snapshot.generation, clean: true)))
      #expect(readyCallbackIndex < usableIndex)
      #expect(usableIndex < syncedIndex)

      let battery = try await snapshot.services.settingsService.getBattery()
      #expect(battery.level == Int(TestMeshLink.defaultBatteryMillivolts))

      let receipt = await manager.disconnect(reason: .userInitiated)
      #expect(manager.isCurrent(receipt))
      #expect(receipt.retiredGeneration == snapshot.generation)
      #expect(manager.connectionState == .disconnected)
      #expect(manager.connectedDevice == nil)
      #expect(manager.services == nil)
      #expect(manager.currentTransportType == nil)
      #expect(manager.connectionIntent == .userDisconnected)
      #expect(manager.shouldSuppressDisconnectedPill)
      #expect(timeline.withLock { $0.contains(.connectionLost(snapshot.generation)) })

      if transportType == .bluetooth {
        #expect(await harness.bleTransport.disconnectInvocations == 1)
      } else {
        #expect(await harness.wifiTransport.disconnectCount == 1)
      }
    }
  }

  @Test
  func `simulatorConnect seeds demo backup transitions through ready and tears down cleanly`() async throws {
    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager
      let observedStates = Mutex<[DeviceConnectionState]>([])
      let stream = manager.subscribeToConnectionState()
      let observer = Task {
        for await state in stream {
          observedStates.withLock { $0.append(state) }
        }
      }
      defer { observer.cancel() }

      var lostReceipts: [ConnectionLossReceipt] = []
      manager.onConnectionLost = { lostReceipts.append($0) }

      let result = try await manager.simulatorConnect()
      guard case let .operational(snapshot) = result else {
        Issue.record("Expected operational simulator connection, got \(result)")
        return
      }

      try await waitUntil("simulator state stream reaches ready") {
        observedStates.withLock { $0.last == .ready }
      }

      let distinctStates = observedStates.withLock { states in
        states.reduce(into: [DeviceConnectionState]()) { acc, next in
          if acc.last != next { acc.append(next) }
        }
      }
      #expect(distinctStates == [.connecting, .connected, .syncing, .ready])
      #expect(manager.connectionState == .ready)
      #expect(manager.simulatorMode.isConnected)
      #expect(manager.wasSimulatorConnection)
      #expect(snapshot.device.id == MockDataProvider.simulatorDeviceID)
      #expect(manager.connectedDevice?.id == MockDataProvider.simulatorDeviceID)

      let contacts = try await manager.persistenceStore.fetchContacts(radioID: snapshot.device.radioID)
      let channels = try await manager.persistenceStore.fetchChannels(radioID: snapshot.device.radioID)
      #expect(contacts.count == MockDataProvider.contacts.count)
      #expect(channels.count == MockDataProvider.channels.count)

      let receipt = await manager.disconnect(reason: .userInitiated)
      #expect(manager.isCurrent(receipt))
      #expect(!manager.simulatorMode.isConnected)
      #expect(manager.connectionState == .disconnected)
      #expect(manager.connectedDevice == nil)
      #expect(manager.services == nil)
      #expect(lostReceipts.map(\.id) == [receipt.id])
    }
  }

  @Test
  func `WiFi unexpected socket drop enters auto-reconnect recovers on retry and gives up when reconnect window expires`() async throws {
    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager
      var autoReconnectReceipts: [ConnectionLossReceipt] = []
      var lostReceipts: [ConnectionLossReceipt] = []
      manager.onAutoReconnectStarted = { autoReconnectReceipts.append($0) }
      manager.onConnectionLost = { lostReceipts.append($0) }

      _ = try await harness.connectWiFi()
      let initialGeneration = try #require(manager.currentConnection?.generation)

      await harness.wifiTransport.setConnectError(WiFiTransportError.connectionFailed("Radio rebooting"))
      await harness.wifiTransport.simulateSocketDrop()

      try await waitUntil("WiFi drop should enter reconnecting state and park backoff") {
        manager.connectionState == .connecting
          && autoReconnectReceipts.count == 1
          && harness.reconnectionClock.sleeperCount == 1
      }
      #expect(manager.connectionActivity?.phase == .reconnecting)
      #expect(lostReceipts.isEmpty)

      await harness.wifiTransport.setConnectError(nil)
      try await waitUntilClockAdvances(harness.reconnectionClock, "WiFi reconnect should recover to ready") {
        manager.connectionState == .ready
      }
      let recoveredGeneration = try #require(manager.currentConnection?.generation)
      #expect(recoveredGeneration != initialGeneration)
      #expect(lostReceipts.isEmpty)

      manager.testWiFiReconnectCooldown = 60
      await harness.wifiTransport.setConnectError(WiFiTransportError.connectionFailed("Unreachable"))
      await harness.wifiTransport.simulateSocketDrop()

      try await waitUntil("WiFi cooldown exhaustion should transition to disconnected and fire onConnectionLost") {
        manager.connectionState == .disconnected && lostReceipts.count == 1
      }
      #expect(manager.currentConnection == nil)
    }
  }

  @Test
  func `launch transport fallback pre-cancelled task guard and request-scoped disconnect preserve active successors`() async throws {
    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager

      let preCancelled = Task { @MainActor in
        withUnsafeCurrentTask { $0?.cancel() }
        return try await harness.connectBLE()
      }
      await #expect(throws: CancellationError.self) {
        _ = try await preCancelled.value
      }
      #expect(manager.connectionRequestID == nil)
      #expect(await harness.bleTransport.connectInvocations.isEmpty)

      _ = try await harness.connectBLE()
      let firstRequestID = try #require(manager.connectionRequestID)
      let firstDevice = try #require(manager.connectedDevice)
      _ = try await harness.connectWiFi(host: "10.0.0.42", port: 5000)
      let secondRequestID = try #require(manager.connectionRequestID)
      let secondSnapshot = try #require(manager.currentConnection)
      #expect(secondRequestID != firstRequestID)

      let staleStop = await manager.disconnect(requestID: firstRequestID)
      #expect(staleStop == nil)
      #expect(manager.isCurrent(secondSnapshot))
      #expect(manager.connectionState == .ready)

      let activeStop = try #require(await manager.disconnect(requestID: secondRequestID))
      #expect(manager.isCurrent(activeStop))
      #expect(manager.connectionState == .disconnected)

      let dualMethodDevice = try #require(try await manager.persistenceStore.fetchDevice(radioID: firstDevice.radioID))
      #expect(dualMethodDevice.lastUsedConnectionMethod == .wifi(host: "10.0.0.42", port: 5000, displayName: nil))

      await harness.wifiTransport.setConnectError(WiFiTransportError.connectionFailed("Offline LAN"))
      await manager.reconnectLastUsedTransport(device: dualMethodDevice, lastDeviceID: harness.peripheralID)
      #expect(manager.connectionState == .ready)
      #expect(manager.currentTransportType == .bluetooth)
      #expect(manager.connectedDevice?.id == harness.peripheralID)

      _ = await manager.disconnect(reason: .userInitiated)
      let wifiOnlyKey = Data(repeating: 0x77, count: TestMeshLink.publicKeyLength)
      let wifiOnlyID = DeviceIdentity.deriveUUID(from: wifiOnlyKey)
      let wifiOnlyDevice = DeviceDTO.testDevice(id: wifiOnlyID, publicKey: wifiOnlyKey, isActive: false).copy {
        $0.connectionMethods = [.wifi(host: "10.0.0.99", port: 5000, displayName: nil)]
      }
      await manager.reconnectLastUsedTransport(device: wifiOnlyDevice, lastDeviceID: wifiOnlyID)
      #expect(manager.connectionState == .disconnected)
      #expect(!manager.isReconnectionWatchdogRunning)
    }
  }

  @Test
  func `retired generation syncCompleted does not poison successor generation establishment`() async throws {
    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager
      let radioID = UUID()
      let deferredSummary = SyncResult(
        contacts: .skipped,
        channels: .clean,
        messages: .clean,
        failedChannelIndices: Data()
      )

      manager.handleSyncingPush(generation: 1, rawRadioID: radioID.ffiBytes)
      await manager.handleDisconnectedPush(generation: 1)
      #expect(manager.earlyGenerationSignals[1]?.didObserveDisconnected == true)

      manager.handleSyncCompletedPush(rawRadioID: radioID.ffiBytes, summary: deferredSummary)
      #expect(manager.earlyGenerationSignals[1]?.lastSyncSummary == nil)

      let gen2 = manager.registerPendingEstablishment(for: 2)
      #expect(manager.earlyGenerationSignals[1] == nil)
      #expect(gen2.lastSyncSummary == nil)
      #expect(!gen2.syncDeferredInBackground)

      manager.handleSyncingPush(generation: 2, rawRadioID: radioID.ffiBytes)
      #expect(gen2.resolvedRadioID == radioID)
      #expect(gen2.lastSyncSummary == nil)
      #expect(!gen2.syncDeferredInBackground)

      manager.handleSyncCompletedPush(rawRadioID: radioID.ffiBytes, summary: deferredSummary)
      #expect(gen2.lastSyncSummary?.radioID == radioID)
      #expect(gen2.syncDeferredInBackground)
      manager.pendingEstablishment = nil

      manager.handleSyncingPush(generation: 3, rawRadioID: radioID.ffiBytes)
      manager.handleSyncCompletedPush(rawRadioID: radioID.ffiBytes, summary: deferredSummary)
      #expect(manager.earlyGenerationSignals[3]?.lastSyncSummary?.radioID == radioID)

      let gen4 = manager.registerPendingEstablishment(for: 4)
      #expect(manager.earlyGenerationSignals[3] == nil)
      #expect(gen4.lastSyncSummary == nil)
      #expect(!gen4.syncDeferredInBackground)
    }
  }

  @Test
  func `early syncCompleted for mismatched radioID does not defer or poison target radio establishment`() async throws {
    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager
      let radioA = UUID()
      let radioB = UUID()
      let deferredSummary = SyncResult(
        contacts: .skipped,
        channels: .clean,
        messages: .clean,
        failedChannelIndices: Data()
      )

      manager.handleSyncingPush(generation: 5, rawRadioID: radioA.ffiBytes)
      manager.handleSyncCompletedPush(rawRadioID: radioB.ffiBytes, summary: deferredSummary)
      #expect(manager.earlyGenerationSignals[5]?.radioID == radioA)
      #expect(manager.earlyGenerationSignals[5]?.lastSyncSummary == nil)

      let pending = manager.registerPendingEstablishment(for: 5)
      #expect(pending.resolvedRadioID == radioA)
      #expect(pending.lastSyncSummary == nil)
      #expect(!pending.syncDeferredInBackground)

      manager.handleSyncCompletedPush(rawRadioID: radioB.ffiBytes, summary: deferredSummary)
      #expect(pending.lastSyncSummary == nil)
      #expect(!pending.syncDeferredInBackground)

      manager.handleSyncCompletedPush(rawRadioID: radioA.ffiBytes, summary: deferredSummary)
      #expect(pending.lastSyncSummary?.radioID == radioA)
      #expect(pending.syncDeferredInBackground)

      let pendingLateID = manager.registerPendingEstablishment(for: 6)
      manager.handleSyncCompletedPush(rawRadioID: radioB.ffiBytes, summary: deferredSummary)
      #expect(pendingLateID.lastSyncSummary?.radioID == radioB)
      manager.handleSyncingPush(generation: 6, rawRadioID: radioA.ffiBytes)
      #expect(pendingLateID.resolvedRadioID == radioA)
      #expect(pendingLateID.lastSyncSummary == nil)
      #expect(!pendingLateID.syncDeferredInBackground)
    }
  }
}
