#if canImport(UIKit)
  import AccessorySetupKit
#endif
import Foundation
@testable import MC1Services
import Synchronization
import Testing

@Suite("ConnectionManager Pairing, Forget Device, Radio Erase & Power-Off", .timeLimit(.minutes(1)))
@MainActor
struct ConnectionManagerPairingAndEraseTests {
  @Test
  func `pairNewDevice guards re-entry stops BLE scan before picker polls other-app reconnection and prunes orphaned system accessories`() async throws {
    try await ConnectionManagerTestHarness.withHarness(requiresActivePairingSession: true) { harness in
      let manager = harness.manager
      let ask = harness.accessorySetupKit

      manager.setTestState(isPairingInProgress: true)
      await #expect(throws: DevicePairingError.alreadyInProgress) {
        _ = try await manager.pairNewDevice()
      }
      #expect(manager.isPairingInProgress)
      manager.setTestState(isPairingInProgress: false)

      await harness.stateMachine.setStubbedIsDeviceConnectedToSystem(true)
      #expect(await manager.waitForOtherAppReconnection(harness.peripheralID) == true)
      #expect(await harness.stateMachine.isDeviceConnectedToSystemCalls.count == 1)

      let checkCounter = Mutex(0)
      await harness.stateMachine.setIsDeviceConnectedToSystemHandler { _ in
        checkCounter.withLock { count in
          count += 1
          return count >= 3
        }
      }
      var delayedDetected: Bool?
      let delayedPoll = Task { @MainActor in
        delayedDetected = await manager.waitForOtherAppReconnection(harness.peripheralID)
      }
      try await waitUntilClockAdvances(harness.reconnectionClock, "delayed other-app poll should finish") {
        delayedDetected != nil
      }
      await delayedPoll.value
      #expect(delayedDetected == true)

      await harness.stateMachine.setIsDeviceConnectedToSystemHandler(nil)
      await harness.stateMachine.setStubbedIsDeviceConnectedToSystem(false)
      var exhaustedDetected: Bool?
      let exhaustedPoll = Task { @MainActor in
        exhaustedDetected = await manager.waitForOtherAppReconnection(harness.peripheralID)
      }
      try await waitUntilClockAdvances(harness.reconnectionClock, "6-check other-app poll should exhaust") {
        exhaustedDetected != nil
      }
      await exhaustedPoll.value
      #expect(exhaustedDetected == false)

      let scanConsumer = Task { @MainActor in
        for await _ in manager.startBLEScanning() {}
      }
      defer { scanConsumer.cancel() }
      try await waitUntil("BLE scan should be active before pairing") {
        await harness.stateMachine.isScanning
      }

      let pickerEntered = AsyncStream<Void>.makeStream()
      let pickerGate = AsyncStream<Void>.makeStream()
      ask.pickerEnteredSignal = pickerEntered.continuation
      ask.pickerGate = pickerGate.stream
      ask.setPairedAccessories([ASAccessory(bluetoothIdentifier: harness.peripheralID, displayName: "PairedRadio")])
      ask.setPickerResult(.success(harness.peripheralID))
      manager.otherAppWaitStrategyOverride = { _ in false }

      let pairTask = Task { @MainActor in
        try await manager.pairNewDevice()
      }
      for await _ in pickerEntered.stream {
        break
      }
      #expect(await harness.stateMachine.stopScanningCallCount == 1)
      #expect(await !harness.stateMachine.isScanning)

      pickerGate.continuation.finish()
      let pairResult = try await pairTask.value
      guard case let .operational(pairedSnapshot) = pairResult else {
        Issue.record("Expected pairNewDevice to produce operational snapshot")
        return
      }
      #expect(manager.connectionState == .ready)
      #expect(pairedSnapshot.device.id == harness.peripheralID)

      let orphanID = UUID()
      ask.setPairedAccessories([
        ASAccessory(bluetoothIdentifier: harness.peripheralID, displayName: "LiveRadio"),
        ASAccessory(bluetoothIdentifier: orphanID, displayName: "OrphanRadio")
      ])
      let missing = try await manager.systemAccessoriesMissingDeviceRecord()
      #expect(missing.map(\.id) == [orphanID])

      try await manager.removeSystemAccessoriesMissingDeviceRecord([harness.peripheralID, orphanID])
      #expect(ask.removeAccessoryCallCount == 1)
      #expect(ask.lastRemovedDeviceID == orphanID)
      #expect(ask.accessory(for: harness.peripheralID) != nil)
      #expect(ask.accessory(for: orphanID) == nil)
    }
  }

  @Test
  func `forgetDevice without deleteData and DevicePairingDelegate demote to Ghost preserve partition history and protect non-holder slots`() async throws {
    try await ConnectionManagerTestHarness.withHarness(requiresActivePairingSession: true) { harness in
      let manager = harness.manager
      let ask = harness.accessorySetupKit
      ask.setPairedAccessories([ASAccessory(bluetoothIdentifier: harness.peripheralID, displayName: "PrimaryRadio")])
      _ = try await ask.activateSession()

      let otherRadioID = UUID()
      let otherDeviceID = UUID()
      _ = try await harness.runtime.seedBackup(
        devices: [
          TestRustRuntime.SeedDevice(
            id: otherDeviceID,
            radioID: otherRadioID,
            publicKey: Data(repeating: 0x99, count: TestMeshLink.publicKeyLength),
            nodeName: "SecondaryRadio",
            isActive: false
          )
        ]
      )

      let bleResult = try await harness.connectBLE()
      guard case let .operational(snapshot) = bleResult else {
        Issue.record("Expected operational BLE snapshot")
        return
      }
      let radioID = snapshot.device.radioID
      let publicChannel = try #require(try await manager.persistenceStore.fetchChannel(radioID: radioID, index: 0))
      _ = try await snapshot.services.chatSendQueueService.enqueueChannelMessage(
        text: "PreservedAcrossGhostForget",
        to: publicChannel
      )

      var clearedLastConnectedCount = 0
      manager.onLastConnectedDeviceCleared = { clearedLastConnectedCount += 1 }

      let declinedContext = try #require(manager.captureCurrentRemoval())
      ask.removeAccessoryError = DevicePairingError.cancelled
      let declinedOutcome = try await manager.forgetDevice(declinedContext, deleteData: false)
      if case .cancelled = declinedOutcome {} else {
        Issue.record("Expected .cancelled when user declines Remove Accessory, got \(declinedOutcome)")
      }
      #expect(manager.connectionState == .ready)
      #expect(manager.lastConnectedDeviceID == harness.peripheralID)
      #expect(ask.accessory(for: harness.peripheralID) != nil)

      ask.removeAccessoryError = nil
      try await manager.deleteDevice(id: otherDeviceID)
      #expect(manager.lastConnectedDeviceID == harness.peripheralID)
      #expect(LastConnectionStore(defaults: harness.defaults).bondVerifiedDeviceID == harness.peripheralID)
      #expect(clearedLastConnectedCount == 0)

      let confirmContext = try #require(manager.captureCurrentRemoval())
      let forgetOutcome = try await manager.forgetDevice(confirmContext, deleteData: false)
      if case .removed = forgetOutcome {} else {
        Issue.record("Expected .removed when forgetting live radio, got \(forgetOutcome)")
      }
      #expect(manager.connectionState == .disconnected)
      #expect(manager.connectedDevice == nil)
      #expect(manager.connectionIntent == .userDisconnected)
      #expect(manager.lastConnectedDeviceID == nil)
      #expect(LastConnectionStore(defaults: harness.defaults).bondVerifiedDeviceID == nil)
      #expect(clearedLastConnectedCount == 1)
      #expect(ask.accessory(for: harness.peripheralID) == nil)

      let ghostDevice = try #require(try await manager.persistenceStore.fetchDevice(radioID: radioID))
      #expect(!ghostDevice.isActive)
      #expect(ghostDevice.connectionMethods.isEmpty)
      #expect(ghostDevice.id != harness.peripheralID)
      let survivingMessages = try await manager.persistenceStore.fetchMessages(radioID: radioID, channelIndex: 0)
      #expect(survivingMessages.map(\.text) == ["PreservedAcrossGhostForget"])
    }

    try await ConnectionManagerTestHarness.withHarness(requiresActivePairingSession: true) { harness in
      let manager = harness.manager
      let ask = harness.accessorySetupKit
      ask.setPairedAccessories([ASAccessory(bluetoothIdentifier: harness.peripheralID, displayName: "DualRadio")])
      _ = try await ask.activateSession()

      _ = try await harness.connectBLE()
      let radioID = try #require(manager.connectedDevice?.radioID)
      _ = try await harness.connectWiFi(host: "192.168.1.77", port: 5000)
      #expect(manager.currentTransportType == .wifi)

      ask.simulateAccessoryRemoved(harness.peripheralID)
      try await waitUntil("external BLE accessory removal should strip Bluetooth method while keeping WiFi session") {
        let updated = try await manager.persistenceStore.fetchDevice(radioID: radioID)
        return updated?.bluetoothPeripheralID == nil
      }
      #expect(manager.connectionState == .ready)
      #expect(manager.currentTransportType == .wifi)
      let retainedDevice = try #require(try await manager.persistenceStore.fetchDevice(radioID: radioID))
      #expect(retainedDevice.connectionMethods == [.wifi(host: "192.168.1.77", port: 5000, displayName: nil)])
      #expect(LastConnectionStore(defaults: harness.defaults).bondVerifiedDeviceID == nil)
    }
  }

  @Test
  func `destructive forgetDevice with deleteData rolls back on cancelled pairing prompt and wipes radio partition and secrets on confirmation`() async throws {
    let remoteSessionKey = Data(repeating: 0xAB, count: TestMeshLink.publicKeyLength)
    let repeaterWire = ConnectionManagerTestHarness.ContactWireEntry(
      publicKey: remoteSessionKey,
      name: "RepeaterVault",
      typeRawValue: ContactType.repeater.rawValue
    )
    try await ConnectionManagerTestHarness.withHarness(
      contacts: [repeaterWire],
      requiresActivePairingSession: true
    ) { harness in
      let manager = harness.manager
      let ask = harness.accessorySetupKit
      ask.setPairedAccessories([ASAccessory(bluetoothIdentifier: harness.peripheralID, displayName: "EraseRadio")])
      _ = try await ask.activateSession()

      let bleResult = try await harness.connectBLE()
      guard case let .operational(snapshot) = bleResult else {
        Issue.record("Expected operational BLE snapshot")
        return
      }
      let radioID = snapshot.device.radioID
      let publicChannel = try #require(try await manager.persistenceStore.fetchChannel(radioID: radioID, index: 0))
      _ = try await snapshot.services.chatSendQueueService.enqueueChannelMessage(
        text: "WipeMeOnErase",
        to: publicChannel
      )

      let repeaterContact = try #require(
        try await manager.persistenceStore.fetchContact(radioID: radioID, publicKey: remoteSessionKey)
      )
      _ = try await snapshot.services.remoteNodeService.loginContact(
        radioID: radioID,
        contact: repeaterContact,
        password: "top-secret",
        rememberPassword: true
      )
      #expect(try harness.runtime.host.secretStore.hasPassword(forNodeKey: remoteSessionKey))

      ask.removeAccessoryError = DevicePairingError.cancelled
      let cancelContext = try #require(manager.captureCurrentRemoval())
      let cancelledResult = try await manager.forgetDevice(cancelContext, deleteData: true)
      if case .cancelled = cancelledResult {} else {
        Issue.record("Expected .cancelled when user cancels destructive erase prompt, got \(cancelledResult)")
      }
      #expect(manager.connectionState == .ready)
      #expect(manager.radioCleanup[radioID] == nil)
      #expect(try await manager.persistenceStore.fetchPendingRadioErases().isEmpty)
      #expect(try await manager.persistenceStore.fetchDevice(radioID: radioID) != nil)
      #expect(try await manager.persistenceStore.fetchMessages(radioID: radioID, channelIndex: 0).count == 1)
      #expect(try harness.runtime.host.secretStore.hasPassword(forNodeKey: remoteSessionKey))

      ask.removeAccessoryError = nil
      let eraseContext = try #require(manager.captureCurrentRemoval())
      let erasedResult = try await manager.forgetDevice(eraseContext, deleteData: true)
      if case .removed = erasedResult {} else {
        Issue.record("Expected .removed when confirming destructive erase, got \(erasedResult)")
      }

      #expect(manager.connectionState == .disconnected)
      #expect(manager.connectedDevice == nil)
      #expect(manager.lastConnectedDeviceID == nil)
      #expect(ask.accessory(for: harness.peripheralID) == nil)
      #expect(manager.radioCleanup[radioID]?.state == .completed)
      #expect(try await manager.persistenceStore.fetchPendingRadioErases().isEmpty)
      #expect(try await manager.persistenceStore.fetchDevice(radioID: radioID) == nil)
      #expect(try await manager.persistenceStore.fetchMessages(radioID: radioID, channelIndex: 0).isEmpty)
      #expect(try !harness.runtime.host.secretStore.hasPassword(forNodeKey: remoteSessionKey))
    }
  }

  @Test
  func `factoryResetAndEraseRadio persists pending cleanup on pairing failure and resumePendingRadioErases retries only local cleanup`() async throws {
    try await ConnectionManagerTestHarness.withHarness(requiresActivePairingSession: true) { harness in
      let manager = harness.manager
      let ask = harness.accessorySetupKit
      ask.setPairedAccessories([ASAccessory(bluetoothIdentifier: harness.peripheralID, displayName: "ResetRadio")])
      _ = try await ask.activateSession()

      _ = try await harness.connectBLE()
      let radioID = try #require(manager.connectedDevice?.radioID)
      harness.bleResponder.clearSentFrames()

      ask.removeAccessoryError = DevicePairingError.cancelled
      let resetContext = try #require(manager.captureCurrentRemoval())
      await #expect(throws: DevicePairingError.cancelled) {
        _ = try await manager.factoryResetAndEraseRadio(resetContext)
      }

      let factoryResetFramesAfterAttempt1 = harness.bleResponder.sentFrames.filter {
        $0.first == ConnectionManagerTestHarness.RadioResponder.cmdFactoryReset
      }
      #expect(factoryResetFramesAfterAttempt1.count == 1)
      #expect(manager.radioCleanup[radioID]?.state == .failed)
      let pendingErases = try await manager.persistenceStore.fetchPendingRadioErases()
      #expect(pendingErases.map(\.radioID) == [radioID])
      #expect(pendingErases.first?.isFactoryReset == true)
      #expect(try await manager.persistenceStore.fetchDevice(radioID: radioID) != nil)

      ask.removeAccessoryError = nil
      await manager.resumePendingRadioErases(pairingReady: true)

      let factoryResetFramesAfterRetry = harness.bleResponder.sentFrames.filter {
        $0.first == ConnectionManagerTestHarness.RadioResponder.cmdFactoryReset
      }
      #expect(factoryResetFramesAfterRetry.count == 1)
      #expect(manager.radioCleanup[radioID]?.state == .completed)
      #expect(ask.accessory(for: harness.peripheralID) == nil)
      #expect(try await manager.persistenceStore.fetchPendingRadioErases().isEmpty)
      #expect(try await manager.persistenceStore.fetchDevice(radioID: radioID) == nil)
      #expect(manager.connectionState == .disconnected)
      #expect(manager.lastConnectedDeviceID == nil)
    }
  }

  @Test
  func `contact pruning preserves favorites and powerOffCurrentLink handles CLI rejection silence completion and cleanup token revocation`() async throws {
    let favKey = Data(repeating: 0x61, count: TestMeshLink.publicKeyLength)
    let staleKey = Data(repeating: 0x62, count: TestMeshLink.publicKeyLength)
    let contacts = [
      ConnectionManagerTestHarness.ContactWireEntry(publicKey: favKey, name: "FavPeer"),
      ConnectionManagerTestHarness.ContactWireEntry(publicKey: staleKey, name: "TransientPeer")
    ]
    try await ConnectionManagerTestHarness.withHarness(contacts: contacts) { harness in
      let manager = harness.manager

      do {
        _ = try await manager.unfavoritedNodeCount()
        Issue.record("Expected disconnected unfavoritedNodeCount to throw notConnected")
      } catch ConnectionError.notConnected {}
      do {
        _ = try await manager.removeUnfavoritedNodes()
        Issue.record("Expected disconnected removeUnfavoritedNodes to throw notConnected")
      } catch ConnectionError.notConnected {}
      do {
        _ = try await manager.removeStaleNodes(olderThanDays: 30)
        Issue.record("Expected disconnected removeStaleNodes to throw notConnected")
      } catch ConnectionError.notConnected {}

      let bleResult = try await harness.connectBLE()
      guard case let .operational(snapshot) = bleResult else {
        Issue.record("Expected operational BLE snapshot")
        return
      }
      let radioID = snapshot.device.radioID
      let favContact = try #require(try await manager.persistenceStore.fetchContact(radioID: radioID, publicKey: favKey))
      _ = try await snapshot.services.contactService.setContactFavorite(favContact.id, isFavorite: true)

      #expect(try await manager.unfavoritedNodeCount() == 1)
      let pruneResult = try await manager.removeUnfavoritedNodes()
      #expect(pruneResult.removed == 1)
      #expect(pruneResult.total == 1)
      #expect(pruneResult.deferredCount == 0)
      let remainingContacts = try await manager.persistenceStore.fetchContacts(radioID: radioID)
      #expect(remainingContacts.map(\.name) == ["FavPeer"])

      harness.bleResponder.setPowerOffOutcome(.cliReply("Unknown command"))
      do {
        _ = try await manager.powerOffCurrentLink()
        Issue.record("Expected powerOffCurrentLink to throw powerOffUnsupported")
      } catch SettingsServiceError.powerOffUnsupported {}
      #expect(manager.connectionState == .ready)
      #expect(manager.connectionIntent.wantsConnection)

      harness.bleResponder.setPowerOffOutcome(.silence)
      let powerOffTokenBox = Mutex<UUID?>(nil)
      let powerOffTask = Task { @MainActor in
        let token = try await manager.powerOffCurrentLink()
        powerOffTokenBox.withLock { $0 = token }
      }
      try await waitUntil("poweroff CLI command reaches wire") {
        harness.bleResponder.sentFrames.contains {
          $0.first == ConnectionManagerTestHarness.RadioResponder.cmdRunCliCommand
        }
      }
      #expect(manager.powerOffSuppressesReconnect(for: harness.peripheralID))

      try await waitUntil("advancing TestRustClock elapses poweroff silence grace") {
        if powerOffTokenBox.withLock({ $0 }) != nil { return true }
        if harness.runtime.clock.sleeperCount > 0 {
          harness.runtime.clock.advance(milliseconds: 5000)
        }
        return powerOffTokenBox.withLock { $0 } != nil
      }
      try await powerOffTask.value

      let cleanupToken = try #require(powerOffTokenBox.withLock { $0 })
      #expect(manager.powerOffOwnsCleanup(cleanupToken))
      #expect(manager.connectionState == .disconnected)
      #expect(manager.connectionIntent == .userDisconnected)

      _ = await manager.disconnect(reason: .userInitiated)
      #expect(!manager.powerOffOwnsCleanup(cleanupToken))
    }
  }
}
