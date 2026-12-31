import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("RepeaterStatusViewModel Enrichment Tests")
@MainActor
struct RepeaterStatusViewModelTests {
  private let testPublicKey = Data(repeating: 0x42, count: 32)

  @MainActor
  private struct TestContext {
    let container: TestRustContainer
    let bridge: AppleRustEngineBridge
    let services: ServiceContainer
    let session: RemoteAdminTargetDTO
    let viewModel: RepeaterStatusViewModel

    func close() async {
      await services.tearDown()
      bridge.close()
      container.shutdown()
    }
  }

  private func createTestService() async throws -> TestContext {
    let transport = TestRadioTransport()
    await transport.setContact(MeshContact(
      id: testPublicKey.hexString,
      publicKey: testPublicKey,
      type: .repeater,
      flags: [],
      outPathLength: 1,
      outPath: Data([0x10]),
      advertisedName: "Test Repeater",
      lastAdvertisement: Date(timeIntervalSince1970: 0),
      latitude: 0,
      longitude: 0,
      lastModified: Date(timeIntervalSince1970: 0)
    ))
    let messageSent = Data([ResponseCode.messageSent.rawValue, 0, 0x00, 0x00, 0x00, 0x01, 0x88, 0x13, 0x00, 0x00])
    var loginOK = Data([ResponseCode.loginSuccess.rawValue, 0x01])
    loginOK.append(testPublicKey.prefix(6))
    await transport.enqueueResponsePackets(for: .sendLogin, packets: [messageSent, loginOK])
    await transport.setResponsePackets(
      for: .sendStatusRequest,
      packets: [messageSent, createStatusResponseFrame()]
    )
    await transport.setResponsePackets(
      for: .getSelfTelemetry,
      packets: [messageSent, createTelemetryResponseFrame()]
    )
    await transport.setResponsePackets(
      for: .binaryRequest,
      packets: [messageSent, createNeighboursResponseFrame()]
    )

    let container = try TestRustContainer()
    do {
      let (bridge, radioID) = try await container.connectTestRadio(transport)
      let store = PersistenceStore(modelContainer: container)
      let services = ServiceContainer.forTesting(host: container.host, radioID: radioID, dataStore: store)
      let contact: ContactDTO
      if let synced = try await store.fetchContact(radioID: radioID, publicKey: testPublicKey) {
        contact = synced
      } else {
        let seeded = ContactDTO.testFixture(
          radioID: radioID,
          publicKey: testPublicKey,
          name: "Test Repeater",
          nodeType: .repeater,
          outPathLength: 1,
          outPath: Data([0x10])
        )
        try await store.saveContact(seeded)
        contact = seeded
      }
      let session = try await services.remoteNodeService.connectAsAdmin(
        radioID: radioID,
        contact: contact,
        role: .repeater,
        password: "admin",
        rememberPassword: false
      )
      let viewModel = RepeaterStatusViewModel()
      viewModel.configure(
        remoteNodeService: { services.remoteNodeService },
        contactService: { services.contactService },
        dataStore: { services.dataStore },
        deviceHashSize: { nil }
      )
      viewModel.helper.session = .adminTarget(session)
      return TestContext(
        container: container,
        bridge: bridge,
        services: services,
        session: session,
        viewModel: viewModel
      )
    } catch {
      container.shutdown()
      throw error
    }
  }

  private func createStatusResponseFrame() -> Data {
    var frame = Data([ResponseCode.statusResponse.rawValue, 0x00])
    frame.append(testPublicKey.prefix(6))
    func appendLE(_ value: some FixedWidthInteger) {
      withUnsafeBytes(of: value.littleEndian) { frame.append(contentsOf: $0) }
    }
    appendLE(UInt16(3850))
    appendLE(UInt16(0))
    appendLE(Int16(-120))
    appendLE(Int16(-87))
    appendLE(UInt32(1000))
    appendLE(UInt32(500))
    appendLE(UInt32(100))
    appendLE(UInt32(3600))
    appendLE(UInt32(0))
    appendLE(UInt32(0))
    appendLE(UInt32(0))
    appendLE(UInt32(0))
    appendLE(UInt16(0))
    appendLE(Int16(34))
    appendLE(UInt16(0))
    appendLE(UInt16(0))
    appendLE(UInt32(100))
    appendLE(UInt32(0))
    return frame
  }

  private func createTelemetryResponseFrame() -> Data {
    var encoder = LPPEncoder()
    encoder.addTemperature(channel: 1, celsius: 22.5)
    var frame = Data([ResponseCode.telemetryResponse.rawValue, 0x00])
    frame.append(testPublicKey.prefix(6))
    frame.append(encoder.encode())
    return frame
  }

