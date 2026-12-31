import Foundation
internal import MC1FFIBindings
import Synchronization

public actor ContactService {
  private static let telemetryFlagsMask: UInt8 = 0x0E
  public static let staleCleanupBatchLimit = 20
  private static let secondsPerDay = 86400

  private let logger = PersistentLogger(subsystem: "com.mc1", category: "ContactService")
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  private let syncCoordinator: SyncCoordinator?
  private let ownsEventHub: Bool
  private let cancellationToken: CancellationToken?
  let eventHub: StreamBroadcastHub<ContactServiceEvent>

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    syncCoordinator: SyncCoordinator? = nil
  ) {
    let resolvedStore = dataStore ?? host.dataStore
    self.host = host
    self.dataStore = resolvedStore
    self.syncCoordinator = syncCoordinator
    ownsEventHub = true
    cancellationToken = nil
    eventHub = StreamBroadcastHub<ContactServiceEvent>(
      bufferingPolicy: .bufferingNewest(RustRuntimeHost.pushEventBufferCapacity)
    )
  }

  init(
    host: RustRuntimeHost,
    dataStore: RustDataStore,
    syncCoordinator: SyncCoordinator?,
    sharedEventHub: StreamBroadcastHub<ContactServiceEvent>,
    cancellationToken: CancellationToken
  ) {
    self.host = host
    self.dataStore = dataStore
    self.syncCoordinator = syncCoordinator
    ownsEventHub = false
    self.cancellationToken = cancellationToken
    eventHub = sharedEventHub
  }

  deinit {
    if ownsEventHub {
      eventHub.close()
    }
  }

  public nonisolated func events() -> AsyncStream<ContactServiceEvent> {
    eventHub.makeStream(scopedTo: cancellationToken)
  }

  nonisolated func publishNodeDeleted() {
    eventHub.publish(.nodeDeleted)
  }

  public func stopEventMonitoring() {
    if ownsEventHub {
      eventHub.close()
    }
  }

  public static func exportContactURI(name: String, publicKey: Data, type: ContactType) -> String {
    MeshCoreURLCodec.exportContactURI(name: name, publicKey: publicKey, contactType: type)
  }

  public static func hasRemoteCLIAllowed(flags: UInt8) -> Bool {
    ContactFlags(rawValue: flags).contains(.remoteCLIAllowed)
  }

  public func syncContactsForRefresh(radioID: UUID) async throws {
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
      case let .syncCompleted(eventRadioID, result) where eventRadioID.uuid == radioID:
        if result.contacts == .failed {
          throw ContactServiceError.syncInterrupted
        }
        return
      case let .syncExhausted(eventRadioID, _) where eventRadioID.uuid == radioID:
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
    guard host.connectionState.radioIDOrNil == radioID else {
      throw ContactServiceError.notConnected
    }
    let meshContact = contact.ffiMeshContact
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
    try await removeContact(radioID: radioID, publicKey: publicKey, notify: true)
  }

  private func removeContact(radioID: UUID, publicKey: Data, notify: Bool) async throws {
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
    if notify {
      eventHub.publish(.nodeDeleted)
      syncCoordinator?.notifyContactsChanged()
      syncCoordinator?.notifyConversationsChanged()
    }
  }

  public func removeLocalContact(contactID: UUID, publicKey: Data) async throws {
    try await removeLocalContact(contactID: contactID, publicKey: publicKey, notify: true)
  }

  private func removeLocalContact(contactID: UUID, publicKey: Data, notify: Bool) async throws {
    if let existing = try await dataStore.fetchContact(id: contactID),
       try await isProtectedVContact(radioID: existing.radioID, publicKey: publicKey) {
      return
    }
    try await dataStore.deleteContact(id: contactID)
    if notify {
      syncCoordinator?.notifyContactsChanged()
      syncCoordinator?.notifyConversationsChanged()
    }
  }

  public func unfavoritedNodeCount(radioID: UUID) async throws -> Int {
    let allContacts = try await dataStore.fetchContacts(radioID: radioID)
    return allContacts.count(where: { !$0.isFavorite && !$0.isVirtualLocalCli })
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
      guard predicate(contact), !contact.isVirtualLocalCli else { return false }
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

    if await !shouldContinue() {
      deferredCount += batchTargets.count
      return RemoveUnfavoritedResult(removed: 0, total: 0, deferredCount: deferredCount)
    }
    try Task.checkCancellation()
    guard await isStillConnected() else {
      return RemoveUnfavoritedResult(removed: 0, total: batchTargets.count, deferredCount: deferredCount)
    }

    let result = try await dataStore.removeContacts(
      radioID: radioID,
      contactIDs: batchTargets.map(\.id)
    )
    let removedIDSet = Set(result.removedIDs)
    if let onRemove, !removedIDSet.isEmpty {
      for contact in batchTargets where removedIDSet.contains(contact.id) {
        onRemove(contact)
      }
    }

    if !result.removedIDs.isEmpty {
      if result.radioRemovalsQueued > 0 {
        eventHub.publish(.nodeDeleted)
      }
      syncCoordinator?.notifyContactsChanged()
      syncCoordinator?.notifyConversationsChanged()
    }
    try Task.checkCancellation()
    return RemoveUnfavoritedResult(
      removed: result.removedIDs.count,
      total: batchTargets.count,
      deferredCount: deferredCount
    )
  }

  public func clearContactMessages(contactID: UUID) async throws {
    let targetRadioID: UUID
    if let contact = try await dataStore.fetchContact(id: contactID) {
      targetRadioID = contact.radioID
    } else if let connectedRadioID = host.connectionState.radioIDOrNil {
      targetRadioID = connectedRadioID
    } else {
      return
    }
    try await clearContactMessages(radioID: targetRadioID, contactID: contactID)
  }

  public func clearContactMessages(radioID: UUID, contactID: UUID) async throws {
    try await dataStore.clearDirectConversation(radioID: radioID, contactID: contactID)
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
    let ffiPublicKey: PublicKey
    do {
      ffiPublicKey = try PublicKey(data: publicKey)
    } catch {
      throw ContactServiceError.sessionError(.invalidInput(error.localizedDescription))
    }
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.applyRadioWrite(write: .shareContact(publicKey: ffiPublicKey), clock: clock)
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
    let isConnectedToContactRadio = host.connectionState.radioIDOrNil == existing.radioID
    if let isBlocked, isConnectedToContactRadio {
      try await performContactMutation(
        contactID: contactID,
        action: .setBlocked(isBlocked: isBlocked)
      )
    }
    let localBlockedUpdate: Bool? = isConnectedToContactRadio ? nil : isBlocked
    if nicknameUpdate != .unchanged || localBlockedUpdate != nil {
      do {
        try await dataStore.updateContactLocalPreferences(
          contactID: contactID,
          nickname: nicknameUpdate,
          isBlocked: localBlockedUpdate,
          isFavorite: nil,
          clearRemoteCLI: localBlockedUpdate == true
        )
      } catch PersistenceStoreError.contactNotFound {
        throw ContactServiceError.contactNotFound
      } catch PersistenceStoreError.virtualLocalCliNotAllowed {
        throw ContactServiceError.virtualLocalCliNotAllowed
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
    guard let updated = try await performContactMutationReturning(
      contactID: contactID,
      action: .setFavorite(isFavorite: isFavorite)
    ) else {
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
    let updated: ContactDTO?
    if isMember {
      guard host.connectionState.radioIDOrNil == radioID else {
        throw ContactServiceError.notConnected
      }
      updated = try await performContactMutationReturning(
        contactID: contactID,
        action: .setWatchlistWrite(isMember: true)
      )
    } else {
      do {
        try await dataStore.removeContactFromWatchlist(radioID: radioID, contactID: contactID)
      } catch {
        throw RustErrorBridge.mapContactError(error)
      }
      updated = try await dataStore.fetchContact(id: contactID)
    }
    guard let updated else {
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
    guard let updated = try await performContactMutationReturning(
      contactID: contactID,
      action: .setTelemetryPermissions(
        shareLocation: telemetryBits.contains(.telemetryLocation),
        shareEnvironment: telemetryBits.contains(.telemetryEnvironment),
        shareBase: telemetryBits.contains(.telemetryBase)
      )
    ) else {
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
    _ = try await performContactMutationReturning(contactID: contactID, action: action)
  }

  private func performContactMutationReturning(
    contactID: UUID,
    action: ContactMutationAction
  ) async throws -> ContactDTO? {
    let ffiContactID = ContactId(contactID)
    do {
      let record = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.mutateContactReturning(
          contactId: ffiContactID,
          action: action,
          clock: clock,
          cancel: cancel
        )
      }
      return record.map(ContactDTO.init(ffi:))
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
  final class SlotHandlerBox: Sendable {
    private struct State {
      var activeToken: UUID?
      var handler: (@Sendable (UUID, Set<UInt8>) async -> Void)?
    }

    private let state = Mutex(State())

    func set(_ handler: @escaping @Sendable (UUID, Set<UInt8>) async -> Void, token: UUID) {
      state.withLock {
        $0.activeToken = token
        $0.handler = handler
      }
    }

    func clear(matching token: UUID) {
      state.withLock {
        if $0.activeToken == token {
          $0.activeToken = nil
          $0.handler = nil
        }
      }
    }

    func clearAll() {
      state.withLock {
        $0.activeToken = nil
        $0.handler = nil
      }
    }

    func currentHandler() -> (@Sendable (UUID, Set<UInt8>) async -> Void)? {
      state.withLock { $0.handler }
    }
  }

  public static let publicChannelSecret = Data([
    0x8B, 0x33, 0x87, 0xE9, 0xC5, 0xCD, 0xEA, 0x6A,
    0xC9, 0xE5, 0xED, 0xBA, 0xA1, 0x15, 0xCD, 0x72
  ])

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  private let ownsHub: Bool
  private let handlerToken = UUID()
  let slotHandlerBox: SlotHandlerBox
  let slotOccupantHub: StreamBroadcastHub<(radioID: UUID, slots: Set<UInt8>)>

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil
  ) {
    self.host = host
    self.dataStore = dataStore ?? host.dataStore
    ownsHub = true
    slotHandlerBox = SlotHandlerBox()
    slotOccupantHub = StreamBroadcastHub<(radioID: UUID, slots: Set<UInt8>)>(
      bufferingPolicy: .bufferingNewest(RustRuntimeHost.pushEventBufferCapacity)
    )
  }

  init(
    host: RustRuntimeHost,
    dataStore: RustDataStore,
    sharedSlotHandlerBox: SlotHandlerBox,
    sharedSlotOccupantHub: StreamBroadcastHub<(radioID: UUID, slots: Set<UInt8>)>
  ) {
    self.host = host
    self.dataStore = dataStore
    ownsHub = false
    slotHandlerBox = sharedSlotHandlerBox
    slotOccupantHub = sharedSlotOccupantHub
  }

  deinit {
    if ownsHub {
      slotOccupantHub.close()
    }
  }

  public nonisolated func slotOccupantChanges() -> AsyncStream<(radioID: UUID, slots: Set<UInt8>)> {
    slotOccupantHub.makeStream()
  }

  public func stopEventMonitoring() async {
    if ownsHub {
      slotHandlerBox.clearAll()
    } else {
      slotHandlerBox.clear(matching: handlerToken)
    }
  }

  public static func hashSecret(_ passphrase: String) -> Data {
    MC1FFIBindings.hashtagChannelSecret(channelName: passphrase)
  }

  public static func exportChannelURI(
    name: String,
    secret: Data,
    floodScope: FloodScope = .inherit
  ) -> String {
    MeshCoreURLCodec.exportChannelURI(name: name, secret: secret, floodScope: floodScope)
  }

  public func setSlotOccupantChangedHandler(
    _ handler: @escaping @Sendable (UUID, Set<UInt8>) async -> Void
  ) async {
    slotHandlerBox.set(handler, token: handlerToken)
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
    let secret16: ChannelSecret16
    do {
      secret16 = try ChannelSecret16(data: secret)
    } catch {
      throw ChannelServiceError.secretHashingFailed
    }
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.applyRadioWrite(
          write: .setChannel(channelIndex: index, name: name, secret16: secret16),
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

  public func deleteChannel(radioID: UUID, channelID: UUID) async throws {
    try await dataStore.deleteChannel(radioID: radioID, channelID: channelID)
  }

  public func clearChannelMessages(radioID: UUID, channelID: UUID) async throws {
    try await dataStore.clearChannelConversation(radioID: radioID, channelID: channelID)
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
    slotOccupantHub.publish((radioID: radioID, slots: slots))
    if let handler = slotHandlerBox.currentHandler() {
      await handler(radioID, slots)
    }
  }
}

public actor MessageService {
  public let host: RustRuntimeHost
  public let radioID: UUID?
  public let dataStore: RustDataStore
  private let ownsStatusEventHub: Bool
  private let cancellationToken: CancellationToken?
  let statusEventHub: StreamBroadcastHub<MessageStatusEvent>

  public init(
    host: RustRuntimeHost,
    radioID: UUID? = nil,
    dataStore: RustDataStore? = nil
  ) {
    self.host = host
    self.radioID = radioID
    self.dataStore = dataStore ?? host.dataStore
    ownsStatusEventHub = true
    cancellationToken = nil
    statusEventHub = StreamBroadcastHub<MessageStatusEvent>(
      bufferingPolicy: .bufferingNewest(RustRuntimeHost.pushEventBufferCapacity)
    )
  }

  init(
    host: RustRuntimeHost,
    radioID: UUID,
    dataStore: RustDataStore,
    sharedStatusEventHub: StreamBroadcastHub<MessageStatusEvent>,
    cancellationToken: CancellationToken
  ) {
    self.host = host
    self.radioID = radioID
    self.dataStore = dataStore
    ownsStatusEventHub = false
    self.cancellationToken = cancellationToken
    statusEventHub = sharedStatusEventHub
  }

  deinit {
    if ownsStatusEventHub {
      statusEventHub.close()
    }
  }

  public nonisolated func statusEvents() -> AsyncStream<MessageStatusEvent> {
    statusEventHub.makeStream(scopedTo: cancellationToken)
  }

  nonisolated func closeEventStreams() {
    if ownsStatusEventHub {
      statusEventHub.close()
    }
  }

  nonisolated func publishStatusEvent(_ event: MessageStatusEvent) {
    statusEventHub.publish(event)
  }

  nonisolated func publishStatusResolved(
    rawID: Data,
    status ffiStatus: MC1FFIBindings.MessageStatus,
    roundTripTime: UInt32?,
    timestampUpdated: Bool
  ) {
    guard let messageID = UUID(ffiBytes: rawID) else { return }
    let status = MessageStatus(ffi: ffiStatus)
    if status.isFailed {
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
      if message.channelID != nil {
        let forceGroupText = Self.shouldForceGroupTextOnResend(for: message)
        let senderNameOverride = message.senderNodeName.flatMap { $0.isEmpty ? nil : $0 }
        let prepared = try await Self.prepareChannelMessage(
          message.text,
          radioID: message.radioID,
          forceGroupText: forceGroupText,
          senderNameOverride: senderNameOverride,
          host: host
        )
        refreshed.text = try MCOImageCodec.refreshNonce(in: prepared.canonicalText)
        if prepared.forceGroupText, refreshed.text.utf8.count > Int(prepared.maxWireBytes) {
          throw MessageServiceError.messageTooLong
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
    try await enqueueDirectMessage(
      text: text,
      to: contact,
      textType: textType,
      replyToID: replyToID
    )
  }

  @discardableResult
  public func sendChannelMessage(
    text: String,
    channelID: UUID,
    radioID: UUID,
    textType: TextType = .plain
  ) async throws -> (id: UUID, timestamp: UInt32) {
    let persisted = try await enqueueChannelMessage(
      text: text,
      channelID: channelID,
      radioID: radioID,
      textType: textType
    )
    return (id: persisted.id, timestamp: persisted.timestamp)
  }

  @discardableResult
  public func enqueueDirectMessage(
    text: String,
    to contact: ContactDTO,
    textType: TextType = .plain,
    replyToID: UUID? = nil,
    onMessageCreated: (@MainActor (MessageDTO) -> Void)? = nil
  ) async throws -> MessageDTO {
    guard host.connectionState.radioIDOrNil == contact.radioID else {
      throw MessageServiceError.notConnected
    }
    let preparedText = try Self.prepareDirectMessageText(text, to: contact)
    let messageID = UUID()
    let rawMessageID = messageID.ffiBytes
    let ffiContactID = ContactId(contact.id)
    let rawReplyToID = replyToID?.ffiBytes
    let textTypeRaw = textType.rawValue
    let engineClock = host.currentClock()
    let message: MessageDTO
    do {
      let record = try await host.runWrite { runtime in
        try runtime.sendDirectMessageReturning(
          messageId: rawMessageID,
          contactId: ffiContactID,
          text: preparedText,
          textType: textTypeRaw,
          replyToId: rawReplyToID,
          isResend: false,
          isSingleAttempt: false,
          clock: engineClock
        )
      }
      message = try MessageDTO(ffi: record)
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
    if let onMessageCreated {
      await onMessageCreated(message)
    }
    return message
  }

  @discardableResult
  public func enqueueChannelDatagram(
    payloadKind: MessagePayloadKind,
    mediaBlob: Data,
    to channel: ChannelDTO,
    onMessageCreated: (@MainActor (MessageDTO) -> Void)? = nil
  ) async throws -> MessageDTO {
    try await enqueueChannelDatagram(
      messageID: UUID(),
      payloadKind: payloadKind,
      mediaBlob: mediaBlob,
      channelID: channel.id,
      radioID: channel.radioID,
      isResend: false,
      onMessageCreated: onMessageCreated
    )
  }

  @discardableResult
  public func enqueueChannelDatagram(
    messageID: UUID = UUID(),
    payloadKind: MessagePayloadKind,
    mediaBlob: Data,
    channelID: UUID,
    radioID: UUID,
    isResend: Bool = false,
    onMessageCreated: (@MainActor (MessageDTO) -> Void)? = nil
  ) async throws -> MessageDTO {
    guard payloadKind != .text else {
      throw MessageServiceError.sendFailed("Channel datagram requires a binary payload kind.")
    }
    guard host.connectionState.radioIDOrNil == radioID else {
      throw MessageServiceError.notConnected
    }
    let rawMessageID = messageID.ffiBytes
    let ffiChannelID = ChannelId(channelID)
    let ffiPayloadKind = payloadKind.ffiValue
    let engineClock = host.currentClock()
    let message: MessageDTO
    do {
      let record = try await host.runWrite { runtime in
        try runtime.sendChannelDatagramReturning(
          messageId: rawMessageID,
          channelId: ffiChannelID,
          payloadKind: ffiPayloadKind,
          mediaBlob: mediaBlob,
          isResend: isResend,
          clock: engineClock
        )
      }
      message = try MessageDTO(ffi: record, mediaBlob: mediaBlob)
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
    if let onMessageCreated {
      await onMessageCreated(message)
    }
    return message
  }

  @discardableResult
  public func enqueueChannelMessage(
    text: String,
    to channel: ChannelDTO,
    onMessageCreated: (@MainActor (MessageDTO) -> Void)? = nil
  ) async throws -> MessageDTO {
    try await enqueueChannelMessage(
      text: text,
      channelID: channel.id,
      radioID: channel.radioID,
      textType: .plain,
      onMessageCreated: onMessageCreated
    )
  }

  func enqueueChannelMessage(
    text: String,
    channelID: UUID,
    radioID: UUID,
    textType: TextType,
    onMessageCreated: (@MainActor (MessageDTO) -> Void)? = nil
  ) async throws -> MessageDTO {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw MessageServiceError.notConnected
    }
    let prepared = try await Self.prepareChannelMessage(
      text,
      radioID: radioID,
      host: host
    )
    guard host.connectionState.radioIDOrNil == radioID else {
      throw MessageServiceError.notConnected
    }
    let messageID = UUID()
    if !prepared.forceGroupText,
       let datagram = try Self.buildChannelDatagram(
         from: prepared,
         sendTime: host.currentClock().unix
       ) {
      return try await enqueueChannelDatagram(
        messageID: messageID,
        payloadKind: datagram.payloadKind,
        mediaBlob: datagram.mediaBlob,
        channelID: channelID,
        radioID: radioID,
        isResend: false,
        onMessageCreated: onMessageCreated
      )
    }
    let rawMessageID = messageID.ffiBytes
    let ffiChannelID = ChannelId(channelID)
    let canonicalText = prepared.canonicalText
    let textTypeRaw = textType.rawValue
    let forceGroupText = prepared.forceGroupText
    let engineClock = host.currentClock()
    let message: MessageDTO
    do {
      let record = try await host.runWrite { runtime in
        try runtime.sendChannelMessageReturning(
          messageId: rawMessageID,
          channelId: ffiChannelID,
          text: canonicalText,
          textType: textTypeRaw,
          isResend: false,
          forceGroupText: forceGroupText,
          clock: engineClock
        )
      }
      message = try MessageDTO(ffi: record)
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
    if let onMessageCreated {
      await onMessageCreated(message)
    }
    return message
  }

  public func enqueueChannel(_ envelope: ChannelMessageEnvelope) async throws {
    guard let targetRadioID = radioID ?? host.connectionState.radioIDOrNil,
          host.connectionState.radioIDOrNil == targetRadioID else {
      throw MessageServiceError.notConnected
    }
    let existing = envelope.isResend
      ? try await dataStore.fetchMessage(id: envelope.messageID)
      : nil
    let datagramKind: MessagePayloadKind? = if let existing, existing.payloadKind != .text {
      existing.payloadKind
    } else if envelope.payloadKind != .text {
      envelope.payloadKind
    } else {
      nil
    }
    if let datagramKind {
      let blob = envelope.mediaBlob ?? existing?.mediaBlob ?? Data()
      let rawMessageID = envelope.messageID.ffiBytes
      let ffiChannelID = ChannelId(envelope.channelID)
      let ffiPayloadKind = datagramKind.ffiValue
      let isResend = envelope.isResend
      let engineClock = host.currentClock()
      do {
        _ = try await host.runWrite { runtime in
          try runtime.sendChannelDatagramReturning(
            messageId: rawMessageID,
            channelId: ffiChannelID,
            payloadKind: ffiPayloadKind,
            mediaBlob: blob,
            isResend: isResend,
            clock: engineClock
          )
        }
      } catch {
        throw RustErrorBridge.mapMessageError(error)
      }
      return
    }
    let forceGroupText = existing.map(Self.shouldForceGroupTextOnResend) ?? false
    let prepared = try await Self.prepareChannelMessage(
      envelope.messageText,
      radioID: targetRadioID,
      forceGroupText: forceGroupText,
      senderNameOverride: existing?.senderNodeName.flatMap { $0.isEmpty ? nil : $0 },
      host: host
    )
    guard host.connectionState.radioIDOrNil == targetRadioID else {
      throw MessageServiceError.notConnected
    }
    if !prepared.forceGroupText,
       let datagram = try Self.buildChannelDatagram(
         from: prepared,
         sendTime: host.currentClock().unix
       ) {
      let rawMessageID = envelope.messageID.ffiBytes
      let ffiChannelID = ChannelId(envelope.channelID)
      let ffiPayloadKind = datagram.payloadKind.ffiValue
      let mediaBlob = datagram.mediaBlob
      let isResend = envelope.isResend
      let engineClock = host.currentClock()
      do {
        _ = try await host.runWrite { runtime in
          try runtime.sendChannelDatagramReturning(
            messageId: rawMessageID,
            channelId: ffiChannelID,
            payloadKind: ffiPayloadKind,
            mediaBlob: mediaBlob,
            isResend: isResend,
            clock: engineClock
          )
        }
      } catch {
        throw RustErrorBridge.mapMessageError(error)
      }
      return
    }
    let rawMessageID = envelope.messageID.ffiBytes
    let ffiChannelID = ChannelId(envelope.channelID)
    let canonicalText = prepared.canonicalText
    let textTypeRaw = TextType.plain.rawValue
    let isResend = envelope.isResend
    let forceGroupTextFinal = prepared.forceGroupText
    let engineClock = host.currentClock()
    do {
      _ = try await host.runWrite { runtime in
        try runtime.sendChannelMessageReturning(
          messageId: rawMessageID,
          channelId: ffiChannelID,
          text: canonicalText,
          textType: textTypeRaw,
          isResend: isResend,
          forceGroupText: forceGroupTextFinal,
          clock: engineClock
        )
      }
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
  }

  @discardableResult
  public func enqueueReaction(
    to target: MessageDTO,
    emoji: String,
    senderName: String
  ) async throws -> ReactionDTO? {
    guard host.connectionState.radioIDOrNil == target.radioID else {
      throw MessageServiceError.notConnected
    }
    if try await dataStore.reactionExists(
      messageID: target.id,
      senderName: senderName,
      emoji: emoji
    ) {
      return nil
    }
    let reactionID = UUID()
    do {
      try await host.dispatch(
        .enqueueReaction(
          reactionId: reactionID.ffiBytes,
          targetMessageId: target.id.ffiBytes,
          emoji: emoji,
          contactId: target.contactID?.ffiBytes,
          channelId: target.channelID.map(ChannelId.init),
          senderName: senderName
        )
      )
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
    let reactions = try await dataStore.fetchReactions(for: target.id)
    return reactions.first { $0.id == reactionID }
  }

  public func retryReaction(id reactionID: UUID) async throws {
    if let radioID, host.connectionState.radioIDOrNil != radioID {
      throw MessageServiceError.notConnected
    }
    do {
      try await host.dispatch(.retryReaction(reactionId: reactionID.ffiBytes))
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
  }

  public func deleteReaction(id reactionID: UUID) async throws {
    do {
      try await host.dispatch(.deleteReaction(reactionId: reactionID.ffiBytes))
    } catch {
      throw RustErrorBridge.mapMessageError(error)
    }
  }

  private static func buildChannelDatagram(
    from prepared: PreparedChannelMessage,
    sendTime: UInt32
  ) throws -> (payloadKind: MessagePayloadKind, mediaBlob: Data)? {
    if MCOImageCodec.isMCOImageText(prepared.canonicalText) {
      guard let senderName = prepared.senderNodeName, !senderName.isEmpty else {
        throw MessageServiceError.sendFailed("Missing sender name for MCO image datagram.")
      }
      do {
        return try (.mcoImage, MCOImageCodec.dataField(text: prepared.canonicalText, senderName: senderName))
      } catch let error as MCOImageCodecError {
        throw Self.mapMCOImageCodecError(error)
      }
    }
    if MeshSeqCodec.isMeshSeqText(prepared.canonicalText) {
      let senderName = prepared.senderNodeName ?? ""
      do {
        return try (
          .meshSeq,
          MeshSeqTransport.dataField(
            text: prepared.canonicalText,
            senderName: senderName,
            sendTime: sendTime
          )
        )
      } catch {
        throw MessageServiceError.sendFailed("Damaged MeshSeq payload.")
      }
    }
    return nil
  }

  static func prepareChannelMessage(
    _ text: String,
    radioID: UUID,
    forceGroupText: Bool = false,
    senderNameOverride: String? = nil,
    host: RustRuntimeHost
  ) async throws -> PreparedChannelMessage {
    let ffiRadioID = RadioId(radioID)
    do {
      return try await host.runRead { runtime in
        try runtime.prepareChannelMessage(
          radioId: ffiRadioID,
          text: text,
          forceGroupText: forceGroupText,
          senderNameOverride: senderNameOverride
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
    return utf8[index...].starts(with: MeshSeqCodec.textPrefixUTF8)
  }

  static func prepareChannelTextForSend(
    _ text: String,
    radioID: UUID,
    forceGroupText: Bool,
    storedSenderName: String?,
    host: RustRuntimeHost
  ) async throws -> (canonicalText: String, forceGroupText: Bool) {
    let senderNameOverride = storedSenderName.flatMap { $0.isEmpty ? nil : $0 }
    let prepared = try await prepareChannelMessage(
      text,
      radioID: radioID,
      forceGroupText: forceGroupText,
      senderNameOverride: senderNameOverride,
      host: host
    )
    return (prepared.canonicalText, prepared.forceGroupText)
  }

  static func shouldForceGroupTextOnResend(for message: MessageDTO) -> Bool {
    message.resolvedTransport == .text
      || (message.resolvedTransport == nil && message.senderNodeName == nil)
  }

  private static func mapMCOImageCodecError(_ error: MCOImageCodecError) -> MessageServiceError {
    switch error {
    case .unsupported:
      .sendFailed("Unsupported MCO image payload.")
    case .damaged:
      .sendFailed("Damaged MCO image payload.")
    }
  }
}
