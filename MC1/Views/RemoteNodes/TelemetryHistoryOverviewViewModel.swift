import MC1Services
import SwiftUI

@Observable
@MainActor
final class TelemetryHistoryOverviewViewModel {
  struct LoadDependencies {
    let snapshotHistory: @MainActor (_ since: Date?) async throws -> NodeStatusSnapshotHistory
    let contact: @MainActor () async throws -> ContactDTO?
    let contacts: @MainActor () async throws -> [ContactDTO]
    let discoveredNodes: @MainActor () async throws -> [DiscoveredNodeDTO]
  }

  // MARK: - State

  private(set) var snapshots: [NodeStatusSnapshotDTO] = []
  private(set) var hasAnyHistory = false
  private(set) var loadedRange: HistoryTimeRange?
  private(set) var ocvArray: [Int] = OCVPreset.liIon.ocvArray
  private(set) var contacts: [ContactDTO] = []
  private(set) var discoveredNodes: [DiscoveredNodeDTO] = []
  var timeRange: HistoryTimeRange = .default
  private var loadGeneration = 0
  private var snapshotLoader: (@MainActor (_ since: Date?) async throws -> NodeStatusSnapshotHistory)?

  // MARK: - Computed

  var filteredSnapshots: [NodeStatusSnapshotDTO] {
    guard let start = timeRange.startDate else { return snapshots }
    return snapshots.filter { $0.timestamp >= start }
  }

  var hasSnapshots: Bool {
    !snapshots.isEmpty
  }

  var hasNeighborData: Bool {
    hasNeighborData(in: filteredSnapshots)
  }

  var hasTelemetryData: Bool {
    hasTelemetryData(in: filteredSnapshots)
  }

  var channelGroups: [ChannelGroup] {
    ChannelGroup.groups(from: filteredSnapshots)
  }

  func hasNeighborData(in snapshots: [NodeStatusSnapshotDTO]) -> Bool {
    snapshots.contains { $0.neighborSnapshots?.isEmpty == false }
  }

  func hasTelemetryData(in snapshots: [NodeStatusSnapshotDTO]) -> Bool {
    snapshots.contains { $0.telemetryEntries?.isEmpty == false }
  }

  func hasRadioData(in snapshots: [NodeStatusSnapshotDTO]) -> Bool {
    snapshots.contains {
      RadioHistoryFilter.includes($0) && (
        $0.batteryMillivolts != nil || $0.lastSNR != nil ||
          $0.lastRSSI != nil || $0.noiseFloor != nil ||
          $0.packetsSent != nil || $0.packetsReceived != nil ||
          $0.receiveErrors != nil ||
          $0.sentDirect != nil || $0.sentFlood != nil ||
          $0.receivedDirect != nil || $0.receivedFlood != nil ||
          $0.directDuplicates != nil || $0.floodDuplicates != nil ||
          $0.postedCount != nil || $0.postPushCount != nil
      )
    }
  }

  // MARK: - Loading

  func loadData(dataStore: PersistenceStore, publicKey: Data, radioID: UUID) async {
    await loadData(dependencies: LoadDependencies(
      snapshotHistory: { since in
        try await dataStore.fetchNodeStatusSnapshotHistory(nodePublicKey: publicKey, since: since)
      },
      contact: { try await dataStore.fetchContact(radioID: radioID, publicKey: publicKey) },
      contacts: { try await dataStore.fetchContacts(radioID: radioID) },
      discoveredNodes: { try await dataStore.fetchDiscoveredNodes(radioID: radioID) }
    ))
  }

  func loadData(dependencies: LoadDependencies) async {
    guard !Task.isCancelled else { return }
    loadGeneration += 1
    let generation = loadGeneration
    let requestedRange = timeRange
    snapshotLoader = dependencies.snapshotHistory

    let loadedHistory: NodeStatusSnapshotHistory?
    do {
      loadedHistory = try await dependencies.snapshotHistory(requestedRange.startDate)
    } catch {
      loadedHistory = nil
    }
    guard !Task.isCancelled, generation == loadGeneration else { return }

    var loadedOCVArray = ocvArray
    do {
      if let contact = try await dependencies.contact() {
        loadedOCVArray = contact.activeOCVArray
      }
    } catch {
      // Keep default liIon
    }
    guard !Task.isCancelled, generation == loadGeneration else { return }

    let loadedContacts = await (try? dependencies.contacts()) ?? []
    guard !Task.isCancelled, generation == loadGeneration else { return }
    let loadedDiscoveredNodes = await (try? dependencies.discoveredNodes()) ?? []
    guard !Task.isCancelled, generation == loadGeneration else { return }

    snapshots = loadedHistory?.snapshots ?? []
    hasAnyHistory = loadedHistory?.hasAnyHistory ?? false
    loadedRange = loadedHistory == nil ? nil : requestedRange
    ocvArray = loadedOCVArray
    contacts = loadedContacts
    discoveredNodes = loadedDiscoveredNodes
  }

  func reloadForTimeRangeIfNeeded() async {
    guard !Task.isCancelled, let snapshotLoader else { return }
    let requestedRange = timeRange
    if let loadedRange, !requestedRange.isWider(than: loadedRange) {
      return
    }
    loadGeneration += 1
    let generation = loadGeneration
    do {
      let loadedHistory = try await snapshotLoader(requestedRange.startDate)
      guard !Task.isCancelled, generation == loadGeneration else { return }
      snapshots = loadedHistory.snapshots
      hasAnyHistory = loadedHistory.hasAnyHistory
      loadedRange = requestedRange
    } catch {
      return
    }
  }

  func cancelLoad() {
    loadGeneration += 1
  }

  func resolveNeighborName(prefix: Data) -> String? {
    NeighborNameResolver.resolveName(
      for: prefix,
      contacts: contacts,
      discoveredNodes: discoveredNodes,
      userLocation: nil
    )
  }
}