  private func createNeighboursResponseFrame() -> Data {
    var frame = Data([ResponseCode.binaryResponse.rawValue, 0x00, 0x00, 0x00, 0x00, 0x01])
    withUnsafeBytes(of: Int16(1).littleEndian) { frame.append(contentsOf: $0) }
    withUnsafeBytes(of: Int16(1).littleEndian) { frame.append(contentsOf: $0) }
    frame.append(contentsOf: [0x01, 0x02, 0x03, 0x04, 0x05, 0x06])
    withUnsafeBytes(of: UInt32(30).littleEndian) { frame.append(contentsOf: $0) }
    frame.append(UInt8(bitPattern: Int8(22)))
    return frame
  }

  private func createStatusResponse() -> RemoteNodeStatus {
    StatusResponse(
      publicKeyPrefix: testPublicKey.prefix(6),
      battery: 3850,
      txQueueLength: 0,
      noiseFloor: -120,
      lastRSSI: -87,
      packetsReceived: 1000,
      packetsSent: 500,
      airtime: 100,
      uptime: 3600,
      sentFlood: 0,
      sentDirect: 0,
      receivedFlood: 0,
      receivedDirect: 0,
      fullEvents: 0,
      lastSNR: 8.5,
      directDuplicates: 0,
      floodDuplicates: 0,
      rxAirtime: 100,
      receiveErrors: 0
    )
  }

  private func createNeighboursResponse() -> NeighboursResponse {
    NeighboursResponse(
      publicKeyPrefix: testPublicKey.prefix(6),
      tag: Data([0x00, 0x00, 0x00, 0x01]),
      totalCount: 1,
      neighbours: [
        Neighbour(publicKeyPrefix: Data([0x01, 0x02, 0x03, 0x04, 0x05, 0x06]), secondsAgo: 30, snr: 5.5)
      ]
    )
  }

  // MARK: - Throttled refresh enrichment

