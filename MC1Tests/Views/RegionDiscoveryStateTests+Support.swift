import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

extension RegionDiscoveryStateTests {
  @MainActor
  final class CallCount {
    var count = 0
  }

  @MainActor
  final class DiscoveryGate {
    private var waiters: [CheckedContinuation<RegionDiscoveryService.Outcome, Never>] = []

    func wait() async -> RegionDiscoveryService.Outcome {
      await withCheckedContinuation { waiters.append($0) }
    }

    func untilWaiting(_ count: Int) async -> Bool {
      for _ in 0..<Wait.yieldLimit where waiters.count < count {
        await Task.yield()
      }
      return waiters.count >= count
    }

    func resumeFirst(_ outcome: RegionDiscoveryService.Outcome) {
      guard !waiters.isEmpty else { return }
      waiters.removeFirst().resume(returning: outcome)
    }

    func resumeLast(_ outcome: RegionDiscoveryService.Outcome) {
      guard !waiters.isEmpty else { return }
      waiters.removeLast().resume(returning: outcome)
    }

    func resumeAll(_ outcome: RegionDiscoveryService.Outcome) {
      let pending = waiters
      waiters.removeAll()
      for waiter in pending {
        waiter.resume(returning: outcome)
      }
    }
  }

  @MainActor
  final class SessionBox {
    var generation: UInt64 = 1
    var services: ServiceContainer?
  }

  @MainActor
  final class DiscoveryFixture {
    let appState: AppState
    let owner = RegionDiscoveryState()
    let radioID: UUID
    let sessions: SessionBox
    let radio: TestRadioTransport
    private let defaults: UserDefaults
    private let suiteName: String
    private var containers: [ServiceContainer] = []

    init() async throws {
      suiteName = "region-discovery-\(UUID().uuidString)"
      guard let defaults = UserDefaults(suiteName: suiteName) else {
        throw DiscoveryFixtureError.defaultsUnavailable
      }
      defaults.removePersistentDomain(forName: suiteName)
      self.defaults = defaults
      let modelContainer = try PersistenceStore.createContainer(inMemory: true)
      let radio = TestRadioTransport(
        publicKey: Data(repeating: 0xB1, count: ProtocolLimits.publicKeySize),
        firmwareVersion: 11,
        nodeName: "Relay"
      )
      self.radio = radio
      let picker = MockAccessorySetupKitService(requiresActiveSession: false)
      picker.isSessionActive = false
      let manager = ConnectionManager(
        modelContainer: modelContainer,
        defaults: defaults,
        stateMachine: MockBLEStateMachine(),
        transport: radio,
        pairing: picker
      )
      appState = AppState(
        modelContainer: modelContainer, isPlaceholder: true, defaults: defaults, injectedConnectionManager: manager
      )
      sessions = SessionBox()
      let initialConnect = try await manager.connect(to: UUID())
      guard case let .operational(initialSnapshot) = initialConnect else {
        throw DiscoveryFixtureError.defaultsUnavailable
      }
      radioID = initialSnapshot.device.radioID
      sessions.services = initialSnapshot.services
      let box = sessions
      let state = appState
      owner.configure(
        services: { box.services },
        connectedDevice: { state.connectedDevice },
        connectionState: { state.connectionState },
        connectionManager: state.connectionManager,
        dataStore: nil
      )
    }

    func install(device: DeviceDTO) async throws {
      let store = appState.connectionManager.persistenceStore
      await radio.configureSelfInfo(publicKey: device.publicKey, nodeName: device.nodeName)
      if let live = appState.connectedDevice, live.radioID == device.radioID {
        if live.knownRegions != device.knownRegions {
          for existingRegion in live.knownRegions {
            appState.connectionManager.removeKnownRegion(existingRegion)
          }
          for region in device.knownRegions {
            appState.connectionManager.addKnownRegion(region)
          }
        }
        if live.nodeName != device.nodeName {
          try await sessions.services?.settingsService.refreshDeviceInfo()
        }
        return
      }
      _ = await appState.connectionManager.disconnect(reason: .userInitiated)
      if try await store.fetchDevice(radioID: device.radioID) == nil {
        try await store.saveDevice(device)
      }
      let connected = try await appState.connectionManager.connect(to: device.id, forceReconnect: true)
      guard case let .operational(snapshot) = connected else {
        throw DiscoveryFixtureError.defaultsUnavailable
      }
      sessions.services = snapshot.services
    }

    func replaceSession() async throws {
      let device = try #require(appState.connectedDevice)
      let connected = try await appState.connectionManager.connect(to: device.id, forceReconnect: true)
      guard case let .operational(snapshot) = connected else {
        throw DiscoveryFixtureError.defaultsUnavailable
      }
      sessions.services = snapshot.services
    }

    func device(
      name: String = "Relay",
      radioID: UUID? = nil,
      regions: [String] = []
    ) -> DeviceDTO {
      let resolvedRadioID = radioID ?? self.radioID
      let publicKey: Data = if resolvedRadioID == self.radioID {
        Data(repeating: 0xB1, count: ProtocolLimits.publicKeySize)
      } else {
        resolvedRadioID.ffiBytes + resolvedRadioID.ffiBytes
      }
      return DeviceDTO(
        id: resolvedRadioID,
        radioID: resolvedRadioID,
        publicKey: publicKey,
        nodeName: name,
        firmwareVersion: 11,
        firmwareVersionString: "1.15.0",
        manufacturerName: "Test",
        buildDate: "2025-01-01",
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
        isActive: true,
        ocvPreset: nil,
        customOCVArrayString: nil,
        knownRegions: regions
      )
    }

    func flush() async {
      for _ in 0..<Wait.yieldLimit {
        await Task.yield()
      }
    }

    func tearDown() async {
      owner.setWorkflowActive(false)
      await appState.disconnect(reason: .userInitiated)
      for container in containers {
        await container.tearDown()
      }
      appState.shutdown()
      defaults.removePersistentDomain(forName: suiteName)
    }
  }

  func withFixture(_ body: @MainActor (DiscoveryFixture) async throws -> Void) async throws {
    let fixture = try await DiscoveryFixture()
    do {
      try await body(fixture)
    } catch {
      await fixture.tearDown()
      throw error
    }
    await fixture.tearDown()
  }

  enum Wait {
    static let yieldLimit = 50
  }

  enum DiscoveryFixtureError: Error {
    case defaultsUnavailable
  }
}
