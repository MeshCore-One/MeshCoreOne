import Foundation
internal import MC1FFIBindings
import Synchronization

public enum PersistenceStoreError: Error, Sendable, Equatable, LocalizedError {
  case deviceNotFound
  case contactNotFound
  case messageNotFound
  case channelNotFound
  case remoteNodeSessionNotFound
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
    case let .saveFailed(msg): "Failed to save: \(msg)"
    case let .fetchFailed(msg): "Failed to fetch: \(msg)"
    case .invalidData: "Invalid data."
    }
  }
}

public final class RustDataStore: DebugLogPersisting, Sendable {
  public static let maxDiscoveredNodes = 1000
  public static let recentlyBlockedRetentionLimit = 100

  private final class HostRef: Sendable {
    private let box: Mutex<RustRuntimeHost?>
    private let pendingEpochWaiters = Mutex<[UUID: CheckedContinuation<RustRuntimeHost?, Never>]>([:])

    init(_ initial: RustRuntimeHost?) {
      box = Mutex(initial)
    }

    var current: RustRuntimeHost? {
      box.withLock { $0 }
    }

    func bind(_ newHost: RustRuntimeHost) {
      box.withLock { $0 = newHost }
      let waiters = pendingEpochWaiters.withLock { dict -> [CheckedContinuation<RustRuntimeHost?, Never>] in
        let values = Array(dict.values)
        dict.removeAll()
        return values
      }
      for waiter in waiters {
        waiter.resume(returning: newHost)
      }
    }

    func require(isWrite: Bool = false) throws -> RustRuntimeHost {
      guard let resolved = box.withLock({ $0 }) else {
        throw isWrite
          ? PersistenceStoreError.saveFailed("Storage runtime is not initialized.")
          : PersistenceStoreError.fetchFailed("Storage runtime is not initialized.")
      }
      return resolved
    }

    var clock: any RustBridgeClock {
      box.withLock { $0 }?.clock ?? SystemRustBridgeClock()
    }

    var dirtyEpochs: RustRuntimeHost.DirtyScopeEpochs {
      box.withLock { $0 }?.dirtyEpochs ?? RustRuntimeHost.DirtyScopeEpochs()
    }

    func dirtyEpochUpdates() -> AsyncStream<RustRuntimeHost.DirtyScopeEpochs> {
      if let resolved = box.withLock({ $0 }) {
        return resolved.dirtyEpochUpdates()
      }
      return AsyncStream(bufferingPolicy: .bufferingNewest(1)) { continuation in
        let waiterID = UUID()
        let relay = Task { [weak self] in
          guard let self else {
            continuation.finish()
            return
          }
          let boundHost = await self.waitForHost(id: waiterID)
          guard let boundHost, !Task.isCancelled else {
            continuation.finish()
            return
          }
          for await epochs in boundHost.dirtyEpochUpdates() {
            guard !Task.isCancelled else { break }
            continuation.yield(epochs)
          }
          continuation.finish()
        }
        continuation.onTermination = { [weak self] _ in
          relay.cancel()
          self?.cancelHostWaiter(id: waiterID)
        }
      }
    }

    private func waitForHost(id: UUID) async -> RustRuntimeHost? {
      await withCheckedContinuation { continuation in
        if let existing = box.withLock({ $0 }) {
          continuation.resume(returning: existing)
          return
        }
        pendingEpochWaiters.withLock { $0[id] = continuation }
        if let raced = box.withLock({ $0 }),
           let claimed = pendingEpochWaiters.withLock({ $0.removeValue(forKey: id) }) {
          claimed.resume(returning: raced)
        }
      }
    }

    private func cancelHostWaiter(id: UUID) {
      let removed = pendingEpochWaiters.withLock { $0.removeValue(forKey: id) }
      removed?.resume(returning: nil)
    }

    func runRead<T: Sendable>(
      _ body: @escaping @Sendable (Mc1Runtime) throws -> T
    ) async throws -> T {
      do {
        return try await require(isWrite: false).runRead(body)
      } catch {
        throw RustErrorBridge.mapPersistenceError(error, isWrite: false)
      }
    }

    func runCancellableRead<T: Sendable>(
      _ body: @escaping @Sendable (Mc1Runtime, FfiCancelToken) throws -> T
    ) async throws -> T {
      do {
        return try await require(isWrite: false).runCancellableRead(body)
      } catch {
        throw RustErrorBridge.mapPersistenceError(error, isWrite: false)
      }
    }

    func runWrite<T: Sendable>(
      notFoundError: (any Error)? = nil,
      _ body: @escaping @Sendable (Mc1Runtime) throws -> T
    ) async throws -> T {
      do {
        return try await require(isWrite: true).runWrite(body)
      } catch {
        throw RustErrorBridge.mapPersistenceError(error, isWrite: true, notFoundError: notFoundError)
      }
    }

    func applyMutation(_ mutation: FfiStoreMutation, notFoundError: (any Error)? = nil) async throws {
      do {
        try await require(isWrite: true).applyMutation(mutation)
      } catch {
        throw RustErrorBridge.mapPersistenceError(error, isWrite: true, notFoundError: notFoundError)
      }
    }
  }

  private let host: HostRef

  public init(host: RustRuntimeHost? = nil) {
    self.host = HostRef(host)
  }

  public var attachedHost: RustRuntimeHost? {
    host.current
  }

  public func bindHost(_ runtimeHost: RustRuntimeHost) {
    host.bind(runtimeHost)
  }

  func requireHost() throws -> RustRuntimeHost {
    try host.require()
  }

  public func backupService() throws -> RustBackupService {
    try RustBackupService(host: requireHost())
  }

  public var dirtyEpochs: RustRuntimeHost.DirtyScopeEpochs {
    host.dirtyEpochs
  }

  public func dirtyEpochUpdates() -> AsyncStream<RustRuntimeHost.DirtyScopeEpochs> {
    host.dirtyEpochUpdates()
  }

  // MARK: - Devices

  public func fetchDevices() async throws -> [DeviceDTO] {
    try await host.runRead { runtime in
      try runtime.fetchDevices().map(DeviceDTO.init(ffi:))
    }
  }

