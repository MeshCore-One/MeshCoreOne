#if canImport(UIKit)
  import AccessorySetupKit
#endif
import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Danger Zone removal ownership")
@MainActor
struct DangerZoneRemovalTests {
  enum ForgetOutcome: CaseIterable {
    case owned, declined, ownedFailure, superseded, supersededFailure

    var superseded: Bool {
      self == .superseded || self == .supersededFailure
    }

    var failed: Bool {
      self == .ownedFailure || self == .supersededFailure
    }
  }

  @Test(arguments: ForgetOutcome.allCases, [false, true])
  func `forget confirmation retains its source outcome`(outcome: ForgetOutcome, deleteData: Bool) async throws {
    let env = try await ConnectionLinkSwitchHarness.make(foreignWiFiRadio: true)
    let model = DangerZoneViewModel()
    model.configure(
      settingsService: { env.manager.services?.settingsService },
      connectedDevice: { env.manager.connectedDevice }, connectionManager: env.manager
    )
    let gate = Gate()
    var forgetting: Task<Bool, Never>?
    do {
      env.pairing.isSessionActive = true
      let peripheralID = try #require(env.device.bluetoothPeripheralID)
      env.pairing.setPairedAccessories([ASAccessory(bluetoothIdentifier: peripheralID, displayName: "Source")])
      env.pairing.beforeRemovalResult = { await gate.wait() }
      if outcome == .declined { env.pairing.removeAccessoryError = DevicePairingError.cancelled }
      if outcome.failed { env.pairing.removeAccessoryError = NSError(domain: "RemovalSystem", code: 1) }
      let forget = Task { await model.forgetDevice(deleteData: deleteData) }
      forgetting = forget
      try await waitUntil { gate.entered }
      if outcome.superseded {
        await env.wifi.setConnectError(nil)
        #expect(try await env.manager.isCurrent(env.manager.connectViaWiFi(host: "successor.radio", port: 4242)))
      }
      let current = try #require(env.manager.currentConnection)
      gate.release()
      #expect(await forget.value == (outcome == .owned))
      #expect((model.errorMessage != nil) == (outcome == .ownedFailure))
      if outcome == .owned {
        let disconnected = env.manager.currentConnection == nil
        #expect(disconnected)
        if deleteData {
          #expect(try await env.manager.persistenceStore.fetchDevice(radioID: env.device.radioID) == nil)
        } else {
          let ghost = try #require(try await env.manager.persistenceStore.fetchDevice(radioID: env.device.radioID))
          #expect(ghost.pairingState == .ghost)
          #expect(try await env.manager.persistenceStore.fetchDevice(bluetoothPeripheralID: peripheralID) == nil)
        }
      } else {
        #expect(env.manager.isCurrent(current))
        #expect(try await env.manager.persistenceStore.fetchDevice(radioID: current.device.radioID)?.radioID == current.device.radioID)
        let observedTime = try await current.services.settingsService.getTime()
        #expect(observedTime.timeIntervalSince1970 > 0)
      }
    } catch {
      gate.release()
      _ = await forgetting?.value
      await env.close()
      throw error
    }
    env.pairing.beforeRemovalResult = nil
    await env.close()
  }

