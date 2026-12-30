import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Device Info self telemetry")
@MainActor
struct DeviceInfoTelemetryViewModelTests {
  private let publicKey = Data(repeating: 0x01, count: ProtocolLimits.publicKeySize)
  private let latitude = 37.7749
  private let longitude = -122.4194

  @Test
  func `a valid reply shows voltage and location and writes the service current at apply`() async throws {
    let opened = try await openLink()
    do {
      let otherContainer = try TestRustSeed.openContainer(devices: opened.box.device.map { [$0] } ?? [])
      defer { otherContainer.shutdown() }
      let otherStore = RustDataStore(modelContainer: otherContainer)

      let task = Task { await opened.model.loadTelemetry() }
      try await waitUntil("self telemetry command") { await self.commandCount(opened.transport) == 1 }
      opened.box.dataStore = otherStore
      await opened.transport.releaseNextHeldReply(for: .getSelfTelemetry)
      await task.value

      #expect(opened.model.cachedDataPoints.allSatisfy { $0.channel != 0 })
      #expect(opened.model.cachedDataPoints.contains { $0.channel == 1 && $0.type == .voltage })
      #expect(opened.model.currentLocationFix?.latitude == latitude)
      #expect(opened.model.currentLocationFix?.longitude == longitude)
      #expect(opened.model.telemetryLoaded)
      #expect(opened.model.telemetrySectionError == nil)
      let radioID = try #require(opened.box.device?.radioID)
      #expect(try await opened.store.fetchSelfTelemetrySnapshots(radioID: radioID, nodePublicKey: publicKey).isEmpty)
      let saved = try await otherStore.fetchSelfTelemetrySnapshots(radioID: radioID, nodePublicKey: publicKey)
      let telemetryRows = saved.filter { $0.sampleKind == .telemetry }
      let locationRows = saved.filter { $0.sampleKind == .locationFix }
      #expect(telemetryRows.count == 1)
      #expect(locationRows.count == 1)
      #expect(locationRows.first?.latitude == latitude)
      #expect(locationRows.first?.selfRadioID == radioID)
      #expect(telemetryRows.first?.telemetryEntries?.count == 1)
      #expect(telemetryRows.first?.telemetryEntries?.first?.channel == 1)
      #expect(telemetryRows.first?.selfRadioID == radioID)

      let points = opened.model.cachedDataPoints
      opened.box.device = opened.box.device?.copy {
        $0.nodeName = "Renamed"
        $0.ocvPreset = OCVPreset.liFePO4.rawValue
      }
      opened.model.synchronizePresentation()
      #expect(opened.model.cachedDataPoints == points)
      #expect(opened.model.displayName == "Renamed")
      #expect(opened.model.ocvValues == OCVPreset.liFePO4.ocvArray)
      #expect(opened.model.mapLabel == "Renamed")
      await opened.close()
    } catch {
      await opened.close()
      throw error
    }
  }

  @Test
  func `an in-flight load keeps the spinner and the next read owns loading`() async throws {
    let opened = try await openLink()
    do {
      let radioID = try #require(opened.box.device?.radioID)
      let first = Task { await opened.model.loadTelemetry() }
      try await waitUntil("first command") { await self.commandCount(opened.transport) == 1 }
      #expect(opened.model.isLoadingTelemetry)

      let sentWhileHeld = await opened.transport.sentData.count
      await opened.model.loadTelemetry()
      #expect(await opened.transport.sentData.count == sentWhileHeld)
      #expect(opened.model.isLoadingTelemetry)

      await opened.transport.releaseNextHeldReply(for: .getSelfTelemetry)
      await first.value
      #expect(opened.model.isLoadingTelemetry == false)
      #expect(try await opened.store.fetchSelfTelemetrySnapshots(radioID: radioID, nodePublicKey: publicKey).filter { $0.sampleKind == .telemetry }.count == 1)

      opened.clock.setUnixSeconds(opened.clock.unixSeconds() + 3600)
      opened.clock.advance(milliseconds: 3_600_000)

      let second = Task { await opened.model.loadTelemetry() }
      try await waitUntil("second command") { await self.commandCount(opened.transport) == 2 }
      #expect(opened.model.isLoadingTelemetry)
      await opened.transport.releaseNextHeldReply(for: .getSelfTelemetry)
      await second.value
      #expect(opened.model.isLoadingTelemetry == false)
      #expect(try await opened.store.fetchSelfTelemetrySnapshots(radioID: radioID, nodePublicKey: publicKey).filter { $0.sampleKind == .telemetry }.count == 2)
      await opened.close()
    } catch {
      await opened.close()
      throw error
    }
  }

