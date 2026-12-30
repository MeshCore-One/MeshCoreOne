import MC1Services
import OSLog
import SwiftUI

private let logger = Logger(subsystem: "com.mc1", category: "RepeaterStatusVM")

/// ViewModel for repeater status display
@Observable
@MainActor
final class RepeaterStatusViewModel {
  // MARK: - Shared Helper

  var helper = NodeStatusViewModel()

  // MARK: - Repeater-Only Properties

  /// Neighbor entries
  var neighbors: [NeighbourInfo] = []

  /// Loading states
  var isLoadingNeighbors = false

  /// Whether neighbors have been loaded at least once (for refresh logic)
  var neighborsLoaded = false

  /// Whether the neighbors disclosure group is expanded
  var neighborsExpanded = false

  /// Error scoped to the neighbors section, kept separate from other sections' errors.
  var neighborsSectionError: String?

  /// Hex width for neighbour identity prefixes. Set with each neighbours response so on-screen
  /// identifiers keep their width if the companion disconnects while the list is shown.
  var neighborKeyDisplayByteCount = NeighborNameResolver.minimumKeyDisplayByteCount

  /// Discovery state
  var isDiscovering: Bool {
    discoverTask != nil
  }

  var discoverySecondsRemaining = 0
  private var discoverTask: Task<Void, Never>?
  private var neighborPollTask: Task<Void, Never>?
  private var statusEpoch = Epoch()
  private var discoveryEpoch = Epoch()
  private var pollsRemoteOverLoRaWhileVisible = false

  private static let discoveryDuration = 60
  private static let discoveryTick: Duration = .seconds(1)
  private static let pollIntervalTicks = 5
  private static let discoverCommand = "discover.neighbors"

  private let clock: any Clock<Duration>
  private let now: () -> Date

  /// Owner info text
  var ownerInfo: String?

  /// Firmware version reported by the node's owner-info response; nil when the
  /// node predates owner-info (FIRMWARE_VER_LEVEL < 2) and returns an empty string.
  var firmwareVersion: String?

  /// Owner info loading/state
  var isLoadingOwnerInfo = false
  var ownerInfoLoaded: Bool {
    ownerInfo != nil
  }

  var ownerInfoExpanded = false
  var ownerInfoError: String?

  // MARK: - Dependencies

  private var repeaterAdminServiceProvider: @MainActor () -> RepeaterAdminService? = { nil }
  var repeaterAdminService: RepeaterAdminService? {
    repeaterAdminServiceProvider()
  }

  private var deviceHashSizeProvider: @MainActor () -> Int? = { nil }
  private var deviceHashSize: Int? {
    deviceHashSizeProvider()
  }

  // MARK: - Initialization

  init(
    clock: (any Clock<Duration>)? = nil,
    now: @escaping () -> Date = Date.init
  ) {
    self.clock = clock ?? ContinuousClock()
    self.now = now
  }

  /// Nil services mirror a disconnected state; requests then no-op.
  func configure(
    repeaterAdminService: @escaping @MainActor () -> RepeaterAdminService?,
    contactService: @escaping @MainActor () -> ContactService?,
    dataStore: @escaping @MainActor () -> PersistenceStore?,
    deviceHashSize: @escaping @MainActor () -> Int?
  ) {
    repeaterAdminServiceProvider = repeaterAdminService
    deviceHashSizeProvider = deviceHashSize
    helper.configure(
      contactService: contactService,
      dataStore: dataStore
    )
  }

  /// Reads the live service from the provider so a reconnect-minted instance
  /// is used at call time. Sets only the slots this view model owns; the admin
  /// service is shared with the settings/CLI view model, so clearing here would
  /// drop its CLI handler and silently break late CLI-response delivery.
  func registerHandlers() async {
    guard let repeaterAdminService else { return }

    await repeaterAdminService.setStatusHandler { [weak self] status in
      guard await self?.helper.matchesSession(status.publicKeyPrefix) == true else { return }
      await self?.handleStatusResponse(status)
    }

    await repeaterAdminService.setNeighboursHandler { [weak self] response in
      guard await self?.helper.matchesSession(response.publicKeyPrefix) == true else { return }
      await self?.handleNeighboursResponse(response)
    }

    await repeaterAdminService.setTelemetryHandler { [weak self] response in
      guard await self?.helper.matchesSession(response.publicKeyPrefix) == true else { return }
      await self?.helper.handleTelemetryResponse(response)
    }
  }

