import CryptoKit
import Foundation
internal import MC1FFIBindings
import Synchronization

public actor ContactService {
  private static let contactURIScheme = "meshcore"
  private static let contactURIHost = "contact"
  private static let contactURIPath = "/add"
  private static let contactURINameKey = "name"
  private static let contactURIPublicKeyKey = "public_key"
  private static let contactURITypeKey = "type"
  private static let telemetryFlagsMask: UInt8 = 0x0E
  public static let staleCleanupBatchLimit = 20
  private static let secondsPerDay = 86400

  private let logger = PersistentLogger(subsystem: "com.mc1", category: "ContactService")
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  private let syncCoordinator: SyncCoordinator?
  private let eventHub = StreamBroadcastHub<ContactServiceEvent>(bufferingPolicy: .unbounded)

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    syncCoordinator: SyncCoordinator? = nil
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    self.host = host
    self.dataStore = resolvedStore
    self.syncCoordinator = syncCoordinator
  }

  deinit {
    eventHub.close()
  }

  public nonisolated func events() -> AsyncStream<ContactServiceEvent> {
    eventHub.makeStream()
  }

  nonisolated func publishNodeDeleted() {
    eventHub.publish(.nodeDeleted)
  }

  public func stopEventMonitoring() {
    eventHub.close()
  }

  public static func exportContactURI(name: String, publicKey: Data, type: ContactType) -> String {
    var components = URLComponents()
    components.scheme = contactURIScheme
    components.host = contactURIHost
    components.path = contactURIPath
    components.percentEncodedQueryItems = MeshCoreURIQuery.percentEncodedQueryItems(from: [
      URLQueryItem(name: contactURINameKey, value: name),
      URLQueryItem(name: contactURIPublicKeyKey, value: publicKey.uppercaseHexString()),
      URLQueryItem(name: contactURITypeKey, value: String(type.rawValue))
    ])
    return components.url?.absoluteString ?? ""
  }

  public static func hasTelemetryPermissions(flags: UInt8) -> Bool {
    (flags & telemetryFlagsMask) != 0
  }

  public static func hasRemoteCLIAllowed(flags: UInt8) -> Bool {
    ContactFlags(rawValue: flags).contains(.remoteCLIAllowed)
  }

  @discardableResult
  public func syncContactsForRefresh(radioID: UUID) async throws -> ContactSyncResult {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw ContactServiceError.notConnected
    }
    let pushStream = host.pushEvents()
    do {
      try await host.dispatch(.triggerFullSync(forceFullSync: true))
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }

    for await event in pushStream {
      try Task.checkCancellation()
      switch event {
      case let .syncCompleted(rawRadioID, result) where UUID(ffiBytes: rawRadioID) == radioID:
        if result.contacts == .failed {
          throw ContactServiceError.syncInterrupted
        }
        let contacts = try await dataStore.fetchContacts(radioID: radioID)
        return ContactSyncResult(
          contactsReceived: contacts.count,
          lastSyncTimestamp: host.clock.unixSeconds(),
          isIncremental: false
        )
      case let .syncExhausted(rawRadioID, _) where UUID(ffiBytes: rawRadioID) == radioID:
        throw ContactServiceError.syncInterrupted
      case let .connectionStateChanged(state) where state.radioIDOrNil != radioID:
        throw ContactServiceError.notConnected
      default:
        continue
      }
    }
    throw ContactServiceError.notConnected
  }

  public func getContact(radioID: UUID, publicKey: Data) async throws -> ContactDTO? {
    try await dataStore.fetchContact(radioID: radioID, publicKey: publicKey)
  }

  public func getContacts(radioID: UUID) async throws -> [ContactDTO] {
    try await dataStore.fetchContacts(radioID: radioID)
  }

  public func addOrUpdateContact(
    radioID: UUID,
    contact: ContactFrame,
    radioIDAtInsert: (@MainActor () -> UUID?)? = nil
  ) async throws {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw ContactServiceError.notConnected
    }
    if let radioIDAtInsert {
      let liveRadioID = await radioIDAtInsert()
      guard liveRadioID == radioID else {
        throw ContactServiceError.notConnected
      }
    }
    let existing = try await dataStore.fetchContact(radioID: radioID, publicKey: contact.publicKey)
    guard host.connectionState.radioIDOrNil == radioID else {
      throw ContactServiceError.notConnected
    }
    let dto = ContactDTO(
      id: existing?.id ?? UUID(),
      radioID: radioID,
      publicKey: contact.publicKey,
      name: contact.name,
      typeRawValue: contact.typeRawValue,
      flags: contact.flags,
      outPathLength: contact.outPathLength,
      outPath: contact.outPath,
      lastAdvertTimestamp: contact.lastAdvertTimestamp,
      latitude: contact.latitude,
      longitude: contact.longitude,
      lastModified: contact.lastModified,
      lastHeardTimestamp: existing?.lastHeardTimestamp,
      nickname: existing?.nickname,
      isBlocked: existing?.isBlocked ?? false,
      isMuted: existing?.isMuted ?? false,
      isFavorite: existing?.isFavorite ?? ContactFlags(rawValue: contact.flags).contains(.favorite),
      isPinned: existing?.isPinned ?? false,
      lastMessageDate: existing?.lastMessageDate,
      unreadCount: existing?.unreadCount ?? 0,
      unreadMentionCount: existing?.unreadMentionCount ?? 0,
      ocvPreset: existing?.ocvPreset,
      customOCVArrayString: existing?.customOCVArrayString,
      avatarImageData: existing?.avatarImageData,
      isMyNode: existing?.isMyNode ?? false,
      myNodeFirmwareVersion: existing?.myNodeFirmwareVersion,
      hasAvatar: existing?.hasAvatar,
      avatarUpdatedAt: existing?.avatarUpdatedAt
    )
    let meshContact = dto.ffiMeshContact
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.applyRadioWrite(write: .addContact(contact: meshContact), clock: clock)
      }
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }
    syncCoordinator?.notifyContactsChanged()
  }

  public func removeContact(radioID: UUID, publicKey: Data) async throws {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw ContactServiceError.notConnected
    }
    if try await isProtectedVContact(radioID: radioID, publicKey: publicKey) {
      return
    }
    guard let contact = try await dataStore.fetchContact(radioID: radioID, publicKey: publicKey) else {
      throw ContactServiceError.contactNotFound
    }
    try await performContactMutation(contactID: contact.id, action: .removeContact)
    eventHub.publish(.nodeDeleted)
    syncCoordinator?.notifyContactsChanged()
    syncCoordinator?.notifyConversationsChanged()
  }

  public func removeLocalContact(contactID: UUID, publicKey: Data) async throws {
    if let existing = try await dataStore.fetchContact(id: contactID),
       try await isProtectedVContact(radioID: existing.radioID, publicKey: publicKey) {
      return
    }
    try await dataStore.deleteContact(id: contactID)
    syncCoordinator?.notifyContactsChanged()
    syncCoordinator?.notifyConversationsChanged()
  }

  public func unfavoritedNodeCount(radioID: UUID) async throws -> Int {
    let allContacts = try await dataStore.fetchContacts(radioID: radioID)
    return allContacts.count(where: { !$0.isFavorite })
  }

  public func removeUnfavoritedNodes(
    radioID: UUID,
    selfPublicKey: Data?,
    isStillConnected: @escaping @MainActor @Sendable () -> Bool = { true }
  ) async throws -> RemoveUnfavoritedResult {
    try await removeContacts(
      radioID: radioID,
      selfPublicKey: selfPublicKey,
      matching: { !$0.isFavorite },
      sortOldestFirst: false,
      maxBatchSize: nil,
      shouldContinue: { true },
      isStillConnected: isStillConnected
    )
  }

  public func removeStaleNodes(
    radioID: UUID,
    selfPublicKey: Data?,
    olderThanDays days: Int,
    maxBatchSize: Int = ContactService.staleCleanupBatchLimit,
    shouldContinue: @escaping @MainActor @Sendable () -> Bool = { true },
    isStillConnected: @escaping @MainActor @Sendable () -> Bool = { true }
  ) async throws -> RemoveUnfavoritedResult {
    let cutoff = UInt32(Date().addingTimeInterval(-Double(days) * Double(Self.secondsPerDay)).timeIntervalSince1970)
    return try await removeContacts(
      radioID: radioID,
      selfPublicKey: selfPublicKey,
      matching: { $0.matchesStaleNodePrune(cutoff: cutoff) },
      sortOldestFirst: true,
      maxBatchSize: maxBatchSize,
      shouldContinue: shouldContinue,
      isStillConnected: isStillConnected
    ) { [logger] contact in
      let ageDays = (Int(Date().timeIntervalSince1970) - Int(contact.recencyTimestamp)) / Self.secondsPerDay
      let keyPrefix = contact.publicKeyHex.prefix(8)
      logger.info("Auto-removed stale node '\(contact.name)' [\(keyPrefix)] (last heard \(ageDays)d ago)")
    }
  }

  private func removeContacts(
    radioID: UUID,
    selfPublicKey: Data?,
    matching predicate: (ContactDTO) -> Bool,
    sortOldestFirst: Bool,
    maxBatchSize: Int?,
    shouldContinue: @escaping @MainActor @Sendable () -> Bool,
    isStillConnected: @escaping @MainActor @Sendable () -> Bool,
    onRemove: ((_ contact: ContactDTO) -> Void)? = nil
  ) async throws -> RemoveUnfavoritedResult {
    let allContacts = try await dataStore.fetchContacts(radioID: radioID)
    try Task.checkCancellation()
    guard await isStillConnected() else {
      throw ConnectionError.notConnected
    }
    // Never bulk-remove the ZephCore V-contact: CMD_REMOVE turns firmware v.contact off.
    var targets = allContacts.filter { contact in
      guard predicate(contact) else { return false }
      if let selfPublicKey,
         VContactIdentity.isVContact(publicKey: contact.publicKey, selfPublicKey: selfPublicKey) {
        return false
      }
      return true
    }

    if sortOldestFirst {
      targets.sort { ($0.recencyTimestamp, $0.id.uuidString) < ($1.recencyTimestamp, $1.id.uuidString) }
    }

    let batchTargets = maxBatchSize.map { Array(targets.prefix($0)) } ?? targets
    var deferredCount = targets.count - batchTargets.count

    if batchTargets.isEmpty {
      return RemoveUnfavoritedResult(removed: 0, total: 0, deferredCount: deferredCount)
    }

    var removedCount = 0
    var totalCount = batchTargets.count

    for (index, target) in batchTargets.enumerated() {
      if await !shouldContinue() {
        let remaining = batchTargets.count - index
        totalCount -= remaining
        deferredCount += remaining
        break
      }
      try Task.checkCancellation()
      guard await isStillConnected() else {
        break
      }
      guard let contact = try await dataStore.fetchContact(id: target.id), predicate(contact) else {
        totalCount -= 1
        continue
      }
      try Task.checkCancellation()
      guard await isStillConnected() else {
        break
      }

      do {
        try await removeContact(radioID: radioID, publicKey: contact.publicKey)
        removedCount += 1
        onRemove?(contact)
      } catch ContactServiceError.contactNotFound {
        do {
          try await removeLocalContact(contactID: contact.id, publicKey: contact.publicKey)
          removedCount += 1
          logger.info("Contact not found on device, cleaned up locally: \(contact.name)")
        } catch is CancellationError {
          try Task.checkCancellation()
          break
        } catch {
          logger.warning("Failed to clean up local data for \(contact.name): \(RustErrorBridge.describeError(error))")
        }
      } catch is CancellationError {
        try Task.checkCancellation()
        break
      } catch {
        logger.warning("Failed to remove contact \(contact.name): \(RustErrorBridge.describeError(error))")
        break
      }
    }
    try Task.checkCancellation()
    return RemoveUnfavoritedResult(removed: removedCount, total: totalCount, deferredCount: deferredCount)
  }

  public func clearContactMessages(contactID: UUID) async throws {
    try await dataStore.deleteMessagesForContact(contactID: contactID)
    try await dataStore.clearUnreadCount(contactID: contactID)
    try await dataStore.clearUnreadMentionCount(contactID: contactID)
    syncCoordinator?.notifyConversationsChanged()
  }

  public func resetPath(radioID: UUID, publicKey: Data) async throws {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw ContactServiceError.notConnected
    }
    guard let contact = try await dataStore.fetchContact(radioID: radioID, publicKey: publicKey) else {
      throw ContactServiceError.contactNotFound
    }
    try await performContactMutation(contactID: contact.id, action: .resetPath)
    syncCoordinator?.notifyContactsChanged()
  }

  public func discoverPath(
    radioID: UUID,
    publicKey: Data,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.PathInfo {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw ContactServiceError.notConnected
    }
    guard let contact = try await dataStore.fetchContact(radioID: radioID, publicKey: publicKey) else {
      throw ContactServiceError.contactNotFound
    }
    let rawID = contact.id.ffiBytes
    let isBackground = priority == .background
    let result: MC1Services.PathInfo
    do {
      let ffiPath = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.discoverContactPath(
          contactId: rawID,
          isBackground: isBackground,
          clock: clock,
          cancel: cancel
        )
      }
      result = MC1Services.PathInfo(ffi: ffiPath)
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }
    syncCoordinator?.notifyContactsChanged()
    return result
  }

  public func setPath(radioID: UUID, publicKey: Data, path: Data, pathLength: UInt8) async throws {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw ContactServiceError.notConnected
    }
    guard let contact = try await dataStore.fetchContact(radioID: radioID, publicKey: publicKey) else {
      throw ContactServiceError.contactNotFound
    }
    try await performContactMutation(
      contactID: contact.id,
      action: .setPath(outPathLength: pathLength, outPath: path)
    )
    syncCoordinator?.notifyContactsChanged()
  }

  public func shareContact(publicKey: Data) async throws {
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.applyRadioWrite(write: .shareContact(publicKey: publicKey), clock: clock)
      }
    } catch {
      let mapped = RustErrorBridge.mapContactError(error)
      if case ContactServiceError.contactTableFull = mapped {
        throw ContactServiceError.shareContactUnavailable
      }
      throw mapped
    }
  }

  public func updateContactPreferences(
    contactID: UUID,
    nickname: String? = nil,
    isBlocked: Bool? = nil,
    isFavorite: Bool? = nil
  ) async throws {
    guard let existing = try await dataStore.fetchContact(id: contactID) else {
      throw ContactServiceError.contactNotFound
    }
    let favoriteChanged = isFavorite.map { $0 != existing.isFavorite } ?? false
    if favoriteChanged, host.connectionState.radioIDOrNil != existing.radioID {
      throw ContactServiceError.notConnected
    }
    let nicknameUpdate: ContactNicknameUpdate
    if let nickname {
      let cleaned = nickname.trimmingCharacters(in: .whitespacesAndNewlines)
      nicknameUpdate = cleaned.isEmpty ? .clear : .set(cleaned)
    } else {
      nicknameUpdate = .unchanged
    }
    if isBlocked == true,
       !existing.isBlocked,
       Self.hasRemoteCLIAllowed(flags: existing.flags),
       host.connectionState.radioIDOrNil == existing.radioID {
      do {
        try await performContactMutation(
          contactID: contactID,
          action: .setRemoteCliAllowed(allowed: false)
        )
      } catch ContactServiceError.contactNotFound {}
    }
    if nicknameUpdate != .unchanged || isBlocked != nil {
      do {
        try await dataStore.updateContactLocalPreferences(
          contactID: contactID,
          nickname: nicknameUpdate,
          isBlocked: isBlocked,
          isFavorite: nil,
          clearRemoteCLI: isBlocked == true
        )
      } catch PersistenceStoreError.contactNotFound {
        throw ContactServiceError.contactNotFound
      }
    }
    if let isFavorite, isFavorite != existing.isFavorite {
      try await performContactMutation(
        contactID: contactID,
        action: .setFavorite(isFavorite: isFavorite)
      )
    }
    syncCoordinator?.notifyContactsChanged()
    if isBlocked != nil || nicknameUpdate != .unchanged {
      syncCoordinator?.notifyConversationsChanged()
    }
  }

  public func updateContactOCVSettings(
    contactID: UUID,
    preset: String,
    customArray: String?
  ) async throws {
    do {
      try await dataStore.updateContactOCVSettings(
        contactID: contactID,
        preset: preset,
        customArray: customArray
      )
    } catch PersistenceStoreError.contactNotFound {
      throw ContactServiceError.contactNotFound
    }
    syncCoordinator?.notifyContactsChanged()
  }

  public func updateContactAvatar(contactID: UUID, imageData: Data?) async throws {
    do {
      _ = try await dataStore.updateContactAvatar(contactID: contactID, imageData: imageData)
    } catch PersistenceStoreError.contactNotFound {
      throw ContactServiceError.contactNotFound
    }
    syncCoordinator?.notifyContactsChanged()
    syncCoordinator?.notifyConversationsChanged()
  }

  @discardableResult
  public func setContactFavorite(_ contactID: UUID, isFavorite: Bool) async throws -> ContactDTO {
    try await performContactMutation(
      contactID: contactID,
      action: .setFavorite(isFavorite: isFavorite)
    )
    guard let updated = try await dataStore.fetchContact(id: contactID) else {
      throw ContactServiceError.contactNotFound
    }
    syncCoordinator?.notifyContactsChanged()
    return updated
  }

  @discardableResult
  public func setWatchlistMembership(
    contactID: UUID,
    radioID: UUID,
    isMember: Bool
  ) async throws -> ContactDTO {
    if isMember {
      guard host.connectionState.radioIDOrNil == radioID else {
        throw ContactServiceError.notConnected
      }
      try await performContactMutation(
        contactID: contactID,
        action: .setWatchlistWrite(isMember: true)
      )
    } else {
      do {
        try await dataStore.removeContactFromWatchlist(radioID: radioID, contactID: contactID)
      } catch {
        throw RustErrorBridge.mapContactError(error)
      }
    }
    guard let updated = try await dataStore.fetchContact(id: contactID) else {
      throw ContactServiceError.contactNotFound
    }
    syncCoordinator?.notifyContactsChanged()
    return updated
  }

  @discardableResult
  public func setTelemetryPermissions(
    _ contactID: UUID,
    telemetryBits: MC1Services.ContactFlags
  ) async throws -> ContactDTO {
    try await performContactMutation(
      contactID: contactID,
      action: .setTelemetryPermissions(
        shareLocation: telemetryBits.contains(.telemetryLocation),
        shareEnvironment: telemetryBits.contains(.telemetryEnvironment),
        shareBase: telemetryBits.contains(.telemetryBase)
      )
    )
    guard let updated = try await dataStore.fetchContact(id: contactID) else {
      throw ContactServiceError.contactNotFound
    }
    syncCoordinator?.notifyContactsChanged()
    return updated
  }

  public func setRemoteCLIAllowed(_ contactID: UUID, granted: Bool) async throws {
    try await performContactMutation(
      contactID: contactID,
      action: .setRemoteCliAllowed(allowed: granted)
    )
    syncCoordinator?.notifyContactsChanged()
  }

  public func startWatchlistRefreshAll() async throws {
    try await dispatchContactAction(.startWatchlistRefresh(scope: .all))
  }

  public func startWatchlistRefreshSkippingFailed() async throws {
    try await dispatchContactAction(.startWatchlistRefresh(scope: .skippingFailed))
  }

  public func startWatchlistRefreshFailedOnly() async throws {
    try await dispatchContactAction(.startWatchlistRefresh(scope: .failedOnly))
  }

  public func startWatchlistRefresh(contactIDs: [UUID]) async throws {
    guard !contactIDs.isEmpty else { return }
    try await dispatchContactAction(.startWatchlistRefresh(scope: .contacts(contactIDs.map(\.ffiBytes))))
  }

  public func cancelWatchlistRefresh() async throws {
    try await dispatchContactAction(.cancelWatchlistRefresh)
  }

  public func clearWatchlistFailure(radioID: UUID, contactID: UUID) async throws {
    try await host.clearWatchlistFailure(radioID: radioID, contactID: contactID)
  }

  private func dispatchContactAction(_ action: FfiSessionAction) async throws {
    do {
      try await host.dispatch(action)
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }
  }

  private func performContactMutation(
    contactID: UUID,
    action: ContactMutationAction
  ) async throws {
    let rawID = contactID.ffiBytes
    do {
      try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.mutateContact(
          contactId: rawID,
          action: action,
          clock: clock,
          cancel: cancel
        )
      }
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }
  }

  private func isProtectedVContact(radioID: UUID, publicKey: Data) async throws -> Bool {
    guard let device = try await dataStore.fetchDevice(radioID: radioID) else {
      return false
    }
    return VContactIdentity.isVContact(publicKey: publicKey, selfPublicKey: device.publicKey)
  }
}

