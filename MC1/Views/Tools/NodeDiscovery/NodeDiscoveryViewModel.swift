import MC1Services
import OSLog
import SwiftUI

// MARK: - Filter & Sort

enum NodeDiscoveryFilter: String, CaseIterable {
  case repeaters
  case sensors

  var filterValue: UInt8 {
    switch self {
    case .repeaters: 0x04
    case .sensors: 0x10
    }
  }

  func matches(_ type: ContactType) -> Bool {
    switch self {
    case .repeaters: type == .repeater
    case .sensors: type == .sensor
    }
  }

  var localizedTitle: String {
    switch self {
    case .repeaters: L10n.Tools.Tools.NodeDiscovery.repeaters
    case .sensors: L10n.Tools.Tools.NodeDiscovery.sensors
    }
  }

  var scanPromptDescription: String {
    let description = L10n.Tools.Tools.NodeDiscovery.scanPromptDescription(localizedTitle)
    guard self == .repeaters else { return description }
    return "\(description)\n\n\(L10n.Tools.Tools.NodeDiscovery.hiddenRepeatersNote)"
  }
}

enum NodeDiscoverySortOrder: String, CaseIterable {
  case snr
  case name

  var localizedTitle: String {
    switch self {
    case .snr: L10n.Tools.Tools.NodeDiscovery.sortSignal
    case .name: L10n.Tools.Tools.NodeDiscovery.sortName
    }
  }
}

// MARK: - Result

struct NodeDiscoveryResult: Identifiable {
  let id = UUID()
  let name: String
  let publicKey: Data
  let nodeType: UInt8
  let snr: Double
  let snrIn: Double
  let rssi: Int
  let scanFilter: NodeDiscoveryFilter
  let receivedAt: Date
}

// MARK: - View Model

@Observable
@MainActor
final class NodeDiscoveryViewModel {
  private static let logger = Logger(subsystem: "com.mc1", category: "NodeDiscoveryViewModel")
  private static let scanSeconds: TimeInterval = 15

  // MARK: - Published state

  var results: [NodeDiscoveryResult] = []
  var isScanning = false
  var errorMessage: String?
  var filter: NodeDiscoveryFilter = .repeaters
  var sortOrder: NodeDiscoverySortOrder = .snr

  var scanStartHapticTrigger = 0
  var scanSuccessHapticTrigger = 0
  var scanEmptyHapticTrigger = 0

  var addedPublicKeys: Set<Data> = []
  var addingPublicKey: Data?
  var addSuccessHapticTrigger = 0
  var addErrorHapticTrigger = 0

  // MARK: - Dependencies

  struct Dependencies {
    var services: @MainActor () -> ServiceContainer?
    var dataStore: @MainActor () -> PersistenceStore?
    var radioID: @MainActor () -> UUID?
    var contactService: @MainActor () -> ContactService?
    var maxContacts: @MainActor () -> UInt16?
  }

  private var deps = Dependencies(
    services: { nil },
    dataStore: { nil },
    radioID: { nil },
    contactService: { nil },
    maxContacts: { nil }
  )

  private var services: ServiceContainer? {
    deps.services()
  }

  private var dataStore: PersistenceStore? {
    deps.dataStore()
  }

  private var radioID: UUID? {
    deps.radioID()
  }

  private var contactService: ContactService? {
    deps.contactService()
  }

  private var maxContacts: UInt16? {
    deps.maxContacts()
  }

  // MARK: - Tasks

  private let clock: any Clock<Duration>
  private let now: () -> Date
  private let makeTag: () -> UInt32
  private var scanTask: Task<Void, Never>?
  private var timeoutTask: Task<Void, Never>?
  private var scanEpoch = Epoch()
  private var scanTicket: Epoch.Ticket?
  private(set) var scanDeadline: Date?
  private var acceptResponses = false
  private var addEpochs: [Data: Epoch] = [:]
  private var addTickets: [Data: Epoch.Ticket] = [:]

  init(
    clock: (any Clock<Duration>)? = nil,
    now: @escaping () -> Date = Date.init,
    makeTag: @escaping () -> UInt32 = { UInt32.random(in: 1...UInt32.max) }
  ) {
    self.clock = clock ?? ContinuousClock()
    self.now = now
    self.makeTag = makeTag
  }

  // MARK: - Name resolution cache

  private var namesByKey: [Data: String] = [:]

  // MARK: - Configuration

  /// Configure with the session, store, and services this view model uses; a provider returning nil mirrors a disconnected state.
  func configure(dependencies: Dependencies) {
    deps = dependencies
  }

  // MARK: - Scan

