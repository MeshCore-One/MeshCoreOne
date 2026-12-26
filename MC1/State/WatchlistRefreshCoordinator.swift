import Foundation
import MC1Services

@Observable
@MainActor
final class WatchlistRefreshCoordinator {
  struct Dependencies {
    let host: @MainActor () -> RustRuntimeHost?
    let contactService: @MainActor () -> ContactService?
    let radioID: @MainActor () -> UUID?
    let selfPublicKey: @MainActor () -> Data?
    let connectionState: @MainActor () -> DeviceConnectionState
    let connectionStates: @MainActor () -> AsyncStream<DeviceConnectionState>
  }

  struct Progress: Equatable {
    let completed: Int
    let total: Int
  }

  struct BatteryReading: Equatable {
    let millivolts: UInt16
    let savedAt: Date
  }

  enum RefreshPhase: Equatable {
    case checkingStatus
    case loggingInDirect
    case loggingInFlood
    case retryingViaFlood
    case fetchingStatus
    case fetchingFirmware
    case fetchingTelemetry

    init(rustPhase: RustRuntimeHost.WatchlistPhase) {
      switch rustPhase {
      case .checkingStatus: self = .checkingStatus
      case .loggingInDirect: self = .loggingInDirect
      case .fetchingStatus: self = .fetchingStatus
      case .fetchingFirmware: self = .fetchingFirmware
      case .fetchingTelemetry: self = .fetchingTelemetry
      }
    }
  }

  struct FailureRecord: Equatable, Sendable {
    enum Kind: Equatable, Sendable {
      case noReply
      case deviceLocked
      case other

      init(rustKind: RustWatchlistFailure.Kind) {
        switch rustKind {
        case .noReply: self = .noReply
        case .deviceLocked: self = .deviceLocked
        case .other: self = .other
        }
      }
    }

    let kind: Kind
    let failedAt: Date
  }

  struct PartialWarning: Equatable, Sendable {
    enum Missing: Equatable, Sendable {
      case battery
      case firmware
    }

    let missing: Missing
    let failedAt: Date
  }

  enum RefreshScope: Equatable {
    case skippingFailed
    case failedOnly
    case all
  }

  private(set) var activeContactID: UUID?
  private(set) var activePhase: RefreshPhase?
  private(set) var progress: Progress?
  private(set) var failures: [UUID: FailureRecord] = [:]
  private(set) var partialWarnings: [UUID: PartialWarning] = [:]
  private(set) var batteryReadings: [UUID: BatteryReading] = [:]
  private(set) var isRefreshing = false

  var failedContactIDs: Set<UUID> {
    Set(failures.keys)
  }

  var timedOutContactIDs: Set<UUID> {
    Set(failures.compactMap { $0.value.kind == .noReply ? $0.key : nil })
  }

  @ObservationIgnored private var store: DataStore?
  @ObservationIgnored private var loadedRadioID: UUID?
  @ObservationIgnored private var loadGeneration: UInt64 = 0
  @ObservationIgnored private var trackedContacts: [ContactDTO] = []
  @ObservationIgnored private var now: (@MainActor () -> Date)?
  @ObservationIgnored private var onContactsChanged: (@MainActor () -> Void)?
  @ObservationIgnored private var dependencies: Dependencies?
  @ObservationIgnored private var connectionObservation: Task<Void, Never>?
  @ObservationIgnored private var watchlistObservation: Task<Void, Never>?
  @ObservationIgnored private var observedHostID: ObjectIdentifier?
  @ObservationIgnored private var commandTask: Task<Void, Never>?

  func configure(
    store: DataStore,
    now: @escaping @MainActor () -> Date,
    onContactsChanged: @escaping @MainActor () -> Void,
    dependencies: Dependencies
  ) {
    self.store = store
    self.now = now
    self.onContactsChanged = onContactsChanged
    self.dependencies = dependencies
    startObservingConnectionState()
    ensureObservingHost()
  }

  func noteRuntimeAttached(_ host: RustRuntimeHost) {
    startObservingWatchlistEvents(on: host)
  }

