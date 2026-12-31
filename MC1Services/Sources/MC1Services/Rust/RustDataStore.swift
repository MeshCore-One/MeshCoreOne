import Foundation
internal import MC1FFIBindings
import Synchronization

public enum PersistenceStoreError: Error, Sendable, Equatable, LocalizedError {
  case deviceNotFound
  case contactNotFound
  case messageNotFound
  case channelNotFound
  case remoteNodeSessionNotFound
  case virtualLocalCliNotAllowed
  case saveFailed(String)
  case fetchFailed(String)
  case invalidData

  public var errorDescription: String? {
    switch self {
    case .deviceNotFound: "Device not found."
    case .contactNotFound: "Contact not found."
    case .messageNotFound: "Message not found."
    case .channelNotFound: "Channel not found."
    case .remoteNodeSessionNotFound: "Remote node session not found."
    case .virtualLocalCliNotAllowed: "Operation is not allowed on the virtual local CLI contact."
    case let .saveFailed(msg): "Failed to save: \(msg)"
    case let .fetchFailed(msg): "Failed to fetch: \(msg)"
    case .invalidData: "Invalid data."
    }
  }
}

public final class RustDataStore: DebugLogPersisting, Sendable {
  public static let maxDiscoveredNodes = 1000
  public static let recentlyBlockedRetentionLimit = 100

  private struct TextRulesState: Sendable {
    var preference: TextRulesPreference?
    var isLoading = true
    var onChange: (@Sendable () -> Void)?
  }

  private let logger = PersistentLogger(subsystem: "com.mc1", category: "RustDataStore")
  private let hostBox: Mutex<RustRuntimeHost?>
  private let textRulesBox: Mutex<TextRulesState>

  public init(host: RustRuntimeHost? = nil) {
    hostBox = Mutex(host)
    textRulesBox = Mutex(TextRulesState())
  }

  public var attachedHost: RustRuntimeHost? {
    hostBox.withLock { $0 }
  }

  public func bindHost(_ runtimeHost: RustRuntimeHost) {
    hostBox.withLock { $0 = runtimeHost }
  }

  func requireHost(isWrite: Bool = false) throws -> RustRuntimeHost {
    guard let resolved = hostBox.withLock({ $0 }) else {
      throw isWrite
        ? PersistenceStoreError.saveFailed("Storage runtime is not initialized.")
        : PersistenceStoreError.fetchFailed("Storage runtime is not initialized.")
    }
    return resolved
  }

  public func backupService() throws -> RustBackupService {
    try RustBackupService(host: requireHost())
  }

  private var clock: any RustBridgeClock {
    attachedHost?.clock ?? SystemRustBridgeClock()
  }

  public var dirtyEpochs: RustRuntimeHost.DirtyScopeEpochs {
    attachedHost?.dirtyEpochs ?? RustRuntimeHost.DirtyScopeEpochs()
  }

  public func dirtyEpochUpdates() -> AsyncStream<RustRuntimeHost.DirtyScopeEpochs> {
    attachedHost?.dirtyEpochUpdates() ?? AsyncStream { $0.finish() }
  }

  public func invalidationUpdates() -> AsyncStream<RustRuntimeHost.InvalidationBatch> {
    attachedHost?.invalidationUpdates() ?? AsyncStream { $0.finish() }
  }

  public func fetchConversationListSnapshot(radioID: UUID) async throws -> ConversationListSnapshot {
    let ffiRadioID = RadioId(radioID)
    return try await runCancellableRead { runtime, cancel in
      let snapshot = try runtime.fetchConversationListSnapshot(radioId: ffiRadioID, cancel: cancel)
      return try ConversationListSnapshot(ffi: snapshot)
    }
  }

  private func runRead<T: Sendable>(
    _ body: @escaping @Sendable (Mc1Runtime) throws -> T
  ) async throws -> T {
    do {
      return try await requireHost(isWrite: false).runRead(body)
    } catch {
      throw RustErrorBridge.mapPersistenceError(error, isWrite: false)
    }
  }

  private func runCancellableRead<T: Sendable>(
    _ body: @escaping @Sendable (Mc1Runtime, FfiCancelToken) throws -> T
  ) async throws -> T {
    do {
      return try await requireHost(isWrite: false).runCancellableRead(body)
    } catch {
      throw RustErrorBridge.mapPersistenceError(error, isWrite: false)
    }
  }

  private func runWrite<T: Sendable>(
    notFoundError: (any Error)? = nil,
    _ body: @escaping @Sendable (Mc1Runtime) throws -> T
  ) async throws -> T {
    do {
      return try await requireHost(isWrite: true).runWrite(body)
    } catch {
      throw RustErrorBridge.mapPersistenceError(error, isWrite: true, notFoundError: notFoundError)
    }
  }

  private func applyPureMutation(_ mutation: PureStoreMutation, notFoundError: (any Error)? = nil) async throws {
    do {
      try await requireHost(isWrite: true).applyPureStoreMutation(mutation)
    } catch {
      throw RustErrorBridge.mapPersistenceError(error, isWrite: true, notFoundError: notFoundError)
    }
  }

  private func applyEngineMutation(_ mutation: EngineStoreMutation, notFoundError: (any Error)? = nil) async throws {
    do {
      try await requireHost(isWrite: true).applyEngineMutation(mutation)
    } catch {
      throw RustErrorBridge.mapPersistenceError(error, isWrite: true, notFoundError: notFoundError)
    }
  }

  // MARK: - Devices

  public func fetchDevices() async throws -> [DeviceDTO] {
    try await runRead { runtime in
      try runtime.fetchDevices().map(DeviceDTO.init(ffi:))
    }
  }