  public func fetchDevice(id: UUID) async throws -> DeviceDTO? {
    let rawID = id.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchDevice(query: .byId(id: rawID)).map(DeviceDTO.init(ffi:))
    }
  }

  public func fetchDevice(radioID: UUID) async throws -> DeviceDTO? {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchDevice(query: .byRadioId(radioId: rawRadioID)).map(DeviceDTO.init(ffi:))
    }
  }

  public func fetchDevice(publicKey: Data) async throws -> DeviceDTO? {
    let matches = try await fetchDevices(publicKey: publicKey)
    return matches.first
  }

  public func fetchDevices(publicKey: Data) async throws -> [DeviceDTO] {
    try await host.runRead { runtime in
      try runtime.fetchDevices()
        .filter { $0.publicKey == publicKey }
        .map(DeviceDTO.init(ffi:))
    }
  }

  public func fetchActiveDevice() async throws -> DeviceDTO? {
    try await host.runRead { runtime in
      try runtime.fetchDevice(query: .active).map(DeviceDTO.init(ffi:))
    }
  }

  public func updateDeviceOCVSettings(
    id: UUID,
    preset: String,
    customArray: String?
  ) async throws -> DeviceDTO? {
    try await host.applyMutation(
      .updateDeviceOcv(deviceId: id.ffiBytes, preset: preset, customArray: customArray)
    )
    return try await fetchDevice(id: id)
  }

  public func updateDevicePreRepeatParams(
    id: UUID,
    frequency: UInt32?,
    bandwidth: UInt32?,
    spreadingFactor: UInt8?,
    codingRate: UInt8?
  ) async throws {
    try await host.applyMutation(
      .updateDevicePreRepeatParams(
        deviceId: id.ffiBytes,
        frequency: frequency,
        bandwidth: bandwidth,
        spreadingFactor: spreadingFactor,
        codingRate: codingRate
      )
    )
  }

  public func addDeviceKnownRegion(radioID: UUID, region: String) async throws {
    try await host.applyMutation(
      .addKnownRegion(radioId: radioID.ffiBytes, region: region)
    )
  }

  public func removeDeviceKnownRegion(radioID: UUID, region: String) async throws {
    try await host.applyMutation(
      .removeKnownRegion(radioId: radioID.ffiBytes, region: region)
    )
  }

  public func demoteDeviceToGhost(id: UUID) async throws {
    try await host.applyMutation(.demoteDeviceToGhost(deviceId: id.ffiBytes))
  }

  public func deleteDevice(id: UUID) async throws {
    try await host.applyMutation(.deleteDevice(deviceId: id.ffiBytes))
  }

  public func removeBluetoothMethod(peripheralID: UUID) async throws -> DeviceDTO? {
    let rawID = peripheralID.ffiBytes
    return try await host.runWrite { runtime in
      try runtime.removeBluetoothMethod(peripheralId: rawID).map(DeviceDTO.init(ffi:))
    }
  }

  public func fetchPendingRadioErases() async throws -> [PendingRadioEraseDTO] {
    try await host.runRead { runtime in
      try runtime.fetchPendingRadioErases().compactMap(PendingRadioEraseDTO.init(ffi:))
    }
  }

  // MARK: - Contacts & Avatars

  public func fetchContacts(radioID: UUID) async throws -> [ContactDTO] {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchContacts(radioId: rawRadioID, filter: .all).map(ContactDTO.init(ffi:))
    }
  }

  public func fetchConversations(radioID: UUID) async throws -> [ContactDTO] {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchContacts(radioId: rawRadioID, filter: .conversations).map(ContactDTO.init(ffi:))
    }
  }

  public func fetchBlockedContacts(radioID: UUID) async throws -> [ContactDTO] {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchContacts(radioId: rawRadioID, filter: .blocked).map(ContactDTO.init(ffi:))
    }
  }

  public func fetchContactIDs(radioID: UUID) async throws -> Set<UUID> {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try Set(runtime.fetchContactIds(radioId: rawRadioID).compactMap(UUID.init(ffiBytes:)))
    }
  }

  public func fetchContact(id: UUID) async throws -> ContactDTO? {
    let rawID = id.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchContact(query: .byId(radioId: nil, contactId: rawID)).map(ContactDTO.init(ffi:))
    }
  }

  public func fetchContact(radioID: UUID, id: UUID) async throws -> ContactDTO? {
    let rawRadioID = radioID.ffiBytes
    let rawID = id.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchContact(query: .byId(radioId: rawRadioID, contactId: rawID)).map(ContactDTO.init(ffi:))
    }
  }

  public func fetchContact(radioID: UUID, publicKey: Data) async throws -> ContactDTO? {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchContact(query: .byPublicKey(radioId: rawRadioID, publicKey: publicKey))
        .map(ContactDTO.init(ffi:))
    }
  }

  public func fetchContact(radioID: UUID, publicKeyPrefix: Data) async throws -> ContactDTO? {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchContact(query: .byPublicKeyPrefix(radioId: rawRadioID, publicKeyPrefix: publicKeyPrefix))
        .map(ContactDTO.init(ffi:))
    }
  }

  public func fetchContactAvatars(publicKeys: [Data]) async throws -> [Data: Data] {
    let uniqueKeys = Array(Set(publicKeys.filter { !$0.isEmpty }))
    guard !uniqueKeys.isEmpty else { return [:] }
    return try await host.runRead { runtime in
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

  public func hydrateAvatar(for contact: ContactDTO) async throws -> ContactDTO {
    guard contact.hasAvatar, contact.avatarImageData == nil else { return contact }
    guard let data = try await fetchContactAvatar(publicKey: contact.publicKey) else {
      return contact
    }
    return contact.with(avatarImageData: data)
  }

  @discardableResult
  public func updateContactAvatar(contactID: UUID, imageData: Data?) async throws -> ContactDTO {
    let normalized = (imageData?.isEmpty == true) ? nil : imageData
    let updatedAt = Double(host.clock.unixSeconds())
    try await host.applyMutation(
      .updateContactAvatar(
        contactId: contactID.ffiBytes,
        imageData: normalized,
        updatedAt: updatedAt
      ),
      notFoundError: PersistenceStoreError.contactNotFound
    )
    guard let updated = try await fetchContact(id: contactID) else {
      throw PersistenceStoreError.contactNotFound
    }
    if let normalized {
      return updated.with(avatarImageData: normalized)
    }
    return updated
  }

  @discardableResult
  public func updateContactLocalPreferences(
    contactID: UUID,
    nickname: ContactNicknameUpdate,
    isBlocked: Bool?,
    isFavorite: Bool?,
    clearRemoteCLI: Bool
  ) async throws -> ContactPreferenceCommit {
    let previous = try await fetchContact(id: contactID)
    guard let previous else {
      throw PersistenceStoreError.contactNotFound
    }

    let (updateNickname, nicknameValue): (Bool, String?) = switch nickname {
    case .unchanged: (false, nil)
    case .clear: (true, nil)
    case let .set(value): (true, value)
    }

    try await host.applyMutation(
      .updateContactLocalFields(
        contactId: contactID.ffiBytes,
        updateNickname: updateNickname,
        nickname: nicknameValue,
        isBlocked: isBlocked,
        isFavorite: isFavorite,
        clearRemoteCli: clearRemoteCLI,
        isPinned: nil,
        isMuted: nil,
        updateOcv: false,
        ocvPreset: nil,
        ocvCustomArray: nil
      ),
      notFoundError: PersistenceStoreError.contactNotFound
    )

    guard let updated = try await fetchContact(id: contactID) else {
      throw PersistenceStoreError.contactNotFound
    }

    let transition: ContactPreferenceCommit.BlockTransition = if previous.isBlocked == updated.isBlocked {
      .none
    } else if updated.isBlocked {
      .blocked
    } else {
      .unblocked
    }

    return ContactPreferenceCommit(contact: updated, blockTransition: transition)
  }

  @discardableResult
  public func updateContactOCVSettings(
    contactID: UUID,
    preset: String,
    customArray: String?
  ) async throws -> ContactDTO {
    try await host.applyMutation(
      .updateContactLocalFields(
        contactId: contactID.ffiBytes,
        updateNickname: false,
        nickname: nil,
        isBlocked: nil,
        isFavorite: nil,
        clearRemoteCli: false,
        isPinned: nil,
        isMuted: nil,
        updateOcv: true,
        ocvPreset: preset,
        ocvCustomArray: customArray
      ),
      notFoundError: PersistenceStoreError.contactNotFound
    )
    guard let updated = try await fetchContact(id: contactID) else {
      throw PersistenceStoreError.contactNotFound
    }
    return updated
  }

  public func setContactPinned(_ contactID: UUID, isPinned: Bool) async throws {
    try await host.applyMutation(
      .setConversationPinned(kind: .direct, id: contactID.ffiBytes, isPinned: isPinned),
      notFoundError: PersistenceStoreError.contactNotFound
    )
  }

  public func setContactMuted(_ contactID: UUID, isMuted: Bool) async throws {
    try await host.applyMutation(
      .updateContactLocalFields(
        contactId: contactID.ffiBytes,
        updateNickname: false,
        nickname: nil,
        isBlocked: nil,
        isFavorite: nil,
        clearRemoteCli: false,
        isPinned: nil,
        isMuted: isMuted,
        updateOcv: false,
        ocvPreset: nil,
        ocvCustomArray: nil
      ),
      notFoundError: PersistenceStoreError.contactNotFound
    )
  }

  public func setContactReadState(_ contactID: UUID, isRead: Bool) async throws {
    try await host.applyMutation(
      .setConversationReadState(kind: .direct, id: contactID.ffiBytes, isRead: isRead),
      notFoundError: PersistenceStoreError.contactNotFound
    )
  }

  public func clearUnreadCount(contactID: UUID) async throws {
    try await host.applyMutation(
      .clearConversationUnread(kind: .direct, id: contactID.ffiBytes)
    )
  }

  public func clearUnreadMentionCount(contactID: UUID) async throws {
    try await host.applyMutation(
      .clearContactUnreadMentions(contactId: contactID.ffiBytes)
    )
  }

  public func deleteContact(id: UUID) async throws {
    try await host.applyMutation(.deleteContact(contactId: id.ffiBytes))
  }

  public func deleteMessagesForContact(contactID: UUID) async throws {
    try await host.applyMutation(
      .deleteConversationMessages(target: .direct(contactId: contactID.ffiBytes))
    )
  }

  public func removeContactFromWatchlist(radioID: UUID, contactID: UUID) async throws {
    try await host.applyMutation(
      .removeContactFromWatchlist(radioId: radioID.ffiBytes, contactId: contactID.ffiBytes)
    )
  }

  public func fetchWatchlistFailures(radioID: UUID) async throws -> [RustWatchlistFailure] {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchWatchlistFailures(radioId: rawRadioID)
        .compactMap(RustWatchlistFailure.init(ffi:))
    }
  }

  @discardableResult
  public func touchContactHeard(radioID: UUID, publicKey: Data, at date: Date) async throws -> Bool {
    let rawRadioID = radioID.ffiBytes
    let epoch = date.timeIntervalSince1970
    let unix = host.clock.unixSeconds()
    return try await host.runWrite { runtime in
      try runtime.touchContactHeard(
        radioId: rawRadioID,
        publicKey: publicKey,
        atEpochSecs: epoch,
        unixSecs: unix
      )
    }
  }

  public func currentDirectMessageContact(_ contact: ContactDTO, scope: ReceiveScope) async throws -> ContactDTO? {
    guard scope.isCurrent,
          contact.radioID == scope.radioID,
          let current = try await fetchContact(id: contact.id),
          current.radioID == scope.radioID,
          current.textRulesID == contact.textRulesID else {
      return nil
    }
    return current
  }

  // MARK: - Channels & Blocked Channel Senders

  public func fetchChannels(radioID: UUID) async throws -> [ChannelDTO] {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchChannels(radioId: rawRadioID).map(ChannelDTO.init(ffi:))
    }
  }

  public func fetchChannel(radioID: UUID, index: UInt8) async throws -> ChannelDTO? {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchChannel(query: .byIndex(radioId: rawRadioID, index: index))
        .map(ChannelDTO.init(ffi:))
    }
  }

  public func fetchChannel(id: UUID) async throws -> ChannelDTO? {
    let rawID = id.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchChannel(query: .byId(id: rawID)).map(ChannelDTO.init(ffi:))
    }
  }

  public func fetchChannelForInfo(id: UUID) async throws -> ChannelDTO? {
    try await fetchChannel(id: id)
  }

  public func setChannelPinned(_ channelID: UUID, isPinned: Bool) async throws {
    try await host.applyMutation(
      .setConversationPinned(kind: .channel, id: channelID.ffiBytes, isPinned: isPinned),
      notFoundError: PersistenceStoreError.channelNotFound
    )
  }

  public func setChannelNotificationLevel(_ channelID: UUID, level: NotificationLevel) async throws {
    try await host.applyMutation(
      .setChannelNotificationLevel(channelId: channelID.ffiBytes, level: UInt8(clamping: level.rawValue)),
      notFoundError: PersistenceStoreError.channelNotFound
    )
  }

  public func setChannelFloodScope(_ channelID: UUID, floodScope: ChannelFloodScope) async throws {
    try await host.applyMutation(
      .setChannelFloodScope(channelId: channelID.ffiBytes, scope: floodScope.ffiValue),
      notFoundError: PersistenceStoreError.channelNotFound
    )
  }

  public func setChannelReadState(_ channelID: UUID, isRead: Bool) async throws {
    try await host.applyMutation(
      .setConversationReadState(kind: .channel, id: channelID.ffiBytes, isRead: isRead),
      notFoundError: PersistenceStoreError.channelNotFound
    )
  }

  public func clearChannelUnreadCount(channelID: UUID) async throws {
    try await host.applyMutation(
      .clearConversationUnread(kind: .channel, id: channelID.ffiBytes)
    )
  }

  public func clearChannelUnreadCount(radioID: UUID, index: UInt8) async throws {
    guard let channel = try await fetchChannel(radioID: radioID, index: index) else { return }
    try await clearChannelUnreadCount(channelID: channel.id)
  }

  public func deleteMessagesForChannel(radioID: UUID, channelIndex: UInt8) async throws {
    try await host.applyMutation(
      .deleteConversationMessages(
        target: .channel(radioId: radioID.ffiBytes, channelIndex: channelIndex)
      )
    )
  }

  public func deleteChannelMessages(fromSender senderName: String, radioID: UUID) async throws {
    try await host.applyMutation(
      .deleteChannelMessagesFromSender(radioId: radioID.ffiBytes, senderName: senderName)
    )
  }

  public func saveBlockedChannelSender(_ dto: BlockedChannelSenderDTO) async throws {
    try await host.applyMutation(
      .saveBlockedChannelSender(
        id: dto.id.ffiBytes,
        radioId: dto.radioID.ffiBytes,
        name: dto.name,
        dateBlocked: dto.dateBlocked.timeIntervalSince1970
      )
    )
  }

  public func deleteBlockedChannelSender(radioID: UUID, name: String) async throws {
    try await host.applyMutation(
      .deleteBlockedChannelSender(radioId: radioID.ffiBytes, name: name)
    )
  }

  public func fetchBlockedChannelSenders(radioID: UUID) async throws -> [BlockedChannelSenderDTO] {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchBlockedChannelSenders(radioId: rawRadioID)
        .map(BlockedChannelSenderDTO.init(ffi:))
    }
  }

  // MARK: - Messages, Windows, Cursors & Legacy Previews

  public func fetchMessage(id: UUID) async throws -> MessageDTO? {
    let rawID = id.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchMessageById(id: rawID).map(MessageDTO.init(ffi:))
    }
  }

  public func fetchMessages(
    radioID: UUID,
    contactID: UUID,
    limit: Int = 50,
    offset: Int = 0
  ) async throws -> [MessageDTO] {
    guard limit > 0 else { return [] }
    let key = FfiConversationKey.direct(radioId: radioID.ffiBytes, contactId: contactID.ffiBytes)
    let clampedLimit = UInt32(clamping: limit)
    let clampedOffset = UInt32(clamping: max(0, offset))
    return try await host.runRead { runtime in
      try runtime.fetchMessagePage(target: key, limit: clampedLimit, offset: clampedOffset)
        .messages
        .map(MessageDTO.init(ffi:))
    }
  }

  public func fetchMessages(
    contactID: UUID,
    limit: Int = 50,
    offset: Int = 0
  ) async throws -> [MessageDTO] {
    guard limit > 0 else { return [] }
    let rawContactID = contactID.ffiBytes
    let clampedLimit = UInt32(clamping: limit)
    let clampedOffset = UInt32(clamping: max(0, offset))
    return try await host.runRead { runtime in
      guard let contact = try runtime.fetchContact(query: .byId(radioId: nil, contactId: rawContactID)) else {
        return []
      }
      let key = FfiConversationKey.direct(radioId: contact.contact.radioId, contactId: rawContactID)
      return try runtime.fetchMessagePage(target: key, limit: clampedLimit, offset: clampedOffset)
        .messages
        .map(MessageDTO.init(ffi:))
    }
  }

  public func fetchMessages(
    radioID: UUID,
    channelIndex: UInt8,
    limit: Int = 50,
    offset: Int = 0
  ) async throws -> [MessageDTO] {
    guard limit > 0 else { return [] }
    let key = FfiConversationKey.channel(radioId: radioID.ffiBytes, channelIndex: channelIndex)
    let clampedLimit = UInt32(clamping: limit)
    let clampedOffset = UInt32(clamping: max(0, offset))
    return try await host.runRead { runtime in
      try runtime.fetchMessagePage(target: key, limit: clampedLimit, offset: clampedOffset)
        .messages
        .map(MessageDTO.init(ffi:))
    }
  }

  public func fetchMessageWindow(
    radioID: UUID,
    contactID: UUID,
    anchorSortDate: Date?,
    floorLimit: Int
  ) async throws -> (messages: [MessageDTO], hasMore: Bool) {
    guard floorLimit > 0 else { return ([], false) }
    let key = FfiConversationKey.direct(radioId: radioID.ffiBytes, contactId: contactID.ffiBytes)
    let anchor = anchorSortDate?.timeIntervalSince1970
    let clampedLimit = UInt32(clamping: floorLimit)
    return try await host.runRead { runtime in
      let window = try runtime.fetchMessageWindow(target: key, anchorSortDate: anchor, limit: clampedLimit)
      return (window.messages.map(MessageDTO.init(ffi:)), window.hasMore)
    }
  }

  public func fetchMessageWindow(
    contactID: UUID,
    anchorSortDate: Date?,
    floorLimit: Int
  ) async throws -> (messages: [MessageDTO], hasMore: Bool) {
    guard floorLimit > 0 else { return ([], false) }
    let rawContactID = contactID.ffiBytes
    let anchor = anchorSortDate?.timeIntervalSince1970
    let clampedLimit = UInt32(clamping: floorLimit)
    return try await host.runRead { runtime in
      guard let contact = try runtime.fetchContact(query: .byId(radioId: nil, contactId: rawContactID)) else {
        return ([], false)
      }
      let key = FfiConversationKey.direct(radioId: contact.contact.radioId, contactId: rawContactID)
      let window = try runtime.fetchMessageWindow(target: key, anchorSortDate: anchor, limit: clampedLimit)
      return (window.messages.map(MessageDTO.init(ffi:)), window.hasMore)
    }
  }

  public func fetchMessageWindow(
    radioID: UUID,
    channelIndex: UInt8,
    anchorSortDate: Date?,
    floorLimit: Int
  ) async throws -> (messages: [MessageDTO], hasMore: Bool) {
    guard floorLimit > 0 else { return ([], false) }
    let key = FfiConversationKey.channel(radioId: radioID.ffiBytes, channelIndex: channelIndex)
    let anchor = anchorSortDate?.timeIntervalSince1970
    let clampedLimit = UInt32(clamping: floorLimit)
    return try await host.runRead { runtime in
      let window = try runtime.fetchMessageWindow(target: key, anchorSortDate: anchor, limit: clampedLimit)
      return (window.messages.map(MessageDTO.init(ffi:)), window.hasMore)
    }
  }

  public func fetchCenteredMessageWindow(
    messageID: UUID,
    radioID: UUID,
    contactID: UUID,
    olderCount: Int,
    newerCount: Int
  ) async throws -> CenteredMessageWindow? {
    let key = FfiConversationKey.direct(radioId: radioID.ffiBytes, contactId: contactID.ffiBytes)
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
    channelIndex: UInt8,
    olderCount: Int,
    newerCount: Int
  ) async throws -> CenteredMessageWindow? {
    let key = FfiConversationKey.channel(radioId: radioID.ffiBytes, channelIndex: channelIndex)
    return try await fetchCenteredWindow(
      target: key,
      messageID: messageID,
      olderCount: olderCount,
      newerCount: newerCount
    )
  }

  public func fetchCenteredMessageWindow(
    conversation: ChatConversationID,
    messageID: UUID,
    olderCount: Int,
    newerCount: Int
  ) async throws -> CenteredMessageWindow? {
    try await fetchCenteredWindow(
      target: conversation.ffiConversationKey,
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
    return try await host.runRead { runtime in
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
      target: .direct(radioId: radioID.ffiBytes, contactId: contactID.ffiBytes),
      cursor: cursor,
      newer: false,
      limit: limit
    )
  }

  public func fetchMessagesOlderThan(
    cursor: MessagePageCursor,
    radioID: UUID,
    channelIndex: UInt8,
    limit: Int
  ) async throws -> MessageCursorPage {
    try await fetchCursorPage(
      target: .channel(radioId: radioID.ffiBytes, channelIndex: channelIndex),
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
      target: .direct(radioId: radioID.ffiBytes, contactId: contactID.ffiBytes),
      cursor: cursor,
      newer: true,
      limit: limit
    )
  }

  public func fetchMessagesNewerThan(
    cursor: MessagePageCursor,
    radioID: UUID,
    channelIndex: UInt8,
    limit: Int
  ) async throws -> MessageCursorPage {
    try await fetchCursorPage(
      target: .channel(radioId: radioID.ffiBytes, channelIndex: channelIndex),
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
    guard limit > 0 else {
      return MessageCursorPage(messages: [], hasMore: false, boundaryCursor: nil)
    }
    let ffiCursor = cursor.ffiValue
    let clampedLimit = UInt32(clamping: limit)
    return try await host.runRead { runtime in
      let page = try runtime.fetchMessageCursorPage(
        target: target,
        cursor: ffiCursor,
        newer: newer,
        limit: clampedLimit
      )
      return MessageCursorPage(ffi: page)
    }
  }

  public func fetchLastMessages(
    contactIDs: [UUID],
    limit: Int
  ) async throws -> [UUID: [MessageDTO]] {
    guard limit > 0, !contactIDs.isEmpty else { return [:] }
    let rawContactIDs = contactIDs.map(\.ffiBytes)
    let clampedLimit = UInt32(clamping: limit)

    return try await host.runRead { runtime in
      guard let firstContact = try runtime.fetchContact(
        query: .byId(radioId: nil, contactId: rawContactIDs[0])
      ) else {
        return try Self.fetchLastMessagesGroupedByRadio(
          runtime: runtime,
          rawContactIDs: rawContactIDs,
          limit: clampedLimit
        )
      }
      let firstRadioID = firstContact.contact.radioId
      let firstRadioContactIDs = try Set(runtime.fetchContactIds(radioId: firstRadioID))
      if firstRadioContactIDs.isSuperset(of: rawContactIDs) {
        let entries = try runtime.fetchLastMessages(
          radioId: firstRadioID,
          contactIds: rawContactIDs,
          channelIndices: Data(),
          channelIds: [],
          limit: clampedLimit
        )
        return Self.projectLastMessages(entries)
      }
      return try Self.fetchLastMessagesGroupedByRadio(
        runtime: runtime,
        rawContactIDs: rawContactIDs,
        limit: clampedLimit
      )
    }
  }

  private static func projectLastMessages(
    _ entries: [FfiLastMessagesEntry],
    into result: inout [UUID: [MessageDTO]]
  ) {
    for entry in entries {
      if let id = UUID(ffiBytes: entry.conversationId) {
        result[id] = entry.messages.map(MessageDTO.init(ffi:))
      }
    }
  }

  private static func projectLastMessages(_ entries: [FfiLastMessagesEntry]) -> [UUID: [MessageDTO]] {
    var result: [UUID: [MessageDTO]] = [:]
    result.reserveCapacity(entries.count)
    projectLastMessages(entries, into: &result)
    return result
  }

  private static func fetchLastMessagesGroupedByRadio(
    runtime: Mc1Runtime,
    rawContactIDs: [Data],
    limit: UInt32
  ) throws -> [UUID: [MessageDTO]] {
    var grouped: [Data: [Data]] = [:]
    for rawID in rawContactIDs {
      if let meta = try runtime.fetchContact(query: .byId(radioId: nil, contactId: rawID)) {
        grouped[meta.contact.radioId, default: []].append(rawID)
      }
    }
    var result: [UUID: [MessageDTO]] = [:]
    for (rawRadioID, radioContactIDs) in grouped {
      let entries = try runtime.fetchLastMessages(
        radioId: rawRadioID,
        contactIds: radioContactIDs,
        channelIndices: Data(),
        channelIds: [],
        limit: limit
      )
      projectLastMessages(entries, into: &result)
    }
    return result
  }

  public func fetchLastMessages(
    radioID: UUID,
    contactIDs: [UUID],
    channelIndices: [UInt8] = [],
    channelIDs: [UUID] = [],
    limit: Int
  ) async throws -> [UUID: [MessageDTO]] {
    guard limit > 0, !contactIDs.isEmpty || !channelIndices.isEmpty else { return [:] }
    let rawRadioID = radioID.ffiBytes
    let rawContactIDs = contactIDs.map(\.ffiBytes)
    let rawChannelIndices = Data(channelIndices)
    let rawChannelIDs = channelIDs.map(\.ffiBytes)
    let clampedLimit = UInt32(clamping: limit)

    return try await host.runRead { runtime in
      let entries = try runtime.fetchLastMessages(
        radioId: rawRadioID,
        contactIds: rawContactIDs,
        channelIndices: rawChannelIndices,
        channelIds: rawChannelIDs,
        limit: clampedLimit
      )
      return Self.projectLastMessages(entries)
    }
  }

  public func fetchLastChannelMessages(
    channels: [(radioID: UUID, channelIndex: UInt8, id: UUID)],
    limit: Int
  ) async throws -> [UUID: [MessageDTO]] {
    guard limit > 0, !channels.isEmpty else { return [:] }
    var grouped: [UUID: [(index: UInt8, id: UUID)]] = [:]
    for entry in channels {
      grouped[entry.radioID, default: []].append((entry.channelIndex, entry.id))
    }
    var combined: [UUID: [MessageDTO]] = [:]
    for (radioID, items) in grouped {
      let partial = try await fetchLastMessages(
        radioID: radioID,
        contactIDs: [],
        channelIndices: items.map(\.index),
        channelIDs: items.map(\.id),
        limit: limit
      )
      combined.merge(partial) { first, _ in first }
    }
    return combined
  }

  public func fetchLegacyMessagePreviewBlobs(
    radioID: UUID,
    messageID: UUID
  ) async throws -> LegacyPreviewBlobs? {
    let rawRadioID = radioID.ffiBytes
    let rawMessageID = messageID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchLegacyMessagePreviewBlobs(radioId: rawRadioID, messageId: rawMessageID)
        .map(LegacyPreviewBlobs.init(ffi:))
    }
  }

  public func hydrateLegacyPreviewBlobs(for message: MessageDTO) async throws -> MessageDTO {
    guard message.hasLegacyPreviewBlobs,
          message.linkPreviewImageData == nil,
          message.linkPreviewIconData == nil else {
      return message
    }
    guard let blobs = try await fetchLegacyMessagePreviewBlobs(
      radioID: message.radioID,
      messageID: message.id
    ) else {
      return message
    }
    return message.copy {
      $0.linkPreviewImageData = blobs.imageData
      $0.linkPreviewIconData = blobs.iconData
    }
  }

  public func fetchMessageRepeats(messageID: UUID) async throws -> [MessageRepeatDTO] {
    let rawID = messageID.ffiBytes
    return try await host.runRead { runtime in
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
    return try await host.runRead { runtime in
      try runtime.fetchReactions(messageId: rawID, limit: clampedLimit).map(ReactionDTO.init(ffi:))
    }
  }

  public func reactionExists(messageID: UUID, senderName: String, emoji: String) async throws -> Bool {
    let rawID = messageID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.reactionExists(messageId: rawID, senderName: senderName, emoji: emoji)
    }
  }

  public func markMentionSeen(messageID: UUID) async throws {
    try await host.applyMutation(.markMentionSeen(messageId: messageID.ffiBytes))
  }

  @discardableResult
  public func markMentionsSeen(contactID: UUID) async throws -> [UUID] {
    let rawContactID = contactID.ffiBytes
    return try await host.runWrite { runtime in
      try runtime.markMentionsSeen(target: .direct(contactId: rawContactID))
        .compactMap(UUID.init(ffiBytes:))
    }
  }

  @discardableResult
  public func markMentionsSeen(radioID: UUID, channelIndex: UInt8) async throws -> [UUID] {
    let rawRadioID = radioID.ffiBytes
    return try await host.runWrite { runtime in
      try runtime.markMentionsSeen(
        target: .channel(radioId: rawRadioID, channelIndex: channelIndex)
      ).compactMap(UUID.init(ffiBytes:))
    }
  }

  public func markMessageAsRead(id: UUID) async throws {
    try await host.applyMutation(.markMessageAsRead(messageId: id.ffiBytes))
  }

  public func updateMessageText(id: UUID, text: String) async throws {
    try await host.applyMutation(.updateMessageText(messageId: id.ffiBytes, text: text))
  }

  public func deleteMessage(id: UUID) async throws {
    try await host.applyMutation(.deleteMessage(messageId: id.ffiBytes))
  }

  @discardableResult
  public func markMessageFailedUnlessDelivered(id: UUID) async throws -> Bool {
    let rawID = id.ffiBytes
    return try await host.runWrite { runtime in
      try runtime.markMessageFailedUnlessDelivered(messageId: rawID)
    }
  }

  public func hasPendingSend(messageID: UUID) async throws -> Bool {
    let rawID = messageID.ffiBytes
    return try await host.runRead { runtime in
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
    let resolvedHost = try host.require(isWrite: true)
    let refreshedText: String?
    do {
      if let existingText, RustMediaPrefixGuards.hasMCOImagePrefix(existingText) {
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

  // MARK: - Rooms & Remote Node Sessions

  public func fetchRemoteNodeSession(id: UUID) async throws -> RemoteNodeSessionDTO? {
    let rawID = id.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchRemoteNodeSessions(query: .byId(sessionId: rawID))
        .first
        .map(RemoteNodeSessionDTO.init(ffi:))
    }
  }

  public func fetchRemoteNodeSession(radioID: UUID, publicKey: Data) async throws -> RemoteNodeSessionDTO? {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchRemoteNodeSessions(
        query: .byPublicKey(radioId: rawRadioID, publicKey: publicKey)
      ).first.map(RemoteNodeSessionDTO.init(ffi:))
    }
  }

  public func fetchRemoteNodeSession(
    radioID: UUID,
    publicKeyPrefix prefix: Data
  ) async throws -> RemoteNodeSessionDTO? {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchRemoteNodeSessions(
        query: .byPublicKeyPrefix(radioId: rawRadioID, publicKeyPrefix: prefix)
      ).first.map(RemoteNodeSessionDTO.init(ffi:))
    }
  }

  public func fetchRemoteNodeSessions(radioID: UUID) async throws -> [RemoteNodeSessionDTO] {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchRemoteNodeSessions(
        query: .byRadio(radioId: rawRadioID, connectedOnly: false)
      ).map(RemoteNodeSessionDTO.init(ffi:))
    }
  }

  public func markSessionDisconnected(_ sessionID: UUID) async throws {
    try await host.applyMutation(.markSessionDisconnected(sessionId: sessionID.ffiBytes))
  }

  public func setSessionPinned(_ sessionID: UUID, isPinned: Bool) async throws {
    try await host.applyMutation(
      .setConversationPinned(kind: .room, id: sessionID.ffiBytes, isPinned: isPinned),
      notFoundError: PersistenceStoreError.remoteNodeSessionNotFound
    )
  }

  public func setSessionNotificationLevel(_ sessionID: UUID, level: NotificationLevel) async throws {
    try await host.applyMutation(
      .setRoomNotificationLevel(sessionId: sessionID.ffiBytes, level: UInt8(clamping: level.rawValue)),
      notFoundError: PersistenceStoreError.remoteNodeSessionNotFound
    )
  }

  public func setRoomReadState(_ sessionID: UUID, isRead: Bool) async throws {
    try await host.applyMutation(
      .setConversationReadState(kind: .room, id: sessionID.ffiBytes, isRead: isRead),
      notFoundError: PersistenceStoreError.remoteNodeSessionNotFound
    )
  }

  public func resetRoomUnreadCount(_ sessionID: UUID) async throws {
    try await host.applyMutation(
      .clearConversationUnread(kind: .room, id: sessionID.ffiBytes)
    )
  }

  public func fetchRoomMessage(id: UUID) async throws -> RoomMessageDTO? {
    let rawID = id.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchRoomMessageById(messageId: rawID).map(RoomMessageDTO.init(ffi:))
    }
  }

  public func fetchRoomMessages(
    radioID: UUID,
    sessionID: UUID,
    limit: Int? = nil,
    offset: Int? = nil
  ) async throws -> [RoomMessageDTO] {
    if let limit, limit <= 0 { return [] }
    let rawRadioID = radioID.ffiBytes
    let rawSessionID = sessionID.ffiBytes
    let clampedLimit = limit.map { UInt32(clamping: $0) }
    let clampedOffset = offset.map { UInt32(clamping: max(0, $0)) }
    return try await host.runRead { runtime in
      try runtime.fetchRoomMessages(
        radioId: rawRadioID,
        sessionId: rawSessionID,
        limit: clampedLimit,
        offset: clampedOffset
      ).map(RoomMessageDTO.init(ffi:))
    }
  }

  public func fetchRoomMessages(
    sessionID: UUID,
    limit: Int? = nil,
    offset: Int? = nil
  ) async throws -> [RoomMessageDTO] {
    if let limit, limit <= 0 { return [] }
    let rawSessionID = sessionID.ffiBytes
    let clampedLimit = limit.map { UInt32(clamping: $0) }
    let clampedOffset = offset.map { UInt32(clamping: max(0, $0)) }
    return try await host.runRead { runtime in
      guard let sessionRow = try runtime.fetchRemoteNodeSessions(
        query: .byId(sessionId: rawSessionID)
      ).first else {
        return []
      }
      return try runtime.fetchRoomMessages(
        radioId: sessionRow.meta.session.radioId,
        sessionId: rawSessionID,
        limit: clampedLimit,
        offset: clampedOffset
      ).map(RoomMessageDTO.init(ffi:))
    }
  }

  public func fetchRoomMessagesNewest(
    radioID: UUID,
    sessionID: UUID,
    limit: Int
  ) async throws -> [RoomMessageDTO] {
    guard limit > 0 else { return [] }
    let rawRadioID = radioID.ffiBytes
    let rawSessionID = sessionID.ffiBytes
    let clampedLimit = UInt32(clamping: limit)
    return try await host.runRead { runtime in
      try runtime.fetchRoomMessagesNewest(
        radioId: rawRadioID,
        sessionId: rawSessionID,
        limit: clampedLimit
      ).map(RoomMessageDTO.init(ffi:))
    }
  }

  public func fetchRoomMessagesBefore(
    radioID: UUID,
    sessionID: UUID,
    before cursor: MessagePageCursor,
    limit: Int
  ) async throws -> [RoomMessageDTO] {
    guard limit > 0 else { return [] }
    let rawRadioID = radioID.ffiBytes
    let rawSessionID = sessionID.ffiBytes
    let ffiCursor = cursor.ffiValue
    let clampedLimit = UInt32(clamping: limit)
    return try await host.runRead { runtime in
      try runtime.fetchRoomMessagesBefore(
        radioId: rawRadioID,
        sessionId: rawSessionID,
        before: ffiCursor,
        limit: clampedLimit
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
    try await searchConversation(
      target: .direct(radioId: radioID.ffiBytes, contactId: contactID.ffiBytes),
      query: query,
      limit: limit
    )
  }

  public func searchChannelMessages(
    radioID: UUID,
    channelIndex: UInt8,
    query: ChatSearchQuery,
    limit: Int = 200
  ) async throws -> [ConversationSearchHit] {
    try await searchConversation(
      target: .channel(radioId: radioID.ffiBytes, channelIndex: channelIndex),
      query: query,
      limit: limit
    )
  }

  public func searchRoomMessages(
    radioID: UUID,
    sessionID: UUID,
    query: ChatSearchQuery,
    limit: Int = 200
  ) async throws -> [ConversationSearchHit] {
    try await searchConversation(
      target: .room(radioId: radioID.ffiBytes, sessionId: sessionID.ffiBytes),
      query: query,
      limit: limit
    )
  }

  private func searchConversation(
    target: FfiConversationKey,
    query: ChatSearchQuery,
    limit: Int
  ) async throws -> [ConversationSearchHit] {
    guard !query.isEmpty, limit > 0 else { return [] }
    let includeMecp = ChatSearchQuery.matchesAnyMECPPhrase(tokens: query.tokens)
    let fetchLimit = UInt32(clamping: includeMecp ? max(limit, RustSearchProjections.mecpCandidateFloor) : limit)
    let queryText = query.tokens.joined(separator: " ")

    let rawHits = try await host.runCancellableRead { runtime, cancel in
      try runtime.searchConversationMessages(
        target: target,
        query: queryText,
        includeMecpCandidates: includeMecp,
        limit: fetchLimit,
        cancel: cancel
      )
    }

    return try RustSearchProjections.postFilterConversationHits(
      rawHits: rawHits,
      query: query,
      limit: limit
    )
  }

  public func searchAllMessages(
    radioID: UUID,
    query: ChatSearchQuery,
    includeDirect: Bool = true,
    includeChannels: Bool = true,
    includeRooms: Bool = true,
    limit: Int = 200
  ) async throws -> [GlobalMessageSearchHit] {
    guard !query.isEmpty, limit > 0, includeDirect || includeChannels || includeRooms else {
      return []
    }
    let includeMecp = ChatSearchQuery.matchesAnyMECPPhrase(tokens: query.tokens)
    let fetchLimit = UInt32(clamping: includeMecp ? max(limit, RustSearchProjections.mecpCandidateFloor) : limit)
    let rawRadioID = radioID.ffiBytes
    let queryText = query.tokens.joined(separator: " ")
    let scope = FfiGlobalSearchScope(
      includeDirect: includeDirect,
      includeChannels: includeChannels,
      includeRooms: includeRooms
    )

    let rawHits = try await host.runCancellableRead { runtime, cancel in
      try runtime.searchGlobalMessages(
        radioId: rawRadioID,
        query: queryText,
        scope: scope,
        includeMecpCandidates: includeMecp,
        limit: fetchLimit,
        cancel: cancel
      )
    }

    return try RustSearchProjections.postFilterGlobalHits(
      rawHits: rawHits,
      query: query,
      limit: limit
    )
  }

  // MARK: - Discovered Nodes

  public func fetchDiscoveredNodes(radioID: UUID) async throws -> [DiscoveredNodeDTO] {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchDiscoveredNodes(radioId: rawRadioID).map(DiscoveredNodeDTO.init(ffi:))
    }
  }

  public func deleteDiscoveredNode(radioID: UUID, publicKey: Data) async throws {
    try await host.applyMutation(
      .deleteDiscoveredNode(radioId: radioID.ffiBytes, publicKey: publicKey)
    )
  }

  public func clearDiscoveredNodes(radioID: UUID) async throws {
    try await host.applyMutation(.clearDiscoveredNodes(radioId: radioID.ffiBytes))
  }

  // MARK: - Saved Trace Paths

  public func fetchSavedTracePaths(radioID: UUID) async throws -> [SavedTracePathDTO] {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchSavedTracePaths(query: .byRadio(radioId: rawRadioID))
        .map(SavedTracePathDTO.init(ffi:))
    }
  }

  public func fetchSavedTracePath(id: UUID) async throws -> SavedTracePathDTO? {
    let rawID = id.ffiBytes
    return try await host.runRead { runtime in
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
    hashSize: Int = 1,
    createdDate: Date = .now,
    initialRun: TracePathRunDTO? = nil
  ) async throws -> SavedTracePathDTO {
    try await host.applyMutation(
      .createSavedTracePath(
        id: id.ffiBytes,
        radioId: radioID.ffiBytes,
        name: name,
        pathBytes: pathBytes,
        hashSize: Int64(hashSize),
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
    try await host.applyMutation(
      .renameSavedTracePath(savedPathId: id.ffiBytes, name: name)
    )
  }

  public func deleteSavedTracePath(id: UUID) async throws {
    try await host.applyMutation(.deleteSavedTracePath(savedPathId: id.ffiBytes))
  }

  public func appendTracePathRun(pathID: UUID, run: TracePathRunDTO) async throws {
    try await host.applyMutation(
      .appendTracePathRun(savedPathId: pathID.ffiBytes, run: run.ffiValue)
    )
  }

  // MARK: - Node Status Snapshots

  public func fetchLatestNodeStatusSnapshot(nodePublicKey: Data) async throws -> NodeStatusSnapshotDTO? {
    try await host.runRead { runtime in
      try runtime.fetchNodeStatusSnapshots(query: .latest(publicKey: nodePublicKey))
        .first
        .map(NodeStatusSnapshotDTO.init(ffi:))
    }
  }

  public func fetchNodeStatusSnapshots(
    nodePublicKey: Data,
    since: Date? = nil
  ) async throws -> [NodeStatusSnapshotDTO] {
    let sinceEpoch = since?.timeIntervalSince1970
    return try await host.runRead { runtime in
      try runtime.fetchNodeStatusSnapshots(
        query: .history(publicKey: nodePublicKey, sinceSecs: sinceEpoch)
      ).map(NodeStatusSnapshotDTO.init(ffi:))
    }
  }

  public func fetchSelfTelemetrySnapshots(
    radioID: UUID,
    nodePublicKey: Data
  ) async throws -> [NodeStatusSnapshotDTO] {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.fetchNodeStatusSnapshots(
        query: .selfTelemetry(radioId: rawRadioID, publicKey: nodePublicKey)
      ).map(NodeStatusSnapshotDTO.init(ffi:))
    }
  }

  public func fetchPreviousStatusSnapshot(
    nodePublicKey: Data,
    before: Date
  ) async throws -> NodeStatusSnapshotDTO? {
    let beforeEpoch = before.timeIntervalSince1970
    return try await host.runRead { runtime in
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
    return try await host.runRead { runtime in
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
    return try await host.runRead { runtime in
      let rows = try runtime.fetchLatestBatterySnapshots(
        publicKeys: nodePublicKeys,
        telemetryOnly: telemetryOnly
      )
      var result: [Data: NodeStatusSnapshotDTO] = [:]
      result.reserveCapacity(rows.count)
      for row in rows {
        result[row.nodePublicKey] = NodeStatusSnapshotDTO(ffi: row)
      }
      return result
    }
  }

  public func recordSelfTelemetrySnapshot(
    deviceID: UUID,
    radioID: UUID,
    nodePublicKey: Data,
    telemetry: [TelemetrySnapshotEntry]?,
    location: NodeLocationFix?,
    capturedAt: Date? = nil
  ) async throws {
    let resolvedCapturedAt = capturedAt?.timeIntervalSince1970 ?? Double(host.clock.unixSeconds())
    try await host.applyMutation(
      .recordSelfTelemetrySnapshot(
        deviceId: deviceID.ffiBytes,
        radioId: radioID.ffiBytes,
        nodePublicKey: nodePublicKey,
        telemetry: telemetry?.map(\.ffiValue),
        latitude: location?.latitude,
        longitude: location?.longitude,
        altitude: location?.altitude,
        capturedAt: resolvedCapturedAt
      )
    )
  }

  public func deleteOldNodeStatusSnapshots(olderThan date: Date) async throws {
    try await host.applyMutation(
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
    let rawRadioID = radioID.ffiBytes
    let clampedLimit = UInt32(clamping: limit)
    let clampedOffset = UInt32(clamping: max(0, offset))
    return try await host.runRead { runtime in
      try runtime.fetchRxLogEntries(radioId: rawRadioID, limit: clampedLimit, offset: clampedOffset)
        .map(RxLogEntryDTO.init(ffi:))
    }
  }

  public func clearRxLogEntries(radioID: UUID) async throws {
    try await host.applyMutation(.clearRxLogEntries(radioId: radioID.ffiBytes))
  }

  public func saveDebugLogEntries(_ dtos: [DebugLogEntryDTO]) async throws {
    guard !dtos.isEmpty else { return }
    try await host.applyMutation(
      .saveDebugLogEntries(entries: dtos.map(\.ffiValue))
    )
  }

  public func fetchDebugLogEntries(since date: Date, limit: Int) async throws -> [DebugLogEntryDTO] {
    guard limit > 0 else { return [] }
    let sinceEpoch = date.timeIntervalSince1970
    let clampedLimit = UInt32(clamping: limit)
    return try await host.runRead { runtime in
      try runtime.fetchDebugLogEntries(sinceSecs: sinceEpoch, limit: clampedLimit)
        .map(DebugLogEntryDTO.init(ffi:))
    }
  }

  public func countDebugLogEntries() async throws -> Int {
    try await host.runRead { runtime in
      try Int(runtime.countDebugLogEntries())
    }
  }

  public func pruneDebugLogEntries(olderThan cutoff: Date, keepCount: Int) async throws {
    try await host.applyMutation(
      .pruneDebugLogEntries(
        olderThan: cutoff.timeIntervalSince1970,
        maxRows: UInt32(clamping: max(0, keepCount))
      )
    )
  }

  public func clearDebugLogEntries() async throws {
    try await host.applyMutation(.clearDebugLogEntries)
    host.current?.clearDiagnosticsLogRing()
  }

  public func fetchLinkPreview(url: String) async throws -> LinkPreviewDataDTO? {
    try await host.runRead { runtime in
      try runtime.fetchLinkPreview(url: url).map(LinkPreviewDataDTO.init(ffi:))
    }
  }

  public func saveLinkPreview(_ dto: LinkPreviewDataDTO) async throws {
    try await host.applyMutation(.saveLinkPreview(preview: dto.ffiValue))
  }

  public func clearLinkPreviews() async throws {
    try await host.applyMutation(.clearLinkPreviews)
  }

  // MARK: - Unread Counts & Failed Sends

  public func getTotalUnreadCounts(
    radioID: UUID
  ) async throws -> (contacts: Int, channels: Int, rooms: Int) {
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      let counts = try runtime.getTotalUnreadCounts(radioId: rawRadioID)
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
    let rawRadioID = radioID.ffiBytes
    return try await host.runRead { runtime in
      try FailedSendConversationKeys(ffi: runtime.fetchFailedSendConversationKeys(radioId: rawRadioID))
    }
  }

  public func markFailedSendsSeen(contactID: UUID) async throws {
    try await host.applyMutation(
      .markFailedSendsSeen(target: .direct(contactId: contactID.ffiBytes))
    )
  }

  public func markFailedSendsSeen(radioID: UUID, channelIndex: UInt8) async throws {
    try await host.applyMutation(
      .markFailedSendsSeen(
        target: .channel(radioId: radioID.ffiBytes, channelIndex: channelIndex)
      )
    )
  }

  public func markFailedSendsSeen(roomSessionID: UUID) async throws {
    try await host.applyMutation(
      .markFailedSendsSeen(target: .room(sessionId: roomSessionID.ffiBytes))
    )
  }

  // MARK: - Text Rules & Recently Blocked

  public func textRulesConversations(
    kind: TextRulesPreference.Kind? = nil
  ) async throws -> [TextRulesPreference.Conversation] {
    let ffiKind = kind?.ffiValue
    return try await host.runRead { runtime in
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

  public func textRulesConversation(
    kind: TextRulesPreference.Kind,
    key: TextRulesPreference.Key
  ) async throws -> TextRulesPreference.Conversation? {
    let matches = try await textRulesConversations(kind: kind)
    return matches.first { $0.key == key }
  }

  public func setTextRulesOverride(
    _ choice: TextRulesPreference.Override,
    kind: TextRulesPreference.Kind,
    key: TextRulesPreference.Key
  ) async throws {
    try await host.applyMutation(
      .setTextRulesOverride(
        radioId: key.radioID.ffiBytes,
        conversationId: key.conversationID.ffiBytes,
        kind: kind.ffiValue,
        overrideValue: choice.ffiValue
      )
    )
  }

  public func recentlyBlockedUpdates() -> AsyncStream<Void> {
    let epochsStream = host.dirtyEpochUpdates()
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
    try await host.runRead { runtime in
      try runtime.fetchRecentlyBlockedMessages()
        .compactMap(RecentlyBlockedMessageDTO.init(ffi:))
    }
  }

  public func recentlyBlockedCount() async throws -> Int {
    let rows = try await recentlyBlockedMessages()
    return rows.count
  }

  public func hasRecentlyBlockedMessages(
    radioID: UUID,
    conversationID: UUID
  ) async throws -> Bool {
    let rawRadioID = radioID.ffiBytes
    let rawConversationID = conversationID.ffiBytes
    return try await host.runRead { runtime in
      try runtime.hasRecentlyBlockedMessages(
        radioId: rawRadioID,
        conversationId: rawConversationID
      )
    }
  }

  public func hasRecentlyBlockedMessage(
    _ identity: RecentlyBlockedMessageDTO.Identity
  ) async throws -> Bool {
    let rawRadioID = identity.radioID.ffiBytes
    let rawConversationID = identity.conversationID?.ffiBytes
    return try await host.runRead { runtime in
      try runtime.hasRecentlyBlockedIdentity(
        radioId: rawRadioID,
        conversationId: rawConversationID,
        senderPrefix: identity.senderPrefix,
        senderTimestamp: identity.senderTimestamp,
        textTypeRawValue: identity.textType,
        wireText: identity.wireText
      )
    }
  }

  public func recordRecentlyBlockedMessage(_ entry: RecentlyBlockedMessageDTO) async throws {
    try await host.applyMutation(.recordRecentlyBlockedMessage(entry: entry.ffiValue))
  }
}