  @Test
  func `forget metadata finishes before successor without dismissing it`() async throws {
    let env = try await ConnectionLinkSwitchHarness.make(foreignWiFiRadio: true)
    let model = DangerZoneViewModel()
    model.configure(
      settingsService: { env.manager.services?.settingsService },
      connectedDevice: { env.manager.connectedDevice }, connectionManager: env.manager
    )
    let gate = Gate()
    var forgetting: Task<Bool, Never>?
    var connecting: Task<ConnectionResult, Error>?
    let sourceRadioID = env.device.radioID
    let accepted = env.manager.enqueueMetadata { store in
      await gate.wait()
      try await store.addDeviceKnownRegion(radioID: sourceRadioID, region: "Accepted before removal")
    }
    do {
      try await waitUntil { gate.entered }
      let forget = Task { await model.forgetDevice(deleteData: false) }
      forgetting = forget
      try await waitUntil { env.manager.currentConnection == nil }
      let terminalID = env.manager.connectionRequestID
      await env.wifi.setConnectError(nil)
      let connect = Task { try await env.manager.connectViaWiFi(host: "successor.radio", port: 4242) }
      connecting = connect
      try await waitUntil { env.manager.connectionRequestID != terminalID }
      #expect(await env.wifi.connectCount == env.initialWiFiAttempts)
      gate.release()
      try await accepted.value
      #expect(await forget.value == false)
      #expect(try await env.manager.isCurrent(connect.value))
      #expect(model.errorMessage == nil)
      let ghost = try #require(try await env.manager.persistenceStore.fetchDevice(publicKey: env.device.publicKey))
      #expect(ghost.radioID == env.device.radioID)
      #expect(ghost.knownRegions.contains("Accepted before removal"))
      #expect(ghost.connectionMethods.isEmpty)
      let observedTime = try await #require(env.manager.services).settingsService.getTime()
      #expect(observedTime.timeIntervalSince1970 > 0)
    } catch {
      gate.release()
      _ = await accepted.result
      _ = await forgetting?.value
      _ = await connecting?.result
      await env.close()
      throw error
    }
    await env.close()
  }

  @Test(arguments: [false, true])
  func `reset completion cannot retire same request replacement link`(loseSuccessor: Bool) async throws {
    let env = try await ConnectionLinkSwitchHarness.make()
    let model = DangerZoneViewModel()
    model.configure(
      settingsService: { env.manager.services?.settingsService },
      connectedDevice: { env.manager.connectedDevice }, connectionManager: env.manager
    )
    var blockingRead: Task<Void, Never>?
    var resetting: Task<Bool, Never>?
    do {
      let source = try #require(env.manager.currentConnection)
      await env.bluetooth.setConnectError(nil)
      await env.bluetooth.holdReplies(for: .getBattery)
      let batteryRead = Task { _ = try? await source.services.settingsService.getBattery() }
      blockingRead = batteryRead
      try await waitUntil { await env.bluetooth.heldReplyCount(for: .getBattery) == 1 }
      let reset = Task { await model.factoryReset() }
      resetting = reset
      try await waitUntil {
        await (try? env.manager.persistenceStore.fetchPendingRadioErases())?.isEmpty == false
      }
      let sourcePeripheralID = try #require(source.device.bluetoothPeripheralID)
      await env.bluetooth.simulateAutoReconnecting(deviceID: sourcePeripheralID)
      try await waitUntil { env.manager.currentConnection == nil }
      await env.bluetooth.discardHeldReplies(for: .getBattery)
      await env.bluetooth.releaseReplies(for: .getBattery)
      await batteryRead.value
      try await waitUntil { env.manager.connectionTeardownCount == 0 }
      await env.bluetooth.simulateReconnected()
      try await waitUntil {
        env.manager.connectionState == .ready && env.manager.currentConnection?.generation != source.generation
      }
      let successor = try #require(env.manager.currentConnection)
      #expect(successor.requestID == source.requestID)
      if loseSuccessor {
        let successorPeripheralID = try #require(successor.device.bluetoothPeripheralID)
        await env.bluetooth.simulateAutoReconnecting(deviceID: successorPeripheralID)
        try await waitUntil { env.manager.currentConnection == nil }
        try await waitUntil { env.manager.connectionTeardownCount == 0 }
      }
      #expect(await reset.value == false)
      let requestSurvives = env.manager.connectionRequestID == source.requestID
      #expect(requestSurvives)
      #expect(try await env.manager.persistenceStore.fetchDevice(radioID: successor.device.radioID) != nil)
      if loseSuccessor, requestSurvives {
        await env.bluetooth.simulateReconnected()
        try await waitUntil {
          env.manager.connectionState == .ready && env.manager.currentConnection?.generation != successor.generation
        }
        let observedTime = try await #require(env.manager.services).settingsService.getTime()
        #expect(observedTime.timeIntervalSince1970 > 0)
      } else if !loseSuccessor {
        let successorIsCurrent = env.manager.isCurrent(successor)
        #expect(successorIsCurrent)
        let observedTime = try await successor.services.settingsService.getTime()
        #expect(observedTime.timeIntervalSince1970 > 0)
      }
    } catch {
      await env.bluetooth.releaseAllGates()
      _ = await blockingRead?.value
      _ = await resetting?.value
      await env.close()
      throw error
    }
    await env.close()
  }

