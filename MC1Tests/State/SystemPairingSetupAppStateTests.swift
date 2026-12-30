#if canImport(UIKit)
  import AccessorySetupKit
#endif
import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("System pairing setup AppState")
@MainActor
struct SystemPairingSetupAppStateTests {
  @Test
  func `scan with two unsaved ASK accessories sets the plural prompt and does not show the picker`() async throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    let idB = UUID()
    let idC = UUID()
    harness.mockASK.setPairedAccessories([
      ASAccessory(bluetoothIdentifier: idB, displayName: "B"),
      ASAccessory(bluetoothIdentifier: idC, displayName: "C")
    ])

    harness.appState.startDeviceScan()
    try await waitUntil(timeout: .seconds(2), "prompt should appear") {
      harness.appState.connectionUI.pendingSystemPairingSetup != nil
        && !harness.appState.connectionUI.isBusy
    }

    let prompt = try #require(harness.appState.connectionUI.pendingSystemPairingSetup)
    #expect(prompt.accessories.map(\.id) == [idB, idC])
    #expect(harness.mockASK.showPickerCallCount == 0)
    #expect(harness.appState.connectionManager.shouldDeferOpportunisticReconnect)
  }

  @Test
  func `forgetting one of two unsaved accessories opens the picker and leaves the sibling`() async throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    let idB = UUID()
    let idC = UUID()
    harness.mockASK.setPairedAccessories([
      ASAccessory(bluetoothIdentifier: idB, displayName: "B"),
      ASAccessory(bluetoothIdentifier: idC, displayName: "C")
    ])
    harness.mockASK.setPickerResult(.failure(AccessorySetupKitError.pickerDismissed))
    harness.appState.connectionUI.pendingSystemPairingSetup = SystemPairingSetupPrompt(
      accessories: [SystemPairedAccessory(id: idB, name: "B")]
    )

    harness.appState.confirmSystemPairingSetup()
    try await waitUntil(timeout: .seconds(2), "confirm should finish") {
      !harness.appState.connectionUI.isBusy
    }

    #expect(harness.appState.connectionUI.pendingSystemPairingSetup == nil)
    #expect(harness.mockASK.lastRemovedDeviceID == idB)
    #expect(harness.mockASK.showPickerCallCount == 1)
    #expect(harness.mockASK.pairedAccessories.map(\.bluetoothIdentifier) == [idC])
  }

  @Test
  func `confirming orphan removal with system accessoryRemoved callback preserves request ID and presents picker`() async throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    let existingDeviceID = UUID()
    let orphanID = UUID()
    harness.mockASK.isSessionActive = false
    await harness.radio.holdReplies(for: .appStart)
    let connectTask = Task { try? await harness.appState.connectionManager.connect(to: existingDeviceID) }
    defer {
      Task {
        await harness.radio.releaseAllGates()
        _ = await connectTask.value
      }
    }
    try await waitUntil("existing connect should register request ID") {
      harness.appState.connectionManager.connectionRequestID != nil
    }
    let requestIDBeforeConfirm = try #require(harness.appState.connectionManager.connectionRequestID)
    harness.mockASK.isSessionActive = true

    harness.mockASK.setPairedAccessories([
      ASAccessory(bluetoothIdentifier: orphanID, displayName: "Orphan")
    ])
    harness.mockASK.emitAccessoryRemovedDuringRemoveDevice = true
    harness.mockASK.setPickerResult(.failure(AccessorySetupKitError.pickerDismissed))
    harness.appState.connectionUI.pendingSystemPairingSetup = SystemPairingSetupPrompt(
      accessories: [SystemPairedAccessory(id: orphanID, name: "Orphan")]
    )

    harness.appState.confirmSystemPairingSetup()
    try await waitUntil(timeout: .seconds(2), "confirm should present picker after orphan removal") {
      !harness.appState.connectionUI.isBusy
    }

    #expect(harness.mockASK.removeAccessoryCallCount == 1)
    #expect(harness.mockASK.lastRemovedDeviceID == orphanID)
    #expect(harness.appState.connectionManager.connectionRequestID == requestIDBeforeConfirm)
    #expect(harness.mockASK.showPickerCallCount == 1)
  }

  @Test
  func `declining iOS Remove Accessory does not fail connection or open the picker`() async throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    let idB = UUID()
    let idC = UUID()
    harness.mockASK.setPairedAccessories([
      ASAccessory(bluetoothIdentifier: idB, displayName: "B"),
      ASAccessory(bluetoothIdentifier: idC, displayName: "C")
    ])
    #if canImport(UIKit)
      harness.mockASK.removeAccessoryError = NSError(
        domain: ASError.errorDomain,
        code: ASError.Code.userCancelled.rawValue
      )
    #endif
    harness.appState.connectionUI.pendingSystemPairingSetup = SystemPairingSetupPrompt(
      accessories: [
        SystemPairedAccessory(id: idB, name: "B"),
        SystemPairedAccessory(id: idC, name: "C")
      ]
    )

    harness.appState.confirmSystemPairingSetup()
    try await waitUntil(timeout: .seconds(2), "confirm should finish") {
      !harness.appState.connectionUI.isBusy
    }

    #expect(harness.appState.connectionUI.connectionAlert == .none)
    #expect(harness.mockASK.showPickerCallCount == 0)
    let remaining = try await harness.appState.connectionManager.systemAccessoriesMissingDeviceRecord()
    #expect(Set(remaining.map(\.id)) == Set([idB, idC]))
  }

  @Test
  func `pickerRestricted after Forget does not fail connection and retries on become-active`() async throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    let idB = UUID()
    harness.mockASK.setPairedAccessories([ASAccessory(bluetoothIdentifier: idB, displayName: "B")])
    harness.mockASK.setPickerResult(.failure(AccessorySetupKitError.pickerRestricted))
    harness.appState.connectionUI.pendingSystemPairingSetup = SystemPairingSetupPrompt(
      accessories: [SystemPairedAccessory(id: idB, name: "B")]
    )

    harness.appState.confirmSystemPairingSetup()
    try await waitUntil(timeout: .seconds(2), "first picker attempt should finish") {
      !harness.appState.connectionUI.isBusy
        && harness.appState.shouldCompleteFreshPairingOnForeground
    }

    #expect(harness.appState.connectionUI.connectionAlert.isPresented == false)
    #expect(harness.mockASK.showPickerCallCount == 1)
    #expect(harness.appState.connectionManager.shouldDeferOpportunisticReconnect)

    harness.mockASK.setPickerResult(.failure(AccessorySetupKitError.pickerDismissed))
    await harness.appState.handleReturnToForeground()
    try await waitUntil(timeout: .seconds(2), "foreground retry should present the picker") {
      harness.mockASK.showPickerCallCount == 2
        && !harness.appState.connectionUI.isBusy
    }

    #expect(harness.appState.connectionUI.connectionAlert.isPresented == false)
    #expect(harness.appState.shouldCompleteFreshPairingOnForeground == false)
    #expect(!harness.appState.connectionManager.shouldDeferOpportunisticReconnect)
  }

  @Test
  func `a second restricted picker ends the foreground retry with an error`() async throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    harness.mockASK.setPickerResult(.failure(AccessorySetupKitError.pickerRestricted))

    harness.appState.startDeviceScan()
    await harness.appState.freshPairingTask?.value
    #expect(harness.appState.shouldCompleteFreshPairingOnForeground)

    await harness.appState.handleReturnToForeground()
    await harness.appState.freshPairingTask?.value

    #expect(harness.mockASK.showPickerCallCount == 2)
    #expect(harness.appState.connectionUI.connectionAlert.isPresented)
    #expect(harness.appState.connectionUI.connectionAlert.message == L10n.Localizable.Error.AccessorySetup.pickerRestricted)
    #expect(!harness.appState.shouldCompleteFreshPairingOnForeground)
    #expect(!harness.appState.connectionUI.isBusy)
    #expect(!harness.appState.connectionManager.shouldDeferOpportunisticReconnect)
    await harness.appState.handleReturnToForeground()
    #expect(harness.mockASK.showPickerCallCount == 2)
    harness.appState.shutdown()
  }

  @Test
  func `repeated foreground callbacks admit only one picker retry`() async throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    harness.mockASK.setPickerResult(.failure(AccessorySetupKitError.pickerRestricted))
    harness.appState.startDeviceScan()
    await harness.appState.freshPairingTask?.value
    #expect(harness.appState.shouldCompleteFreshPairingOnForeground)

    let gate = AsyncStream<Void>.makeStream()
    defer { gate.continuation.finish() }
    harness.mockASK.beforePickerResultAsync = {
      for await _ in gate.stream {
        break
      }
    }
    harness.mockASK.setPickerResult(.failure(AccessorySetupKitError.pickerDismissed))
    await harness.appState.handleReturnToForeground()
    await harness.appState.handleReturnToForeground()
    try await waitUntil(timeout: .seconds(2), "the retry should enter the picker") {
      harness.mockASK.showPickerCallCount == 2
    }
    await harness.appState.handleReturnToForeground()

    #expect(harness.appState.connectionUI.isBusy)
    #expect(!harness.appState.shouldCompleteFreshPairingOnForeground)
    gate.continuation.finish()
    await harness.appState.freshPairingTask?.value
    #expect(harness.mockASK.showPickerCallCount == 2)
    #expect(!harness.appState.connectionUI.isBusy)
    #expect(!harness.appState.connectionManager.shouldDeferOpportunisticReconnect)
    #expect(!harness.appState.connectionUI.connectionAlert.isPresented)
    harness.appState.shutdown()
  }

  @Test
  func `auth failure after Forget routes through presentFreshPairingFailure`() async throws {
    let harness = try makeHarness(injectTransport: true)
    defer { harness.cleanup() }
    let idB = UUID()
    harness.mockASK.setPairedAccessories([ASAccessory(bluetoothIdentifier: idB, displayName: "B")])
    harness.mockASK.setPickerResult(.success(idB))
    harness.mockASK.isSessionActive = false
    await harness.radio.setConnectError(BLEError.authenticationFailed)
    _ = try? await harness.appState.connectionManager.connect(to: idB)
    try await waitUntil("failed auth connect should settle disconnected while wanting connection") {
      harness.appState.connectionManager.connectionState == .disconnected
        && harness.appState.connectionManager.connectionIntent.wantsConnection
    }
    harness.appState.connectionUI.pendingSystemPairingSetup = SystemPairingSetupPrompt(
      accessories: [SystemPairedAccessory(id: idB, name: "B")]
    )

    harness.appState.confirmSystemPairingSetup()
    try await waitUntil(timeout: .seconds(5), "auth failure should present") {
      !harness.appState.connectionUI.isBusy
        && harness.appState.connectionUI.connectionAlert.isPresented
    }

    let failure = try #require(harness.appState.connectionUI.connectionAlert.pairingFailure)
    #expect(failure.kind == .pinRejected)
    #expect(harness.appState.connectionUI.connectionAlert.title == L10n.Localizable.Alert.PairingFailed.title)
    #expect(failure.deviceID == idB)
  }

  @Test
  func `device-selection dismiss promotes a queued setup prompt and does not open the picker`() throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    let id = UUID()
    harness.appState.connectionUI.queuedSystemPairingSetup = SystemPairingSetupPrompt(
      accessories: [SystemPairedAccessory(id: id, name: "Stray")]
    )

    harness.appState.handleDeviceSelectionSheetDismissed()

    let prompt = try #require(harness.appState.connectionUI.pendingSystemPairingSetup)
    #expect(prompt.accessories.map(\.id) == [id])
    #expect(harness.appState.connectionUI.queuedSystemPairingSetup == nil)
    #expect(harness.mockASK.showPickerCallCount == 0)
  }

  @Test
  func `queued scan while connected presents leftover Forget without dropping the live radio`() async throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    let liveID = UUID()
    let leftoverID = UUID()
    harness.mockASK.isSessionActive = false
    _ = try await harness.appState.connectionManager.connect(to: liveID)
    harness.mockASK.isSessionActive = true
    harness.mockASK.setPairedAccessories([
      ASAccessory(bluetoothIdentifier: leftoverID, displayName: "Leftover")
    ])
    harness.appState.connectionUI.queuedDeviceScanAfterSelectionDismiss = true

    harness.appState.handleDeviceSelectionSheetDismissed()
    try await waitUntil(timeout: .seconds(2), "queued scan should set the prompt") {
      harness.appState.connectionUI.pendingSystemPairingSetup != nil
        && !harness.appState.connectionUI.isBusy
    }

    #expect(harness.appState.connectionUI.pendingSystemPairingSetup?.accessories.map(\.id) == [leftoverID])
    #expect(harness.appState.connectionManager.connectionState == .ready)
    #expect(harness.appState.connectionManager.connectedDevice?.bluetoothPeripheralID == liveID)
    #expect(harness.appState.connectionManager.connectionIntent.wantsConnection)
    #expect(harness.mockASK.showPickerCallCount == 0)

    harness.appState.cancelSystemPairingSetup()

    #expect(harness.appState.connectionUI.pendingSystemPairingSetup == nil)
    #expect(harness.appState.connectionManager.connectionState == .ready)
    #expect(harness.appState.connectionManager.connectedDevice?.bluetoothPeripheralID == liveID)
    #expect(harness.appState.connectionManager.connectionIntent.wantsConnection)
    #expect(!harness.appState.connectionManager.shouldDeferOpportunisticReconnect)
  }

  @Test
  func `setup-sheet swipe dismiss (pending already nil) ends pairing-flow deferral`() throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    harness.appState.connectionManager.isPairingFlowActive = true
    harness.appState.connectionUI.pendingSystemPairingSetup = nil

    harness.appState.handleSystemPairingSetupSheetDismissed()

    #expect(harness.appState.connectionUI.pendingSystemPairingSetup == nil)
    #expect(!harness.appState.connectionManager.shouldDeferOpportunisticReconnect)
  }

  @Test
  func `setup-sheet onDismiss with a replacement prompt keeps it`() throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    let id = UUID()
    harness.appState.connectionManager.isPairingFlowActive = true
    harness.appState.connectionUI.pendingSystemPairingSetup = SystemPairingSetupPrompt(
      accessories: [SystemPairedAccessory(id: id, name: "B")]
    )

    harness.appState.handleSystemPairingSetupSheetDismissed()

    let prompt = try #require(harness.appState.connectionUI.pendingSystemPairingSetup)
    #expect(prompt.accessories.map(\.id) == [id])
    #expect(harness.appState.connectionManager.shouldDeferOpportunisticReconnect)
  }

  @Test
  func `device-selection dismiss does not replace a live setup prompt`() throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    let liveID = UUID()
    let queuedID = UUID()
    harness.appState.connectionUI.pendingSystemPairingSetup = SystemPairingSetupPrompt(
      accessories: [SystemPairedAccessory(id: liveID, name: "Live")]
    )
    harness.appState.connectionUI.queuedSystemPairingSetup = SystemPairingSetupPrompt(
      accessories: [SystemPairedAccessory(id: queuedID, name: "Queued")]
    )
    harness.appState.connectionManager.isPairingFlowActive = true

    harness.appState.handleDeviceSelectionSheetDismissed()

    let prompt = try #require(harness.appState.connectionUI.pendingSystemPairingSetup)
    #expect(prompt.accessories.map(\.id) == [liveID])
    #expect(harness.appState.connectionUI.queuedSystemPairingSetup == nil)
    #expect(harness.mockASK.showPickerCallCount == 0)
  }

  @Test
  func `startDeviceScan does not replace a live setup prompt`() async throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    let idA = UUID()
    let idB = UUID()
    harness.mockASK.setPairedAccessories([
      ASAccessory(bluetoothIdentifier: idB, displayName: "B")
    ])
    harness.appState.connectionUI.pendingSystemPairingSetup = SystemPairingSetupPrompt(
      accessories: [SystemPairedAccessory(id: idA, name: "A")]
    )
    harness.appState.connectionManager.isPairingFlowActive = true

    harness.appState.startDeviceScan()
    try await waitUntil(timeout: .seconds(2), "scan should finish") {
      !harness.appState.connectionUI.isBusy
    }

    let prompt = try #require(harness.appState.connectionUI.pendingSystemPairingSetup)
    #expect(prompt.accessories.map(\.id) == [idA])
    #expect(harness.mockASK.showPickerCallCount == 0)
    #expect(harness.appState.connectionManager.shouldDeferOpportunisticReconnect)
  }

  @Test
  func `became-active picker retry is skipped while setup is pending`() async throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    let id = UUID()
    harness.mockASK.setPairedAccessories([
      ASAccessory(bluetoothIdentifier: id, displayName: "B")
    ])
    harness.appState.connectionUI.pendingSystemPairingSetup = SystemPairingSetupPrompt(
      accessories: [SystemPairedAccessory(id: id, name: "B")]
    )
    harness.appState.connectionManager.isPairingFlowActive = true

    await harness.appState.handleReturnToForeground()

    #expect(harness.appState.connectionUI.pendingSystemPairingSetup?.accessories.map(\.id) == [id])
    #expect(harness.appState.connectionUI.isBusy == false)
    #expect(harness.mockASK.showPickerCallCount == 0)
  }

  @Test
  func `became-active without a pairing operation does not open a picker`() async throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    let id = UUID()
    harness.mockASK.setPairedAccessories([ASAccessory(bluetoothIdentifier: id, displayName: "B")])

    await harness.appState.handleReturnToForeground()

    #expect(harness.appState.connectionUI.pendingSystemPairingSetup == nil)
    #expect(!harness.appState.connectionUI.isBusy)
    #expect(harness.mockASK.showPickerCallCount == 0)
  }

  @Test
  func `foreground restoration runs before resuming a pending picker retry`() async throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    var events: [String] = []
    await harness.stateMachine.setLifecycleHandlers(becomeActive: {
      await MainActor.run { events.append("becomeActive") }
    })
    harness.mockASK.setPickerResult(.failure(AccessorySetupKitError.pickerRestricted))
    harness.appState.startDeviceScan()
    await harness.appState.freshPairingTask?.value
    #expect(harness.appState.shouldCompleteFreshPairingOnForeground)

    harness.mockASK.beforePickerResultAsync = {
      events.append("picker")
    }
    harness.mockASK.setPickerResult(.failure(AccessorySetupKitError.pickerDismissed))
    await harness.appState.handleReturnToForeground()
    await harness.appState.freshPairingTask?.value

    #expect(events == ["becomeActive", "picker"])
    #expect(!harness.appState.shouldCompleteFreshPairingOnForeground)
    #expect(!harness.appState.connectionManager.isPairingFlowActive)
  }

  @Test
  func `foreground restoration clears a superseded pairing claim before become-active`() async throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    let manager = harness.appState.connectionManager
    let pairingFlowBox = MutableBox<Bool?>(nil)
    await harness.stateMachine.setLifecycleHandlers(becomeActive: {
      let active = await MainActor.run { manager.isPairingFlowActive }
      pairingFlowBox.value = active
    })
    harness.mockASK.setPickerResult(.failure(AccessorySetupKitError.pickerRestricted))
    harness.appState.startDeviceScan()
    await harness.appState.freshPairingTask?.value
    #expect(harness.appState.shouldCompleteFreshPairingOnForeground)

    let next = harness.appState.connectionUI.beginConnectionAction()
    defer { harness.appState.connectionUI.finishConnectionAction(next) }
    await harness.appState.handleReturnToForeground()

    #expect(pairingFlowBox.value == false)
    #expect(!harness.appState.shouldCompleteFreshPairingOnForeground)
    #expect(!harness.appState.connectionManager.isPairingFlowActive)
    #expect(harness.mockASK.showPickerCallCount == 1)
  }

  @Test
  func `cancelling setup ends pairing-flow deferral`() throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    harness.appState.connectionManager.isPairingFlowActive = true
    harness.appState.connectionUI.pendingSystemPairingSetup = SystemPairingSetupPrompt(
      accessories: [SystemPairedAccessory(id: UUID(), name: "B")]
    )

    harness.appState.cancelSystemPairingSetup()

    #expect(harness.appState.connectionUI.pendingSystemPairingSetup == nil)
    #expect(!harness.appState.connectionManager.shouldDeferOpportunisticReconnect)
  }

  @Test
  func `setup-sheet dismissal after removal preserves the initial picker`() async throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    let id = UUID()
    harness.mockASK.setPairedAccessories([ASAccessory(bluetoothIdentifier: id, displayName: "Radio")])
    harness.appState.connectionUI.pendingSystemPairingSetup = SystemPairingSetupPrompt(
      accessories: [SystemPairedAccessory(id: id, name: "Radio")]
    )
    let gate = AsyncStream<Void>.makeStream()
    defer { gate.continuation.finish() }
    harness.mockASK.beforePickerResultAsync = {
      for await _ in gate.stream {
        break
      }
    }
    harness.mockASK.setPickerResult(.failure(AccessorySetupKitError.pickerDismissed))

    harness.appState.confirmSystemPairingSetup()
    try await waitUntil(timeout: .seconds(2), "removal should advance to the picker") {
      harness.mockASK.showPickerCallCount == 1
    }
    harness.appState.handleSystemPairingSetupSheetDismissed()

    #expect(harness.mockASK.removeAccessoryCallCount == 1)
    #expect(harness.appState.connectionUI.isBusy)
    #expect(harness.appState.connectionManager.shouldDeferOpportunisticReconnect)
    let worker = try #require(harness.appState.freshPairingTask)
    #expect(!worker.isCancelled)
    gate.continuation.finish()
    await worker.value
    #expect(!harness.appState.connectionUI.isBusy)
    #expect(!harness.appState.connectionManager.shouldDeferOpportunisticReconnect)
    #expect(!harness.appState.connectionUI.connectionAlert.isPresented)
  }

  @Test
  func `setup-sheet onDismiss during confirm does not end pairing-flow deferral`() async throws {
    let harness = try makeHarness()
    defer { harness.cleanup() }
    let idB = UUID()
    harness.mockASK.setPairedAccessories([ASAccessory(bluetoothIdentifier: idB, displayName: "B")])
    harness.mockASK.setPickerResult(.failure(AccessorySetupKitError.pickerDismissed))
    harness.appState.connectionUI.pendingSystemPairingSetup = SystemPairingSetupPrompt(
      accessories: [SystemPairedAccessory(id: idB, name: "B")]
    )

    harness.appState.confirmSystemPairingSetup()
    harness.appState.handleSystemPairingSetupSheetDismissed()
    #expect(harness.appState.connectionManager.shouldDeferOpportunisticReconnect)

    try await waitUntil(timeout: .seconds(2), "confirm should finish") {
      !harness.appState.connectionUI.isBusy
    }
    #expect(!harness.appState.connectionManager.shouldDeferOpportunisticReconnect)
  }

  @Test(arguments: [false, true])
  func `foreground return preserves an in-flight pairing request`(fails: Bool) async throws {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let suite = "test.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    defaults.set(false, forKey: AppStorageKey.hasCompletedOnboarding.rawValue)
    let mockASK = MockAccessorySetupKitService(requiresActiveSession: false)
    let deviceID = UUID()
    mockASK.isSessionActive = false
    mockASK.setPickerResult(.success(deviceID))
    let ble = TestRadioTransport(publicKey: Data(repeating: 0xA1, count: ProtocolLimits.publicKeySize))
    if fails { await ble.setConnectError(BLEError.authenticationFailed) }
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      transport: ble,
      pairing: mockASK
    )
    let appState = AppState(
      modelContainer: container,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: manager
    )
    var bodyError: (any Error)?
    do {
      await ble.holdConnect()
      appState.startDeviceScan()
      try await waitUntil(timeout: .seconds(2), "pairing should reach the held connect") {
        let held = await ble.connectIsHeld
        return manager.admittedPairingRequestID != nil && held
      }
      let operation = try #require(appState.freshPairingOperation)
      let admittedID = try #require(manager.admittedPairingRequestID)
      #expect(manager.connectionRequestID == admittedID)
      #expect(operation.requestID != admittedID)

      await appState.handleReturnToForeground()

      #expect(appState.freshPairingOperation?.actionID == operation.actionID)
      #expect(manager.isPairingFlowActive)
      #expect(appState.connectionUI.isBusy)

      await ble.releaseConnect()
      await appState.freshPairingTask?.value

      if fails {
        #expect(appState.connectionUI.connectionAlert.isPresented)
        let failure = try #require(appState.connectionUI.connectionAlert.pairingFailure)
        #expect(failure.kind == .pinRejected)
        #expect(failure.deviceID == deviceID)
        #expect(!appState.onboarding.onboardingPath.contains(.region))
      } else {
        #expect(appState.onboarding.onboardingPath.contains(.region))
        #expect(!appState.connectionUI.connectionAlert.isPresented)
      }
      #expect(appState.freshPairingOperation == nil)
      #expect(!manager.isPairingFlowActive)
      #expect(!appState.connectionUI.isBusy)
    } catch {
      bodyError = error
    }
    await ble.releaseAllGates()
    await appState.freshPairingTask?.value
    _ = await appState.disconnect(reason: .userInitiated)
    appState.tearDownAppStateSessionState()
    appState.shutdown()
    await manager.retirementTask?.value
    UserDefaults().removePersistentDomain(forName: suite)
    if let bodyError { throw bodyError }
  }

  private func makeDevice(id: UUID) -> DeviceDTO {
    DeviceDTO(
      radioID: UUID(),
      publicKey: Data(repeating: 0x01, count: 32),
      nodeName: "TestDevice",
      firmwareVersion: 9,
      firmwareVersionString: "v1.13.0",
      manufacturerName: "TestMfg",
      buildDate: "01 Jan 2025",
      maxContacts: 100,
      maxChannels: 8,
      frequency: 915_000,
      bandwidth: 250_000,
      spreadingFactor: 10,
      codingRate: 5,
      txPower: 20,
      maxTxPower: 20,
      latitude: 0,
      longitude: 0,
      blePin: 0,
      manualAddContacts: false,
      multiAcks: 2,
      telemetryModeBase: 2,
      telemetryModeLoc: 0,
      telemetryModeEnv: 0,
      advertLocationPolicy: 0,
      lastConnected: Date(),
      lastContactSync: 0,
      pairingState: .paired,
      ocvPreset: nil,
      customOCVArrayString: nil,
      connectionMethods: [.bluetooth(peripheralUUID: id, displayName: "Radio")]
    )
  }

  private struct Harness {
    let appState: AppState
    let mockASK: MockAccessorySetupKitService
    let stateMachine: MockBLEStateMachine
    let radio: TestRadioTransport
    let cleanup: () -> Void
  }

  private func makeHarness(injectTransport _: Bool = false) throws -> Harness {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let suite = "test.\(UUID().uuidString)"
    let defaults = UserDefaults(suiteName: suite)!
    defaults.removePersistentDomain(forName: suite)
    let mockASK = MockAccessorySetupKitService(requiresActiveSession: false)
    let stateMachine = MockBLEStateMachine()
    let radio = TestRadioTransport()
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: stateMachine,
      transport: radio,
      pairing: mockASK
    )
    let appState = AppState(
      modelContainer: container,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: manager
    )
    return Harness(
      appState: appState,
      mockASK: mockASK,
      stateMachine: stateMachine,
      radio: radio,
      cleanup: {
        appState.shutdown()
        Task { @MainActor in
          await radio.releaseAllGates()
          _ = await manager.disconnect(reason: .userInitiated)
          container.shutdown()
          UserDefaults().removePersistentDomain(forName: suite)
        }
      }
    )
  }
}