  /// Clears this view model's handler slots on the shared admin service.
  func cleanup() async {
    await clearStatusHandlers()
  }

  /// Clears only this view model's status/neighbours/telemetry handler slots.
  func clearStatusHandlers() async {
    guard let repeaterAdminService else { return }
    await repeaterAdminService.clearStatusHandlers()
  }

  // MARK: - Status

  func requestStatus(for session: RemoteAdminTargetDTO) async {
    guard let repeaterAdminService else { return }
    if helper.session == nil { helper.session = .adminTarget(session) }

    statusEpoch.bump()
    let ticket = statusEpoch.ticket()
    await helper.runRetryingSectionRequest(
      operationName: "status",
      setLoading: { self.helper.isLoadingStatus = $0 },
      setError: { self.helper.statusSectionError = $0 },
      operation: { [repeaterAdminService] in
        try await repeaterAdminService.requestStatus(sessionID: session.id, priority: .interactive)
      },
      onSuccess: { [ticket] response in
        guard ticket.isCurrent(in: self.statusEpoch) else { return }
        await self.handleStatusResponse(response)
      }
    )
  }

  private func handleStatusResponse(_ response: RemoteNodeStatus) async {
    await helper.handleStatusResponse(
      response,
      rxAirtimeSeconds: response.repeaterRxAirtimeSeconds,
      receiveErrors: response.receiveErrors
    )
  }

  // MARK: - Neighbors

  private func pollNeighbors(for session: RemoteAdminTargetDTO, ticket: Epoch.Ticket) async {
    guard ticket.isCurrent(in: discoveryEpoch) else { return }
    await requestNeighbors(for: session)
  }

  func requestNeighbors(for session: RemoteAdminTargetDTO) async {
    guard let repeaterAdminService else { return }
    if helper.session == nil { helper.session = .adminTarget(session) }

    await helper.runRetryingSectionRequest(
      operationName: "neighbors",
      setLoading: { self.isLoadingNeighbors = $0 },
      setError: { self.neighborsSectionError = $0 },
      operation: { [repeaterAdminService] in
        try await repeaterAdminService.fetchAllNeighbors(
          sessionID: session.id,
          priority: .interactive
        )
      },
      onSuccess: { await self.handleNeighboursResponse($0) }
    )
  }

  func handleNeighboursResponse(_ response: NeighboursResponse) async {
    neighbors = response.neighbours
    neighborKeyDisplayByteCount = NeighborNameResolver.keyDisplayByteCount(deviceHashSize: deviceHashSize)
    isLoadingNeighbors = false
    neighborsLoaded = true

    let entries = response.neighbours.map {
      NeighborSnapshotEntry(publicKeyPrefix: $0.publicKeyPrefix, snr: $0.snr, secondsAgo: $0.secondsAgo)
    }
    await helper.enrichNeighbors(entries)
  }

  // MARK: - Discovery