  func scan() {
    guard services != nil else {
      errorMessage = L10n.Tools.Tools.NodeDiscovery.notConnectedDescription(filter.localizedTitle)
      return
    }
    guard radioID != nil else { return }

    stopScan()
    let ticket = scanEpoch.ticket()
    scanTicket = ticket
    let activeFilter = filter
    results.removeAll { $0.scanFilter == activeFilter }
    errorMessage = nil
    isScanning = true
    acceptResponses = true
    scanStartHapticTrigger += 1

    scanTask = Task { [weak self] in
      guard let self else { return }
      do {
        if let radioID = self.radioID {
          await self.loadNameResolutionData(radioID: radioID, ticket: ticket)
        }
        guard ticket.isCurrent(in: self.scanEpoch), !Task.isCancelled else { return }

        let subscribed = self.services
        let responses = await subscribed?.discoverResponses()
        guard ticket.isCurrent(in: self.scanEpoch), !Task.isCancelled else { return }
        let tag = try await self.sendDiscover(filter: activeFilter.filterValue, tag: self.makeTag())
        guard ticket.isCurrent(in: self.scanEpoch), !Task.isCancelled else { return }
        let tagData = withUnsafeBytes(of: tag.littleEndian) { Data($0) }
        self.armScanDeadline(ticket: ticket)
        await self.listen(ticket: ticket, tag: tagData, filter: activeFilter, responses: responses)
      } catch is CancellationError {
        if !Task.isCancelled, ticket.isCurrent(in: self.scanEpoch) {
          self.finishScan()
        }
        return
      } catch {
        guard ticket.isCurrent(in: self.scanEpoch) else { return }
        Self.logger.error("Node discovery failed: \(error.localizedDescription)")
        self.errorMessage = error.userFacingMessage
        self.finishScan()
      }
    }
  }

  /// Foreground return. A deadline that passed while suspended finishes the scan.
  func expireScanIfDeadlinePassed() {
    guard isScanning, let deadline = scanDeadline, now() >= deadline else { return }
    guard let scanTicket, scanTicket.isCurrent(in: scanEpoch) else { return }
    finishScan()
  }

  func stopScan() {
    scanEpoch.bump()
    scanTicket = nil
    scanDeadline = nil
    acceptResponses = false
    timeoutTask?.cancel()
    timeoutTask = nil
    scanTask?.cancel()
    scanTask = nil
    if isScanning {
      finishScan()
    }
  }

  /// Drops scan results. Does not publish a timeout into `errorMessage`.
  func reset() {
    for key in Array(addEpochs.keys) {
      addEpochs[key]?.bump()
    }
    addTickets.removeAll()
    stopScan()
    results.removeAll()
    addedPublicKeys.removeAll()
    addingPublicKey = nil
    errorMessage = nil
  }

  // MARK: - Sorted results

  var sortedResults: [NodeDiscoveryResult] {
    let filtered = results.filter { $0.scanFilter == filter }
    return switch sortOrder {
    case .snr:
      filtered.sorted { $0.snr > $1.snr }
    case .name:
      filtered.sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
    }
  }

  // MARK: - Private

  private func sendDiscover(filter: UInt8, tag: UInt32) async throws -> UInt32 {
    guard let services else { throw MeshCoreError.notConnected }
    return try await services.sendNodeDiscoverRequest(filter: filter, prefixOnly: false, tag: tag)
  }

  private func armScanDeadline(ticket: Epoch.Ticket) {
    scanDeadline = now().addingTimeInterval(Self.scanSeconds)
    timeoutTask?.cancel()
    timeoutTask = Task { [weak self, clock] in
      try? await clock.sleep(for: .seconds(Self.scanSeconds))
      guard let self, !Task.isCancelled, ticket.isCurrent(in: self.scanEpoch) else { return }
      self.finishScan()
    }
  }

  private func listen(
    ticket: Epoch.Ticket,
    tag: Data,
    filter: NodeDiscoveryFilter,
    responses: AsyncStream<DiscoverResponse>?
  ) async {
    guard let responses else {
      guard ticket.isCurrent(in: scanEpoch), acceptResponses, !Task.isCancelled else { return }
      errorMessage = MeshCoreError.notConnected.userFacingMessage
      finishScan()
      return
    }
    for await response in responses {
      guard ticket.isCurrent(in: scanEpoch), acceptResponses, !Task.isCancelled else { break }
      if response.tag == tag {
        guard (scanDeadline.map { now() < $0 } ?? false),
              let type = ContactType(rawValue: response.nodeType),
              filter.matches(type) else { continue }
        appendOrUpdateResult(from: response, filter: filter)
      }
    }
    guard ticket.isCurrent(in: scanEpoch), acceptResponses, !Task.isCancelled else { return }
    errorMessage = MeshCoreError.notConnected.userFacingMessage
    finishScan()
  }

  private func loadNameResolutionData(radioID: UUID, ticket: Epoch.Ticket) async {
    guard ticket.isCurrent(in: scanEpoch) else { return }
    guard let dataStore else { return }
    do {
      let nodes = try await dataStore.fetchDiscoveredNodes(radioID: radioID)
      guard ticket.isCurrent(in: scanEpoch) else { return }
      namesByKey = Dictionary(
        nodes.map { ($0.publicKey, $0.name) },
        uniquingKeysWith: { first, _ in first }
      )
      let contacts = try await dataStore.fetchContacts(radioID: radioID)
      guard ticket.isCurrent(in: scanEpoch) else { return }
      for contact in contacts {
        namesByKey[contact.publicKey] = contact.name
      }
      let storeKeys = Set(contacts.map(\.publicKey))
      let inFlight = Set(addTickets.compactMap { key, addTicket -> Data? in
        guard let epoch = addEpochs[key], addTicket.isCurrent(in: epoch) else { return nil }
        return key
      })
      addedPublicKeys = storeKeys.union(inFlight)
    } catch {
      Self.logger.error("Failed to load name resolution data: \(error.localizedDescription)")
    }
  }