  func shutdown() {
    connectionObservation?.cancel()
    connectionObservation = nil
    watchlistObservation?.cancel()
    watchlistObservation = nil
    observedHostID = nil
    commandTask?.cancel()
    commandTask = nil
    loadedRadioID = nil
    loadGeneration &+= 1
    trackedContacts = []
    isRefreshing = false
    activeContactID = nil
    activePhase = nil
    progress = nil
    if !failures.isEmpty { failures.removeAll() }
    if !partialWarnings.isEmpty { partialWarnings.removeAll() }
    if !batteryReadings.isEmpty { batteryReadings.removeAll() }
  }

  func refresh(_ contacts: [ContactDTO]) {
    guard !isRefreshing,
          let dependencies,
          dependencies.connectionState() == .ready,
          let radioID = dependencies.radioID() else { return }
    let selfPublicKey = dependencies.selfPublicKey()
    let eligible = contacts.filter {
      $0.radioID == radioID && WatchlistDirectory.isEligible($0, selfPublicKey: selfPublicKey)
    }
    guard !eligible.isEmpty else { return }
    ensureObservingHost()
    if trackedContacts.isEmpty || loadedRadioID != radioID {
      trackedContacts = eligible
    }
    let ids = eligible.map(\.id)
    enqueueCommand { [weak self] in
      guard let self, let service = self.dependencies?.contactService() else { return }
      await self.syncFailures(for: radioID)
      try? await service.startWatchlistRefresh(contactIDs: ids)
    }
  }

  func refresh(_ contacts: [ContactDTO], scope: RefreshScope) {
    guard !isRefreshing,
          let dependencies,
          dependencies.connectionState() == .ready,
          let radioID = dependencies.radioID() else { return }
    ensureObservingHost()
    if !contacts.isEmpty, trackedContacts.isEmpty || loadedRadioID != radioID {
      trackedContacts = contacts
    }
    enqueueCommand { [weak self] in
      guard let self, let service = self.dependencies?.contactService() else { return }
      await self.syncFailures(for: radioID)
      switch scope {
      case .all:
        try? await service.startWatchlistRefreshAll()
      case .skippingFailed:
        try? await service.startWatchlistRefreshSkippingFailed()
      case .failedOnly:
        try? await service.startWatchlistRefreshFailedOnly()
      }
    }
  }

  func cancelRefresh() {
    enqueueCommand { [weak self] in
      try? await self?.dependencies?.contactService()?.cancelWatchlistRefresh()
    }
  }

  func clearFailure(for contact: ContactDTO) {
    if loadedRadioID == contact.radioID, failures[contact.id] != nil {
      failures.removeValue(forKey: contact.id)
    }
    enqueueCommand { [weak self] in
      guard let self else { return }
      if let service = dependencies?.contactService() {
        try? await service.clearWatchlistFailure(radioID: contact.radioID, contactID: contact.id)
      } else if let store, let host = dependencies?.host() {
        try? await RustContactFacade(host: host, dataStore: store)
          .clearWatchlistFailure(radioID: contact.radioID, contactID: contact.id)
      }
    }
  }

  func clearPartialWarning(for contactID: UUID, missing: PartialWarning.Missing, radioID: UUID) {
    guard loadedRadioID == radioID, partialWarnings[contactID]?.missing == missing else { return }
    partialWarnings.removeValue(forKey: contactID)
  }

  func loadReadings(for contacts: [ContactDTO], radioID: UUID) async {
    ensureObservingHost()
    loadGeneration &+= 1
    let generation = loadGeneration
    let radioChanged = loadedRadioID != radioID
    loadedRadioID = radioID
    trackedContacts = contacts
    if radioChanged {
      if !partialWarnings.isEmpty { partialWarnings.removeAll() }
      if !batteryReadings.isEmpty { batteryReadings.removeAll() }
      if !failures.isEmpty { failures.removeAll() }
    }
    guard let store else { return }

    let (repeaterSnapshots, companionSnapshots) = await fetchSnapshots(for: contacts, store: store)
    guard !Task.isCancelled, loadGeneration == generation, loadedRadioID == radioID else { return }
    let latestFailures = await fetchFailures(for: radioID, store: store)
    guard !Task.isCancelled, loadGeneration == generation, loadedRadioID == radioID else { return }

    applyReadings(
      for: contacts,
      repeaterSnapshots: repeaterSnapshots,
      companionSnapshots: companionSnapshots,
      resetExisting: radioChanged
    )
    if let latestFailures, failures != latestFailures {
      failures = latestFailures
    }
  }

