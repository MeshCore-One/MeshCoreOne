import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("TelemetryHistoryOverviewViewModel Tests")
@MainActor
struct TelemetryHistoryOverviewViewModelTests {
  private let testPublicKey = Data(repeating: 0xAB, count: 32)
  private let testDeviceID = UUID()

  private func createStore() async throws -> PersistenceStore {
    let container = try PersistenceStore.createContainer(inMemory: true)
    return PersistenceStore(modelContainer: container)
  }

  private func createContactDTO(
    publicKey: Data? = nil,
    name: String = "Test Repeater",
    lastAdvertTimestamp: UInt32 = 0,
    ocvPreset: String? = nil
  ) -> ContactDTO {
    ContactDTO(
      id: UUID(),
      radioID: testDeviceID,
      publicKey: publicKey ?? testPublicKey,
      name: name,
      typeRawValue: ContactType.repeater.rawValue,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: lastAdvertTimestamp,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: nil,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0,
      ocvPreset: ocvPreset
    )
  }

  // MARK: - Loading

  @Test
  func `loadData fetches snapshots from persistence store`() async throws {
    let store = try await createStore()

    try await store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      nodePublicKey: testPublicKey,
      batteryMillivolts: 3800,
      lastSNR: 8.0,
      lastRSSI: -90,
      noiseFloor: -120,
      uptimeSeconds: 3600,
      rxAirtimeSeconds: 100,
      packetsSent: 500,
      packetsReceived: 1000
    ))
    try await store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      nodePublicKey: testPublicKey,
      batteryMillivolts: 3750,
      lastSNR: 7.5,
      lastRSSI: -92,
      noiseFloor: -118,
      uptimeSeconds: 7200,
      rxAirtimeSeconds: 200,
      packetsSent: 600,
      packetsReceived: 1100
    ))

    let viewModel = TelemetryHistoryOverviewViewModel()
    await viewModel.loadData(
      dataStore: store, publicKey: testPublicKey, radioID: testDeviceID
    )

    #expect(viewModel.snapshots.count == 2)
  }

  @Test
  func `loadData with no snapshots leaves empty array`() async throws {
    let store = try await createStore()

    let viewModel = TelemetryHistoryOverviewViewModel()
    await viewModel.loadData(
      dataStore: store, publicKey: testPublicKey, radioID: testDeviceID
    )

    #expect(viewModel.snapshots.isEmpty)
  }

  // MARK: - OCV Resolution

  @Test
  func `loadData resolves OCV from contact preset`() async throws {
    let store = try await createStore()

    let contact = createContactDTO(ocvPreset: OCVPreset.liFePO4.rawValue)
    try await store.saveContact(contact)

    let viewModel = TelemetryHistoryOverviewViewModel()
    await viewModel.loadData(
      dataStore: store, publicKey: testPublicKey, radioID: testDeviceID
    )

    #expect(viewModel.ocvArray == OCVPreset.liFePO4.ocvArray)
  }

  @Test
  func `loadData defaults to liIon when no contact found`() async throws {
    let store = try await createStore()

    let viewModel = TelemetryHistoryOverviewViewModel()
    await viewModel.loadData(
      dataStore: store, publicKey: testPublicKey, radioID: testDeviceID
    )

    #expect(viewModel.ocvArray == OCVPreset.liIon.ocvArray)
  }

  // MARK: - Filtering

  @Test
  func `filteredSnapshots returns all when timeRange is .all`() async throws {
    let store = try await createStore()

    try await store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      nodePublicKey: testPublicKey,
      batteryMillivolts: 3800
    ))

    let viewModel = TelemetryHistoryOverviewViewModel()
    await viewModel.loadData(
      dataStore: store, publicKey: testPublicKey, radioID: testDeviceID
    )
    viewModel.timeRange = .all

    #expect(viewModel.filteredSnapshots.count == 1)
  }

  @Test
  func `filteredSnapshots excludes old snapshots for .week range`() async throws {
    let store = try await createStore()

    let thirtyDaysAgo = try #require(Calendar.current.date(byAdding: .day, value: -30, to: .now))
    try await store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      timestamp: thirtyDaysAgo,
      nodePublicKey: testPublicKey,
      batteryMillivolts: 3600
    ))

    try await store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      nodePublicKey: testPublicKey,
      batteryMillivolts: 3800
    ))

    let viewModel = TelemetryHistoryOverviewViewModel()
    await viewModel.loadData(
      dataStore: store, publicKey: testPublicKey, radioID: testDeviceID
    )
    viewModel.timeRange = .week

    #expect(viewModel.filteredSnapshots.count == 1)
    #expect(viewModel.filteredSnapshots.first?.batteryMillivolts == 3800)
  }

  // MARK: - Computed Properties

  @Test
  func `hasSnapshots reflects snapshot count`() async throws {
    let viewModel = TelemetryHistoryOverviewViewModel()
    #expect(!viewModel.hasSnapshots)

    let store = try await createStore()
    try await store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      nodePublicKey: testPublicKey,
      batteryMillivolts: 3800
    ))

    await viewModel.loadData(
      dataStore: store, publicKey: testPublicKey, radioID: testDeviceID
    )
    #expect(viewModel.hasSnapshots)
  }

  @Test
  func `hasTelemetryData returns true when telemetry entries exist`() async throws {
    let store = try await createStore()

    let snapshotID = UUID()
    try await store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      id: snapshotID,
      nodePublicKey: testPublicKey,
      batteryMillivolts: 3800
    ))

    let viewModel = TelemetryHistoryOverviewViewModel()
    await viewModel.loadData(
      dataStore: store, publicKey: testPublicKey, radioID: testDeviceID
    )
    #expect(!viewModel.hasTelemetryData, "Should be false with no telemetry entries")

    try await store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      id: UUID(),
      timestamp: Date().addingTimeInterval(60),
      nodePublicKey: testPublicKey,
      batteryMillivolts: 3800,
      telemetryEntries: [TelemetrySnapshotEntry(channel: 0, sensorType: .voltage, value: 3.8)]
    ))

    await viewModel.loadData(
      dataStore: store, publicKey: testPublicKey, radioID: testDeviceID
    )
    #expect(viewModel.hasTelemetryData, "Should be true after adding telemetry entries")
  }

  @Test
  func `hasNeighborData returns true when neighbor snapshots exist`() async throws {
    let store = try await createStore()

    let snapshotID = UUID()
    try await store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      id: snapshotID,
      nodePublicKey: testPublicKey,
      batteryMillivolts: 3800
    ))

    let viewModel = TelemetryHistoryOverviewViewModel()
    await viewModel.loadData(
      dataStore: store, publicKey: testPublicKey, radioID: testDeviceID
    )
    #expect(!viewModel.hasNeighborData, "Should be false with no neighbor snapshots")

    try await store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      id: UUID(),
      timestamp: Date().addingTimeInterval(60),
      nodePublicKey: testPublicKey,
      batteryMillivolts: 3800,
      neighborSnapshots: [NeighborSnapshotEntry(publicKeyPrefix: Data([0x01, 0x02]), snr: 6.5, secondsAgo: 30)]
    ))

    await viewModel.loadData(
      dataStore: store, publicKey: testPublicKey, radioID: testDeviceID
    )
    #expect(viewModel.hasNeighborData, "Should be true after adding neighbor snapshots")
  }

  @Test
  func `resolveNeighborName disambiguates short contact prefixes by resolver policy`() async throws {
    let store = try await createStore()
    let older = createContactDTO(
      publicKey: Data([0xAB, 0xCD, 0x01] + Array(repeating: UInt8(0), count: 29)),
      name: "A Older Repeater",
      lastAdvertTimestamp: 100
    )
    let newer = createContactDTO(
      publicKey: Data([0xAB, 0xCD, 0x02] + Array(repeating: UInt8(0), count: 29)),
      name: "Z Newer Repeater",
      lastAdvertTimestamp: 200
    )
    try await store.saveContact(older)
    try await store.saveContact(newer)

    let viewModel = TelemetryHistoryOverviewViewModel()
    await viewModel.loadData(
      dataStore: store, publicKey: testPublicKey, radioID: testDeviceID
    )

    #expect(viewModel.resolveNeighborName(prefix: Data([0xAB, 0xCD])) == "Z Newer Repeater")
  }

  // MARK: - Radio Data Gate

  @Test
  func `Radio section surfaces for a snapshot carrying only packet-type counters`() {
    let viewModel = TelemetryHistoryOverviewViewModel()
    // A partial-import row with only the six new counters and no other radio data.
    let onlyCounters = NodeStatusSnapshotDTO(
      nodePublicKey: testPublicKey,
      sentDirect: 100, sentFlood: 200, receivedDirect: 300, receivedFlood: 400,
      directDuplicates: 11, floodDuplicates: 22
    )
    #expect(viewModel.hasRadioData(in: [onlyCounters]))

    // A snapshot with no radio data at all does not surface the section.
    let empty = NodeStatusSnapshotDTO(nodePublicKey: testPublicKey)
    #expect(!viewModel.hasRadioData(in: [empty]))
  }

  // MARK: - Channel Groups

  @Test
  func `channelGroups groups by channel and sorts by chartSortPriority then alphabetically`() async throws {
    let store = try await createStore()

    try await store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      nodePublicKey: testPublicKey,
      batteryMillivolts: 3800,
      telemetryEntries: [
        TelemetrySnapshotEntry(channel: 0, sensorType: .voltage, value: 3.8),
        TelemetrySnapshotEntry(channel: 0, sensorType: .temperature, value: 22.5),
        TelemetrySnapshotEntry(channel: 0, sensorType: .temperature, value: 41.0, isMcuTemperature: true),
        TelemetrySnapshotEntry(channel: 2, sensorType: .humidity, value: 55.0),
        TelemetrySnapshotEntry(channel: 2, sensorType: .voltage, value: 4.1),
      ]
    ))

    let viewModel = TelemetryHistoryOverviewViewModel()
    await viewModel.loadData(
      dataStore: store, publicKey: testPublicKey, radioID: testDeviceID
    )

    let groups = viewModel.channelGroups

    #expect(groups.count == 2)
    #expect(groups[0].channel == 0)
    #expect(groups[1].channel == 2)

    #expect(groups[0].charts.count == 3)
    #expect(groups[0].charts[0].sensorType == .voltage)
    #expect(groups[0].charts[0].title == L10n.RemoteNodes.RemoteNodes.Status.Sensor.voltage)
    #expect(groups[0].charts[1].sensorType == .temperature)
    #expect(groups[0].charts[1].isMcuTemperature)
    #expect(groups[0].charts[1].title == L10n.RemoteNodes.RemoteNodes.Status.Sensor.mcuTemperature)
    #expect(groups[0].charts[2].sensorType == .temperature)
    #expect(!groups[0].charts[2].isMcuTemperature)
    #expect(groups[0].charts[2].title == L10n.RemoteNodes.RemoteNodes.Status.Sensor.temperature)

    #expect(groups[1].charts.count == 2)
    #expect(groups[1].charts[0].sensorType == .voltage)
    #expect(groups[1].charts[1].sensorType == .humidity)
  }

  @Test
  func `timeRange pushes since to SQLite, distinguishes hasAnyHistory, and reloads only when widening`() async throws {
    let store = try await createStore()
    let sixtyDaysAgo = try #require(Calendar.current.date(byAdding: .day, value: -60, to: .now))
    let oldSnapshot = NodeStatusSnapshotDTO(
      timestamp: sixtyDaysAgo,
      nodePublicKey: testPublicKey,
      batteryMillivolts: 3500
    )
    try await store.saveNodeStatusSnapshot(oldSnapshot)

    var requestedCutoffs: [Date?] = []
    let viewModel = TelemetryHistoryOverviewViewModel()
    await viewModel.loadData(dependencies: .init(
      snapshotHistory: { since in
        requestedCutoffs.append(since)
        return try await store.fetchNodeStatusSnapshotHistory(nodePublicKey: testPublicKey, since: since)
      },
      contact: { nil },
      contacts: { [] },
      discoveredNodes: { [] }
    ))

    #expect(requestedCutoffs.count == 1)
    #expect(requestedCutoffs[0] != nil)
    #expect(viewModel.hasAnyHistory)
    #expect(!viewModel.hasSnapshots)
    #expect(viewModel.loadedRange == .month)

    viewModel.timeRange = .week
    await viewModel.reloadForTimeRangeIfNeeded()
    #expect(requestedCutoffs.count == 1)

    viewModel.timeRange = .threeMonths
    await viewModel.reloadForTimeRangeIfNeeded()
    #expect(requestedCutoffs.count == 2)
    #expect(requestedCutoffs[1] != nil)
    #expect(viewModel.snapshots.count == 1)
    #expect(viewModel.snapshots.first?.batteryMillivolts == 3500)
    #expect(viewModel.loadedRange == .threeMonths)

    viewModel.timeRange = .month
    await viewModel.reloadForTimeRangeIfNeeded()
    #expect(requestedCutoffs.count == 2)

    viewModel.timeRange = .all
    await viewModel.reloadForTimeRangeIfNeeded()
    #expect(requestedCutoffs.count == 3)
    #expect(requestedCutoffs[2] == nil)
    #expect(viewModel.loadedRange == .all)
  }

  @Test
  func `loadData reports hasAnyHistory false when store has no snapshots for node`() async throws {
    let store = try await createStore()
    let viewModel = TelemetryHistoryOverviewViewModel()
    await viewModel.loadData(dataStore: store, publicKey: testPublicKey, radioID: testDeviceID)
    #expect(!viewModel.hasAnyHistory)
    #expect(!viewModel.hasSnapshots)
  }
}