  @Test
  func `a reply after leaving ready does not apply and the next expansion can load`() async throws {
    let opened = try await openLink()
    do {
      let radioID = try #require(opened.box.device?.radioID)
      try await deliverStale(opened) { $0.ready = false }
      opened.box.ready = true
      opened.model.synchronizePresentation()
      #expect(opened.model.telemetryExpanded == false)
      #expect(opened.model.telemetryLoaded == false)

      let task = Task { await opened.model.loadTelemetry() }
      try await waitUntil("reconnect command") { await self.commandCount(opened.transport) == 2 }
      await opened.transport.releaseNextHeldReply(for: .getSelfTelemetry)
      await task.value
      #expect(opened.model.currentLocationFix?.latitude == latitude)
      #expect(try await opened.store.fetchSelfTelemetrySnapshots(radioID: radioID, nodePublicKey: publicKey).filter { $0.sampleKind == .telemetry }.count == 1)
      await opened.close()
    } catch {
      await opened.close()
      throw error
    }
  }

  @Test
  func `a replaced ready service cannot clear the newer spinner or write the old store`() async throws {
    let opened = try await openLink()
    let replacement = try await startedService(seeding: opened.box.device)
    do {
      let radioID = try #require(opened.box.device?.radioID)
      let first = Task { await opened.model.loadTelemetry() }
      try await waitUntil("original command") { await self.commandCount(opened.transport) == 1 }

      let replacementStore = replacement.store
      opened.box.service = replacement.service
      opened.box.dataStore = replacementStore
      let second = Task { await opened.model.loadTelemetry() }
      try await waitUntil("replacement command") { await self.commandCount(replacement.transport) == 1 }

      await opened.transport.releaseNextHeldReply(for: .getSelfTelemetry)
      await first.value
      #expect(opened.model.isLoadingTelemetry)
      #expect(opened.model.telemetry == nil)
      #expect(try await opened.store.fetchSelfTelemetrySnapshots(radioID: radioID, nodePublicKey: publicKey).isEmpty)

      await replacement.transport.releaseNextHeldReply(for: .getSelfTelemetry)
      await second.value
      #expect(opened.model.currentLocationFix?.latitude == latitude)
      #expect(opened.model.isLoadingTelemetry == false)
      #expect(try await replacementStore.fetchSelfTelemetrySnapshots(radioID: radioID, nodePublicKey: publicKey).filter { $0.sampleKind == .telemetry }.count == 1)
      #expect(try await opened.store.fetchSelfTelemetrySnapshots(radioID: radioID, nodePublicKey: publicKey).isEmpty)
      await replacement.close()
      await opened.close()
    } catch {
      await replacement.close()
      await opened.close()
      throw error
    }
  }

  @Test
  func `switching radios drops the in flight reply`() async throws {
    let opened = try await openLink()
    do {
      try await deliverStale(opened) { box in
        box.device = box.device?.copy {
          $0.radioID = UUID()
        }
      }
      await opened.close()
    } catch {
      await opened.close()
      throw error
    }
  }

  @Test
  func `leaving and reopening device info drops the in flight reply`() async throws {
    let opened = try await openLink()
    do {
      try await deliverStale(opened) { $0.presentationRevision += 1 }
      try await deliverStale(opened) { $0.deviceInfoSelected = false }
      await opened.close()
    } catch {
      await opened.close()
      throw error
    }
  }

  @Test
  func `navigating to the selected device info root drops the in flight reply`() async throws {
    let opened = try await openLink()
    do {
      try await deliverStale(opened) { $0.rootGeneration += 1 }
      await opened.close()
    } catch {
      await opened.close()
      throw error
    }
  }

  @Test
  func `missing short and unready links send no command`() async throws {
    let opened = try await openLink()
    do {
      let sent = await opened.transport.sentData.count
      let originalDevice = opened.box.device

      opened.box.device = nil
      await opened.model.loadTelemetry()
      opened.box.device = makeRadio(publicKey: Data([0x01]))
      await opened.model.loadTelemetry()
      opened.box.device = originalDevice
      opened.box.ready = false
      await opened.model.loadTelemetry()
      #expect(await opened.transport.sentData.count == sent)

      opened.box.ready = true
      let task = Task { await opened.model.loadTelemetry() }
      try await waitUntil("in-flight command") { await self.commandCount(opened.transport) == 1 }
      let duringFlight = await opened.transport.sentData.count
      await opened.model.loadTelemetry()
      #expect(await opened.transport.sentData.count == duringFlight)
      #expect(duringFlight == sent + 1)
      await opened.transport.releaseNextHeldReply(for: .getSelfTelemetry)
      await task.value
      await opened.close()
    } catch {
      await opened.close()
      throw error
    }
  }