  private func enqueueCommand(_ work: @escaping @MainActor () async -> Void) {
    let previous = commandTask
    commandTask = Task { @MainActor in
      await previous?.value
      await work()
    }
  }

  private func startObservingConnectionState() {
    connectionObservation?.cancel()
    guard let stream = dependencies?.connectionStates() else { return }
    connectionObservation = Task { [weak self] in
      for await state in stream {
        await self?.handleConnectionState(state)
      }
    }
  }

  private func ensureObservingHost() {
    guard let host = dependencies?.host() else { return }
    if observedHostID == ObjectIdentifier(host), watchlistObservation != nil {
      return
    }
    startObservingWatchlistEvents(on: host)
  }

  private func startObservingWatchlistEvents(on host: RustRuntimeHost) {
    watchlistObservation?.cancel()
    observedHostID = ObjectIdentifier(host)
    let events = host.watchlistEvents()
    watchlistObservation = Task { [weak self] in
      for await event in events {
        guard let self, !Task.isCancelled else { return }
        await self.handleWatchlistEvent(event)
      }
    }
  }

  private func handleConnectionState(_ state: DeviceConnectionState) async {
    ensureObservingHost()
    if let radioID = dependencies?.radioID(), radioID != loadedRadioID {
      await syncFailures(for: radioID)
    }
    if !state.isConnected, isRefreshing {
      isRefreshing = false
      activeContactID = nil
      activePhase = nil
      progress = nil
    }
  }

  private func handleWatchlistEvent(_ event: RustRuntimeHost.WatchlistEvent) async {
    switch event {
    case let .refreshStarted(eventRadioID, total):
      guard loadedRadioID == nil || loadedRadioID == eventRadioID else { return }
      loadedRadioID = eventRadioID
      isRefreshing = true
      activeContactID = nil
      activePhase = nil
      progress = Progress(completed: 0, total: total)

    case let .phaseChanged(eventRadioID, contactID, phase):
      guard loadedRadioID == nil || loadedRadioID == eventRadioID else { return }
      loadedRadioID = eventRadioID
      isRefreshing = true
      activeContactID = contactID
      activePhase = RefreshPhase(rustPhase: phase)

    case let .targetCompleted(eventRadioID, contactID, outcome, completed, total):
      guard loadedRadioID == nil || loadedRadioID == eventRadioID else { return }
      loadedRadioID = eventRadioID
      let timestamp = now?() ?? .now
      switch outcome {
      case let .partial(missing):
        let warningMissing: PartialWarning.Missing = missing == .battery ? .battery : .firmware
        partialWarnings[contactID] = PartialWarning(missing: warningMissing, failedAt: timestamp)
      case .succeeded, .failed:
        partialWarnings.removeValue(forKey: contactID)
      case .cancelled:
        break
      }
      if activeContactID == contactID {
        activeContactID = nil
        activePhase = nil
      }
      progress = Progress(completed: completed, total: total)
      await reloadTrackedBattery(radioID: eventRadioID, contactID: contactID)
      onContactsChanged?()

    case let .failuresUpdated(eventRadioID, entries):
      guard loadedRadioID == nil || loadedRadioID == eventRadioID else { return }
      loadedRadioID = eventRadioID
      var mapped: [UUID: FailureRecord] = [:]
      mapped.reserveCapacity(entries.count)
      for entry in entries {
        mapped[entry.contactID] = FailureRecord(kind: .init(rustKind: entry.kind), failedAt: entry.failedAt)
      }
      if failures != mapped {
        failures = mapped
      }

    case let .refreshFinished(eventRadioID, _, _, _):
      guard loadedRadioID == nil || loadedRadioID == eventRadioID else { return }
      isRefreshing = false
      activeContactID = nil
      activePhase = nil
      progress = nil
    }
  }

