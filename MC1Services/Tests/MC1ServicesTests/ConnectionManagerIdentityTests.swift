import Foundation
import MC1FFIBindings
@testable import MC1Services
@testable import MC1TestSupport
import Synchronization
import Testing

@Suite("ConnectionManager Three-Axis Identity & In-Place Switchover", .timeLimit(.minutes(1)))
@MainActor
struct ConnectionManagerIdentityTests {
  @Test
  func `three-axis Device identity preserves BLE peripheral ID and radioID across WiFi transport switches and isolates foreign radios`() async throws {
    let keyA = Data(repeating: 0xA1, count: TestMeshLink.publicKeyLength)
    try await ConnectionManagerTestHarness.withHarness(sameRadioOnWiFi: true, publicKey: keyA) { harness in
      let manager = harness.manager

      let bleResult = try await harness.connectBLE()
      guard case let .operational(bleSnapshot) = bleResult else {
        Issue.record("Expected operational BLE result, got \(bleResult)")
        return
      }

      let deviceOnBLE = try #require(manager.connectedDevice)
      #expect(deviceOnBLE.bluetoothPeripheralID == harness.peripheralID)
      #expect(deviceOnBLE.publicKey == keyA)
      let originalRadioID = deviceOnBLE.radioID

      let publicChannel = try #require(
        try await manager.persistenceStore.fetchChannel(radioID: originalRadioID, index: 0)
      )
      let seededMessage = try await bleSnapshot.services.messageService.enqueueChannelMessage(
        text: "Partition witness",
        to: publicChannel
      )

      let wifiResult = try await harness.connectWiFi(host: "10.0.0.15", port: 5000)
      guard case let .operational(wifiSnapshot) = wifiResult else {
        Issue.record("Expected operational WiFi result, got \(wifiResult)")
        return
      }

      let deviceOnWiFi = try #require(manager.connectedDevice)
      #expect(wifiSnapshot.generation != bleSnapshot.generation)
      #expect(deviceOnWiFi.publicKey == keyA)
      #expect(deviceOnWiFi.radioID == originalRadioID)
      #expect(deviceOnWiFi.bluetoothPeripheralID == harness.peripheralID)
      #expect(deviceOnWiFi.lastUsedConnectionMethod == .wifi(host: "10.0.0.15", port: 5000, displayName: nil))
      #expect(try await manager.persistenceStore.fetchDevices().count == 1)
      #expect(
        try await manager.persistenceStore.fetchMessages(radioID: originalRadioID, channelID: publicChannel.id).map(\.id)
          == [seededMessage.id]
      )