  @Test
  func `factory reset cannot forget successor`() async throws {
    let env = try await ConnectionLinkSwitchHarness.make(foreignWiFiRadio: true)
    let model = DangerZoneViewModel()
    model.configure(
      settingsService: { env.manager.services?.settingsService },
      connectedDevice: { env.manager.connectedDevice }, connectionManager: env.manager
    )
    var resetting: Task<Bool, Never>?
    var connecting: Task<ConnectionResult, Error>?
    do {
      await env.wifi.setConnectError(nil)
      await env.bluetooth.holdReplies(for: .factoryReset)
      let reset = Task { await model.factoryReset() }
      resetting = reset
      try await waitUntil { await env.bluetooth.sentData.contains { $0.first == CommandCode.factoryReset.rawValue } }
      let connect = Task { try await env.manager.connectViaWiFi(host: "successor.radio", port: 4242) }
      connecting = connect
      try await waitUntil { env.manager.connectionRequestID != env.manager.currentConnection?.requestID }
      await env.bluetooth.releaseReplies(for: .factoryReset)
      let result = try await connect.value
      #expect(env.manager.isCurrent(result))
      let successor = try #require(env.manager.currentConnection)
      let observedTime = try await successor.services.settingsService.getTime()
      #expect(observedTime.timeIntervalSince1970 > 0)
      #expect(await reset.value == false, "A superseded reset cannot dismiss the successor page")
      let successorIsCurrent = env.manager.isCurrent(successor)
      #expect(successorIsCurrent)
      #expect(try await env.manager.persistenceStore.fetchDevice(radioID: successor.device.radioID) != nil)
    } catch {
      await env.bluetooth.releaseAllGates()
      await env.wifi.releaseAllGates()
      _ = await resetting?.value
      _ = await connecting?.result
      await env.close()
      throw error
    }
    await env.close()
  }

  @MainActor
  private final class Gate {
    private(set) var entered = false
    private var released = false
    private var continuation: CheckedContinuation<Void, Never>?
    func wait() async {
      entered = true
      guard !released else { return }
      await withCheckedContinuation { continuation = $0 }
    }

    func release() {
      released = true
      continuation?.resume()
      continuation = nil
    }
  }

  #if canImport(UIKit)
    @Test
    func `declining Remove Accessory does not set errorMessage`() async throws {
      let container = try PersistenceStore.createContainer(inMemory: true)
      let suiteName = "test.\(UUID().uuidString)"
      let defaults = try #require(UserDefaults(suiteName: suiteName))
      defer { UserDefaults().removePersistentDomain(forName: suiteName) }

      let deviceID = UUID()
      let radio = TestRadioTransport(publicKey: Data(repeating: 0x01, count: 32), nodeName: "TestDevice")
      let mockASK = MockAccessorySetupKitService()
      mockASK.isSessionActive = true
      mockASK.setPairedAccessories([
        ASAccessory(bluetoothIdentifier: deviceID, displayName: "Radio")
      ])
      mockASK.removeAccessoryError = NSError(
        domain: ASError.errorDomain,
        code: ASError.Code.userCancelled.rawValue
      )

      let manager = ConnectionManager(
        modelContainer: container,
        defaults: defaults,
        stateMachine: MockBLEStateMachine(),
        transport: radio,
        pairing: mockASK
      )
      defer {
        Task { @MainActor in
          _ = await manager.disconnect(reason: .userInitiated)
          container.shutdown()
        }
      }
      _ = try await manager.connect(to: deviceID)
      let device = try #require(manager.connectedDevice)

      let viewModel = DangerZoneViewModel()
      viewModel.configure(
        settingsService: { nil },
        connectedDevice: { device },
        connectionManager: manager
      )

      let dismissed = await viewModel.forgetDevice(deleteData: false)

      #expect(dismissed == false)
      #expect(viewModel.errorMessage == nil)
      #expect(manager.connectionState == .ready)
      #expect(manager.connectedDevice?.bluetoothPeripheralID == deviceID)
      #expect(manager.connectionIntent.wantsConnection)
    }
  #endif
}