public actor ChannelService {
  public static let publicChannelSecret = Data([
    0x8B, 0x33, 0x87, 0xE9, 0xC5, 0xCD, 0xEA, 0x6A,
    0xC9, 0xE5, 0xED, 0xBA, 0xA1, 0x15, 0xCD, 0x72
  ])
  private static let secretByteCount = 16
  private static let channelURIScheme = "meshcore"
  private static let channelURIHost = "channel"
  private static let channelURIPath = "/add"
  private static let channelURINameKey = "name"
  private static let channelURISecretKey = "secret"
  private static let channelURIRegionScopeKey = "region_scope"

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  private var slotOccupantChangedHandler: (@Sendable (UUID, Set<UInt8>) async -> Void)?

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil
  ) {
    self.host = host
    self.dataStore = dataStore ?? RustDataStore(host: host)
  }

  public func stopEventMonitoring() {
    slotOccupantChangedHandler = nil
  }

  public static func hashSecret(_ passphrase: String) -> Data {
    Data(SHA256.hash(data: Data(passphrase.utf8)).prefix(secretByteCount))
  }

  public static func validateSecret(_ secret: Data) -> Bool {
    secret.count == secretByteCount
  }

  public static func exportChannelURI(
    name: String,
    secret: Data,
    floodScope: ChannelFloodScope = .inherit
  ) -> String {
    var components = URLComponents()
    components.scheme = channelURIScheme
    components.host = channelURIHost
    components.path = channelURIPath

    var queryItems = [
      URLQueryItem(name: channelURINameKey, value: name),
      URLQueryItem(name: channelURISecretKey, value: secret.uppercaseHexString())
    ]
    if case let .region(regionName) = floodScope, !regionName.isEmpty {
      queryItems.append(URLQueryItem(name: channelURIRegionScopeKey, value: regionName))
    }
    components.percentEncodedQueryItems = MeshCoreURIQuery.percentEncodedQueryItems(from: queryItems)
    return components.url?.absoluteString ?? ""
  }

  public func setSlotOccupantChangedHandler(
    _ handler: @escaping @Sendable (UUID, Set<UInt8>) async -> Void
  ) {
    slotOccupantChangedHandler = handler
  }

  public func setChannel(
    radioID: UUID,
    index: UInt8,
    name: String,
    passphrase: String
  ) async throws {
    try await setChannelWithSecret(
      radioID: radioID,
      index: index,
      name: name,
      secret: Self.hashSecret(passphrase)
    )
  }

  public func setChannelWithSecret(
    radioID: UUID,
    index: UInt8,
    name: String,
    secret: Data
  ) async throws {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw ChannelServiceError.notConnected
    }
    guard secret.count == Self.secretByteCount else {
      throw ChannelServiceError.secretHashingFailed
    }
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.applyRadioWrite(
          write: .setChannel(channelIndex: index, name: name, secret16: secret),
          clock: clock
        )
      }
    } catch {
      throw RustErrorBridge.mapChannelError(error)
    }
  }

  public func clearChannel(radioID: UUID, index: UInt8) async throws {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw ChannelServiceError.notConnected
    }
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.applyRadioWrite(
          write: .clearChannel(channelIndex: index),
          clock: clock
        )
      }
    } catch {
      throw RustErrorBridge.mapChannelError(error)
    }
  }

  public func clearChannelMessages(radioID: UUID, channelIndex: UInt8) async throws {
    try await dataStore.deleteMessagesForChannel(radioID: radioID, channelIndex: channelIndex)
    if let channel = try await dataStore.fetchChannel(radioID: radioID, index: channelIndex) {
      try await dataStore.clearChannelUnreadCount(channelID: channel.id)
      _ = try await dataStore.markMentionsSeen(radioID: radioID, channelIndex: channelIndex)
    }
  }

  public func setupPublicChannel(radioID: UUID) async throws {
    try await setChannelWithSecret(
      radioID: radioID,
      index: 0,
      name: "Public",
      secret: Self.publicChannelSecret
    )
  }

  func handleSlotOccupantsChanged(radioID: UUID, slots: Set<UInt8>) async {
    await slotOccupantChangedHandler?(radioID, slots)
  }
}