  public func fetchDevice(radioID: UUID) async throws -> DeviceDTO? {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchDevice(query: .byRadioId(radioId: ffiRadioID)).map(DeviceDTO.init(ffi:))
    }
  }

  public func fetchDevice(bluetoothPeripheralID: UUID) async throws -> DeviceDTO? {
    let address = BluetoothAddress.coreBluetoothUuid(bluetoothPeripheralID.ffiBytes)
    return try await runRead { runtime in
      try runtime.fetchDevice(query: .byBluetoothAddress(address: address)).map(DeviceDTO.init(ffi:))
    }
  }

  public func fetchDevice(publicKey: Data) async throws -> DeviceDTO? {
    let matches = try await fetchDevices(publicKey: publicKey)
    return matches.first
  }

  public func fetchDevices(publicKey: Data) async throws -> [DeviceDTO] {
    try await runRead { runtime in
      try runtime.fetchDevices()
        .filter { $0.publicKey == publicKey }
        .map(DeviceDTO.init(ffi:))
    }
  }

  public func updateDeviceOCVSettings(
    radioID: UUID,
    preset: String,
    customArray: String?
  ) async throws -> DeviceDTO? {
    try await applyPureMutation(
      .updateDeviceOcv(radioId: RadioId(radioID), preset: preset, customArray: customArray)
    )
    return try await fetchDevice(radioID: radioID)
  }

  public func updateDevicePreRepeatParams(
    radioID: UUID,
    frequency: UInt32?,
    bandwidth: UInt32?,
    spreadingFactor: UInt8?,
    codingRate: UInt8?
  ) async throws {
    try await applyPureMutation(
      .updateDevicePreRepeatParams(
        radioId: RadioId(radioID),
        frequency: frequency,
        bandwidth: bandwidth,
        spreadingFactor: spreadingFactor,
        codingRate: codingRate
      )
    )
  }

  public func addDeviceKnownRegion(radioID: UUID, region: String) async throws {
    try await applyEngineMutation(
      .addKnownRegion(radioId: RadioId(radioID), region: region)
    )
  }

  public func removeDeviceKnownRegion(radioID: UUID, region: String) async throws {
    try await applyEngineMutation(
      .removeKnownRegion(radioId: RadioId(radioID), region: region)
    )
  }

  public func demoteDeviceToGhost(radioID: UUID) async throws {
    try await applyEngineMutation(.demoteDeviceToGhost(radioId: RadioId(radioID)))
  }

  public func deleteDevice(radioID: UUID) async throws {
    try await applyEngineMutation(.deleteDevice(radioId: RadioId(radioID)))
  }

  public func removeBluetoothMethod(peripheralID: UUID) async throws -> DeviceDTO? {
    let address = BluetoothAddress.coreBluetoothUuid(peripheralID.ffiBytes)
    return try await runWrite { runtime in
      try runtime.removeBluetoothMethod(address: address).map(DeviceDTO.init(ffi:))
    }
  }

  public func fetchPendingRadioErases() async throws -> [PendingRadioEraseDTO] {
    try await runRead { runtime in
      try runtime.fetchPendingRadioErases().compactMap(PendingRadioEraseDTO.init(ffi:))
    }
  }

  // MARK: - Contacts & Avatars

  public func fetchContacts(radioID: UUID) async throws -> [ContactDTO] {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchContacts(radioId: ffiRadioID, filter: .all).map(ContactDTO.init(ffi:))
    }
  }

  public func fetchConversations(radioID: UUID) async throws -> [ContactDTO] {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchContacts(radioId: ffiRadioID, filter: .conversations).map(ContactDTO.init(ffi:))
    }
  }

  public func fetchBlockedContacts(radioID: UUID) async throws -> [ContactDTO] {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchContacts(radioId: ffiRadioID, filter: .blocked).map(ContactDTO.init(ffi:))
    }
  }

  public func fetchContactIDs(radioID: UUID) async throws -> Set<UUID> {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try Set(runtime.fetchContactIds(radioId: ffiRadioID).compactMap(UUID.init(ffiBytes:)))
    }
  }

  public func fetchContact(id: UUID) async throws -> ContactDTO? {
    let rawID = id.ffiBytes
    return try await runRead { runtime in
      try runtime.fetchContact(query: .byId(radioId: nil, contactId: rawID)).map(ContactDTO.init(ffi:))
    }
  }

  public func fetchContact(radioID: UUID, publicKey: Data) async throws -> ContactDTO? {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchContact(query: .byPublicKey(radioId: ffiRadioID, publicKey: publicKey))
        .map(ContactDTO.init(ffi:))
    }
  }

  public func fetchContactByPrefix(radioID: UUID, publicKeyPrefix: Data) async throws -> PrefixMatch {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try PrefixMatch(
        ffi: runtime.fetchContactByPrefix(radioId: ffiRadioID, publicKeyPrefix: publicKeyPrefix)
      )
    }
  }

  public func fetchMeshNodeDirectory(radioID: UUID) async throws -> MeshNodeDirectory {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try MeshNodeDirectory(ffi: runtime.fetchMeshNodeDirectory(radioId: ffiRadioID))
    }
  }

  public func fetchMeshNodeByPublicKey(radioID: UUID, publicKey: Data) async throws -> MeshNodeEntry? {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchMeshNodeByPublicKey(radioId: ffiRadioID, publicKey: publicKey)
        .map(MeshNodeEntry.init(ffi:))
    }
  }

  public func fetchMeshNodeByPrefix(radioID: UUID, publicKeyPrefix: Data) async throws -> MeshNodePrefixMatch {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try MeshNodePrefixMatch(
        ffi: runtime.fetchMeshNodeByPrefix(radioId: ffiRadioID, publicKeyPrefix: publicKeyPrefix)
      )
    }
  }

  public func fetchContactAvatars(publicKeys: [Data]) async throws -> [Data: Data] {
    let uniqueKeys = Array(Set(publicKeys.filter { !$0.isEmpty }))
    guard !uniqueKeys.isEmpty else { return [:] }
    return try await runRead { runtime in
      let rows = try runtime.fetchContactAvatars(publicKeys: uniqueKeys)
      var avatars: [Data: Data] = [:]
      avatars.reserveCapacity(rows.count)
      for row in rows where !row.imageData.isEmpty {
        avatars[row.publicKey] = row.imageData
      }
      return avatars
    }
  }

  public func fetchContactAvatar(publicKey: Data) async throws -> Data? {
    guard !publicKey.isEmpty else { return nil }
    let map = try await fetchContactAvatars(publicKeys: [publicKey])
    return map[publicKey]
  }

  public func hydrateAvatars(for contacts: [ContactDTO]) async throws -> [ContactDTO] {
    let keysToLoad = contacts
      .filter { $0.hasAvatar && $0.avatarImageData == nil && !$0.publicKey.isEmpty }
      .map(\.publicKey)
    guard !keysToLoad.isEmpty else { return contacts }
    let avatars = try await fetchContactAvatars(publicKeys: keysToLoad)
    guard !avatars.isEmpty else { return contacts }
    return contacts.map { contact in
      guard contact.avatarImageData == nil, let data = avatars[contact.publicKey] else {
        return contact
      }
      return contact.with(avatarImageData: data)
    }
  }

  @discardableResult
  public func updateContactAvatar(contactID: UUID, imageData: Data?) async throws -> ContactDTO {
    let normalized = (imageData?.isEmpty == true) ? nil : imageData
    let updatedAtMs = Int64(clock.unixSeconds()) * 1000
    let ffiContactID = ContactId(contactID)
    guard let record = try await runWrite(notFoundError: PersistenceStoreError.contactNotFound, { runtime in
      try runtime.updateContactAvatarReturning(
        contactId: ffiContactID,
        imageData: normalized,
        updatedAtMs: updatedAtMs
      )
    }) else {
      throw PersistenceStoreError.contactNotFound
    }
    let updated = ContactDTO(ffi: record)
    if let normalized {
      return updated.with(avatarImageData: normalized)
    }
    return updated
  }

  @discardableResult
  public func updateContactLocalFields(
    contactID: UUID,
    nickname: FieldPatch<String> = .unchanged,
    isBlocked: Bool? = nil,
    isFavorite: Bool? = nil,
    clearRemoteCLI: Bool = false,
    isPinned: Bool? = nil,
    isMuted: Bool? = nil,
    ocv: FieldPatch<OCVPatchValue> = .unchanged
  ) async throws -> ContactDTO {
    let resolvedHost = try requireHost(isWrite: true)
    let engineClock = resolvedHost.currentClock()
    let ffiContactID = ContactId(contactID)
    let nicknamePatch = nickname.ffiStringPatch
    let ocvPatch = ocv.ffiOcvPatch
    guard let record = try await runWrite(notFoundError: PersistenceStoreError.contactNotFound, { runtime in
      try runtime.updateContactLocalFieldsReturning(
        contactId: ffiContactID,
        nickname: nicknamePatch,
        isBlocked: isBlocked,
        isFavorite: isFavorite,
        clearRemoteCli: clearRemoteCLI,
        isPinned: isPinned,
        isMuted: isMuted,
        ocv: ocvPatch,
        clock: engineClock
      )
    }) else {
      throw PersistenceStoreError.contactNotFound
    }
    return ContactDTO(ffi: record)
  }

  @discardableResult
  public func updateContactLocalPreferences(
    contactID: UUID,
    nickname: ContactNicknameUpdate,
    isBlocked: Bool?,
    isFavorite: Bool?,
    clearRemoteCLI: Bool
  ) async throws -> ContactDTO {
    let nicknamePatch: FieldPatch<String> = switch nickname {
    case .unchanged: .unchanged
    case .clear: .clear
    case let .set(value): .set(value)
    }

    return try await updateContactLocalFields(
      contactID: contactID,
      nickname: nicknamePatch,
      isBlocked: isBlocked,
      isFavorite: isFavorite,
      clearRemoteCLI: clearRemoteCLI
    )
  }

  @discardableResult
  public func updateContactOCVSettings(
    contactID: UUID,
    preset: String,
    customArray: String?
  ) async throws -> ContactDTO {
    try await updateContactLocalFields(
      contactID: contactID,
      ocv: .set(OCVPatchValue(preset: preset, customArray: customArray))
    )
  }

  public func setContactPinned(_ contactID: UUID, isPinned: Bool) async throws {
    try await applyPureMutation(
      .setConversationPinned(kind: .direct, id: contactID.ffiBytes, isPinned: isPinned),
      notFoundError: PersistenceStoreError.contactNotFound
    )
  }

  @discardableResult
  public func setContactMuted(_ contactID: UUID, isMuted: Bool) async throws -> ContactDTO {
    try await updateContactLocalFields(contactID: contactID, isMuted: isMuted)
  }

  public func removeContacts(
    radioID: UUID,
    contactIDs: [UUID]
  ) async throws -> RemoveContactsBatchResult {
    guard !contactIDs.isEmpty else {
      return RemoveContactsBatchResult(removedIDs: [], skippedIDs: [], radioRemovalsQueued: 0)
    }
    let ffiRadioID = RadioId(radioID)
    let ffiContactIDs = contactIDs.map(ContactId.init)
    let result = try await runWrite { runtime in
      try runtime.removeContacts(radioId: ffiRadioID, contactIds: ffiContactIDs)
    }
    return RemoveContactsBatchResult(ffi: result)
  }

  public func clearConversation(
    radioID: UUID,
    target: ConversationTarget
  ) async throws {
    let resolvedHost = try requireHost(isWrite: true)
    let engineClock = resolvedHost.currentClock()
    let ffiRadioID = RadioId(radioID)
    let ffiTarget = target.ffiValue
    try await runWrite { runtime in
      try runtime.clearConversation(radioId: ffiRadioID, target: ffiTarget, clock: engineClock)
    }
  }

  public func clearDirectConversation(radioID: UUID, contactID: UUID) async throws {
    try await clearConversation(radioID: radioID, target: .direct(contactID: contactID))
  }

  public func clearChannelConversation(radioID: UUID, channelID: UUID) async throws {
    try await clearConversation(radioID: radioID, target: .channel(channelID: channelID))
  }

  public func clearRoomConversation(radioID: UUID, sessionID: UUID) async throws {
    try await clearConversation(radioID: radioID, target: .room(roomMembershipID: sessionID))
  }

  public func setContactReadState(_ contactID: UUID, isRead: Bool) async throws {
    try await applyPureMutation(
      .setConversationReadState(kind: .direct, id: contactID.ffiBytes, isRead: isRead),
      notFoundError: PersistenceStoreError.contactNotFound
    )
  }

  public func clearUnreadCount(contactID: UUID) async throws {
    try await applyPureMutation(
      .clearConversationUnread(kind: .direct, id: contactID.ffiBytes)
    )
  }

  public func clearUnreadMentionCount(contactID: UUID) async throws {
    try await applyPureMutation(
      .clearContactUnreadMentions(contactId: contactID.ffiBytes)
    )
  }

  public func deleteContact(id: UUID) async throws {
    try await applyEngineMutation(.deleteContact(contactId: id.ffiBytes))
  }

  public func deleteMessagesForContact(contactID: UUID) async throws {
    try await applyEngineMutation(
      .deleteConversationMessages(target: .direct(contactId: contactID.ffiBytes))
    )
  }

  public func removeContactFromWatchlist(radioID: UUID, contactID: UUID) async throws {
    try await applyEngineMutation(
      .removeContactFromWatchlist(radioId: RadioId(radioID), contactId: contactID.ffiBytes)
    )
  }

  public func fetchWatchlistFailures(radioID: UUID) async throws -> [RustWatchlistFailure] {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchWatchlistFailures(radioId: ffiRadioID)
        .compactMap(RustWatchlistFailure.init(ffi:))
    }
  }

  @discardableResult
  public func touchContactHeard(radioID: UUID, publicKey: Data, at date: Date) async throws -> Bool {
    let ffiRadioID = RadioId(radioID)
    let ffiPublicKey: PublicKey
    do {
      ffiPublicKey = try PublicKey(data: publicKey)
    } catch {
      throw PersistenceStoreError.invalidData
    }
    let epoch = date.timeIntervalSince1970
    let unix = clock.unixSeconds()
    return try await runWrite { runtime in
      try runtime.touchContactHeard(
        radioId: ffiRadioID,
        publicKey: ffiPublicKey,
        atEpochSecs: epoch,
        unixSecs: unix
      )
    }
  }

  public func currentDirectMessageContact(_ contact: ContactDTO, scope: ReceiveScope) async throws -> ContactDTO? {
    guard scope.isCurrent,
          contact.radioID == scope.radioID,
          let current = try await fetchContact(id: contact.id),
          current.radioID == scope.radioID else {
      return nil
    }
    return current
  }

  // MARK: - Channels & Blocked Channel Senders

  public func fetchChannels(radioID: UUID) async throws -> [ChannelDTO] {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchChannels(radioId: ffiRadioID).map(ChannelDTO.init(ffi:))
    }
  }

  public func fetchChannel(radioID: UUID, index: UInt8) async throws -> ChannelDTO? {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchChannel(query: .byIndex(radioId: ffiRadioID, index: index))
        .map(ChannelDTO.init(ffi:))
    }
  }

  public func fetchChannel(id: UUID) async throws -> ChannelDTO? {
    let channelID = ChannelId(id)
    return try await runRead { runtime in
      try runtime.fetchChannel(query: .byId(channelId: channelID)).map(ChannelDTO.init(ffi:))
    }
  }

  public func fetchChannel(radioID: UUID, secret: Data) async throws -> ChannelDTO? {
    let secret16: ChannelSecret16
    do {
      secret16 = try ChannelSecret16(data: secret)
    } catch {
      throw PersistenceStoreError.fetchFailed(error.localizedDescription)
    }
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchChannel(query: .bySecret(radioId: ffiRadioID, secret: secret16))
        .map(ChannelDTO.init(ffi:))
    }
  }

  public func fetchRadioChannelSlots(radioID: UUID) async throws -> [UInt8: UUID] {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      let bindings = try runtime.fetchRadioChannelSlots(radioId: ffiRadioID)
      var result: [UInt8: UUID] = [:]
      result.reserveCapacity(bindings.count)
      for binding in bindings {
        if let channelID = UUID(ffiBytes: binding.channelId) {
          result[binding.slotIndex] = channelID
        }
      }
      return result
    }
  }

  public func fetchChannelForInfo(id: UUID) async throws -> ChannelDTO? {
    try await fetchChannel(id: id)
  }

  @discardableResult
  public func updateChannelPreferences(
    channelID: UUID,
    isPinned: Bool? = nil,
    notificationLevel: NotificationLevel? = nil,
    floodScope: FloodScope? = nil
  ) async throws -> ChannelDTO {
    let ffiChannelID = ChannelId(channelID)
    let rawLevel = notificationLevel.map { UInt8(clamping: $0.rawValue) }
    let ffiScope = floodScope?.ffiValue
    guard let record = try await runWrite(notFoundError: PersistenceStoreError.channelNotFound, { runtime in
      try runtime.updateChannelPreferencesReturning(
        channelId: ffiChannelID,
        isPinned: isPinned,
        notificationLevel: rawLevel,
        floodScope: ffiScope
      )
    }) else {
      throw PersistenceStoreError.channelNotFound
    }
    return ChannelDTO(ffi: record)
  }

  @discardableResult
  public func setChannelPinned(_ channelID: UUID, isPinned: Bool) async throws -> ChannelDTO {
    try await updateChannelPreferences(channelID: channelID, isPinned: isPinned)
  }

  @discardableResult
  public func setChannelNotificationLevel(_ channelID: UUID, level: NotificationLevel) async throws -> ChannelDTO {
    try await updateChannelPreferences(channelID: channelID, notificationLevel: level)
  }

  @discardableResult
  public func setChannelFloodScope(_ channelID: UUID, floodScope: FloodScope) async throws -> ChannelDTO {
    try await updateChannelPreferences(channelID: channelID, floodScope: floodScope)
  }

  public func setChannelReadState(_ channelID: UUID, isRead: Bool) async throws {
    try await applyPureMutation(
      .setConversationReadState(kind: .channel, id: channelID.ffiBytes, isRead: isRead),
      notFoundError: PersistenceStoreError.channelNotFound
    )
  }

  public func clearChannelUnreadCount(channelID: UUID) async throws {
    try await applyPureMutation(
      .clearConversationUnread(kind: .channel, id: channelID.ffiBytes)
    )
  }

  public func deleteChannel(radioID: UUID, channelID: UUID) async throws {
    let resolvedHost = try requireHost(isWrite: true)
    do {
      try await resolvedHost.runAsyncOp { runtime, clock in
        try await runtime.applyRadioWrite(
          write: .deleteChannel(radioId: RadioId(radioID), channelId: ChannelId(channelID)),
          clock: clock
        )
      }
    } catch {
      throw RustErrorBridge.mapChannelError(error)
    }
  }

  public func deleteMessagesForChannel(radioID: UUID, channelID: UUID) async throws {
    try await applyEngineMutation(
      .deleteConversationMessages(
        target: .channel(radioId: RadioId(radioID), channelId: ChannelId(channelID))
      )
    )
  }

  public func deleteChannelMessages(fromSender senderName: String, radioID: UUID) async throws {
    try await applyPureMutation(
      .deleteChannelMessagesFromSender(radioId: RadioId(radioID), senderName: senderName)
    )
  }

  public func saveBlockedChannelSender(_ dto: BlockedChannelSenderDTO) async throws {
    try await applyEngineMutation(
      .saveBlockedChannelSender(
        id: dto.id.ffiBytes,
        radioId: RadioId(dto.radioID),
        name: dto.name,
        dateBlocked: dto.dateBlocked.timeIntervalSince1970
      )
    )
  }

  public func deleteBlockedChannelSender(radioID: UUID, name: String) async throws {
    try await applyEngineMutation(
      .deleteBlockedChannelSender(radioId: RadioId(radioID), name: name)
    )
  }

  public func fetchBlockedChannelSenders(radioID: UUID) async throws -> [BlockedChannelSenderDTO] {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchBlockedChannelSenders(radioId: ffiRadioID)
        .map(BlockedChannelSenderDTO.init(ffi:))
    }
  }

  // MARK: - Messages, Windows, Cursors & Legacy Previews

  public func fetchMessage(id: UUID) async throws -> MessageDTO? {
    let rawID = id.ffiBytes
    return try await runRead { runtime in
      try runtime.fetchMessageById(id: rawID).map(MessageDTO.init(ffi:))
    }
  }

  public func fetchMessages(ids: [UUID]) async throws -> [UUID: MessageDTO] {
    guard !ids.isEmpty else { return [:] }
    let rawIDs = ids.map { ($0, $0.ffiBytes) }
    return try await runRead { runtime in
      var fetched: [UUID: MessageDTO] = [:]
      fetched.reserveCapacity(rawIDs.count)
      for (id, rawID) in rawIDs {
        if let message = try runtime.fetchMessageById(id: rawID) {
          fetched[id] = try MessageDTO(ffi: message)
        }
      }
      return fetched
    }
  }

  public func fetchMessages(
    radioID: UUID,
    contactID: UUID,
    limit: Int = 50
  ) async throws -> [MessageDTO] {
    try await fetchMessageWindowPage(
      radioID: radioID,
      contactID: contactID,
      direction: .before,
      cursor: nil,
      offset: 0,
      limit: limit
    ).messages
  }

  public func fetchMessages(
    radioID: UUID,
    channelID: UUID,
    limit: Int = 50
  ) async throws -> [MessageDTO] {
    try await fetchMessageWindowPage(
      radioID: radioID,
      channelID: channelID,
      direction: .before,
      cursor: nil,
      offset: 0,
      limit: limit
    ).messages
  }

  public func fetchMessageWindowPage(
    radioID: UUID,
    contactID: UUID,
    direction: MessagePageDirection = .before,
    cursor: MessagePageCursor? = nil,
    offset: Int = 0,
    limit: Int
  ) async throws -> MessageWindowPage {
    try await fetchMessageWindowPage(
      target: .direct(radioId: RadioId(radioID), contactId: contactID.ffiBytes),
      direction: direction,
      cursor: cursor,
      offset: offset,
      limit: limit
    )
  }

  public func fetchMessageWindowPage(
    radioID: UUID,
    channelID: UUID,
    direction: MessagePageDirection = .before,
    cursor: MessagePageCursor? = nil,
    offset: Int = 0,
    limit: Int
  ) async throws -> MessageWindowPage {
    try await fetchMessageWindowPage(
      target: .channel(radioId: RadioId(radioID), channelId: ChannelId(channelID)),
      direction: direction,
      cursor: cursor,
      offset: offset,
      limit: limit
    )
  }

  private func fetchMessageWindowPage(
    target: FfiConversationKey,
    direction: MessagePageDirection,
    cursor: MessagePageCursor?,
    offset: Int,
    limit: Int
  ) async throws -> MessageWindowPage {
    guard limit > 0 else {
      return MessageWindowPage(messages: [], hasMore: false, oldestCursor: nil, newestCursor: nil)
    }
    let ffiDirection = direction.ffiValue
    let ffiCursor = cursor?.ffiV2Value
    let clampedOffset = UInt32(clamping: max(0, offset))
    let clampedLimit = UInt32(clamping: limit)
    return try await runCancellableRead { runtime, cancel in
      let page = try runtime.fetchMessageWindowPage(
        target: target,
        direction: ffiDirection,
        cursor: ffiCursor,
        offset: clampedOffset,
        limit: clampedLimit,
        cancel: cancel
      )
      return try MessageWindowPage(ffi: page)
    }
  }

  public func fetchMessageWindow(
    radioID: UUID,
    contactID: UUID,
    anchorSortDate: Date?,
    floorLimit: Int
  ) async throws -> (messages: [MessageDTO], hasMore: Bool) {
    guard floorLimit > 0 else { return ([], false) }
    if anchorSortDate == nil {
      let page = try await fetchMessageWindowPage(
        radioID: radioID,
        contactID: contactID,
        direction: .before,
        cursor: nil,
        offset: 0,
        limit: floorLimit
      )
      return (page.messages, page.hasMore)
    }
    let key = FfiConversationKey.direct(radioId: RadioId(radioID), contactId: contactID.ffiBytes)
    let anchor = anchorSortDate?.timeIntervalSince1970
    let clampedLimit = UInt32(clamping: floorLimit)
    return try await runRead { runtime in
      let window = try runtime.fetchMessageWindow(target: key, anchorSortDate: anchor, limit: clampedLimit)
      return try (window.messages.map(MessageDTO.init(ffi:)), window.hasMore)
    }
  }

  public func fetchMessageWindow(
    radioID: UUID,
    channelID: UUID,
    anchorSortDate: Date?,
    floorLimit: Int
  ) async throws -> (messages: [MessageDTO], hasMore: Bool) {
    guard floorLimit > 0 else { return ([], false) }
    if anchorSortDate == nil {
      let page = try await fetchMessageWindowPage(
        radioID: radioID,
        channelID: channelID,
        direction: .before,
        cursor: nil,
        offset: 0,
        limit: floorLimit
      )
      return (page.messages, page.hasMore)
    }
    let key = FfiConversationKey.channel(radioId: RadioId(radioID), channelId: ChannelId(channelID))
    let anchor = anchorSortDate?.timeIntervalSince1970
    let clampedLimit = UInt32(clamping: floorLimit)
    return try await runRead { runtime in
      let window = try runtime.fetchMessageWindow(target: key, anchorSortDate: anchor, limit: clampedLimit)
      return try (window.messages.map(MessageDTO.init(ffi:)), window.hasMore)
    }
  }

  public func fetchCenteredMessageWindow(
    messageID: UUID,
    radioID: UUID,
    contactID: UUID,
    olderCount: Int,
    newerCount: Int
  ) async throws -> CenteredMessageWindow? {
    let key = FfiConversationKey.direct(radioId: RadioId(radioID), contactId: contactID.ffiBytes)
    return try await fetchCenteredWindow(
      target: key,
      messageID: messageID,
      olderCount: olderCount,
      newerCount: newerCount
    )
  }

  public func fetchCenteredMessageWindow(
    messageID: UUID,
    radioID: UUID,
    channelID: UUID,
    olderCount: Int,
    newerCount: Int
  ) async throws -> CenteredMessageWindow? {
    let key = FfiConversationKey.channel(radioId: RadioId(radioID), channelId: ChannelId(channelID))
    return try await fetchCenteredWindow(
      target: key,
      messageID: messageID,
      olderCount: olderCount,
      newerCount: newerCount
    )
  }

  private func fetchCenteredWindow(
    target: FfiConversationKey,
    messageID: UUID,
    olderCount: Int,
    newerCount: Int
  ) async throws -> CenteredMessageWindow? {
    let rawMessageID = messageID.ffiBytes
    let older = UInt32(clamping: max(0, olderCount))
    let newer = UInt32(clamping: max(0, newerCount))
    return try await runRead { runtime in
      try runtime.fetchCenteredMessageWindow(
        target: target,
        centerMessageId: rawMessageID,
        olderLimit: older,
        newerCount: newer
      ).map(CenteredMessageWindow.init(ffi:))
    }
  }

  public func fetchMessagesOlderThan(
    cursor: MessagePageCursor,
    radioID: UUID,
    contactID: UUID,
    limit: Int
  ) async throws -> MessageCursorPage {
    try await fetchCursorPage(
      target: .direct(radioId: RadioId(radioID), contactId: contactID.ffiBytes),
      cursor: cursor,
      newer: false,
      limit: limit
    )
  }

  public func fetchMessagesOlderThan(
    cursor: MessagePageCursor,
    radioID: UUID,
    channelID: UUID,
    limit: Int
  ) async throws -> MessageCursorPage {
    try await fetchCursorPage(
      target: .channel(radioId: RadioId(radioID), channelId: ChannelId(channelID)),
      cursor: cursor,
      newer: false,
      limit: limit
    )
  }

  public func fetchMessagesNewerThan(
    cursor: MessagePageCursor,
    radioID: UUID,
    contactID: UUID,
    limit: Int
  ) async throws -> MessageCursorPage {
    try await fetchCursorPage(
      target: .direct(radioId: RadioId(radioID), contactId: contactID.ffiBytes),
      cursor: cursor,
      newer: true,
      limit: limit
    )
  }

  public func fetchMessagesNewerThan(
    cursor: MessagePageCursor,
    radioID: UUID,
    channelID: UUID,
    limit: Int
  ) async throws -> MessageCursorPage {
    try await fetchCursorPage(
      target: .channel(radioId: RadioId(radioID), channelId: ChannelId(channelID)),
      cursor: cursor,
      newer: true,
      limit: limit
    )
  }

  private func fetchCursorPage(
    target: FfiConversationKey,
    cursor: MessagePageCursor,
    newer: Bool,
    limit: Int
  ) async throws -> MessageCursorPage {
    let direction: MessagePageDirection = newer ? .after : .before
    let page = try await fetchMessageWindowPage(
      target: target,
      direction: direction,
      cursor: cursor,
      offset: 0,
      limit: limit
    )
    return MessageCursorPage(
      messages: page.messages,
      hasMore: page.hasMore,
      boundaryCursor: newer ? page.newestCursor : page.oldestCursor
    )
  }

  private static func projectLastMessages(
    _ entries: [FfiLastMessagesEntry],
    into result: inout [UUID: [MessageDTO]]
  ) throws {
    for entry in entries {
      if let id = UUID(ffiBytes: entry.conversationId) {
        result[id] = try entry.messages.map(MessageDTO.init(ffi:))
      }
    }
  }

  private static func projectLastMessages(_ entries: [FfiLastMessagesEntry]) throws -> [UUID: [MessageDTO]] {
    var result: [UUID: [MessageDTO]] = [:]
    result.reserveCapacity(entries.count)
    try projectLastMessages(entries, into: &result)
    return result
  }

  public func fetchLastMessages(
    radioID: UUID,
    contactIDs: [UUID],
    channelIDs: [UUID] = [],
    limit: Int
  ) async throws -> [UUID: [MessageDTO]] {
    guard limit > 0, !contactIDs.isEmpty || !channelIDs.isEmpty else { return [:] }
    let ffiRadioID = RadioId(radioID)
    let rawContactIDs = contactIDs.map(\.ffiBytes)
    let ffiChannelIDs = channelIDs.map(ChannelId.init)
    let clampedLimit = UInt32(clamping: limit)

    return try await runRead { runtime in
      let entries = try runtime.fetchLastMessages(
        radioId: ffiRadioID,
        contactIds: rawContactIDs,
        channelIds: ffiChannelIDs,
        limit: clampedLimit
      )
      return try Self.projectLastMessages(entries)
    }
  }

  public func fetchLastChannelMessages(
    channels: [(radioID: UUID, id: UUID)],
    limit: Int
  ) async throws -> [UUID: [MessageDTO]] {
    guard limit > 0, !channels.isEmpty else { return [:] }
    var grouped: [UUID: [UUID]] = [:]
    for entry in channels {
      grouped[entry.radioID, default: []].append(entry.id)
    }
    var combined: [UUID: [MessageDTO]] = [:]
    for (radioID, ids) in grouped {
      let partial = try await fetchLastMessages(
        radioID: radioID,
        contactIDs: [],
        channelIDs: ids,
        limit: limit
      )
      combined.merge(partial) { first, _ in first }
    }
    return combined
  }

  public func fetchMessageRepeats(messageID: UUID) async throws -> [MessageRepeatDTO] {
    let rawID = messageID.ffiBytes
    return try await runRead { runtime in
      try runtime.fetchMessageRepeats(messageId: rawID).map(MessageRepeatDTO.init(ffi:))
    }
  }

  public func fetchReactions(
    for messageID: UUID,
    limit: Int = 100
  ) async throws -> [ReactionDTO] {
    guard limit > 0 else { return [] }
    let rawID = messageID.ffiBytes
    let clampedLimit = UInt32(clamping: limit)
    return try await runRead { runtime in
      try runtime.fetchReactions(messageId: rawID, limit: clampedLimit).map(ReactionDTO.init(ffi:))
    }
  }

  public func fetchReactionSummary(for messageID: UUID) async throws -> [ReactionSummaryItem] {
    let rawID = messageID.ffiBytes
    return try await runRead { runtime in
      try runtime.fetchReactionSummary(messageId: rawID).map(ReactionSummaryItem.init(ffi:))
    }
  }

  public func fetchActiveOutgoingReactions(radioID: UUID) async throws -> [ReactionDTO] {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchActiveOutgoingReactions(radioId: ffiRadioID).map(ReactionDTO.init(ffi:))
    }
  }

  public func reactionExists(messageID: UUID, senderName: String, emoji: String) async throws -> Bool {
    let rawID = messageID.ffiBytes
    return try await runRead { runtime in
      try runtime.reactionExists(messageId: rawID, senderName: senderName, emoji: emoji)
    }
  }

  public func markMentionSeen(messageID: UUID) async throws {
    try await applyPureMutation(.markMentionSeen(messageId: messageID.ffiBytes))
  }

  @discardableResult
  public func markMentionsSeen(contactID: UUID) async throws -> [UUID] {
    let rawContactID = contactID.ffiBytes
    return try await runWrite { runtime in
      try runtime.markMentionsSeen(target: .direct(contactId: rawContactID))
        .compactMap(UUID.init(ffiBytes:))
    }
  }

  @discardableResult
  public func markMentionsSeen(radioID: UUID, channelID: UUID) async throws -> [UUID] {
    let ffiRadioID = RadioId(radioID)
    let ffiChannelID = ChannelId(channelID)
    return try await runWrite { runtime in
      try runtime.markMentionsSeen(
        target: .channel(radioId: ffiRadioID, channelId: ffiChannelID)
      ).compactMap(UUID.init(ffiBytes:))
    }
  }

  public func deleteMessage(id: UUID) async throws {
    try await applyEngineMutation(.deleteMessage(messageId: id.ffiBytes))
  }

  public func hasPendingSend(messageID: UUID) async throws -> Bool {
    let rawID = messageID.ffiBytes
    return try await runRead { runtime in
      try runtime.hasPendingSend(messageId: rawID)
    }
  }

  public func stageDirectMessageRetry(
    messageID: UUID,
    contactID: UUID,
    existingText: String? = nil,
    isResend: Bool = false,
    isSingleAttempt: Bool = false
  ) async throws {
    let resolvedHost = try requireHost(isWrite: true)
    let refreshedText: String?
    do {
      if let existingText, MCOImageCodec.isMCOImageText(existingText) {
        refreshedText = try MCOImageCodec.refreshNonce(in: existingText)
      } else {
        refreshedText = nil
      }
      try await resolvedHost.dispatch(
        .stageDirectMessageRetry(
          messageId: messageID.ffiBytes,
          contactId: contactID.ffiBytes,
          isResend: isResend,
          isSingleAttempt: isSingleAttempt,
          refreshedText: refreshedText
        )
      )
    } catch let error as MCOImageCodecError {
      throw PersistenceStoreError.saveFailed(error.localizedDescription)
    } catch {
      throw RustErrorBridge.mapPersistenceError(error, isWrite: true)
    }
  }

  // MARK: - Rooms & Remote Admin Targets

  public func fetchRoomMembership(id: UUID) async throws -> RoomMembershipDTO? {
    let rawID = id.ffiBytes
    return try await runRead { runtime in
      try runtime.fetchRoomMemberships(query: .byId(roomMembershipId: rawID))
        .first
        .map(RoomMembershipDTO.init(ffi:))
    }
  }

  public func fetchRoomMembership(radioID: UUID, publicKey: Data) async throws -> RoomMembershipDTO? {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchRoomMemberships(
        query: .byPublicKey(radioId: ffiRadioID, publicKey: publicKey)
      ).first.map(RoomMembershipDTO.init(ffi:))
    }
  }

  public func fetchRoomMembership(
    radioID: UUID,
    publicKeyPrefix prefix: Data
  ) async throws -> RoomMembershipDTO? {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchRoomMemberships(
        query: .byPublicKeyPrefix(radioId: ffiRadioID, publicKeyPrefix: prefix)
      ).first.map(RoomMembershipDTO.init(ffi:))
    }
  }

  public func fetchRoomMemberships(
    radioID: UUID,
    connectedOnly: Bool = false
  ) async throws -> [RoomMembershipDTO] {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchRoomMemberships(
        query: .byRadio(radioId: ffiRadioID, connectedOnly: connectedOnly)
      ).map(RoomMembershipDTO.init(ffi:))
    }
  }

  public func fetchRemoteAdminTarget(id: UUID) async throws -> RemoteAdminTargetDTO? {
    let rawID = id.ffiBytes
    return try await runRead { runtime in
      try runtime.fetchRemoteAdminTargets(query: .byId(targetId: rawID))
        .first
        .map(RemoteAdminTargetDTO.init(ffi:))
    }
  }

  public func fetchRemoteAdminTarget(radioID: UUID, publicKey: Data) async throws -> RemoteAdminTargetDTO? {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchRemoteAdminTargets(
        query: .byPublicKey(radioId: ffiRadioID, publicKey: publicKey)
      ).first.map(RemoteAdminTargetDTO.init(ffi:))
    }
  }

  public func fetchRemoteAdminTarget(
    radioID: UUID,
    publicKeyPrefix prefix: Data
  ) async throws -> RemoteAdminTargetDTO? {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchRemoteAdminTargets(
        query: .byPublicKeyPrefix(radioId: ffiRadioID, publicKeyPrefix: prefix)
      ).first.map(RemoteAdminTargetDTO.init(ffi:))
    }
  }

  public func fetchRemoteAdminTargets(
    radioID: UUID,
    connectedOnly: Bool = false
  ) async throws -> [RemoteAdminTargetDTO] {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchRemoteAdminTargets(
        query: .byRadio(radioId: ffiRadioID, connectedOnly: connectedOnly)
      ).map(RemoteAdminTargetDTO.init(ffi:))
    }
  }

  @discardableResult
  public func updateRoomMembershipPreferences(
    sessionID: UUID,
    isPinned: Bool? = nil,
    notificationLevel: NotificationLevel? = nil
  ) async throws -> RoomMembershipDTO {
    let rawID = sessionID.ffiBytes
    let rawLevel = notificationLevel.map { UInt8(clamping: $0.rawValue) }
    guard let record = try await runWrite(notFoundError: PersistenceStoreError.remoteNodeSessionNotFound, { runtime in
      try runtime.updateRoomMembershipPreferencesReturning(
        roomMembershipId: rawID,
        isPinned: isPinned,
        notificationLevel: rawLevel
      )
    }) else {
      throw PersistenceStoreError.remoteNodeSessionNotFound
    }
    return try RoomMembershipDTO(ffi: record)
  }

  @discardableResult
  public func setSessionPinned(_ sessionID: UUID, isPinned: Bool) async throws -> RoomMembershipDTO {
    try await updateRoomMembershipPreferences(sessionID: sessionID, isPinned: isPinned)
  }

  @discardableResult
  public func setSessionNotificationLevel(_ sessionID: UUID, level: NotificationLevel) async throws -> RoomMembershipDTO {
    try await updateRoomMembershipPreferences(sessionID: sessionID, notificationLevel: level)
  }

  public func setRoomReadState(_ sessionID: UUID, isRead: Bool) async throws {
    try await applyPureMutation(
      .setConversationReadState(kind: .room, id: sessionID.ffiBytes, isRead: isRead),
      notFoundError: PersistenceStoreError.remoteNodeSessionNotFound
    )
  }

  public func resetRoomUnreadCount(_ sessionID: UUID) async throws {
    try await applyPureMutation(
      .clearConversationUnread(kind: .room, id: sessionID.ffiBytes)
    )
  }

  public func clearRoomConversation(sessionID: UUID) async throws {
    guard let membership = try await fetchRoomMembership(id: sessionID) else { return }
    try await clearRoomConversation(radioID: membership.radioID, sessionID: sessionID)
  }

  public func fetchRoomMessage(id: UUID) async throws -> RoomMessageDTO? {
    let rawID = id.ffiBytes
    return try await runRead { runtime in
      try runtime.fetchRoomMessageById(messageId: rawID).map(RoomMessageDTO.init(ffi:))
    }
  }

  public func fetchRoomMessageWindowPage(
    radioID: UUID,
    roomMembershipID: UUID,
    direction: MessagePageDirection = .before,
    cursor: RoomMessagePageCursor? = nil,
    offset: Int = 0,
    limit: Int
  ) async throws -> RoomMessageWindowPage {
    guard limit > 0 else {
      return RoomMessageWindowPage(messages: [], hasMore: false, oldestCursor: nil, newestCursor: nil)
    }
    let ffiRadioID = RadioId(radioID)
    let rawRoomMembershipID = roomMembershipID.ffiBytes
    let ffiDirection = direction.ffiValue
    let ffiCursor = cursor?.ffiValue
    let clampedOffset = UInt32(clamping: max(0, offset))
    let clampedLimit = UInt32(clamping: limit)
    return try await runCancellableRead { runtime, cancel in
      let page = try runtime.fetchRoomMessageWindowPage(
        radioId: ffiRadioID,
        roomMembershipId: rawRoomMembershipID,
        direction: ffiDirection,
        cursor: ffiCursor,
        offset: clampedOffset,
        limit: clampedLimit,
        cancel: cancel
      )
      return try RoomMessageWindowPage(ffi: page)
    }
  }

  public func fetchRoomMessages(
    radioID: UUID,
    roomMembershipID: UUID,
    limit: Int? = nil,
    offset: Int? = nil
  ) async throws -> [RoomMessageDTO] {
    if let limit, limit <= 0 { return [] }
    if limit == nil, offset == nil {
      return try await fetchRoomMessageWindowPage(
        radioID: radioID,
        roomMembershipID: roomMembershipID,
        direction: .before,
        cursor: nil,
        offset: 0,
        limit: Int(Int32.max)
      ).messages
    }
    let ffiRadioID = RadioId(radioID)
    let rawRoomMembershipID = roomMembershipID.ffiBytes
    let clampedLimit = limit.map { UInt32(clamping: $0) }
    let clampedOffset = offset.map { UInt32(clamping: max(0, $0)) }
    return try await runRead { runtime in
      try runtime.fetchRoomMessages(
        radioId: ffiRadioID,
        roomMembershipId: rawRoomMembershipID,
        limit: clampedLimit,
        offset: clampedOffset
      ).map(RoomMessageDTO.init(ffi:))
    }
  }

  // MARK: - Search

  public func searchDirectMessages(
    radioID: UUID,
    contactID: UUID,
    query: ChatSearchQuery,
    limit: Int = 200
  ) async throws -> [ConversationSearchHit] {
    try await searchConversationPage(
      radioID: radioID,
      target: .direct(contactID: contactID),
      query: query,
      cursor: nil,
      limit: limit
    ).hits
  }

  public func searchChannelMessages(
    radioID: UUID,
    channelID: UUID,
    query: ChatSearchQuery,
    limit: Int = 200
  ) async throws -> [ConversationSearchHit] {
    try await searchConversationPage(
      radioID: radioID,
      target: .channel(channelID: channelID),
      query: query,
      cursor: nil,
      limit: limit
    ).hits
  }

  public func searchRoomMessages(
    radioID: UUID,
    sessionID: UUID,
    query: ChatSearchQuery,
    limit: Int = 200
  ) async throws -> [ConversationSearchHit] {
    try await searchConversationPage(
      radioID: radioID,
      target: .room(roomMembershipID: sessionID),
      query: query,
      cursor: nil,
      limit: limit
    ).hits
  }

  public func searchConversationPage(
    radioID: UUID,
    target: ConversationTarget,
    query: ChatSearchQuery,
    cursor: MessageSearchCursor? = nil,
    limit: Int = 200
  ) async throws -> ConversationSearchPage {
    guard !query.isEmpty, limit > 0 else {
      return ConversationSearchPage(hits: [], nextCursor: nil, hasMore: false)
    }
    let ffiRadioID = RadioId(radioID)
    let ffiTarget = target.ffiValue
    let filter = FfiMessageSearchFilter(
      rawQuery: query.tokens.joined(separator: " "),
      locale: Locale.current.identifier
    )
    let ffiCursor = cursor?.ffiValue
    let fetchLimit = UInt32(clamping: limit)

    let page = try await runCancellableRead { runtime, cancel in
      try runtime.searchConversationPage(
        radioId: ffiRadioID,
        target: ffiTarget,
        query: filter,
        cursor: ffiCursor,
        limit: fetchLimit,
        cancel: cancel
      )
    }

    return try RustSearchProjections.projectConversationPage(ffi: page, limit: limit)
  }

  public func searchGlobalMessagesPage(
    radioID: UUID?,
    query: ChatSearchQuery,
    includeDirect: Bool = true,
    includeChannels: Bool = true,
    includeRooms: Bool = true,
    cursor: MessageSearchCursor? = nil,
    limit: Int = 200
  ) async throws -> GlobalMessageSearchPage {
    guard !query.isEmpty, limit > 0, includeDirect || includeChannels || includeRooms else {
      return GlobalMessageSearchPage(hits: [], nextCursor: nil, hasMore: false)
    }
    let ffiRadioID = radioID.map(RadioId.init)
    let scope = FfiGlobalSearchScope(
      includeDirect: includeDirect,
      includeChannels: includeChannels,
      includeRooms: includeRooms
    )
    let filter = FfiMessageSearchFilter(
      rawQuery: query.tokens.joined(separator: " "),
      locale: Locale.current.identifier,
      scope: scope
    )
    let ffiCursor = cursor?.ffiValue
    let fetchLimit = UInt32(clamping: limit)

    let page = try await runCancellableRead { runtime, cancel in
      try runtime.searchGlobalMessagesPage(
        radioId: ffiRadioID,
        query: filter,
        cursor: ffiCursor,
        limit: fetchLimit,
        cancel: cancel
      )
    }

    return try RustSearchProjections.projectGlobalPage(ffi: page, limit: limit)
  }

  public func searchAllMessages(
    radioID: UUID,
    query: ChatSearchQuery,
    includeDirect: Bool = true,
    includeChannels: Bool = true,
    includeRooms: Bool = true,
    limit: Int = 200
  ) async throws -> [GlobalMessageSearchHit] {
    try await searchGlobalMessagesPage(
      radioID: radioID,
      query: query,
      includeDirect: includeDirect,
      includeChannels: includeChannels,
      includeRooms: includeRooms,
      cursor: nil,
      limit: limit
    ).hits
  }

  // MARK: - Discovered Nodes

  public func fetchDiscoveredNodes(radioID: UUID) async throws -> [DiscoveredNodeDTO] {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchDiscoveredNodes(radioId: ffiRadioID).map(DiscoveredNodeDTO.init(ffi:))
    }
  }

  public func deleteDiscoveredNode(radioID: UUID, publicKey: Data) async throws {
    try await applyPureMutation(
      .deleteDiscoveredNode(radioId: RadioId(radioID), publicKey: publicKey)
    )
  }

  public func clearDiscoveredNodes(radioID: UUID) async throws {
    try await applyPureMutation(.clearDiscoveredNodes(radioId: RadioId(radioID)))
  }

  // MARK: - Saved Trace Paths

  public func fetchSavedTracePaths(radioID: UUID) async throws -> [SavedTracePathDTO] {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchSavedTracePaths(query: .byRadio(radioId: ffiRadioID))
        .map(SavedTracePathDTO.init(ffi:))
    }
  }

  public func fetchSavedTracePath(id: UUID) async throws -> SavedTracePathDTO? {
    let rawID = id.ffiBytes
    return try await runRead { runtime in
      try runtime.fetchSavedTracePaths(query: .byId(id: rawID))
        .first
        .map(SavedTracePathDTO.init(ffi:))
    }
  }

  @discardableResult
  public func createSavedTracePath(
    id: UUID = UUID(),
    radioID: UUID,
    name: String,
    pathBytes: Data,
    hashWidth: TraceHashWidth = .oneByte,
    isAutoReturn: Bool = false,
    createdDate: Date = .now,
    initialRun: TracePathRunDTO? = nil
  ) async throws -> SavedTracePathDTO {
    try await applyPureMutation(
      .createSavedTracePath(
        id: id.ffiBytes,
        radioId: RadioId(radioID),
        name: name,
        pathBytes: pathBytes,
        hashWidth: hashWidth.ffiValue,
        isAutoReturn: isAutoReturn,
        createdDate: createdDate.timeIntervalSince1970,
        initialRun: initialRun?.ffiValue
      )
    )
    guard let fetched = try await fetchSavedTracePath(id: id) else {
      throw PersistenceStoreError.saveFailed("Saved trace path \(id.uuidString) missing after create.")
    }
    return fetched
  }

  public func updateSavedTracePathName(id: UUID, name: String) async throws {
    try await applyPureMutation(
      .renameSavedTracePath(savedPathId: id.ffiBytes, name: name)
    )
  }

  public func deleteSavedTracePath(id: UUID) async throws {
    try await applyPureMutation(.deleteSavedTracePath(savedPathId: id.ffiBytes))
  }

  public func appendTracePathRun(pathID: UUID, run: TracePathRunDTO) async throws {
    try await applyPureMutation(
      .appendTracePathRun(savedPathId: pathID.ffiBytes, run: run.ffiValue)
    )
  }

  // MARK: - Node Status Snapshots

  public func fetchLatestNodeStatusSnapshot(nodePublicKey: Data) async throws -> NodeStatusSnapshotDTO? {
    try await runRead { runtime in
      try runtime.fetchNodeStatusSnapshots(query: .latest(publicKey: nodePublicKey))
        .first
        .map(NodeStatusSnapshotDTO.init(ffi:))
    }
  }

  public func fetchLatestNodeStatusSnapshotByKind(
    nodePublicKey: Data,
    sampleKind: SnapshotSampleKind
  ) async throws -> NodeStatusSnapshotDTO? {
    let ffiKind = sampleKind.ffiValue
    return try await runRead { runtime in
      try runtime.fetchLatestNodeStatusSnapshotByKind(
        nodePublicKey: nodePublicKey,
        sampleKind: ffiKind
      ).map(NodeStatusSnapshotDTO.init(ffi:))
    }
  }

  public func fetchNodeStatusSnapshotHistory(
    nodePublicKey: Data,
    since: Date? = nil
  ) async throws -> NodeStatusSnapshotHistory {
    let sinceEpoch = since?.timeIntervalSince1970
    return try await runRead { runtime in
      try NodeStatusSnapshotHistory(
        ffi: runtime.fetchNodeStatusSnapshotHistory(
          nodePublicKey: nodePublicKey,
          sinceSecs: sinceEpoch
        )
      )
    }
  }

  public func fetchNodeStatusSnapshots(
    nodePublicKey: Data,
    since: Date? = nil
  ) async throws -> [NodeStatusSnapshotDTO] {
    try await fetchNodeStatusSnapshotHistory(nodePublicKey: nodePublicKey, since: since).snapshots
  }

  public func fetchSelfTelemetrySnapshots(
    radioID: UUID,
    nodePublicKey: Data
  ) async throws -> [NodeStatusSnapshotDTO] {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try runtime.fetchNodeStatusSnapshots(
        query: .selfTelemetry(radioId: ffiRadioID, publicKey: nodePublicKey)
      ).map(NodeStatusSnapshotDTO.init(ffi:))
    }
  }

  public func fetchPreviousStatusSnapshot(
    nodePublicKey: Data,
    before: Date
  ) async throws -> NodeStatusSnapshotDTO? {
    let beforeEpoch = before.timeIntervalSince1970
    return try await runRead { runtime in
      try runtime.fetchNodeStatusSnapshots(
        query: .statusBaseline(publicKey: nodePublicKey, nowSecs: beforeEpoch)
      ).first.map(NodeStatusSnapshotDTO.init(ffi:))
    }
  }

  public func fetchNeighborBaseline(
    nodePublicKey: Data,
    now: Date = .now
  ) async throws -> (previous: NodeStatusSnapshotDTO?, seenPrefixes: Set<Data>) {
    let nowEpoch = now.timeIntervalSince1970
    return try await runRead { runtime in
      let baseline = try RustNeighborBaseline(
        ffi: runtime.fetchNeighborBaseline(publicKey: nodePublicKey, nowSecs: nowEpoch)
      )
      return (baseline.previousSnapshot, baseline.seenPrefixes)
    }
  }

  public func fetchLatestBatterySnapshots(
    nodePublicKeys: [Data]
  ) async throws -> [Data: NodeStatusSnapshotDTO] {
    try await fetchBatterySnapshots(nodePublicKeys: nodePublicKeys, telemetryOnly: false)
  }

  public func fetchLatestTelemetryBatterySnapshots(
    nodePublicKeys: [Data]
  ) async throws -> [Data: NodeStatusSnapshotDTO] {
    try await fetchBatterySnapshots(nodePublicKeys: nodePublicKeys, telemetryOnly: true)
  }

  private func fetchBatterySnapshots(
    nodePublicKeys: [Data],
    telemetryOnly: Bool
  ) async throws -> [Data: NodeStatusSnapshotDTO] {
    guard !nodePublicKeys.isEmpty else { return [:] }
    return try await runRead { runtime in
      let rows = try runtime.fetchLatestBatterySnapshots(
        publicKeys: nodePublicKeys,
        telemetryOnly: telemetryOnly
      )
      var result: [Data: NodeStatusSnapshotDTO] = [:]
      result.reserveCapacity(rows.count)
      for row in rows {
        result[row.nodePublicKey] = try NodeStatusSnapshotDTO(ffi: row)
      }
      return result
    }
  }

  public func recordSelfTelemetrySnapshot(
    radioID: UUID,
    nodePublicKey: Data,
    telemetry: [TelemetrySnapshotEntry]?,
    location: NodeLocationFix?,
    capturedAt: Date? = nil
  ) async throws {
    let ffiPublicKey: PublicKey
    do {
      ffiPublicKey = try PublicKey(data: nodePublicKey)
    } catch {
      throw PersistenceStoreError.invalidData
    }
    let resolvedCapturedAt = capturedAt?.timeIntervalSince1970 ?? Double(clock.unixSeconds())
    try await applyPureMutation(
      .recordSelfTelemetrySnapshot(
        radioId: RadioId(radioID),
        nodePublicKey: ffiPublicKey,
        telemetry: telemetry?.map(\.ffiValue),
        latitude: location?.latitude,
        longitude: location?.longitude,
        altitude: location?.altitude,
        capturedAt: resolvedCapturedAt
      )
    )
  }

  public func deleteOldNodeStatusSnapshots(olderThan date: Date) async throws {
    try await applyPureMutation(
      .pruneNodeStatusSnapshots(olderThan: date.timeIntervalSince1970)
    )
  }

  // MARK: - RX Log, Debug Log & Link Previews

  public func fetchRxLogEntries(
    radioID: UUID,
    limit: Int = 500,
    offset: Int = 0
  ) async throws -> [RxLogEntryDTO] {
    guard limit > 0 else { return [] }
    let ffiRadioID = RadioId(radioID)
    let clampedLimit = UInt32(clamping: limit)
    let clampedOffset = UInt32(clamping: max(0, offset))
    return try await runRead { runtime in
      try runtime.fetchRxLogEntries(radioId: ffiRadioID, limit: clampedLimit, offset: clampedOffset)
        .map(RxLogEntryDTO.init(ffi:))
    }
  }

  public func clearRxLogEntries(radioID: UUID) async throws {
    try await applyPureMutation(.clearRxLogEntries(radioId: RadioId(radioID)))
  }

  public func saveDebugLogEntries(_ dtos: [DebugLogEntryDTO]) async throws {
    guard !dtos.isEmpty else { return }
    try await applyPureMutation(
      .saveDebugLogEntries(entries: dtos.map(\.ffiValue))
    )
  }

  public func fetchDebugLogEntries(since date: Date, limit: Int) async throws -> [DebugLogEntryDTO] {
    guard limit > 0 else { return [] }
    let sinceEpoch = date.timeIntervalSince1970
    let clampedLimit = UInt32(clamping: limit)
    return try await runRead { runtime in
      try runtime.fetchDebugLogEntries(sinceSecs: sinceEpoch, limit: clampedLimit)
        .map(DebugLogEntryDTO.init(ffi:))
    }
  }

  public func countDebugLogEntries() async throws -> Int {
    try await runRead { runtime in
      try Int(runtime.countDebugLogEntries())
    }
  }

  public func pruneDebugLogEntries(olderThan cutoff: Date, keepCount: Int) async throws {
    try await applyPureMutation(
      .pruneDebugLogEntries(
        olderThan: cutoff.timeIntervalSince1970,
        maxRows: UInt32(clamping: max(0, keepCount))
      )
    )
  }

  public func clearDebugLogEntries() async throws {
    try await applyPureMutation(.clearDebugLogEntries)
    attachedHost?.clearDiagnosticsLogRing()
  }

  public func fetchLinkPreview(url: String) async throws -> LinkPreviewDataDTO? {
    try await runRead { runtime in
      try runtime.fetchLinkPreview(url: url).map(LinkPreviewDataDTO.init(ffi:))
    }
  }

  public func saveLinkPreview(_ dto: LinkPreviewDataDTO) async throws {
    try await applyPureMutation(.saveLinkPreview(preview: dto.ffiValue))
  }

  public func pruneLinkPreviews(olderThan: TimeInterval, maxRows: Int) async throws {
    try await applyPureMutation(
      .pruneLinkPreviews(
        olderThan: olderThan,
        maxRows: UInt32(clamping: max(0, maxRows))
      )
    )
  }

  public func clearLinkPreviews() async throws {
    try await applyPureMutation(.clearLinkPreviews)
  }

  // MARK: - Unread Counts & Failed Sends

  public func getTotalUnreadCounts(
    radioID: UUID
  ) async throws -> (contacts: Int, channels: Int, rooms: Int) {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      let counts = try runtime.getTotalUnreadCounts(radioId: ffiRadioID)
      return (
        contacts: Int(counts.contacts),
        channels: Int(counts.channels),
        rooms: Int(counts.rooms)
      )
    }
  }

  public func getUnreadCount(contactID: UUID) async throws -> Int {
    let contact = try await fetchContact(id: contactID)
    return contact?.unreadCount ?? 0
  }

  public func getChannelUnreadCount(channelID: UUID) async throws -> Int {
    let channel = try await fetchChannel(id: channelID)
    return channel?.unreadCount ?? 0
  }

  public func fetchFailedSendConversationKeys(
    radioID: UUID
  ) async throws -> FailedSendConversationKeys {
    let ffiRadioID = RadioId(radioID)
    return try await runRead { runtime in
      try FailedSendConversationKeys(ffi: runtime.fetchFailedSendConversationKeys(radioId: ffiRadioID))
    }
  }

  public func markFailedSendsSeen(contactID: UUID) async throws {
    try await applyPureMutation(
      .markFailedSendsSeen(target: .direct(contactId: contactID.ffiBytes))
    )
  }

  public func markFailedSendsSeen(radioID: UUID, channelID: UUID) async throws {
    try await applyPureMutation(
      .markFailedSendsSeen(
        target: .channel(radioId: RadioId(radioID), channelId: ChannelId(channelID))
      )
    )
  }

  public func markFailedSendsSeen(roomMembershipID: UUID) async throws {
    try await applyPureMutation(
      .markFailedSendsSeen(target: .room(roomMembershipId: roomMembershipID.ffiBytes))
    )
  }

  // MARK: - Text Rules & Recently Blocked

  public var textRulesPreference: TextRulesPreference? {
    textRulesBox.withLock(\.preference)
  }

  public var isTextRulesLoading: Bool {
    textRulesBox.withLock(\.isLoading)
  }

  public func setTextRulesObserver(_ observer: (@Sendable () -> Void)?) {
    textRulesBox.withLock { $0.onChange = observer }
    observer?()
  }

  public func fetchTextRules() async throws -> [TextRulesPreference.Rule] {
    try await runRead { runtime in
      try runtime.fetchTextRules().map(TextRulesPreference.Rule.init(ffi:))
    }
  }

  public func fetchTextRulesPreference() async throws -> TextRulesPreference {
    try await runRead { runtime in
      try TextRulesPreference(ffi: runtime.fetchTextRulesPreference())
    }
  }

  @discardableResult
  public func upsertTextRule(_ rule: TextRulesPreference.Rule) async throws -> Bool {
    let ffiRule = rule.ffiValue
    let (changed, refreshed): (Bool, TextRulesPreference?) = try await runWrite { runtime in
      let changed = try runtime.upsertTextRule(rule: ffiRule)
      guard changed else { return (false, nil) }
      return try (true, TextRulesPreference(ffi: runtime.fetchTextRulesPreference()))
    }
    if let refreshed {
      publishTextRulesPreference(refreshed)
    }
    return changed
  }

  @discardableResult
  public func deleteTextRule(id: UUID) async throws -> Bool {
    let rawID = id.ffiBytes
    let (changed, refreshed): (Bool, TextRulesPreference?) = try await runWrite { runtime in
      let changed = try runtime.deleteTextRule(id: rawID)
      guard changed else { return (false, nil) }
      return try (true, TextRulesPreference(ffi: runtime.fetchTextRulesPreference()))
    }
    if let refreshed {
      publishTextRulesPreference(refreshed)
    }
    return changed
  }

  public func replaceTextRules(_ rules: [TextRulesPreference.Rule]) async throws {
    guard rules.allSatisfy(\.isValid), Set(rules.map(\.id)).count == rules.count else {
      throw PersistenceStoreError.invalidData
    }
    let ffiRules = rules.map(\.ffiValue)
    let refreshed: TextRulesPreference = try await runWrite { runtime in
      try runtime.replaceTextRules(rules: ffiRules)
      return try TextRulesPreference(ffi: runtime.fetchTextRulesPreference())
    }
    publishTextRulesPreference(refreshed)
  }

  public func setTextRulesSelection(
    _ selection: TextRulesPreference.Selection,
    for kind: TextRulesPreference.Kind
  ) async throws {
    let ffiKind = kind.ffiValue
    let ffiSelection = selection.ffiValue
    let refreshed: TextRulesPreference = try await runWrite { runtime in
      try runtime.setTextRulesSelection(kind: ffiKind, selection: ffiSelection)
      return try TextRulesPreference(ffi: runtime.fetchTextRulesPreference())
    }
    publishTextRulesPreference(refreshed)
  }

  @discardableResult
  public func setConversationTextRulesOverride(
    kind: TextRulesPreference.Kind,
    key: TextRulesPreference.Key,
    enabled: Bool?
  ) async throws -> Bool {
    let ffiKind = kind.ffiValue
    let ffiKey = key.ffiValue
    let (changed, refreshed): (Bool, TextRulesPreference?) = try await runWrite { runtime in
      let changed = try runtime.setConversationTextRulesOverride(
        kind: ffiKind,
        key: ffiKey,
        enabled: enabled
      )
      guard changed else { return (false, nil) }
      return try (true, TextRulesPreference(ffi: runtime.fetchTextRulesPreference()))
    }
    if let refreshed {
      publishTextRulesPreference(refreshed)
    }
    return changed
  }

  public func saveTextRulesPreference(_ preference: TextRulesPreference) async throws {
    guard preference.isValid else {
      throw PersistenceStoreError.invalidData
    }
    let ffiPreference = preference.ffiValue
    let refreshed: TextRulesPreference = try await runWrite { runtime in
      try runtime.saveTextRulesPreference(preference: ffiPreference)
      return try TextRulesPreference(ffi: runtime.fetchTextRulesPreference())
    }
    publishTextRulesPreference(refreshed)
  }

  public func loadTextRules() async {
    let loaded: TextRulesPreference?
    do {
      loaded = try await fetchTextRulesPreference()
    } catch {
      loaded = nil
      logger.error("Could not load Text Rules: \(error.localizedDescription)")
    }
    let observer = textRulesBox.withLock { state -> (@Sendable () -> Void)? in
      state.preference = loaded
      state.isLoading = false
      return state.onChange
    }
    observer?()
  }

  public func retryTextRulesLoad() async {
    let shouldRetry = textRulesBox.withLock { state -> (Bool, (@Sendable () -> Void)?) in
      guard !state.isLoading, state.preference == nil else { return (false, nil) }
      state.isLoading = true
      return (true, state.onChange)
    }
    guard shouldRetry.0 else { return }
    shouldRetry.1?()
    await loadTextRules()
  }

  public func updateTextRules(_ update: @Sendable @escaping (inout TextRulesPreference) -> Void) async throws {
    let (isLoading, cached) = textRulesBox.withLock { ($0.isLoading, $0.preference) }
    guard !isLoading, cached != nil else {
      throw PersistenceStoreError.fetchFailed("Text Rules are not loaded.")
    }
    let refreshed: TextRulesPreference? = try await runWrite { runtime in
      let current = try TextRulesPreference(ffi: runtime.fetchTextRulesPreference())
      var updated = current
      update(&updated)
      guard updated.isValid else {
        throw PersistenceStoreError.invalidData
      }
      guard updated != current else { return nil }
      try runtime.saveTextRulesPreference(preference: updated.ffiValue)
      return try TextRulesPreference(ffi: runtime.fetchTextRulesPreference())
    }
    if let refreshed {
      publishTextRulesPreference(refreshed)
    }
  }

  private func publishTextRulesPreference(_ preference: TextRulesPreference) {
    let observer = textRulesBox.withLock { state -> (@Sendable () -> Void)? in
      state.preference = preference
      state.isLoading = false
      return state.onChange
    }
    observer?()
  }

  public func textRulesConversations(
    kind: TextRulesPreference.Kind? = nil
  ) async throws -> [TextRulesPreference.Conversation] {
    let ffiKind = kind?.ffiValue
    return try await runRead { runtime in
      try runtime.fetchTextRulesConversations(kind: ffiKind)
        .compactMap(TextRulesPreference.Conversation.init(ffi:))
        .sorted {
          if $0.name != $1.name {
            return $0.name.localizedStandardCompare($1.name) == .orderedAscending
          }
          return $0.radioName.localizedStandardCompare($1.radioName) == .orderedAscending
        }
    }
  }

  public func recentlyBlockedUpdates() -> AsyncStream<Void> {
    let epochsStream = dirtyEpochUpdates()
    return AsyncStream(bufferingPolicy: .bufferingNewest(1)) { continuation in
      let task = Task {
        var lastSettingsEpoch: UInt64?
        for await epochs in epochsStream {
          if let previous = lastSettingsEpoch, epochs.settings != previous {
            continuation.yield(())
          }
          lastSettingsEpoch = epochs.settings
        }
        continuation.finish()
      }
      continuation.onTermination = { _ in
        task.cancel()
      }
    }
  }

  public func recentlyBlockedMessages() async throws -> [RecentlyBlockedMessageDTO] {
    try await runRead { runtime in
      try runtime.fetchRecentlyBlockedMessages()
        .compactMap(RecentlyBlockedMessageDTO.init(ffi:))
    }
  }

  public func recentlyBlockedCount() async throws -> Int {
    try await runRead { runtime in
      try Int(runtime.countRecentlyBlockedMessages())
    }
  }
}
