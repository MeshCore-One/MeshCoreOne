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

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let contactFacade: RustContactFacade
  public let settingsFacade: RustSettingsFacade
  private let syncCoordinator: SyncCoordinator?
  private let serviceLifetime = ReceiveScope.Lifetime()
  private let operationGate: RadioOperationGate
  private let eventHub = StreamBroadcastHub<ContactServiceEvent>(bufferingPolicy: .unbounded)
  private var pushEventsTask: Task<Void, Never>?

  init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    contactFacade: RustContactFacade? = nil,
    settingsFacade: RustSettingsFacade? = nil,
    syncCoordinator: SyncCoordinator? = nil,
    operationGate: RadioOperationGate
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    self.host = host
    self.dataStore = resolvedStore
    self.contactFacade = contactFacade ?? RustContactFacade(host: host, dataStore: resolvedStore)
    self.settingsFacade = settingsFacade ?? RustSettingsFacade(host: host)
    self.syncCoordinator = syncCoordinator
    self.operationGate = operationGate.with(serviceLifetime: serviceLifetime)

    let pushStream = host.pushEvents()
    let hub = eventHub
    pushEventsTask = Task {
      for await event in pushStream {
        if case let .contactsDeleted(_, _, clearStorageFull) = event, clearStorageFull {
          hub.publish(.nodeDeleted)
        }
      }
    }
  }

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    contactFacade: RustContactFacade? = nil,
    settingsFacade: RustSettingsFacade? = nil,
    syncCoordinator: SyncCoordinator? = nil
  ) {
    self.init(
      host: host,
      dataStore: dataStore,
      contactFacade: contactFacade,
      settingsFacade: settingsFacade,
      syncCoordinator: syncCoordinator,
      operationGate: RadioOperationGate(host: host)
    )
  }

  deinit {
    pushEventsTask?.cancel()
    eventHub.close()
  }

  public nonisolated func events() -> AsyncStream<ContactServiceEvent> {
    eventHub.makeStream()
  }

  public func stopEventMonitoring() {
    serviceLifetime.retire()
    pushEventsTask?.cancel()
    pushEventsTask = nil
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
    try operationGate.requireActive(radioID: radioID, throwing: ContactServiceError.notConnected)
    let pushStream = host.pushEvents()
    do {
      try await settingsFacade.triggerFullSync(forceFullSync: true)
    } catch SettingsServiceError.notConnected {
      throw ContactServiceError.notConnected
    } catch SettingsServiceError.sendFailed {
      throw ContactServiceError.sendFailed
    } catch SettingsServiceError.invalidResponse {
      throw ContactServiceError.invalidResponse
    } catch let SettingsServiceError.sessionError(meshError) {
      throw ContactServiceError.sessionError(meshError)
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
    try operationGate.requireActive(radioID: radioID, throwing: ContactServiceError.notConnected)
    if let radioIDAtInsert {
      let liveRadioID = await radioIDAtInsert()
      guard liveRadioID == radioID else {
        throw ContactServiceError.notConnected
      }
    }
    let existing = try await dataStore.fetchContact(radioID: radioID, publicKey: contact.publicKey)
    try operationGate.requireActive(radioID: radioID, throwing: ContactServiceError.notConnected)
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
    try await contactFacade.addOrUpdateContact(dto)
    syncCoordinator?.notifyContactsChanged()
  }

  public func removeContact(radioID: UUID, publicKey: Data) async throws {
    try operationGate.requireActive(radioID: radioID, throwing: ContactServiceError.notConnected)
    if try await isProtectedVContact(radioID: radioID, publicKey: publicKey) {
      return
    }
    guard let contact = try await dataStore.fetchContact(radioID: radioID, publicKey: publicKey) else {
      throw ContactServiceError.contactNotFound
    }
    try operationGate.requireActive(radioID: radioID, throwing: ContactServiceError.notConnected)
    try await contactFacade.removeContact(contactID: contact.id)
    eventHub.publish(.nodeDeleted)
    syncCoordinator?.notifyContactsChanged()
    syncCoordinator?.notifyConversationsChanged()
  }

  public func removeLocalContact(contactID: UUID, publicKey: Data) async throws {
    if let existing = try await dataStore.fetchContact(id: contactID),
       try await isProtectedVContact(radioID: existing.radioID, publicKey: publicKey) {
      return
    }
    try await contactFacade.removeLocalContact(contactID: contactID)
    syncCoordinator?.notifyContactsChanged()
    syncCoordinator?.notifyConversationsChanged()
  }

  public func clearContactMessages(contactID: UUID) async throws {
    try await dataStore.deleteMessagesForContact(contactID: contactID)
    try await dataStore.clearUnreadCount(contactID: contactID)
    try await dataStore.clearUnreadMentionCount(contactID: contactID)
    syncCoordinator?.notifyConversationsChanged()
  }

  public func resetPath(radioID: UUID, publicKey: Data) async throws {
    try operationGate.requireActive(radioID: radioID, throwing: ContactServiceError.notConnected)
    guard let contact = try await dataStore.fetchContact(radioID: radioID, publicKey: publicKey) else {
      throw ContactServiceError.contactNotFound
    }
    try operationGate.requireActive(radioID: radioID, throwing: ContactServiceError.notConnected)
    try await contactFacade.resetPath(contactID: contact.id)
    syncCoordinator?.notifyContactsChanged()
  }

  public func discoverPath(
    radioID: UUID,
    publicKey: Data,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.PathInfo {
    try operationGate.requireActive(radioID: radioID, throwing: ContactServiceError.notConnected)
    guard let contact = try await dataStore.fetchContact(radioID: radioID, publicKey: publicKey) else {
      throw ContactServiceError.contactNotFound
    }
    try operationGate.requireActive(radioID: radioID, throwing: ContactServiceError.notConnected)
    let result = try await contactFacade.discoverPath(
      contactID: contact.id,
      isBackground: priority == .background
    )
    syncCoordinator?.notifyContactsChanged()
    return result
  }

  public func setPath(radioID: UUID, publicKey: Data, path: Data, pathLength: UInt8) async throws {
    try operationGate.requireActive(radioID: radioID, throwing: ContactServiceError.notConnected)
    guard let contact = try await dataStore.fetchContact(radioID: radioID, publicKey: publicKey) else {
      throw ContactServiceError.contactNotFound
    }
    try operationGate.requireActive(radioID: radioID, throwing: ContactServiceError.notConnected)
    try await contactFacade.setPath(contactID: contact.id, outPathLength: pathLength, outPath: path)
    syncCoordinator?.notifyContactsChanged()
  }

  public func shareContact(publicKey: Data) async throws {
    try operationGate.requireActiveBound(throwing: ContactServiceError.notConnected)
    do {
      try await contactFacade.shareContact(publicKey: publicKey)
    } catch ContactServiceError.contactTableFull {
      throw ContactServiceError.shareContactUnavailable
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
    if favoriteChanged {
      try operationGate.requireActive(radioID: existing.radioID, throwing: ContactServiceError.notConnected)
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
       operationGate.isActive(for: existing.radioID) {
      do {
        try await contactFacade.setRemoteCLIAllowed(contactID: contactID, allowed: false)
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
      try operationGate.requireActive(radioID: existing.radioID, throwing: ContactServiceError.notConnected)
      try await contactFacade.setContactFavorite(contactID: contactID, isFavorite: isFavorite)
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
    try operationGate.requireActiveBound(throwing: ContactServiceError.notConnected)
    guard let existing = try await dataStore.fetchContact(id: contactID) else {
      throw ContactServiceError.contactNotFound
    }
    try operationGate.requireActive(radioID: existing.radioID, throwing: ContactServiceError.notConnected)
    try await contactFacade.setContactFavorite(contactID: contactID, isFavorite: isFavorite)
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
      try operationGate.requireActive(radioID: radioID, throwing: ContactServiceError.notConnected)
      try await contactFacade.setWatchlistMembership(contactID: contactID, isMember: true)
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
    try operationGate.requireActiveBound(throwing: ContactServiceError.notConnected)
    guard let existing = try await dataStore.fetchContact(id: contactID) else {
      throw ContactServiceError.contactNotFound
    }
    try operationGate.requireActive(radioID: existing.radioID, throwing: ContactServiceError.notConnected)
    try await contactFacade.setTelemetryPermissions(
      contactID: contactID,
      shareLocation: telemetryBits.contains(.telemetryLocation),
      shareEnvironment: telemetryBits.contains(.telemetryEnvironment),
      shareBase: telemetryBits.contains(.telemetryBase)
    )
    guard let updated = try await dataStore.fetchContact(id: contactID) else {
      throw ContactServiceError.contactNotFound
    }
    syncCoordinator?.notifyContactsChanged()
    return updated
  }

  public func setRemoteCLIAllowed(_ contactID: UUID, granted: Bool) async throws {
    try operationGate.requireActiveBound(throwing: ContactServiceError.notConnected)
    guard let existing = try await dataStore.fetchContact(id: contactID) else {
      throw ContactServiceError.contactNotFound
    }
    try operationGate.requireActive(radioID: existing.radioID, throwing: ContactServiceError.notConnected)
    try await contactFacade.setRemoteCLIAllowed(contactID: contactID, allowed: granted)
    syncCoordinator?.notifyContactsChanged()
  }

  public func startWatchlistRefreshAll() async throws {
    try operationGate.requireActiveBound(throwing: ContactServiceError.notConnected)
    try await contactFacade.startWatchlistRefreshAll()
  }

  public func startWatchlistRefreshSkippingFailed() async throws {
    try operationGate.requireActiveBound(throwing: ContactServiceError.notConnected)
    try await contactFacade.startWatchlistRefreshSkippingFailed()
  }

  public func startWatchlistRefreshFailedOnly() async throws {
    try operationGate.requireActiveBound(throwing: ContactServiceError.notConnected)
    try await contactFacade.startWatchlistRefreshFailedOnly()
  }

  public func startWatchlistRefresh(contactIDs: [UUID]) async throws {
    try operationGate.requireActiveBound(throwing: ContactServiceError.notConnected)
    try await contactFacade.startWatchlistRefresh(contactIDs: contactIDs)
  }

  public func cancelWatchlistRefresh() async throws {
    try operationGate.requireActiveBound(throwing: ContactServiceError.notConnected)
    try await contactFacade.cancelWatchlistRefresh()
  }

  public func clearWatchlistFailure(radioID: UUID, contactID: UUID) async throws {
    try await contactFacade.clearWatchlistFailure(radioID: radioID, contactID: contactID)
  }

  private func isProtectedVContact(radioID: UUID, publicKey: Data) async throws -> Bool {
    guard let device = try await dataStore.fetchDevice(radioID: radioID) else {
      return false
    }
    return VContactIdentity.isVContact(publicKey: publicKey, selfPublicKey: device.publicKey)
  }
}

public actor ChannelService {
  public static let publicChannelSecret = RustChannelFacade.publicChannelSecret
  private static let secretByteCount = 16
  private static let channelURIScheme = "meshcore"
  private static let channelURIHost = "channel"
  private static let channelURIPath = "/add"
  private static let channelURINameKey = "name"
  private static let channelURISecretKey = "secret"
  private static let channelURIRegionScopeKey = "region_scope"

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let channelFacade: RustChannelFacade
  private let serviceLifetime = ReceiveScope.Lifetime()
  private let operationGate: RadioOperationGate
  private var slotOccupantChangedHandler: (@Sendable (UUID, Set<UInt8>) async -> Void)?
  private let pushEventsTask = Mutex<Task<Void, Never>?>(nil)

  init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    channelFacade: RustChannelFacade? = nil,
    operationGate: RadioOperationGate
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    self.host = host
    self.dataStore = resolvedStore
    self.channelFacade = channelFacade ?? RustChannelFacade(host: host, dataStore: resolvedStore)
    self.operationGate = operationGate.with(serviceLifetime: serviceLifetime)

    let pushStream = host.pushEvents()
    let task = Task { [weak self] in
      for await event in pushStream {
        guard let self, !Task.isCancelled else { return }
        if case let .channelSlotOccupantsChanged(rawRadioID, changedSlots) = event,
           let radioID = UUID(ffiBytes: rawRadioID),
           !changedSlots.isEmpty {
          await self.forwardSlotOccupantsChanged(radioID: radioID, slots: Set(changedSlots))
        }
      }
    }
    pushEventsTask.withLock { $0 = task }
  }

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    channelFacade: RustChannelFacade? = nil
  ) {
    self.init(
      host: host,
      dataStore: dataStore,
      channelFacade: channelFacade,
      operationGate: RadioOperationGate(host: host)
    )
  }

  deinit {
    pushEventsTask.withLock { $0?.cancel() }
  }

  public func stopEventMonitoring() {
    serviceLifetime.retire()
    pushEventsTask.withLock {
      $0?.cancel()
      $0 = nil
    }
    slotOccupantChangedHandler = nil
  }

  public static func hashSecret(_ passphrase: String) -> Data {
    RustChannelFacade.deriveSecret(from: passphrase)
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
    try operationGate.requireActive(radioID: radioID, throwing: ChannelServiceError.notConnected)
    try await channelFacade.setChannel(
      radioID: radioID,
      index: index,
      name: name,
      passphrase: passphrase
    )
  }

  public func setChannelWithSecret(
    radioID: UUID,
    index: UInt8,
    name: String,
    secret: Data
  ) async throws {
    try operationGate.requireActive(radioID: radioID, throwing: ChannelServiceError.notConnected)
    try await channelFacade.setChannelWithSecret(
      radioID: radioID,
      index: index,
      name: name,
      secret: secret
    )
  }

  public func clearChannel(radioID: UUID, index: UInt8) async throws {
    try operationGate.requireActive(radioID: radioID, throwing: ChannelServiceError.notConnected)
    try await channelFacade.clearChannel(radioID: radioID, index: index)
  }

  public func clearChannelMessages(radioID: UUID, channelIndex: UInt8) async throws {
    try await channelFacade.clearChannelMessages(radioID: radioID, channelIndex: channelIndex)
  }

  public func setupPublicChannel(radioID: UUID) async throws {
    try operationGate.requireActive(radioID: radioID, throwing: ChannelServiceError.notConnected)
    try await channelFacade.setupPublicChannel(radioID: radioID)
  }

  public func getChannels(radioID: UUID) async throws -> [ChannelDTO] {
    try await channelFacade.getChannels(radioID: radioID)
  }

  public func getChannel(radioID: UUID, index: UInt8) async throws -> ChannelDTO? {
    try await channelFacade.getChannel(radioID: radioID, index: index)
  }

  public func hasPublicChannel(radioID: UUID) async throws -> Bool {
    guard let channel = try await channelFacade.getChannel(radioID: radioID, index: 0) else {
      return false
    }
    return !channel.name.isEmpty && channel.secret == Self.publicChannelSecret
  }

  private func forwardSlotOccupantsChanged(radioID: UUID, slots: Set<UInt8>) async {
    await slotOccupantChangedHandler?(radioID, slots)
  }
}

public actor MessageService {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let messageFacade: RustMessageFacade
  private let operationGate: RadioOperationGate

  init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    messageFacade: RustMessageFacade? = nil,
    operationGate: RadioOperationGate
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    self.host = host
    self.dataStore = resolvedStore
    self.messageFacade = messageFacade ?? RustMessageFacade(host: host, dataStore: resolvedStore)
    self.operationGate = operationGate
  }

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    messageFacade: RustMessageFacade? = nil
  ) {
    self.init(
      host: host,
      dataStore: dataStore,
      messageFacade: messageFacade,
      operationGate: RadioOperationGate(host: host)
    )
  }

  public nonisolated func statusEvents() -> AsyncStream<MessageStatusEvent> {
    messageFacade.statusEvents()
  }

  public func prepareMCOImageForResend(_ message: MessageDTO) async throws -> MessageDTO {
    try await messageFacade.prepareMCOImageForResend(message)
  }

  @discardableResult
  public func sendDirectMessage(
    text: String,
    to contact: ContactDTO,
    textType: TextType = .plain,
    replyToID: UUID? = nil
  ) async throws -> MessageDTO {
    try operationGate.requireActive(radioID: contact.radioID, throwing: MessageServiceError.notConnected)
    let preparedText = try Self.prepareDirectMessageText(text, to: contact)
    let messageID = try await messageFacade.enqueueDirectMessage(
      contactID: contact.id,
      text: preparedText,
      textType: textType,
      replyToID: replyToID
    )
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
    try operationGate.requireActive(radioID: radioID, throwing: MessageServiceError.notConnected)
    let prepared = try await messageFacade.prepareChannelMessage(text, radioID: radioID)
    try operationGate.requireActive(radioID: radioID, throwing: MessageServiceError.notConnected)
    let messageID = try await messageFacade.enqueueChannelMessage(
      channelIndex: channelIndex,
      text: prepared.canonicalText,
      textType: textType,
      forceGroupText: prepared.forceGroupText
    )
    guard let persisted = try await dataStore.fetchMessage(id: messageID) else {
      throw MessageServiceError.notConnected
    }
    return (id: messageID, timestamp: persisted.timestamp)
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
    guard RustMediaPrefixGuards.hasLeadingMeshSeqPrefix(text) else {
      return text
    }
    let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
    return MeshSeqCodec.content(from: trimmed) != nil ? trimmed : text
  }
}

public final class ChatSendQueueService: Sendable {
  public let radioID: UUID
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let messageFacade: RustMessageFacade
  private let serviceLifetime = ReceiveScope.Lifetime()
  private let operationGate: RadioOperationGate

  init(
    radioID: UUID,
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    messageFacade: RustMessageFacade? = nil,
    operationGate: RadioOperationGate
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    self.radioID = radioID
    self.host = host
    self.dataStore = resolvedStore
    self.messageFacade = messageFacade ?? RustMessageFacade(host: host, dataStore: resolvedStore)
    self.operationGate = operationGate.with(serviceLifetime: serviceLifetime)
  }

  public convenience init(
    radioID: UUID,
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    messageFacade: RustMessageFacade? = nil
  ) {
    self.init(
      radioID: radioID,
      host: host,
      dataStore: dataStore,
      messageFacade: messageFacade,
      operationGate: RadioOperationGate(host: host, boundRadioID: radioID)
    )
  }

  public func shutdown() async {
    serviceLifetime.retire()
  }

  public func beginRetirement() {
    serviceLifetime.retire()
  }

  public func enqueueDirectMessage(
    text: String,
    to contact: ContactDTO,
    replyToID: UUID? = nil,
    onMessageCreated: (@MainActor (MessageDTO) -> Void)? = nil
  ) async throws -> ChatSendAdmission {
    try operationGate.requireActive(radioID: contact.radioID, throwing: ChatSendQueueServiceError.notConnected)
    let preparedText = try MessageService.prepareDirectMessageText(text, to: contact)
    let messageID = UUID()
    do {
      try await messageFacade.enqueueDirectMessage(
        messageID: messageID,
        contactID: contact.id,
        text: preparedText,
        replyToID: replyToID
      )
    } catch MessageServiceError.notConnected {
      throw ChatSendQueueServiceError.notConnected
    } catch {
      throw ChatSendQueueServiceError.persistFailed(underlying: error)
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
    try operationGate.requireActive(radioID: channel.radioID, throwing: ChatSendQueueServiceError.notConnected)
    let prepared = try await messageFacade.prepareChannelMessage(text, radioID: channel.radioID)
    try operationGate.requireActive(radioID: channel.radioID, throwing: ChatSendQueueServiceError.notConnected)
    let messageID = UUID()
    do {
      try await messageFacade.enqueueChannelMessage(
        messageID: messageID,
        channelIndex: channel.index,
        text: prepared.canonicalText,
        forceGroupText: prepared.forceGroupText
      )
    } catch MessageServiceError.notConnected {
      throw ChatSendQueueServiceError.notConnected
    } catch let error as MessageServiceError {
      throw error
    } catch {
      throw ChatSendQueueServiceError.persistFailed(underlying: error)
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
    try operationGate.requireActive(radioID: radioID, throwing: ChatSendQueueServiceError.notConnected)
    let prepared = try await messageFacade.prepareChannelMessage(
      envelope.messageText,
      radioID: radioID
    )
    try operationGate.requireActive(radioID: radioID, throwing: ChatSendQueueServiceError.notConnected)
    try await messageFacade.enqueueChannelMessage(
      messageID: envelope.messageID,
      channelIndex: envelope.channelIndex,
      text: prepared.canonicalText,
      isResend: envelope.isResend,
      forceGroupText: prepared.forceGroupText
    )
  }

  public func enqueueReaction(
    to target: MessageDTO,
    emoji: String,
    senderName: String
  ) async throws -> MessageDTO? {
    try operationGate.requireActive(radioID: target.radioID, throwing: ChatSendQueueServiceError.notConnected)
    if try await dataStore.reactionExists(
      messageID: target.id,
      senderName: senderName,
      emoji: emoji
    ) {
      return nil
    }
    try operationGate.requireActive(radioID: target.radioID, throwing: ChatSendQueueServiceError.notConnected)
    let messageID = try await messageFacade.enqueueReaction(
      targetMessageID: target.id,
      emoji: emoji,
      contactID: target.contactID,
      channelIndex: target.channelIndex,
      senderName: senderName
    )
    return try await dataStore.fetchMessage(id: messageID)
  }
}

public actor ReactionService {
  public init(
    dataStore _: RustDataStore? = nil,
    messageFacade _: RustMessageFacade? = nil
  ) {}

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