  private func reloadTrackedBattery(radioID: UUID, contactID: UUID) async {
    guard loadedRadioID == radioID, let store else { return }
    let matching = trackedContacts.filter { $0.radioID == radioID && $0.id == contactID }
    guard !matching.isEmpty else { return }
    let (repeaterSnapshots, companionSnapshots) = await fetchSnapshots(for: matching, store: store)
    guard loadedRadioID == radioID else { return }
    applyReadings(
      for: matching,
      repeaterSnapshots: repeaterSnapshots,
      companionSnapshots: companionSnapshots,
      resetExisting: false
    )
  }

  private func syncFailures(for radioID: UUID) async {
    let radioChanged = loadedRadioID != radioID
    if radioChanged {
      loadGeneration &+= 1
      if !partialWarnings.isEmpty { partialWarnings.removeAll() }
      if !batteryReadings.isEmpty { batteryReadings.removeAll() }
      if !failures.isEmpty { failures.removeAll() }
    }
    let generation = loadGeneration
    loadedRadioID = radioID
    guard let store else { return }
    guard let persisted = await fetchFailures(for: radioID, store: store) else { return }
    guard !Task.isCancelled, loadGeneration == generation, loadedRadioID == radioID else { return }
    if failures != persisted {
      failures = persisted
    }
  }

  private func fetchFailures(for radioID: UUID, store: DataStore) async -> [UUID: FailureRecord]? {
    guard let entries = try? await store.fetchWatchlistFailures(radioID: radioID) else { return nil }
    var mapped: [UUID: FailureRecord] = [:]
    mapped.reserveCapacity(entries.count)
    for entry in entries {
      mapped[entry.contactID] = FailureRecord(kind: .init(rustKind: entry.kind), failedAt: entry.failedAt)
    }
    return mapped
  }

  private func fetchSnapshots(
    for contacts: [ContactDTO],
    store: DataStore
  ) async -> (repeaters: [Data: NodeStatusSnapshotDTO], companions: [Data: NodeStatusSnapshotDTO]) {
    let repeaterKeys = contacts.compactMap {
      $0.typeRawValue == ContactType.repeater.rawValue ? $0.publicKey : nil
    }
    let companionKeys = contacts.compactMap {
      $0.typeRawValue == ContactType.chat.rawValue ? $0.publicKey : nil
    }
    let repeaters = await repeaterKeys.isEmpty
      ? [:]
      : (try? store.fetchLatestBatterySnapshots(nodePublicKeys: repeaterKeys)) ?? [:]
    let companions = await companionKeys.isEmpty
      ? [:]
      : (try? store.fetchLatestTelemetryBatterySnapshots(nodePublicKeys: companionKeys)) ?? [:]
    return (repeaters, companions)
  }

  private func applyReadings(
    for contacts: [ContactDTO],
    repeaterSnapshots: [Data: NodeStatusSnapshotDTO],
    companionSnapshots: [Data: NodeStatusSnapshotDTO],
    resetExisting: Bool
  ) {
    var nextReadings = resetExisting ? [:] : batteryReadings
    var nextWarnings = partialWarnings
    for contact in contacts {
      let reading: BatteryReading? = switch contact.typeRawValue {
      case ContactType.repeater.rawValue:
        repeaterSnapshots[contact.publicKey].flatMap(BatteryReading.init(snapshot:))
      case ContactType.chat.rawValue:
        companionSnapshots[contact.publicKey].flatMap(BatteryReading.init(telemetrySnapshot:))
      default:
        nil
      }
      nextReadings[contact.id] = reading
      if let warning = nextWarnings[contact.id],
         warning.missing == .battery,
         let reading,
         reading.savedAt > warning.failedAt {
        nextWarnings.removeValue(forKey: contact.id)
      }
    }
    if nextReadings != batteryReadings {
      batteryReadings = nextReadings
    }
    if nextWarnings != partialWarnings {
      partialWarnings = nextWarnings
    }
  }
}

extension WatchlistRefreshCoordinator.BatteryReading {
  init?(snapshot: NodeStatusSnapshotDTO) {
    guard let millivolts = snapshot.batteryMillivolts else { return nil }
    self.init(millivolts: millivolts, savedAt: snapshot.timestamp)
  }

  init?(telemetrySnapshot: NodeStatusSnapshotDTO) {
    guard let millivolts = telemetrySnapshot.telemetryBatteryMillivolts else { return nil }
    self.init(millivolts: millivolts, savedAt: telemetrySnapshot.timestamp)
  }
}