  func startDiscovery(for session: RemoteAdminTargetDTO) {
    guard let repeaterAdminService, !isDiscovering else { return }

    discoveryEpoch.bump()
    let ticket = discoveryEpoch.ticket()
    pollsRemoteOverLoRaWhileVisible = true
    discoverySecondsRemaining = Self.discoveryDuration

    discoverTask = Task {
      do {
        _ = try await repeaterAdminService.sendCommand(
          sessionID: session.id,
          command: Self.discoverCommand
        )
      } catch is CancellationError {
        return
      } catch {
        guard ticket.isCurrent(in: self.discoveryEpoch) else { return }
        neighborsSectionError = error.userFacingMessage
        discoverySecondsRemaining = 0
        discoverTask = nil
        return
      }

      let startTime = now()
      var tickCount = 0

      while !Task.isCancelled, ticket.isCurrent(in: self.discoveryEpoch) {
        try? await clock.sleep(for: Self.discoveryTick)
        guard !Task.isCancelled, ticket.isCurrent(in: self.discoveryEpoch) else { break }

        let elapsed = Int(now().timeIntervalSince(startTime))
        let remaining = max(0, Self.discoveryDuration - elapsed)
        discoverySecondsRemaining = remaining

        tickCount += 1
        if pollsRemoteOverLoRaWhileVisible,
           neighborPollTask == nil,
           tickCount.isMultiple(of: Self.pollIntervalTicks) {
          neighborPollTask = Task { [weak self] in
            guard let self else { return }
            defer {
              if ticket.isCurrent(in: self.discoveryEpoch) {
                self.neighborPollTask = nil
              }
            }
            await self.pollNeighbors(for: session, ticket: ticket)
          }
        }

        if remaining <= 0 { break }
      }

      guard ticket.isCurrent(in: self.discoveryEpoch) else { return }
      discoverySecondsRemaining = 0
      neighborPollTask?.cancel()
      neighborPollTask = nil
      discoverTask = nil
    }
  }

  func stopPollingOnViewDismissKeepingCountdown() {
    pollsRemoteOverLoRaWhileVisible = false
  }

  func stopDiscovery() {
    discoveryEpoch.bump()
    pollsRemoteOverLoRaWhileVisible = false
    neighborPollTask?.cancel()
    neighborPollTask = nil
    discoverTask?.cancel()
    discoverTask = nil
    discoverySecondsRemaining = 0
  }

  func reset() {
    statusEpoch.bump()
    stopDiscovery()
    helper.status = nil
    helper.statusSectionError = nil
    helper.isLoadingStatus = false
    neighborsSectionError = nil
  }

  // MARK: - Telemetry

  func requestTelemetry(for session: RemoteAdminTargetDTO) async {
    guard let repeaterAdminService else { return }
    if helper.session == nil { helper.session = .adminTarget(session) }

    await helper.runRetryingSectionRequest(
      operationName: "telemetry",
      setLoading: { self.helper.isLoadingTelemetry = $0 },
      setError: { self.helper.telemetrySectionError = $0 },
      operation: { [repeaterAdminService] in
        try await repeaterAdminService.requestTelemetry(sessionID: session.id, priority: .interactive)
      },
      onSuccess: { await self.helper.handleTelemetryResponse($0) }
    )
  }

  // MARK: - Owner Info

  func requestOwnerInfo(for session: RemoteAdminTargetDTO) async {
    guard let repeaterAdminService else { return }
    if helper.session == nil { helper.session = .adminTarget(session) }

    await helper.runRetryingSectionRequest(
      operationName: "ownerInfo",
      setLoading: { self.isLoadingOwnerInfo = $0 },
      setError: { self.ownerInfoError = $0 },
      operation: { [repeaterAdminService] in
        try await repeaterAdminService.requestOwnerInfo(sessionID: session.id, priority: .interactive)
      },
      onSuccess: { self.applyOwnerInfo($0) }
    )
  }

  /// Applies an owner-info response to the display state, mapping an empty firmware
  /// string (nodes predating owner-info, FIRMWARE_VER_LEVEL < 2) to nil so the
  /// firmware row stays hidden rather than showing a blank value.
  func applyOwnerInfo(_ response: OwnerInfoResponse) {
    ownerInfo = response.ownerInfo
    firmwareVersion = response.firmwareVersion.isEmpty ? nil : response.firmwareVersion
  }

  // MARK: - Repeater-Only Display

  var receiveErrorsDisplay: String? {
    guard let count = helper.status?.receiveErrors, count > 0 else { return nil }
    return count.formatted()
  }
}