public actor MessageService {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  private let statusEventHub = StreamBroadcastHub<MessageStatusEvent>(bufferingPolicy: .unbounded)

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil
  ) {
    self.host = host
    self.dataStore = dataStore ?? RustDataStore(host: host)
  }

  deinit {
    statusEventHub.close()
  }

  public nonisolated func statusEvents() -> AsyncStream<MessageStatusEvent> {
    statusEventHub.makeStream()
  }

  nonisolated func closeEventStreams() {
    statusEventHub.close()
  }

  nonisolated func publishStatusEvent(_ event: MessageStatusEvent) {
    statusEventHub.publish(event)
  }

  nonisolated func publishStatusResolved(
    rawID: Data,
    rawStatus: Int64,
    roundTripTime: UInt32?,
    timestampUpdated: Bool
  ) {
    guard let messageID = UUID(ffiBytes: rawID) else { return }
    let status = MessageStatus(rawValue: Int(rawStatus)) ?? .pending
    if status == .failed {
      statusEventHub.publish(.failed(messageID: messageID))
    } else {
      statusEventHub.publish(
        .statusResolved(
          messageID: messageID,
          status: status,
          roundTripTime: roundTripTime,
          timestampUpdated: timestampUpdated
        )
      )
    }
  }

  func handleRoutingChanged(rawContactID: Data) async {
    guard let contactID = UUID(ffiBytes: rawContactID),
          let contact = try? await dataStore.fetchContact(id: contactID) else {
      return
    }
    statusEventHub.publish(.routingChanged(contactID: contactID, isFlood: contact.isFloodRouted))
  }

  public func prepareMCOImageForResend(_ message: MessageDTO) async throws -> MessageDTO {
    guard MCOImageCodec.isMCOImageText(message.text),
          message.mcoImage != nil else {
      return message
    }
    var refreshed = message
    do {
      if message.channelIndex != nil {
        let device = try await dataStore.fetchDevice(radioID: message.radioID)
        let forceGroupText = Self.shouldForceGroupTextOnResend(for: message)
        if !forceGroupText, device?.supportsChannelData == true {
          let senderName = (message.senderNodeName?.isEmpty == false ? message.senderNodeName : nil)
            ?? device?.nodeName ?? ""
          let canonical = try Self.prepareMCOImageDatagramText(message.text, senderNodeName: senderName)
          refreshed.text = try MCOImageCodec.refreshNonce(in: canonical)
        } else {
          let prepared = try await Self.prepareChannelMessage(
            message.text,
            radioID: message.radioID,
            forceGroupText: forceGroupText,
            host: host
          )
          refreshed.text = try MCOImageCodec.refreshNonce(in: prepared.canonicalText)
          guard refreshed.text.utf8.count <= Int(prepared.maxWireBytes) else {
            throw MessageServiceError.messageTooLong
          }
        }
      } else {
        refreshed.text = try MCOImageCodec.refreshNonce(in: message.text)
        guard refreshed.text.utf8.count <= ProtocolLimits.maxDirectMessageLength else {
          throw MessageServiceError.messageTooLong
        }
      }
    } catch let error as MCOImageCodecError {
      throw Self.mapMCOImageCodecError(error)
    }
    return refreshed
  }

  @discardableResult
  public func sendDirectMessage(
    text: String,
    to contact: ContactDTO,
    textType: TextType = .plain,
    replyToID: UUID? = nil
  ) async throws -> MessageDTO {
    guard host.connectionState.radioIDOrNil == contact.radioID else {
      throw MessageServiceError.notConnected
    }
    let preparedText = try Self.prepareDirectMessageText(text, to: contact)
    let messageID = UUID()
    do {
      try await host.dispatch(
        .enqueueDirectMessage(
          messageId: messageID.ffiBytes,
          contactId: contact.id.ffiBytes,
          text: preparedText,
          textType: textType.rawValue,
          replyToId: replyToID?.ffiBytes,
          isResend: false,
          isSingleAttempt: false
        )
      )
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
    guard let persisted = try await dataStore.fetchMessage(id: messageID) else {
      throw MessageServiceError.notConnected
    }
    return persisted
  }

  @discardableResult
  public func sendChannelMessage(
    text: String,
    channelIndex: UInt8,
    radioID: UUID,
    textType: TextType = .plain
  ) async throws -> (id: UUID, timestamp: UInt32) {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw MessageServiceError.notConnected
    }
    let prepared = try await Self.prepareChannelMessage(text, radioID: radioID, host: host)
    guard host.connectionState.radioIDOrNil == radioID else {
      throw MessageServiceError.notConnected
    }
    let messageID = UUID()
    do {
      try await host.dispatch(
        .enqueueChannelMessage(
          messageId: messageID.ffiBytes,
          channelIndex: channelIndex,
          text: prepared.canonicalText,
          textType: textType.rawValue,
          isResend: false,
          forceGroupText: prepared.forceGroupText
        )
      )
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
    guard let persisted = try await dataStore.fetchMessage(id: messageID) else {
      throw MessageServiceError.notConnected
    }
    return (id: messageID, timestamp: persisted.timestamp)
  }

  static func prepareChannelMessage(
    _ text: String,
    radioID: UUID,
    forceGroupText: Bool = false,
    host: RustRuntimeHost
  ) async throws -> PreparedChannelMessage {
    let rawRadioID = radioID.ffiBytes
    do {
      return try await host.runRead { runtime in
        try runtime.prepareChannelMessage(
          radioId: rawRadioID,
          text: text,
          forceGroupText: forceGroupText
        )
      }
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
  }

  static func prepareDirectMessageText(_ text: String, to contact: ContactDTO) throws -> String {
    guard contact.type != .repeater, contact.type != .sensor else {
      throw MessageServiceError.invalidRecipient
    }
    let canonical = Self.canonicalizedPastedMeshSeq(text)
    guard canonical.utf8.count <= ProtocolLimits.maxDirectMessageLength else {
      throw MessageServiceError.messageTooLong
    }
    return canonical
  }

  static func canonicalizedPastedMeshSeq(_ text: String) -> String {
    guard hasLeadingMeshSeqPrefix(text) else {
      return text
    }
    let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
    return MeshSeqCodec.content(from: trimmed) != nil ? trimmed : text
  }

  static func hasLeadingMeshSeqPrefix(_ text: String) -> Bool {
    let utf8 = text.utf8
    var index = utf8.startIndex
    while index < utf8.endIndex,
          utf8[index] == 0x20 || utf8[index] == 0x09 || utf8[index] == 0x0A || utf8[index] == 0x0D {
      index = utf8.index(after: index)
    }
    return text[index...].hasPrefix(MeshSeqCodec.textPrefix)
  }

  static func prepareChannelTextForSend(
    _ text: String,
    radioID: UUID,
    forceGroupText: Bool,
    storedSenderName: String?,
    dataStore: RustDataStore,
    host: RustRuntimeHost
  ) async throws -> (canonicalText: String, forceGroupText: Bool) {
    if !forceGroupText,
       let storedSenderName,
       let device = try await dataStore.fetchDevice(radioID: radioID),
       device.supportsChannelData {
      let senderName = storedSenderName.isEmpty ? device.nodeName : storedSenderName
      if MCOImageCodec.isMCOImageText(text) {
        return try (prepareMCOImageDatagramText(text, senderNodeName: senderName), false)
      }
      if let canonical = try? MeshSeqCodec.canonicalText(from: text),
         let raw = try? MeshSeqCodec.validatedRawPayload(fromText: canonical) {
        let wireBytes = try MeshSeqTransport.encode(rawPayload: raw, senderName: senderName, sendTime: 0).count
        guard wireBytes <= ChannelAppDataEnvelope.maximumChannelDataBytes else {
          throw MessageServiceError.messageTooLong
        }
        return (canonical, false)
      }
    }
    let prepared = try await prepareChannelMessage(
      text,
      radioID: radioID,
      forceGroupText: forceGroupText,
      host: host
    )
    return (prepared.canonicalText, prepared.forceGroupText)
  }

  static func shouldForceGroupTextOnResend(for message: MessageDTO) -> Bool {
    message.resolvedTransport == .text
      || (message.resolvedTransport == nil && message.senderNodeName == nil)
  }

  static func prepareMCOImageDatagramText(
    _ text: String,
    senderNodeName: String
  ) throws -> String {
    do {
      let datagramPayload = try MCOImageCodec.channelAppPayload(fromText: text)
      let canonical = try MCOImageCodec.text(fromAppPayload: datagramPayload)
      try requireChannelDatagramWireBudget(
        payloadByteCount: datagramPayload.count,
        senderNodeName: senderNodeName
      )
      return canonical
    } catch let error as MCOImageCodecError {
      throw mapMCOImageCodecError(error)
    }
  }

  private static func mapMCOImageCodecError(_ error: MCOImageCodecError) -> MessageServiceError {
    switch error {
    case .unsupported:
      .sendFailed("Unsupported MCO image payload.")
    case .damaged:
      .sendFailed("Damaged MCO image payload.")
    }
  }

  private static func requireChannelDatagramWireBudget(
    payloadByteCount: Int,
    senderNodeName: String
  ) throws {
    let wireBytes = MCOImageTransport.framedByteCount(
      appPayloadByteCount: payloadByteCount,
      senderNameByteCount: senderNodeName.utf8.count
    )
    guard !senderNodeName.isEmpty,
          wireBytes <= MCOImageWireBudget.maximumChannelDataBytes else {
      throw MessageServiceError.messageTooLong
    }
  }
}

public final class ChatSendQueueService: Sendable {
  public let radioID: UUID
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore

  public init(
    radioID: UUID,
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil
  ) {
    self.radioID = radioID
    self.host = host
    self.dataStore = dataStore ?? RustDataStore(host: host)
  }

  public func shutdown() async {}

  public func enqueueDirectMessage(
    text: String,
    to contact: ContactDTO,
    replyToID: UUID? = nil,
    onMessageCreated: (@MainActor (MessageDTO) -> Void)? = nil
  ) async throws -> ChatSendAdmission {
    guard host.connectionState.radioIDOrNil == contact.radioID else {
      throw ChatSendQueueServiceError.notConnected
    }
    let preparedText = try MessageService.prepareDirectMessageText(text, to: contact)
    let messageID = UUID()
    do {
      try await host.dispatch(
        .enqueueDirectMessage(
          messageId: messageID.ffiBytes,
          contactId: contact.id.ffiBytes,
          text: preparedText,
          textType: TextType.plain.rawValue,
          replyToId: replyToID?.ffiBytes,
          isResend: false,
          isSingleAttempt: false
        )
      )
    } catch {
      let mapped = RustErrorBridge.mapMessageError(error)
      if case MessageServiceError.notConnected = mapped {
        throw ChatSendQueueServiceError.notConnected
      }
      throw ChatSendQueueServiceError.persistFailed(underlying: mapped)
    }

    guard let message = try await dataStore.fetchMessage(id: messageID) else {
      throw ChatSendQueueServiceError.notConnected
    }
    if let onMessageCreated {
      await onMessageCreated(message)
    }
    return .queued(message)
  }

  public func enqueueChannelMessage(
    text: String,
    to channel: ChannelDTO,
    localNodeName _: String? = nil,
    onMessageCreated: (@MainActor (MessageDTO) -> Void)? = nil
  ) async throws -> ChatSendAdmission {
    guard host.connectionState.radioIDOrNil == channel.radioID else {
      throw ChatSendQueueServiceError.notConnected
    }
    let prepared = try await MessageService.prepareChannelMessage(
      text,
      radioID: channel.radioID,
      host: host
    )
    guard host.connectionState.radioIDOrNil == channel.radioID else {
      throw ChatSendQueueServiceError.notConnected
    }
    let messageID = UUID()
    do {
      try await host.dispatch(
        .enqueueChannelMessage(
          messageId: messageID.ffiBytes,
          channelIndex: channel.index,
          text: prepared.canonicalText,
          textType: TextType.plain.rawValue,
          isResend: false,
          forceGroupText: prepared.forceGroupText
        )
      )
    } catch {
      let mapped = RustErrorBridge.mapMessageError(error)
      if case MessageServiceError.notConnected = mapped {
        throw ChatSendQueueServiceError.notConnected
      }
      if let messageError = mapped as? MessageServiceError {
        throw messageError
      }
      throw ChatSendQueueServiceError.persistFailed(underlying: mapped)
    }

    guard let message = try await dataStore.fetchMessage(id: messageID) else {
      throw ChatSendQueueServiceError.notConnected
    }
    if let onMessageCreated {
      await onMessageCreated(message)
    }
    return .queued(message)
  }

  public func enqueueChannel(_ envelope: ChannelMessageEnvelope) async throws {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw ChatSendQueueServiceError.notConnected
    }
    let existing = envelope.isResend
      ? try await dataStore.fetchMessage(id: envelope.messageID)
      : nil
    let forceGroupText = existing.map(MessageService.shouldForceGroupTextOnResend) ?? false
    let (canonicalText, resolvedForceGroupText) = try await MessageService.prepareChannelTextForSend(
      envelope.messageText,
      radioID: radioID,
      forceGroupText: forceGroupText,
      storedSenderName: existing?.senderNodeName,
      dataStore: dataStore,
      host: host
    )
    guard host.connectionState.radioIDOrNil == radioID else {
      throw ChatSendQueueServiceError.notConnected
    }
    do {
      try await host.dispatch(
        .enqueueChannelMessage(
          messageId: envelope.messageID.ffiBytes,
          channelIndex: envelope.channelIndex,
          text: canonicalText,
          textType: TextType.plain.rawValue,
          isResend: envelope.isResend,
          forceGroupText: resolvedForceGroupText
        )
      )
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
  }

  public func enqueueReaction(
    to target: MessageDTO,
    emoji: String,
    senderName: String
  ) async throws -> MessageDTO? {
    guard host.connectionState.radioIDOrNil == target.radioID else {
      throw ChatSendQueueServiceError.notConnected
    }
    if try await dataStore.reactionExists(
      messageID: target.id,
      senderName: senderName,
      emoji: emoji
    ) {
      return nil
    }
    let messageID = UUID()
    do {
      try await host.dispatch(
        .enqueueReaction(
          messageId: messageID.ffiBytes,
          targetMessageId: target.id.ffiBytes,
          emoji: emoji,
          contactId: target.contactID?.ffiBytes,
          channelIndex: target.channelIndex,
          senderName: senderName
        )
      )
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
    return try await dataStore.fetchMessage(id: messageID)
  }
}

public actor ReactionService {
  public init(dataStore _: RustDataStore? = nil) {}

  public init(host _: RustRuntimeHost) {}

  public nonisolated func buildReactionText(
    emoji: String,
    targetSender: String,
    targetText: String,
    targetTimestamp: UInt32
  ) -> String {
    buildReactionText(
      emoji: emoji,
      target: ChannelReactionTarget(
        senderName: targetSender,
        text: targetText,
        timestamp: targetTimestamp
      )
    )
  }

  public nonisolated func buildReactionText(
    emoji: String,
    target: ChannelReactionTarget
  ) -> String {
    "@[\(target.senderName)]\(emoji)\n\(target.messageHash)"
  }

  public nonisolated func buildDMReactionText(
    emoji: String,
    targetText: String,
    targetTimestamp: UInt32
  ) -> String {
    ReactionParser.buildDMReactionText(
      emoji: emoji,
      targetText: targetText,
      targetTimestamp: targetTimestamp
    )
  }
}