  @Test
  func `first load and reload timeouts set the section error without a new snapshot`() async throws {
    let opened = try await openLink()
    do {
      let radioID = try #require(opened.box.device?.radioID)
      await opened.transport.enqueueResponsePackets(for: .getSelfTelemetry, packets: [])
      let firstTimeout = Task { await opened.model.loadTelemetry() }
      try await waitUntil("first timeout timer parked") {
        await self.commandCount(opened.transport) == 1 && opened.clock.sleeperCount > 0
      }
      opened.clock.advance(milliseconds: 60000)
      await firstTimeout.value

      #expect(opened.model.telemetrySectionError == L10n.Localizable.Error.MeshCore.timeout)
      #expect(opened.model.telemetry == nil)
      #expect(opened.model.telemetryLoaded == false)
      #expect(try await opened.store.fetchSelfTelemetrySnapshots(radioID: radioID, nodePublicKey: publicKey).isEmpty)
      #expect(opened.model.isLoadingTelemetry == false)

      let recovery = Task { await opened.model.loadTelemetry() }
      try await waitUntil("timeout recovery command") { await self.commandCount(opened.transport) == 2 }
      await opened.transport.releaseNextHeldReply(for: .getSelfTelemetry)
      await recovery.value
      let points = opened.model.cachedDataPoints
      #expect(points.isEmpty == false)

      await opened.transport.enqueueResponsePackets(for: .getSelfTelemetry, packets: [])
      let secondTimeout = Task { await opened.model.loadTelemetry() }
      try await waitUntil("second timeout timer parked") {
        await self.commandCount(opened.transport) == 3 && opened.clock.sleeperCount > 0
      }
      opened.clock.advance(milliseconds: 60000)
      await secondTimeout.value

      #expect(opened.model.telemetrySectionError == L10n.Localizable.Error.MeshCore.timeout)
      #expect(opened.model.cachedDataPoints == points)
      #expect(opened.model.telemetryLoaded)
      #expect(try await opened.store.fetchSelfTelemetrySnapshots(radioID: radioID, nodePublicKey: publicKey).filter { $0.sampleKind == .telemetry }.count == 1)
      #expect(opened.model.isLoadingTelemetry == false)
      await opened.close()
    } catch {
      await opened.close()
      throw error
    }
  }

  private func deliverStale(
    _ opened: OpenedLink,
    mutate: (LinkBox) -> Void
  ) async throws {
    let radioID = try #require(opened.box.device?.radioID)
    let task = Task { await opened.model.loadTelemetry() }
    let expected = await commandCount(opened.transport) + 1
    try await waitUntil("stale command") { await self.commandCount(opened.transport) == expected }
    mutate(opened.box)
    await opened.transport.releaseNextHeldReply(for: .getSelfTelemetry)
    await task.value
    #expect(opened.model.telemetry == nil)
    #expect(opened.model.isLoadingTelemetry)
    #expect(try await opened.store.fetchSelfTelemetrySnapshots(radioID: radioID, nodePublicKey: publicKey).isEmpty)
    opened.model.synchronizePresentation()
    #expect(opened.model.isLoadingTelemetry == false)
    #expect(opened.model.telemetryExpanded == false)
    #expect(opened.model.telemetrySectionError == nil)
    #expect(opened.model.cachedDataPoints.isEmpty)
  }

  private func openLink() async throws -> OpenedLink {
    let started = try await startedService()
    let device = try #require(started.manager.connectedDevice)
    let box = LinkBox(
      device: device,
      service: started.service,
      dataStore: started.store
    )
    let model = DeviceInfoTelemetryViewModel()
    box.bind(model)
    return OpenedLink(started: started, model: model, box: box)
  }

