import MC1Services
import SwiftUI

/// Navigation controls discovery activity so row removal does not cancel the run.
/// Only the active run may publish results.
@Observable
@MainActor
final class RegionDiscoveryState {
  private(set) var isDiscovering = false
  private(set) var discoveryMessage: String?

  /// Replaced in tests so a run can suspend without radio traffic.
  @ObservationIgnored var discover: (@MainActor () async -> RegionDiscoveryService.Outcome)?

  @ObservationIgnored private var servicesProvider: @MainActor () -> ServiceContainer? = { nil }
  private var services: ServiceContainer? {
    servicesProvider()
  }

  @ObservationIgnored private var connectedDeviceProvider: @MainActor () -> DeviceDTO? = { nil }
  private var connectedDevice: DeviceDTO? {
    connectedDeviceProvider()
  }

  @ObservationIgnored private var connectionStateProvider: @MainActor () -> DeviceConnectionState = { .disconnected }
  private var connectionState: DeviceConnectionState {
    connectionStateProvider()
  }

  @ObservationIgnored private var connectionManager: ConnectionManager?
  @ObservationIgnored private var dataStore: PersistenceStore?
  @ObservationIgnored private var task: Task<Void, Never>?
  @ObservationIgnored private var activeRun: Run?
  @ObservationIgnored private var workflowActive = false
  @ObservationIgnored private var admittedRadioID: UUID?
  @ObservationIgnored private var admittedGeneration: UInt64?
  private var regionsRevision = 0

  var knownRegions: [String] {
    _ = regionsRevision
    return connectedDevice?.knownRegions ?? []
  }

  isolated deinit {
    task?.cancel()
  }

  func configure(
    services: @escaping @MainActor () -> ServiceContainer?,
    connectedDevice: @escaping @MainActor () -> DeviceDTO?,
    connectionState: @escaping @MainActor () -> DeviceConnectionState,
    connectionManager: ConnectionManager,
    dataStore: PersistenceStore?
  ) {
    servicesProvider = services
    connectedDeviceProvider = connectedDevice
    connectionStateProvider = connectionState
    self.connectionManager = connectionManager
    self.dataStore = dataStore
    // Notify existing readers because their first read may precede provider configuration.
    noteRegionsChanged()
  }

  /// `true` while Settings is showing Advanced or Manage Regions.
  /// Becoming inactive cancels the run and keeps the last message. Becoming active does not start a run.
  func setWorkflowActive(_ isActive: Bool) {
    guard workflowActive != isActive else { return }
    workflowActive = isActive
    if isActive {
      captureAdmission()
    } else {
      invalidateRun()
    }
  }

  /// A different radio or session cancels the current run.
  func noteConnectionChanged() {
    let radioID = connectedDevice?.radioID
    let generation = services?.connectionGeneration
    if let activeRun, activeRun.radioID != radioID || activeRun.connectionGeneration != generation {
      invalidateRun()
    }
    if workflowActive {
      admittedRadioID = radioID
      admittedGeneration = generation
    }
  }

  func noteRegionsChanged() {
    regionsRevision += 1
  }

  func start() {
    guard workflowActive, let services, let device = connectedDevice else { return }
    let operation: @MainActor () async -> RegionDiscoveryService.Outcome = if let discover {
      discover
    } else {
      {
        await services.discoverRegions(
          radioID: device.radioID,
          knownRegions: device.knownRegions
        )
      }
    }
    let run = Run(
      token: UUID(),
      radioID: device.radioID,
      connectionGeneration: services.connectionGeneration
    )
    task?.cancel()
    activeRun = run
    isDiscovering = true
    discoveryMessage = nil
    task = Task { @MainActor [weak self] in
      let outcome = await operation()
      guard let self, !Task.isCancelled else { return }
      self.finish(outcome, run: run)
    }
  }

  func addKnownRegion(_ region: String) {
    guard admitsCallback, let connectionManager else { return }
    connectionManager.addKnownRegion(region)
    noteRegionsChanged()
  }

  func removeKnownRegion(_ region: String) {
    guard admitsCallback, let connectionManager else { return }
    connectionManager.removeKnownRegion(region)
    noteRegionsChanged()
  }

  private struct Run: Equatable {
    let token: UUID
    let radioID: UUID
    let connectionGeneration: UInt64
  }

  private func captureAdmission() {
    admittedRadioID = connectedDevice?.radioID
    admittedGeneration = services?.connectionGeneration
  }

  private var admitsCallback: Bool {
    guard workflowActive, connectionState.isConnected,
          let device = connectedDevice, let services else { return false }
    return device.radioID == admittedRadioID && services.connectionGeneration == admittedGeneration
  }

  private func invalidateRun() {
    activeRun = nil
    task?.cancel()
    task = nil
    isDiscovering = false
  }

  private func finish(_ outcome: RegionDiscoveryService.Outcome, run: Run) {
    guard activeRun == run else { return }
    guard workflowActive,
          connectedDevice?.radioID == run.radioID,
          services?.connectionGeneration == run.connectionGeneration else {
      if activeRun == run { isDiscovering = false }
      return
    }
    switch outcome {
    case .sendFailed:
      break
    case .noRepeatersResponded:
      discoveryMessage = L10n.Chats.Chats.ChannelInfo.Region.noRepeatersResponded
    case .errorLoadingRepeaters:
      discoveryMessage = L10n.Chats.Chats.ChannelInfo.Region.errLoadingRepeaters
    case let .completed(newRegions, allRepeatersTableFull):
      if newRegions.isEmpty, allRepeatersTableFull {
        discoveryMessage = L10n.Chats.Chats.ChannelInfo.Region.errRadioContactsFull
      } else if newRegions.isEmpty {
        discoveryMessage = L10n.Chats.Chats.ChannelInfo.Region.noNewRegions
      } else {
        publishDiscoveredRegions(newRegions, run: run)
      }
    }
    guard activeRun == run else { return }
    isDiscovering = false
  }

  private func publishDiscoveredRegions(_ newRegions: [String], run: Run) {
    for region in newRegions {
      guard activeRun == run else { return }
      guard let connectionManager else { break }
      connectionManager.addKnownRegion(region)
    }
    guard activeRun == run else { return }
    noteRegionsChanged()
  }
}