  @Test
  func `Enrichment lost when snapshot is throttled on refresh`() async throws {
    let context = try await createTestService()
    let viewModel = context.viewModel
    let session = context.session

    // Visit 1: First status response — snapshot saved (not throttled)
    await viewModel.requestStatus(for: session)
    let snapshots1 = await viewModel.helper.fetchHistory()
    #expect(snapshots1.count == 1, "First visit should save a snapshot")

    // Simulate refresh within 15 min — snapshot will be throttled
    await viewModel.requestStatus(for: session)
    let snapshots2 = await viewModel.helper.fetchHistory()
    #expect(snapshots2.count == 1, "Throttled save should not create a new snapshot")

    // User expands neighbors section — enrichment data arrives
    await viewModel.requestNeighbors(for: session)

    let snapshots = await viewModel.helper.fetchHistory()
    #expect(snapshots.filter { $0.sampleKind == .status }.count == 1,
            "Throttled status refresh should keep a single status snapshot")
    #expect(snapshots.first { $0.sampleKind == .neighbors }?.neighborSnapshots?.isEmpty == false,
            "Neighbor snapshot should persist even after throttled status refresh")
    await context.close()
  }

  // MARK: - Status lazy-load

  @Test
  func `Status stays unloaded until a status response is applied`() async throws {
    let context = try await createTestService()
    let viewModel = context.viewModel
    let session = context.session

    #expect(viewModel.helper.statusLoaded == false, "Status should start unloaded")
    #expect(viewModel.helper.statusExpanded == false, "Status should start collapsed")

    await viewModel.requestStatus(for: session)

    #expect(viewModel.helper.statusLoaded == true, "Status should load after a response is applied")
    await context.close()
  }

  // MARK: - Telemetry without status

  @Test
  func `Telemetry without status persists a telemetry-only snapshot`() async throws {
    let context = try await createTestService()
    let viewModel = context.viewModel
    let session = context.session

    // No status response applied, so no snapshot exists yet.
    let before = await viewModel.helper.fetchHistory()
    #expect(before.isEmpty, "No snapshot should exist before any response")

    // Telemetry expanded without status: handler must persist immediately.
    await viewModel.requestTelemetry(for: session)

    let snapshots = await viewModel.helper.fetchHistory()
    let persisted = snapshots.first
    #expect(persisted != nil, "Telemetry-only snapshot should persist when no status snapshot exists")
    #expect(persisted?.telemetryEntries?.count == 1, "Snapshot should carry the telemetry entry")
    await context.close()
  }

  // MARK: - Neighbors without status

  @Test
  func `Neighbors expanded without status persist a neighbor-only snapshot`() async throws {
    let context = try await createTestService()
    let viewModel = context.viewModel
    let session = context.session

    let before = await viewModel.helper.fetchHistory()
    #expect(before.isEmpty, "No snapshot should exist before any response")

    // Neighbors expanded before status: enrichment must still persist
    // rather than being stranded in a buffer waiting for a status response.
    await viewModel.requestNeighbors(for: session)

    let snapshots = await viewModel.helper.fetchHistory()
    let persisted = snapshots.first
    #expect(persisted != nil, "Neighbors-first should persist a neighbor-bearing snapshot")
    #expect(persisted?.neighborSnapshots?.count == 1)
    #expect(persisted?.uptimeSeconds == nil, "A neighbor-only row carries no status yet")
    await context.close()
  }

  @Test
  func `Status applied after telemetry-first enriches the telemetry-only snapshot`() async throws {
    let context = try await createTestService()
    let viewModel = context.viewModel
    let session = context.session

    // Telemetry expanded before status: a telemetry-only snapshot is created
    // (no status fields yet) and becomes the current enrichment target.
    await viewModel.requestTelemetry(for: session)

    let telemetryOnly = await viewModel.helper.fetchHistory().first
    #expect(telemetryOnly != nil, "Telemetry-first should persist a telemetry-only snapshot")
    #expect(telemetryOnly?.uptimeSeconds == nil, "Telemetry-only snapshot should not carry status fields yet")

    // Status applied within the window enriches the telemetry-only row
    // atomically rather than dropping the status data point or duplicating it.
    let status = createStatusResponse()
    await viewModel.requestStatus(for: session)

    let snapshots = await viewModel.helper.fetchHistory()
    let telemetryRow = snapshots.first { $0.sampleKind == .telemetry }
    let statusRow = snapshots.first { $0.sampleKind == .status }
    #expect(snapshots.count == 2, "Per-modality history records separate telemetry and status snapshots")
    #expect(telemetryRow?.telemetryEntries?.count == 1, "Telemetry entry should be preserved")
    #expect(statusRow?.uptimeSeconds == status.uptimeSeconds, "Status uptime should be persisted")
    #expect(statusRow?.batteryMillivolts == status.batteryMillivolts, "Status battery should be persisted")
    await context.close()
  }

  // MARK: - Owner info firmware capture

  @Test
  func `Owner info response exposes the firmware version`() {
    let viewModel = RepeaterStatusViewModel()

    viewModel.applyOwnerInfo(
      OwnerInfoResponse(firmwareVersion: "v1.16.0", nodeName: "Test Repeater", ownerInfo: "Hello")
    )

    #expect(viewModel.firmwareVersion == "v1.16.0", "Firmware version should be captured from owner info")
    #expect(viewModel.ownerInfo == "Hello", "Owner info text should still be captured")
  }

  @Test
  func `Empty firmware string maps to nil so the row stays hidden`() {
    let viewModel = RepeaterStatusViewModel()

    viewModel.applyOwnerInfo(
      OwnerInfoResponse(firmwareVersion: "", nodeName: "Test Repeater", ownerInfo: "")
    )

    #expect(viewModel.firmwareVersion == nil, "Nodes predating owner-info return an empty firmware string, which must map to nil")
  }

  // MARK: - Neighbor key display width capture

  @Test
  func `Neighbours response captures the key display width from the device hash size`() async {
    let viewModel = RepeaterStatusViewModel()
    viewModel.configure(
      remoteNodeService: { nil },
      contactService: { nil },
      dataStore: { nil },
      deviceHashSize: { 3 }
    )

    #expect(viewModel.neighborKeyDisplayByteCount == NeighborNameResolver.minimumKeyDisplayByteCount,
            "Width should start at the floor before any neighbours response")

    await viewModel.handleNeighboursResponse(createNeighboursResponse())

    #expect(viewModel.neighborKeyDisplayByteCount == 3, "Width should be captured from the device hash size at fetch")
  }

  @Test
  func `Captured key display width survives a later disconnect`() async {
    let viewModel = RepeaterStatusViewModel()
    let device = HashSizeStub(value: 3)
    viewModel.configure(
      remoteNodeService: { nil },
      contactService: { nil },
      dataStore: { nil },
      deviceHashSize: { device.value }
    )

    await viewModel.handleNeighboursResponse(createNeighboursResponse())
    device.value = nil

    #expect(viewModel.neighborKeyDisplayByteCount == 3,
            "A disconnect must not reflow identifiers already on screen")
  }
}

/// Mutable hash-size source for provider closures. A captured local var would trip the
/// sendable-closure mutation warning.
@MainActor
private final class HashSizeStub {
  var value: Int?

  init(value: Int?) {
    self.value = value
  }
}
