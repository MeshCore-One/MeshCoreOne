import Foundation
@testable import MC1Services
@testable import MC1TestSupport
import Synchronization
import Testing

@Suite("ConnectionManager Pairing, Forget Device, Radio Erase & Power-Off", .timeLimit(.minutes(1)))
@MainActor
struct ConnectionManagerPairingAndEraseTests {
  @Test
  func `pairNewDevice guards re-entry stops BLE scan before picker and prunes orphaned system accessories`() async throws {
    try await ConnectionManagerTestHarness.withHarness(requiresActivePairingSession: true) { harness in
      let manager = harness.manager
      let ask = harness.accessorySetupKit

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
      ask.setPairedAccessories([.init(bluetoothIdentifier: harness.peripheralID, displayName: "PairedRadio")])
      ask.setPickerResult(.success(harness.peripheralID))

      let pairTask = Task { @MainActor in
        try await manager.pairNewDevice()
      }
      for await _ in pickerEntered.stream {
        break
      }
      #expect(manager.isPairingInProgress)
      await #expect(throws: DevicePairingError.alreadyInProgress) {
        _ = try await manager.pairNewDevice()
      }
      #expect(manager.isPairingInProgress)
      #expect(await harness.stateMachine.stopScanningCallCount == 1)
      #expect(await !harness.stateMachine.isScanning)

      pickerGate.continuation.finish()
      let pairResult = try await pairTask.value
      guard case let .operational(pairedSnapshot) = pairResult else {
        Issue.record("Expected pairNewDevice to produce operational snapshot")
        return
      }
      #expect(manager.connectionState == .ready)
      #expect(pairedSnapshot.device.bluetoothPeripheralID == harness.peripheralID)

      let orphanID = UUID()
      ask.setPairedAccessories([
        .init(bluetoothIdentifier: harness.peripheralID, displayName: "LiveRadio"),
        .init(bluetoothIdentifier: orphanID, displayName: "OrphanRadio")
      ])
      let missing = try await manager.systemAccessoriesMissingDeviceRecord()
      #expect(missing.map(\.id) == [orphanID])

      let requestIDBeforeRemoval = try #require(manager.connectionRequestID)
      manager.isPairingFlowActive = true
      ask.emitAccessoryRemovedDuringRemoveDevice = true
      try await manager.removeSystemAccessoriesMissingDeviceRecord([harness.peripheralID, orphanID])
      ask.simulateAccessoryRemoved(orphanID)
      await Task.yield()
      #expect(ask.removeAccessoryCallCount == 1)
      #expect(ask.lastRemovedDeviceID == orphanID)
      #expect(ask.accessory(for: harness.peripheralID) != nil)
      #expect(ask.accessory(for: orphanID) == nil)
      #expect(manager.connectionRequestID == requestIDBeforeRemoval)
      #expect(manager.connectionState == .ready)

      let freshID = UUID()
      ask.setPairedAccessories([
        .init(bluetoothIdentifier: harness.peripheralID, displayName: "LiveRadio"),
        .init(bluetoothIdentifier: freshID, displayName: "FreshRadio")
      ])
      ask.setPickerResult(.success(freshID))
      ask.pickerEnteredSignal = nil
      ask.pickerGate = nil
      let freshResult = try await manager.pairNewDevice()
      manager.isPairingFlowActive = false
      guard case let .operational(freshSnapshot) = freshResult else {
        Issue.record("Expected fresh pairing after orphan cleanup to reach operational state")
        return
      }
      #expect(freshSnapshot.device.bluetoothPeripheralID == freshID)
    }
  }

  @Test
  func `forgetDevice without deleteData and DevicePairingDelegate demote to Ghost preserve partition history and protect non-holder slots`() async throws {
    try await ConnectionManagerTestHarness.withHarness(requiresActivePairingSession: true) { harness in
      let manager = harness.manager
      let ask = harness.accessorySetupKit
      ask.setPairedAccessories([.init(bluetoothIdentifier: harness.peripheralID, displayName: "PrimaryRadio")])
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
      _ = try await snapshot.services.messageService.enqueueChannelMessage(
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
      try await manager.deleteDevice(radioID: otherRadioID)
      #expect(manager.lastConnectedDeviceID == harness.peripheralID)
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
      #expect(clearedLastConnectedCount == 1)
      #expect(ask.accessory(for: harness.peripheralID) == nil)

      let ghostDevice = try #require(try await manager.persistenceStore.fetchDevice(radioID: radioID))
      #expect(ghostDevice.pairingState == .ghost)
      #expect(ghostDevice.connectionMethods.isEmpty)
      #expect(ghostDevice.bluetoothPeripheralID == nil)
      let survivingMessages = try await manager.persistenceStore.fetchMessages(radioID: radioID, channelID: publicChannel.id)
      #expect(survivingMessages.map(\.text) == ["PreservedAcrossGhostForget"])
    }

    try await ConnectionManagerTestHarness.withHarness(requiresActivePairingSession: true) { harness in
      let manager = harness.manager
      let ask = harness.accessorySetupKit
      ask.setPairedAccessories([.init(bluetoothIdentifier: harness.peripheralID, displayName: "DualRadio")])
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
      ask.setPairedAccessories([.init(bluetoothIdentifier: harness.peripheralID, displayName: "EraseRadio")])
      _ = try await ask.activateSession()

      let bleResult = try await harness.connectBLE()
      guard case let .operational(snapshot) = bleResult else {
        Issue.record("Expected operational BLE snapshot")
        return
      }
      let radioID = snapshot.device.radioID
      let publicChannel = try #require(try await manager.persistenceStore.fetchChannel(radioID: radioID, index: 0))
      _ = try await snapshot.services.messageService.enqueueChannelMessage(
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
      #expect(try await manager.persistenceStore.fetchMessages(radioID: radioID, channelID: publicChannel.id).count == 1)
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
      #expect(try await manager.persistenceStore.fetchMessages(radioID: radioID, channelID: publicChannel.id).isEmpty)
      #expect(try !harness.runtime.host.secretStore.hasPassword(forNodeKey: remoteSessionKey))
    }
  }

  @Test
  func `factoryResetAndEraseRadio persists pending cleanup on pairing failure and resumePendingRadioErases retries only local cleanup`() async throws {
    try await ConnectionManagerTestHarness.withHarness(requiresActivePairingSession: true) { harness in
      let manager = harness.manager
      let ask = harness.accessorySetupKit
      ask.setPairedAccessories([.init(bluetoothIdentifier: harness.peripheralID, displayName: "ResetRadio")])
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
        $0.first == CommandCode.factoryReset.rawValue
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
        $0.first == CommandCode.factoryReset.rawValue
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
  func `concurrent resumePendingRadioErases and retryRadioErase deduplicate pairing removal and do not hang or wedge reconnect`() async throws {
    try await ConnectionManagerTestHarness.withHarness(requiresActivePairingSession: true) { harness in
      let manager = harness.manager
      let ask = harness.accessorySetupKit
      ask.setPairedAccessories([.init(bluetoothIdentifier: harness.peripheralID, displayName: "ConcurrentResetRadio")])
      _ = try await ask.activateSession()

      _ = try await harness.connectBLE()
      let radioID = try #require(manager.connectedDevice?.radioID)

      ask.removeAccessoryError = DevicePairingError.cancelled
      let resetContext = try #require(manager.captureCurrentRemoval())
      await #expect(throws: DevicePairingError.cancelled) {
        _ = try await manager.factoryResetAndEraseRadio(resetContext)
      }
      let pendingTarget = try #require(try await manager.persistenceStore.fetchPendingRadioErases().first)
      #expect(pendingTarget.radioID == radioID)

      ask.removeAccessoryError = nil
      let removalGate = AsyncStream<Void>.makeStream()
      ask.removeAccessoryGate = removalGate.stream
      let callsBeforeResume = ask.removeAccessoryCallCount

      let resumeTask1 = Task { @MainActor in
        await manager.resumePendingRadioErases(pairingReady: true)
      }
      let resumeTask2 = Task { @MainActor in
        await manager.resumePendingRadioErases(pairingReady: true)
      }
      manager.retryRadioErase(pendingTarget)

      try await waitUntil("gated pairing removal should begin once") {
        ask.removeAccessoryCallCount == callsBeforeResume + 1
      }
      #expect(manager.radioEraseBlocksReconnect)
      manager.retryRadioErase(pendingTarget)
      let resumeTask3 = Task { @MainActor in
        await manager.resumePendingRadioErases(pairingReady: true)
      }

      removalGate.continuation.finish()
      await resumeTask1.value
      await resumeTask2.value
      await resumeTask3.value

      #expect(ask.removeAccessoryCallCount == callsBeforeResume + 1)
      #expect(!manager.radioEraseBlocksReconnect)
      #expect(manager.radioEraseTargets.isEmpty)
      #expect(manager.radioCleanup[radioID]?.state == .completed)
      #expect(try await manager.persistenceStore.fetchPendingRadioErases().isEmpty)

      await manager.resumePendingRadioErases(pairingReady: true)
      #expect(!manager.radioEraseBlocksReconnect)
      #expect(manager.radioEraseTargets.isEmpty)
    }
  }

  @Test
  func `contact pruning preserves favorites and virtual local CLI while powerOffCurrentLink handles CLI rejection silence completion and cleanup token revocation`() async throws {
    let radioKey = Data(repeating: 0x33, count: TestMeshLink.publicKeyLength)
    let vContactKey = try #require(VContactIdentity.publicKey(forSelfPublicKey: radioKey))
    let favKey = Data(repeating: 0x61, count: TestMeshLink.publicKeyLength)
    let staleKey = Data(repeating: 0x62, count: TestMeshLink.publicKeyLength)
    let contacts = [
      ConnectionManagerTestHarness.ContactWireEntry(publicKey: vContactKey, name: "LocalCLI"),
      ConnectionManagerTestHarness.ContactWireEntry(publicKey: favKey, name: "FavPeer"),
      ConnectionManagerTestHarness.ContactWireEntry(publicKey: staleKey, name: "TransientPeer")
    ]
    try await ConnectionManagerTestHarness.withHarness(publicKey: radioKey, contacts: contacts) { harness in
      let manager = harness.manager
      #expect(try await harness.accessorySetupKit.removeDevice(UUID()) == .notFound)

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
      let byBLE = try #require(try await manager.persistenceStore.fetchDevice(bluetoothPeripheralID: harness.peripheralID))
      #expect(byBLE.radioID == radioID)
      #expect(byBLE.pairingState == .paired)
      #expect(try await manager.persistenceStore.fetchDevice(bluetoothPeripheralID: UUID()) == nil)

      let vContact = try #require(try await manager.persistenceStore.fetchContact(radioID: radioID, publicKey: vContactKey))
      #expect(vContact.isVirtualLocalCli)
      let favContact = try #require(try await manager.persistenceStore.fetchContact(radioID: radioID, publicKey: favKey))
      #expect(!favContact.isVirtualLocalCli)
      _ = try await snapshot.services.contactService.setContactFavorite(favContact.id, isFavorite: true)

      do {
        try await snapshot.services.contactService.updateContactPreferences(contactID: vContact.id, isBlocked: true)
        Issue.record("Expected blocking virtual local CLI contact to throw virtualLocalCliNotAllowed")
      } catch ContactServiceError.virtualLocalCliNotAllowed {}
      try await snapshot.services.contactService.updateContactPreferences(contactID: favContact.id, isBlocked: true)
      let blockedFav = try #require(try await manager.persistenceStore.fetchContact(id: favContact.id))
      #expect(blockedFav.isBlocked)
      try await snapshot.services.contactService.updateContactPreferences(contactID: favContact.id, isBlocked: false)

      #expect(try await manager.unfavoritedNodeCount() == 1)
      let pruneResult = try await manager.removeUnfavoritedNodes()
      #expect(pruneResult.removed == 1)
      #expect(pruneResult.total == 1)
      #expect(pruneResult.deferredCount == 0)
      let remainingContacts = try await manager.persistenceStore.fetchContacts(radioID: radioID)
      #expect(Set(remainingContacts.map(\.name)) == Set(["FavPeer", "LocalCLI"]))

      harness.bleResponder.setPowerOffOutcome(.cliReply("Unknown command"))
      do {
        _ = try await manager.powerOffCurrentLink()
        Issue.record("Expected powerOffCurrentLink to throw powerOffUnsupported")
      } catch SettingsServiceError.powerOffUnsupported {}
      #expect(manager.connectionState == .ready)
      #expect(manager.connectionIntent.wantsConnection)

      harness.bleResponder.setPowerOffOutcome(.silence)
      let powerOffReceiptBox = Mutex<ConnectionLossReceipt?>(nil)
      let powerOffTask = Task { @MainActor in
        let receipt = try await manager.powerOffCurrentLink()
        powerOffReceiptBox.withLock { $0 = receipt }
      }
      try await waitUntil("poweroff CLI command reaches wire") {
        harness.bleResponder.sentFrames.contains {
          $0.first == CommandCode.runCliCommand.rawValue
        }
      }
      #expect(manager.connectionIntent.isUserDisconnected)

      try await waitUntil("advancing TestRustClock elapses poweroff silence grace") {
        if powerOffReceiptBox.withLock({ $0 }) != nil { return true }
        if harness.runtime.clock.sleeperCount > 0 {
          harness.runtime.clock.advance(milliseconds: 5000)
        }
        return powerOffReceiptBox.withLock { $0 } != nil
      }
      try await powerOffTask.value

      let lossReceipt = try #require(powerOffReceiptBox.withLock { $0 })
      #expect(manager.isCurrent(lossReceipt))
      #expect(manager.connectionState == .disconnected)
      #expect(manager.connectionIntent == .userDisconnected)

      _ = await manager.disconnect(reason: .userInitiated)
      #expect(!manager.isCurrent(lossReceipt))
    }
  }
}