  private func startedService(seeding seededDevice: DeviceDTO? = nil) async throws -> StartedService {
    let suite = "test.devicetelemetry.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    let clock = TestRustClock()
    let container = if let seededDevice {
      try TestRustSeed.openContainer(devices: [seededDevice], clock: clock)
    } else {
      try TestRustContainer(clock: clock)
    }
    let transport = TestRadioTransport(publicKey: publicKey)
    await transport.setResponsePackets(for: .getSelfTelemetry, packets: [telemetryFrame()])
    await transport.holdReplies(for: .getSelfTelemetry)
    let pairing = MockAccessorySetupKitService(requiresActiveSession: false)
    pairing.isSessionActive = false
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      transport: transport,
      pairing: pairing
    )
    do {
      _ = try await manager.connect(to: seededDevice?.id ?? UUID())
      let services = try #require(manager.services)
      return StartedService(
        container: container,
        clock: clock,
        manager: manager,
        transport: transport,
        store: services.dataStore,
        service: services.binaryProtocolService,
        defaults: defaults,
        suite: suite
      )
    } catch {
      await transport.releaseAllGates()
      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
      defaults.removePersistentDomain(forName: suite)
      throw error
    }
  }

  private func telemetryFrame() -> Data {
    var frame = Data([ResponseCode.telemetryResponse.rawValue, 0x00])
    frame.append(publicKey.prefix(6))
    frame.append(sampleLPP())
    return frame
  }

  private func sampleLPP() -> Data {
    func int24BE(_ scaled: Int32) -> [UInt8] {
      [UInt8((scaled >> 16) & 0xFF), UInt8((scaled >> 8) & 0xFF), UInt8(scaled & 0xFF)]
    }
    var bytes: [UInt8] = [0x01, LPPSensorType.voltage.rawValue, 0x01, 0x90]
    bytes += [0x01, LPPSensorType.gps.rawValue]
    bytes += int24BE(Int32((latitude * 10000).rounded()))
    bytes += int24BE(Int32((longitude * 10000).rounded()))
    bytes += int24BE(0)
    bytes += [0x00, LPPSensorType.voltage.rawValue, 0x00, 0x64]
    return Data(bytes)
  }

  private func commandCount(_ transport: TestRadioTransport) async -> Int {
    await transport.sentCount(for: .getSelfTelemetry)
  }

  private func waitUntil(
    _ reason: String,
    timeout: Duration = .seconds(2),
    _ condition: @escaping @MainActor () async -> Bool
  ) async throws {
    let deadline = ContinuousClock.now.advanced(by: timeout)
    while ContinuousClock.now < deadline {
      if await condition() { return }
      try await Task.sleep(for: .milliseconds(20))
    }
    let matched = await condition()
    #expect(matched, "Timed out waiting until \(reason)")
  }

  private func makeRadio(publicKey: Data) -> DeviceDTO {
    DeviceDTO.testFixture(publicKey: publicKey, nodeName: "Field")
  }
}

@MainActor
private struct OpenedLink {
  let started: StartedService
  let model: DeviceInfoTelemetryViewModel
  let box: LinkBox

  var transport: TestRadioTransport { started.transport }
  var store: RustDataStore { started.store }
  var clock: TestRustClock { started.clock }

  func close() async {
    await started.close()
  }
}

@MainActor
private struct StartedService {
  let container: TestRustContainer
  let clock: TestRustClock
  let manager: ConnectionManager
  let transport: TestRadioTransport
  let store: RustDataStore
  let service: BinaryProtocolService
  let defaults: UserDefaults
  let suite: String

  func close() async {
    await transport.releaseAllGates()
    _ = await manager.disconnect(reason: .userInitiated)
    container.shutdown()
    defaults.removePersistentDomain(forName: suite)
  }
}

@MainActor
private final class LinkBox {
  var device: DeviceDTO?
  var ready = true
  var deviceInfoSelected = true
  var presentationRevision = 0
  var rootGeneration = 0
  var service: BinaryProtocolService
  var dataStore: PersistenceStore

  init(device: DeviceDTO, service: BinaryProtocolService, dataStore: PersistenceStore) {
    self.device = device
    self.service = service
    self.dataStore = dataStore
  }

  func bind(_ model: DeviceInfoTelemetryViewModel) {
    model.configure(
      device: { self.device },
      readyScope: { self.scope() },
      dataStore: { self.dataStore }
    )
    model.synchronizePresentation()
  }

  func scope() -> DeviceInfoTelemetryViewModel.ReadyScope? {
    guard ready, deviceInfoSelected else { return nil }
    return DeviceInfoTelemetryViewModel.ReadyScope(
      binaryProtocolService: service,
      presentationRevision: presentationRevision,
      rootNavigationGeneration: rootGeneration
    )
  }
}