  private func resolveName(for publicKey: Data) -> String {
    if let name = namesByKey[publicKey] {
      return name
    }
    let hexPrefix = publicKey.prefix(4).map { String(format: "%02X", $0) }.joined()
    return "\(L10n.Tools.Tools.NodeDiscovery.unknownNode) (\(hexPrefix))"
  }

  private func appendOrUpdateResult(from response: DiscoverResponse, filter: NodeDiscoveryFilter) {
    let result = NodeDiscoveryResult(
      name: resolveName(for: response.publicKey),
      publicKey: response.publicKey,
      nodeType: response.nodeType,
      snr: response.snr,
      snrIn: response.snrIn,
      rssi: response.rssi,
      scanFilter: filter,
      receivedAt: now()
    )
    if let existingIndex = results.firstIndex(where: { $0.publicKey == response.publicKey && $0.scanFilter == filter }) {
      results[existingIndex] = result
    } else {
      results.append(result)
    }
  }

  private func finishScan() {
    acceptResponses = false
    scanTask?.cancel()
    scanTask = nil
    timeoutTask?.cancel()
    timeoutTask = nil
    isScanning = false
    if results.contains(where: { $0.scanFilter == filter }) {
      scanSuccessHapticTrigger += 1
    } else {
      scanEmptyHapticTrigger += 1
    }
  }

  // MARK: - Add Node

  func isAdded(publicKey: Data) -> Bool {
    addedPublicKeys.contains(publicKey)
  }

  func canAdd(_ result: NodeDiscoveryResult) -> Bool {
    guard result.publicKey.count == ProtocolLimits.publicKeySize,
          let type = ContactType(rawValue: result.nodeType) else { return false }
    return result.scanFilter.matches(type)
  }

  func addNode(_ result: NodeDiscoveryResult) {
    guard canAdd(result), !isAdded(publicKey: result.publicKey),
          addTickets[result.publicKey] == nil,
          let type = ContactType(rawValue: result.nodeType) else { return }
    guard contactService != nil, radioID != nil else { return }

    var epoch = addEpochs[result.publicKey] ?? Epoch()
    epoch.bump()
    addEpochs[result.publicKey] = epoch
    let ticket = epoch.ticket()
    addTickets[result.publicKey] = ticket
    let capturedRadioID = radioID
    let admittedContactService = contactService

    addingPublicKey = result.publicKey
    Task { [weak self] in
      guard let self, self.addTicketIsCurrent(result.publicKey, ticket: ticket) else { return }
      do {
        let contact = ContactFrame(
          publicKey: result.publicKey,
          nodeType: ContactNodeType(contactType: type),
          flags: 0,
          outPathLength: ProtocolLimits.floodPathSentinel,
          outPath: Data(),
          name: result.name,
          lastAdvertTimestamp: 0,
          latitude: 0,
          longitude: 0,
          lastModified: 0
        )
        try await self.performAdd(contact: contact, capturedRadioID: capturedRadioID, admittedContactService: admittedContactService)
        guard self.addTicketIsCurrent(result.publicKey, ticket: ticket) else { return }
        self.addedPublicKeys.insert(result.publicKey)
        self.addSuccessHapticTrigger += 1
      } catch ContactServiceError.contactTableFull {
        guard self.addTicketIsCurrent(result.publicKey, ticket: ticket) else { return }
        if let maxContacts = self.maxContacts {
          self.errorMessage = L10n.Contacts.Contacts.Add.Error.nodeListFull(Int(maxContacts))
        } else {
          self.errorMessage = L10n.Contacts.Contacts.Add.Error.nodeListFullSimple
        }
        self.addErrorHapticTrigger += 1
      } catch {
        guard self.addTicketIsCurrent(result.publicKey, ticket: ticket) else { return }
        self.errorMessage = error.userFacingMessage
        self.addErrorHapticTrigger += 1
      }
      guard self.addTicketIsCurrent(result.publicKey, ticket: ticket) else { return }
      self.addTickets[result.publicKey] = nil
      if self.addingPublicKey == result.publicKey { self.addingPublicKey = nil }
    }
  }

  private func performAdd(
    contact: ContactFrame,
    capturedRadioID: UUID?,
    admittedContactService: ContactService?
  ) async throws {
    guard let contactService = admittedContactService, self.contactService === contactService,
          let capturedRadioID else { throw CancellationError() }
    try await contactService.addOrUpdateContact(radioID: capturedRadioID, contact: contact) {
      guard self.contactService === contactService else { return nil }
      return self.radioID
    }
  }

  private func addTicketIsCurrent(_ publicKey: Data, ticket: Epoch.Ticket) -> Bool {
    guard let epoch = addEpochs[publicKey] else { return false }
    return ticket.isCurrent(in: epoch)
  }
}