      let backToBLEResult = try await manager.connectViaBluetooth(peripheralID: harness.peripheralID)
      guard case let .operational(returnSnapshot) = backToBLEResult else {
        Issue.record("Expected operational return-to-BLE result, got \(backToBLEResult)")
        return
      }
      #expect(returnSnapshot.generation != wifiSnapshot.generation)
      #expect(returnSnapshot.device.bluetoothPeripheralID == harness.peripheralID)
      #expect(returnSnapshot.device.publicKey == keyA)
      #expect(returnSnapshot.device.radioID == originalRadioID)
      #expect(returnSnapshot.device.lastUsedConnectionMethod == .bluetooth(peripheralUUID: harness.peripheralID, displayName: nil))
    }

    try await ConnectionManagerTestHarness.withHarness(sameRadioOnWiFi: false, publicKey: keyA) { harness in
      let manager = harness.manager
      let bleResult = try await harness.connectBLE()
      guard case let .operational(bleSnapshot) = bleResult else {
        Issue.record("Expected operational BLE result")
        return
      }
      let radioA = try #require(manager.connectedDevice)
      let channelA = try #require(try await manager.persistenceStore.fetchChannel(radioID: radioA.radioID, index: 0))
      _ = try await bleSnapshot.services.messageService.enqueueChannelMessage(text: "Alpha only", to: channelA)

      _ = try await harness.connectWiFi(host: "10.0.0.88", port: 5000)
      let radioB = try #require(manager.connectedDevice)
      #expect(radioB.bluetoothPeripheralID == nil)
      #expect(radioB.wifiConnectionMethod == .wifi(host: "10.0.0.88", port: 5000, displayName: nil))
      #expect(radioB.publicKey == harness.wifiResponder.publicKey)
      #expect(radioB.radioID != radioA.radioID)
      let channelB = try #require(try await manager.persistenceStore.fetchChannel(radioID: radioB.radioID, index: 0))
      #expect(try await manager.persistenceStore.fetchMessages(radioID: radioB.radioID, channelID: channelB.id).isEmpty)
      #expect(try await manager.persistenceStore.fetchMessages(radioID: radioA.radioID, channelID: channelA.id).count == 1)
    }
  }

  @Test(arguments: [TransportType.bluetooth, .wifi])
  func `importIdentity rotates publicKey in place while keeping connectedDevice non-nil and preserving Device ID and radioID`(
    transportType: TransportType
  ) async throws {
    let initialKey = Data(repeating: 0x31, count: TestMeshLink.publicKeyLength)
    let generated = try generateVanityKeypair(
      seed32: Seed32(data: Data(repeating: 0x63, count: TestMeshLink.publicKeyLength)),
      prefixHex: nil,
      cancel: FfiCancelToken()
    )
    let targetPublicKey = generated.publicKey.data
    let expandedPrivateKey = Data(generated.expandedPrivateKey)
    #expect(targetPublicKey != initialKey)

    try await ConnectionManagerTestHarness.withHarness(publicKey: initialKey) { harness in
      let manager = harness.manager
      let initialResult: ConnectionResult = if transportType == .bluetooth {
        try await harness.connectBLE()
      } else {
        try await harness.connectWiFi()
      }
      guard case let .operational(initialSnapshot) = initialResult else {
        Issue.record("Expected initial connection to become operational")
        return
      }

      let initialDevice = try #require(manager.connectedDevice)
      var readySnapshots: [ConnectionSnapshot] = []
      var lostReceipts: [ConnectionLossReceipt] = []
      let sawNilDeviceDuringSwitchover = Mutex(false)

      manager.onConnectionReady = { snapshot in
        if manager.connectedDevice == nil || manager.services == nil {
          sawNilDeviceDuringSwitchover.withLock { $0 = true }
        }
        readySnapshots.append(snapshot)
      }
      manager.onConnectionBecameUsable = { _ in
        if manager.connectedDevice == nil {
          sawNilDeviceDuringSwitchover.withLock { $0 = true }
        }
      }
      manager.onConnectionLost = { lostReceipts.append($0) }

      let stateStream = manager.subscribeToConnectionState()
      let observedSwitchoverStates = Mutex<[DeviceConnectionState]>([])
      let monitor = Task { @MainActor in
        for await state in stateStream {
          observedSwitchoverStates.withLock { $0.append(state) }
          if manager.connectedDevice == nil {
            sawNilDeviceDuringSwitchover.withLock { $0 = true }
          }
        }
      }
      defer { monitor.cancel() }

      harness.bleResponder.setImportIdentityOutcome(.accept(targetPublicKey: targetPublicKey))
      try await manager.importIdentity(expandedPrivateKey)

      try await waitUntil("switchover should settle at ready with rotated publicKey") {
        manager.connectionState == .ready
          && manager.connectedDevice?.publicKey == targetPublicKey
          && readySnapshots.count == 1
      }
      await Task.yield()
      try await waitUntil("queued push monitor state transitions should finish draining to ready") {
        manager.connectionState == .ready
      }

      #expect(!sawNilDeviceDuringSwitchover.withLock { $0 })
      #expect(lostReceipts.isEmpty)
      #expect(readySnapshots.count == 1)
      #expect(readySnapshots.first?.generation != initialSnapshot.generation)

      let rotatedDevice = try #require(manager.connectedDevice)
      #expect(manager.connectionState == .ready)
      #expect(rotatedDevice.id == initialDevice.id)
      #expect(rotatedDevice.radioID == initialDevice.radioID)
      #expect(rotatedDevice.bluetoothPeripheralID == initialDevice.bluetoothPeripheralID)
      #expect(rotatedDevice.publicKey == targetPublicKey)
      #expect(manager.lastConnectedDeviceID == (initialDevice.bluetoothPeripheralID ?? initialDevice.radioID))
      #expect(manager.lastConnectedRadioID == initialDevice.radioID)
    }
  }

  @Test
  func `importIdentity reconciles onto an existing Ghost partition while preserving live BLE peripheral ID and non-nil connectedDevice`() async throws {
    let ghostIdentity = try generateVanityKeypair(
      seed32: Seed32(data: Data(repeating: 0x79, count: TestMeshLink.publicKeyLength)),
      prefixHex: nil,
      cancel: FfiCancelToken()
    )
    let ghostPublicKey = ghostIdentity.publicKey.data
    let rawGhostRadioID = UUID()
    let ghostRadioID = try TestRustSeed.canonicalRadioID(publicKey: ghostPublicKey, legacyRadioID: rawGhostRadioID)
    let ghostDeviceID = UUID()
    let (seededRuntime, seededStore) = try TestRustSeed.open(
      devices: [
        TestRustSeed.Device(
          id: ghostDeviceID,
          radioID: rawGhostRadioID,
          publicKey: ghostPublicKey,
          nodeName: "HistoricalGhost",
          isActive: false
        )
      ],
      channels: [
        TestRustSeed.Channel(
          radioID: rawGhostRadioID,
          index: 0,
          name: "Public",
          secret: TestMeshLink.publicChannelSecret
        )
      ],
      messages: [
        TestRustSeed.Message(
          radioID: rawGhostRadioID,
          channelIndex: 0,
          text: "GhostHistory",
          direction: .incoming,
          status: .received
        )
      ]
    )
    try await seededStore.demoteDeviceToGhost(radioID: ghostRadioID)

    let freshKey = Data(repeating: 0x45, count: TestMeshLink.publicKeyLength)
    try await ConnectionManagerTestHarness.withHarness(
      runtime: seededRuntime,
      publicKey: freshKey
    ) { harness in
      let manager = harness.manager
      _ = try await harness.connectBLE()
      let beforeSwitchover = try #require(manager.connectedDevice)
      #expect(beforeSwitchover.bluetoothPeripheralID == harness.peripheralID)
      #expect(beforeSwitchover.radioID != ghostRadioID)

      var sawNilConnectedDevice = false
      manager.onConnectionReady = { _ in
        if manager.connectedDevice == nil { sawNilConnectedDevice = true }
      }

      harness.bleResponder.setImportIdentityOutcome(.accept(targetPublicKey: ghostPublicKey))
      try await manager.importIdentity(Data(ghostIdentity.expandedPrivateKey))

      try await waitUntil("ghost switchover should settle at ready") {
        manager.connectionState == .ready && manager.connectedDevice?.radioID == ghostRadioID
      }
      await Task.yield()
      try await waitUntil("ghost switchover push stream should settle at ready") {
        manager.connectionState == .ready
      }

      #expect(!sawNilConnectedDevice)
      let adopted = try #require(manager.connectedDevice)
      #expect(manager.connectionState == .ready)
      #expect(adopted.bluetoothPeripheralID == harness.peripheralID)
      #expect(adopted.publicKey == ghostPublicKey)
      #expect(adopted.radioID == ghostRadioID)
      let ghostPublicChannel = try #require(
        try await manager.persistenceStore.fetchChannel(radioID: adopted.radioID, index: 0)
      )
      let messages = try await manager.persistenceStore.fetchMessages(radioID: adopted.radioID, channelID: ghostPublicChannel.id)
      #expect(messages.map(\.text) == ["GhostHistory"])
    }
  }

  @Test
  func `rejected importIdentity disconnects cleanly and updateDevice guards three-axis provenance and appliedRadioPresetID`() async throws {
    let generated = try generateVanityKeypair(
      seed32: Seed32(data: Data(repeating: 0x88, count: TestMeshLink.publicKeyLength)),
      prefixHex: nil,
      cancel: FfiCancelToken()
    )
    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager
      _ = try await harness.connectBLE()
      let source = try #require(manager.connectedDevice)

      manager.updateDevice(with: source.copy { $0.radioID = UUID(); $0.nodeName = "WrongRadio" })
      manager.updateDevice(with: source.copy {
        $0.publicKey = Data(repeating: 0xEE, count: TestMeshLink.publicKeyLength)
        $0.nodeName = "WrongKey"
      })
      #expect(manager.connectedDevice == source)

      harness.bleResponder.setImportIdentityOutcome(.rejectError)
      do {
        try await manager.importIdentity(Data(generated.expandedPrivateKey))
        Issue.record("Expected rejected importIdentity to throw MeshCoreError.deviceError")
      } catch let MeshCoreError.deviceError(code) {
        #expect(code == 0x01)
      } catch {
        Issue.record("Unexpected error from rejected importIdentity: \(error)")
      }
      #expect(manager.connectionState == .disconnected)
      #expect(manager.connectedDevice == nil)
      #expect(manager.connectionIntent == .none)
    }
  }

  @Test
  func `active-radio erase suppresses unplanned disconnected teardown and reconnection watchdog`() async throws {
    let barrierDeviceID = UUID()
    let rawBarrierRadioID = UUID()
    let barrierPK = Data(repeating: 0x5B, count: TestMeshLink.publicKeyLength)
    let barrierRadioID = try TestRustSeed.canonicalRadioID(publicKey: barrierPK, legacyRadioID: rawBarrierRadioID)
    let (seededRuntime, _) = try TestRustSeed.open(
      devices: [
        TestRustSeed.Device(
          id: barrierDeviceID,
          radioID: rawBarrierRadioID,
          publicKey: barrierPK,
          nodeName: "BarrierRadio",
          isActive: false
        )
      ]
    )
    try await ConnectionManagerTestHarness.withHarness(
      runtime: seededRuntime,
      requiresActivePairingSession: true
    ) { harness in
      let manager = harness.manager
      let ask = harness.accessorySetupKit
      ask.setPairedAccessories([.init(bluetoothIdentifier: harness.peripheralID, displayName: "EraseRadio")])
      _ = try await ask.activateSession()

      _ = try await harness.connectBLE()
      let link = try #require(manager.installedLink)
      let generation = link.rustGeneration
      let eraseContext = try #require(manager.captureCurrentRemoval())

      var lostReceipts: [ConnectionLossReceipt] = []
      manager.onConnectionLost = { lostReceipts.append($0) }

      let (gateStream, gateContinuation) = AsyncStream<Void>.makeStream()
      ask.removeAccessoryGate = gateStream
      defer { gateContinuation.finish() }

      let eraseTask = Task { @MainActor in
        try await manager.forgetDevice(eraseContext, deleteData: true)
      }
      try await waitUntil("public forgetDevice erase should park at pairing removal") {
        ask.removeAccessoryCallCount == 1
      }
      #expect(manager.radioEraseBlocksReconnect)

      let pushEvents = harness.runtime.host.pushEvents()
      let clock = harness.runtime.host.currentClock()
      _ = try harness.runtime.host.runtime.transportDisconnected(
        generation: generation,
        reason: .connectionLost,
        clock: clock
      )

      var sawDisconnectedPush = false
      for await event in pushEvents {
        if case let .connectionStateChanged(.disconnected(disconnectedGen, _)) = event,
           disconnectedGen == generation {
          sawDisconnectedPush = true
          break
        }
      }
      #expect(sawDisconnectedPush)

      try await harness.runtime.host.dispatch(
        .beginRadioErase(
          radioId: RadioId(barrierRadioID),
          isFactoryReset: false
        )
      )
      try await harness.runtime.host.dispatch(
        .reportPairingRemoved(radioId: RadioId(barrierRadioID), outcome: .failed)
      )
      try await waitUntil("push monitor should process post-disconnect barrier event") {
        manager.radioCleanup[barrierRadioID]?.state == .failed
      }

      #expect(lostReceipts.isEmpty)
      #expect(manager.installedLink === link)
      #expect(manager.connectionState == .ready)
      #expect(manager.reconnectionWatchdogTask == nil)

      gateContinuation.finish()
      let eraseResult = try await eraseTask.value
      guard case .removed = eraseResult else {
        Issue.record("Expected .removed when pairing removal completes, got \(eraseResult)")
        return
      }
    }
  }

  @Test
  func `post-publish pre-promotion disconnect retires installedLink without leaking ServiceContainer or wedging syncing`() async throws {
    try await ConnectionManagerTestHarness.withHarness(sameRadioOnWiFi: false) { harness in
      let manager = harness.manager
      let (syncGateStream, syncGateContinuation) = AsyncStream<Void>.makeStream()
      let syncIntercepted = Mutex(false)
      var publishedServices: ServiceContainer?

      harness.wifiResponder.setCommandInterceptor { command, _ in
        guard command == TestMeshLink.cmdGetContacts else { return nil }
        syncIntercepted.withLock { $0 = true }
        for await _ in syncGateStream { break }
        return []
      }

      manager.onConnectionReady = { snapshot in
        publishedServices = snapshot.services
        #expect(snapshot.services.isAcceptingRuntimeWork)
        #expect(manager.installedLink != nil)
        #expect(manager.connectionState == .syncing)
        if let rustGen = manager.installedLink?.rustGeneration {
          let clock = harness.runtime.host.currentClock()
          _ = try? harness.runtime.host.runtime.transportDisconnected(
            generation: rustGen,
            reason: .connectionLost,
            clock: clock
          )
        }
        syncGateContinuation.finish()
      }

      await #expect(throws: (any Error).self) {
        _ = try await harness.connectWiFi(host: "10.0.0.42", port: 5000)
      }

      syncGateContinuation.finish()
      let capturedServices = try #require(publishedServices)
      #expect(syncIntercepted.withLock { $0 })
      #expect(!capturedServices.isAcceptingRuntimeWork)
      #expect(manager.installedLink == nil)
      #expect(manager.connectionState == .disconnected)
      #expect(manager.desiredRequest?.attempt == nil)
    }
  }

  @Test
  func `WiFi factory reset suppresses reconnect on TCP drop and returns removed disposition`() async throws {
    try await ConnectionManagerTestHarness.withHarness(sameRadioOnWiFi: false) { harness in
      let manager = harness.manager
      _ = try await harness.connectWiFi(host: "10.0.0.77", port: 5000)
      let connectedDevice = try #require(manager.connectedDevice)
      let radioID = connectedDevice.radioID
      let resetContext = try #require(manager.captureCurrentRemoval())

      var autoReconnectCount = 0
      var lostReceipts: [ConnectionLossReceipt] = []
      manager.onAutoReconnectStarted = { _ in autoReconnectCount += 1 }
      manager.onConnectionLost = { lostReceipts.append($0) }

      let factoryResetDispatched = Mutex(false)
      harness.wifiResponder.setCommandInterceptor { command, _ in
        guard command == CommandCode.factoryReset.rawValue else { return nil }
        factoryResetDispatched.withLock { $0 = true }
        Task {
          await harness.wifiTransport.simulateSocketDrop()
        }
        return []
      }

      let result = try await manager.factoryResetAndEraseRadio(resetContext)

      #expect(factoryResetDispatched.withLock { $0 })
      guard case let .removed(receipt) = result else {
        Issue.record("Expected .removed disposition for WiFi factory reset, got \(result)")
        return
      }
      #expect(autoReconnectCount == 0)
      #expect(manager.wifiReconnectTask == nil)
      #expect(manager.installedLink == nil)
      #expect(manager.connectionState == .disconnected)
      #expect(lostReceipts.map(\.id) == [receipt.id])
      #expect(manager.radioCleanup[radioID]?.state == .completed)
      #expect(try await manager.persistenceStore.fetchDevice(radioID: radioID) == nil)
    }
  }

  @Test
  func `BLE factory reset replays deferred autoReconnecting pre-dispatch and suppresses recovery post-dispatch`() async throws {
    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager
      _ = try await harness.connectBLE()
      let source = try #require(manager.installedLink)
      let radioID = source.device.radioID
      let resetContext = try #require(manager.captureCurrentRemoval())

      var autoReconnectCount = 0
      manager.onAutoReconnectStarted = { _ in autoReconnectCount += 1 }

      let batteryHeld = Mutex(false)
      harness.bleResponder.setCommandInterceptor { command, _ in
        guard command == CommandCode.getBattery.rawValue else { return nil }
        batteryHeld.withLock { $0 = true }
        return []
      }

      let batteryRead = Task { _ = try? await source.services.settingsService.getBattery() }
      try await waitUntil("blocking getBattery should reach wire") {
        batteryHeld.withLock { $0 }
      }

      let resetTask = Task {
        try await manager.factoryResetAndEraseRadio(resetContext)
      }
      try await waitUntil("queued factory reset should persist pending erase before dispatch") {
        await (try? manager.persistenceStore.fetchPendingRadioErases())?.isEmpty == false
      }
      #expect(
        !harness.bleResponder.sentFrames.contains {
          $0.first == CommandCode.factoryReset.rawValue
        }
      )

      let disconnectsBefore = await harness.bleTransport.disconnectInvocations
      await harness.bleTransport.simulateAutoReconnecting(deviceID: harness.peripheralID)

      await #expect {
        _ = try await resetTask.value
      } throws: { error in
        if case ConnectionError.notConnected = error { return true }
        return false
      }
      await batteryRead.value

      #expect(manager.radioCleanup[radioID] == nil)
      #expect(manager.activeBLERecovery?.requestID == source.requestID)
      #expect(manager.installedLink == nil)
      #expect(manager.connectionState == .connecting)
      #expect(autoReconnectCount == 1)
      #expect(await harness.bleTransport.disconnectInvocations == disconnectsBefore)
      #expect(try await manager.persistenceStore.fetchPendingRadioErases().isEmpty)
      #expect(try await manager.persistenceStore.fetchDevice(radioID: radioID) != nil)

      harness.bleResponder.setCommandInterceptor(nil)
      await harness.bleTransport.simulateReconnected(deviceID: harness.peripheralID)
      try await waitUntil("deferred BLE recovery should rebuild same-request successor link") {
        manager.connectionState == .ready && manager.installedLink?.generation != source.generation
      }
      let successor = try #require(manager.installedLink)
      #expect(successor.requestID == source.requestID)
      #expect(successor.device.radioID == radioID)
    }

    try await ConnectionManagerTestHarness.withHarness { harness in
      let manager = harness.manager
      _ = try await harness.connectBLE()
      let radioID = try #require(manager.connectedDevice?.radioID)
      let resetContext = try #require(manager.captureCurrentRemoval())

      var autoReconnectCount = 0
      var lostReceipts: [ConnectionLossReceipt] = []
      manager.onAutoReconnectStarted = { _ in autoReconnectCount += 1 }
      manager.onConnectionLost = { lostReceipts.append($0) }

      let factoryResetDispatched = Mutex(false)
      harness.bleResponder.setCommandInterceptor { command, _ in
        guard command == CommandCode.factoryReset.rawValue else { return nil }
        factoryResetDispatched.withLock { $0 = true }
        Task {
          await harness.bleTransport.simulateAutoReconnecting(deviceID: harness.peripheralID)
        }
        return []
      }

      let result = try await manager.factoryResetAndEraseRadio(resetContext)

      #expect(factoryResetDispatched.withLock { $0 })
      guard case let .removed(receipt) = result else {
        Issue.record("Expected .removed disposition for post-dispatch BLE factory reset, got \(result)")
        return
      }
      #expect(autoReconnectCount == 0)
      #expect(manager.activeBLERecovery == nil)
      #expect(manager.installedLink == nil)
      #expect(manager.connectionState == .disconnected)
      #expect(lostReceipts.map(\.id) == [receipt.id])
      #expect(manager.radioCleanup[radioID]?.state == .completed)
      #expect(try await manager.persistenceStore.fetchDevice(radioID: radioID) == nil)
    }
  }

  @Test
  func `repeat identity rotation updates publicKey in place without dual-container switchover state and rejects disconnected import`() async throws {
    let initialKey = Data(repeating: 0x36, count: TestMeshLink.publicKeyLength)
    let firstIdentity = try generateVanityKeypair(
      seed32: Seed32(data: Data(repeating: 0x68, count: TestMeshLink.publicKeyLength)),
      prefixHex: nil,
      cancel: FfiCancelToken()
    )
    let secondIdentity = try generateVanityKeypair(
      seed32: Seed32(data: Data(repeating: 0x69, count: TestMeshLink.publicKeyLength)),
      prefixHex: nil,
      cancel: FfiCancelToken()
    )
    let firstKey = firstIdentity.publicKey.data
    let secondKey = secondIdentity.publicKey.data

    try await ConnectionManagerTestHarness.withHarness(publicKey: initialKey) { harness in
      let manager = harness.manager
      _ = try await harness.connectBLE()
      let initialDevice = try #require(manager.connectedDevice)
      let initialGeneration = try #require(manager.installedLink?.rustGeneration)
      let initialDebugLogBuffer = manager.services?.debugLogBuffer
      let initialDimensionsStore = manager.services?.inlineImageDimensionsStore

      harness.bleResponder.setImportIdentityOutcome(.accept(targetPublicKey: firstKey))
      try await manager.importIdentity(Data(firstIdentity.expandedPrivateKey))
      try await waitUntil("first identity rotation should settle at ready") {
        manager.connectionState == .ready && manager.connectedDevice?.publicKey == firstKey
      }
      #expect(manager.installedLink?.rustGeneration == initialGeneration)
      #expect(manager.connectedDevice?.radioID == initialDevice.radioID)
      #expect(manager.services?.debugLogBuffer === initialDebugLogBuffer)
      #expect(manager.services?.inlineImageDimensionsStore === initialDimensionsStore)

      harness.bleResponder.setImportIdentityOutcome(.accept(targetPublicKey: secondKey))
      try await manager.importIdentity(Data(secondIdentity.expandedPrivateKey))
      try await waitUntil("second same-radioID rotation should update publicKey and settle at ready") {
        manager.connectionState == .ready && manager.connectedDevice?.publicKey == secondKey
      }
      #expect(manager.installedLink?.rustGeneration == initialGeneration)
      #expect(manager.connectedDevice?.id == initialDevice.id)
      #expect(manager.connectedDevice?.radioID == initialDevice.radioID)
      #expect(manager.services?.debugLogBuffer === initialDebugLogBuffer)
      #expect(manager.services?.inlineImageDimensionsStore === initialDimensionsStore)

      harness.bleResponder.clearSentFrames()
      _ = await manager.disconnect(reason: .userInitiated)
      await #expect {
        try await manager.importIdentity(Data(firstIdentity.expandedPrivateKey))
      } throws: { error in
        if case ConnectionError.notConnected = error { return true }
        return false
      }
      #expect(
        harness.bleResponder.sentFrames.filter {
          $0.first == CommandCode.importPrivateKey.rawValue
        }.isEmpty
      )
    }
  }

  @Test
  func `importIdentity awaits single-flight switchover and preserves failed channel sync flag before ready`() async throws {
    let initialKey = Data(repeating: 0x35, count: TestMeshLink.publicKeyLength)
    let generated = try generateVanityKeypair(
      seed32: Seed32(data: Data(repeating: 0x67, count: TestMeshLink.publicKeyLength)),
      prefixHex: nil,
      cancel: FfiCancelToken()
    )
    let targetPublicKey = generated.publicKey.data
    let expandedPrivateKey = Data(generated.expandedPrivateKey)

    try await ConnectionManagerTestHarness.withHarness(publicKey: initialKey) { harness in
      let manager = harness.manager
      _ = try await harness.connectBLE()
      let initialDevice = try #require(manager.connectedDevice)
      let failChannelsAfterImport = Mutex(false)

      harness.bleResponder.setCommandInterceptor { command, _ in
        if command == CommandCode.importPrivateKey.rawValue {
          failChannelsAfterImport.withLock { $0 = true }
          return nil
        }
        if command == 0x1F, failChannelsAfterImport.withLock({ $0 }) {
          return [Data([TestMeshLink.respErr, 0x01])]
        }
        return nil
      }

      var readySnapshots: [ConnectionSnapshot] = []
      var syncedCleanFlags: [Bool] = []
      manager.onConnectionReady = { readySnapshots.append($0) }
      manager.onDeviceSynced = { _, hasCleanRecipientData in
        syncedCleanFlags.append(hasCleanRecipientData)
      }

      harness.bleResponder.setImportIdentityOutcome(.accept(targetPublicKey: targetPublicKey))
      try await manager.importIdentity(expandedPrivateKey)

      #expect(manager.connectedDevice?.radioID == initialDevice.radioID)
      #expect(manager.connectedDevice?.publicKey == targetPublicKey)

      try await waitUntil("post-switchover sync should settle at ready with unclean recipient flag") {
        manager.connectionState == .ready && !syncedCleanFlags.isEmpty
      }

      #expect(failChannelsAfterImport.withLock { $0 })
      #expect(readySnapshots.count == 1)
      #expect(syncedCleanFlags == [false])
    }
  }

  @Test
  func `importIdentity awaits single-flight rotation teardown and readiness before returning`() async throws {
    let initialKey = Data(repeating: 0x39, count: TestMeshLink.publicKeyLength)
    let generated = try generateVanityKeypair(
      seed32: Seed32(data: Data(repeating: 0x6A, count: TestMeshLink.publicKeyLength)),
      prefixHex: nil,
      cancel: FfiCancelToken()
    )
    let targetPublicKey = generated.publicKey.data
    let expandedPrivateKey = Data(generated.expandedPrivateKey)

    try await ConnectionManagerTestHarness.withHarness(publicKey: initialKey) { harness in
      let manager = harness.manager
      _ = try await harness.connectBLE()

      let (readyEnteredStream, readyEnteredCont) = AsyncStream<Void>.makeStream()
      let (readyReleaseStream, readyReleaseCont) = AsyncStream<Void>.makeStream()
      defer {
        readyEnteredCont.finish()
        readyReleaseCont.finish()
      }

      var readySnapshots: [ConnectionSnapshot] = []
      var syncedCount = 0
      manager.onConnectionReady = { snapshot in
        readySnapshots.append(snapshot)
        readyEnteredCont.yield()
        for await _ in readyReleaseStream { break }
      }
      manager.onDeviceSynced = { _, _ in
        syncedCount += 1
      }

      harness.bleResponder.setImportIdentityOutcome(.accept(targetPublicKey: targetPublicKey))
      let importCompleted = Mutex(false)
      let importTask = Task { @MainActor in
        try await manager.importIdentity(expandedPrivateKey)
        importCompleted.withLock { $0 = true }
      }

      for await _ in readyEnteredStream { break }
      await Task.yield()
      #expect(!importCompleted.withLock { $0 })
      #expect(readySnapshots.count == 1)

      readyReleaseCont.finish()
      try await importTask.value

      #expect(importCompleted.withLock { $0 })
      #expect(manager.connectionState == .ready)
      #expect(manager.connectedDevice?.publicKey == targetPublicKey)
      #expect(readySnapshots.count == 1)
      #expect(syncedCount == 1)
    }
  }

  private static func selfInfo(for preset: RadioPreset, source: DeviceDTO) -> MC1Services.SelfInfo {
    MC1Services.SelfInfo(
      advertisementType: 1,
      txPower: source.txPower,
      maxTxPower: source.maxTxPower,
      publicKey: source.publicKey,
      latitude: source.latitude,
      longitude: source.longitude,
      multiAcks: source.multiAcks,
      advertisementLocationPolicy: source.advertLocationPolicy,
      telemetryModeEnvironment: source.telemetryModeEnv,
      telemetryModeLocation: source.telemetryModeLoc,
      telemetryModeBase: source.telemetryModeBase,
      manualAddContacts: source.manualAddContacts,
      radioFrequency: preset.frequencyMHz,
      radioBandwidth: preset.bandwidthKHz,
      radioSpreadingFactor: preset.spreadingFactor,
      radioCodingRate: preset.codingRate,
      name: source.nodeName
    )
  }
}
