import Foundation
import MC1Services
import OSLog
import SwiftUI

@Observable
@MainActor
final class ConversationListViewModel {
  struct Dependencies {
    var dataStore: @MainActor () -> DataStore?
    var notificationService: @MainActor () -> NotificationService?
    var syncCoordinator: @MainActor () -> SyncCoordinator?
    var connectionState: @MainActor () -> DeviceConnectionState
    var currentRadioID: @MainActor () -> UUID?
  }

  struct LastMessagePreviewFetcher: Sendable {
    var fetchContactMessages: @Sendable (DataStore, UUID, [UUID], Int) async throws -> [UUID: [MessageDTO]]
    var fetchChannelMessages: @Sendable (DataStore, [(radioID: UUID, id: UUID)], Int) async throws -> [UUID: [MessageDTO]]

    static let live = LastMessagePreviewFetcher(
      fetchContactMessages: { store, radioID, contactIDs, limit in
        try await store.fetchLastMessages(radioID: radioID, contactIDs: contactIDs, limit: limit)
      },
      fetchChannelMessages: { store, channels, limit in
        try await store.fetchLastChannelMessages(channels: channels, limit: limit)
      }
    )
  }

  private static let lastMessagePreviewFetchLimit = 1

  private enum ReadStateConversationKind: Hashable {
    case direct, channel, room
  }

  private struct ReadStateOperationKey: Hashable {
    let storeID: ObjectIdentifier
    let radioID: UUID
    let kind: ReadStateConversationKind
    let rowID: UUID
  }

  private struct ReadStateTask {
    let id: UUID
    let task: Task<Void, Never>
  }

  private static var latestReadStateOperations: [ReadStateOperationKey: UUID] = [:]
  private static var pendingReadStateTasks: [ReadStateOperationKey: ReadStateTask] = [:]

  static let noMessageSentinel = Date.distantPast

  let logger = Logger(subsystem: "com.mc1", category: "ConversationListViewModel")

  var conversationSnapshot: ConversationSnapshot = .empty
  var snapshotGeneration: Int = 0
  @ObservationIgnored var conversations: [ContactDTO] = []
  var retainingDirectContactIDs: Set<UUID>?
  @ObservationIgnored var channels: [ChannelDTO] = []
  @ObservationIgnored var roomSessions: [RoomMembershipDTO] = []
  @ObservationIgnored var pendingRemovalIDs: Set<UUID> = []
  var deletingIDs: Set<UUID> = []
  @ObservationIgnored var reloadTask: Task<Void, Never>?

  var isLoading = false
  var hasLoadedOnce = false
  var errorMessage: String?
  var errorBannerMessage: String?

  var lastMessageCache: [UUID: MessageDTO] = [:]
  @ObservationIgnored var meshSeqPreviewCache: [UUID: (content: MessageContent, preview: String?)] = [:]
  var failedSendConversationIDs: Set<UUID> = []
  @ObservationIgnored var failedSendRefreshGeneration = 0

  @ObservationIgnored private var dataStoreProvider: @MainActor () -> DataStore? = { nil }
  var dataStore: DataStore? {
    dataStoreProvider()
  }

  @ObservationIgnored private var notificationServiceProvider: @MainActor () -> NotificationService? = { nil }
  var notificationService: NotificationService? {
    notificationServiceProvider()
  }

  @ObservationIgnored private var syncCoordinatorProvider: @MainActor () -> SyncCoordinator? = { nil }
  var syncCoordinator: SyncCoordinator? {
    syncCoordinatorProvider()
  }

  @ObservationIgnored var connectionStateProvider: @MainActor () -> DeviceConnectionState = { .disconnected }
  @ObservationIgnored var currentRadioIDProvider: @MainActor () -> UUID? = { nil }

  @ObservationIgnored let notificationDefaults: UserDefaults
  @ObservationIgnored let notificationSystemOperations: NotificationService.SystemOperations
  @ObservationIgnored let lastMessagePreviewFetcher: LastMessagePreviewFetcher

  init(
    notificationDefaults: UserDefaults = .standard,
    notificationSystemOperations: NotificationService.SystemOperations = .live,
    lastMessagePreviewFetcher: LastMessagePreviewFetcher = .live
  ) {
    self.notificationDefaults = notificationDefaults
    self.notificationSystemOperations = notificationSystemOperations
    self.lastMessagePreviewFetcher = lastMessagePreviewFetcher
  }

  func configure(dependencies: Dependencies) {
    dataStoreProvider = dependencies.dataStore
    notificationServiceProvider = dependencies.notificationService
    syncCoordinatorProvider = dependencies.syncCoordinator
    connectionStateProvider = dependencies.connectionState
    currentRadioIDProvider = dependencies.currentRadioID
  }

  var allConversations: [Conversation] {
    conversationSnapshot.pinned + conversationSnapshot.others
  }

  var pinnedConversations: [Conversation] {
    conversationSnapshot.pinned
  }

  var unpinnedConversations: [Conversation] {
    conversationSnapshot.others
  }

  func recomputeSnapshot() {
    let contactConversations = conversations
      .filter { $0.type != .repeater && $0.type != .sensor && !$0.isBlocked && !pendingRemovalIDs.contains($0.id) }
      .map { Conversation.direct($0) }
    let channelConversations = channels
      .filter { (!$0.name.isEmpty || $0.hasSecret) && !pendingRemovalIDs.contains($0.id) }
      .map { Conversation.channel($0) }
    let roomConversations = roomSessions
      .filter { !pendingRemovalIDs.contains($0.id) }
      .map { Conversation.room($0) }
    let all = contactConversations + channelConversations + roomConversations

    let newSnapshot = ConversationSnapshot(
      pinned: sortedByLastMessage(all.filter(\.isPinned)),
      others: sortedByLastMessage(all.filter { !$0.isPinned })
    )

    guard newSnapshot != conversationSnapshot else { return }

    conversationSnapshot = newSnapshot
    snapshotGeneration &+= 1
  }

  func reconcilePendingRemovals() {
    guard !pendingRemovalIDs.isEmpty else { return }
    let presentIDs = Set(conversations.map(\.id))
      .union(channels.map(\.id))
      .union(roomSessions.map(\.id))
    pendingRemovalIDs.formIntersection(presentIDs)
  }

  func sortedByLastMessage(_ items: [Conversation]) -> [Conversation] {
    items.sorted { ($0.lastMessageDate ?? Self.noMessageSentinel) > ($1.lastMessageDate ?? Self.noMessageSentinel) }
  }

  func setNotificationLevel(_ conversation: Conversation, level: NotificationLevel) async {
    guard connectionStateProvider() == .ready else { return }
    let originalLevel = conversation.notificationLevel
    let radioID = switch conversation {
    case let .direct(contact): contact.radioID
    case let .channel(channel): channel.radioID
    case let .room(session): session.radioID
    }

    let dataStore = dataStore
    let notificationService = notificationService

    updateConversationNotificationLevel(conversation, level: level)

    do {
      switch conversation {
      case let .direct(contact):
        try await dataStore?.setContactMuted(contact.id, isMuted: level == .muted)
      case let .channel(channel):
        try await dataStore?.setChannelNotificationLevel(channel.id, level: level)
      case let .room(session):
        try await dataStore?.setSessionNotificationLevel(session.id, level: level)
      }
      // `updateContactLocalFields` does not bump conversation dirty epochs; channel and room updates do.
      if case .direct = conversation,
         let dataStore,
         currentRadioIDProvider() == radioID,
         self.dataStore === dataStore {
        syncCoordinator?.notifyConversationsChanged()
      }
      await notificationService?.updateBadgeCount()
    } catch {
      updateConversationNotificationLevel(conversation, level: originalLevel)
      logger.error("Failed to set notification level: \(error)")
    }
  }

  func liveConversation(id: UUID) -> Conversation? {
    _ = snapshotGeneration
    if let contact = conversations.first(where: { $0.id == id }) {
      return .direct(contact)
    }
    if let channel = channels.first(where: { $0.id == id }) {
      return .channel(channel)
    }
    if let session = roomSessions.first(where: { $0.id == id }) {
      return .room(session)
    }
    return nil
  }

  func toggleMute(_ conversation: Conversation) async {
    guard let current = liveConversation(id: conversation.id) else { return }
    let newLevel: NotificationLevel = current.isMuted ? .all : .muted
    await setNotificationLevel(current, level: newLevel)
  }

  func toggleMentionsOnly(_ conversation: Conversation) async {
    guard let current = liveConversation(id: conversation.id) else { return }
    guard case .channel = current else { return }
    let newLevel: NotificationLevel = current.notificationLevel == .mentionsOnly ? .all : .mentionsOnly
    await setNotificationLevel(current, level: newLevel)
  }

  private func updateConversationNotificationLevel(_ conversation: Conversation, level: NotificationLevel) {
    updateConversation(
      conversation,
      direct: { $0.with(isMuted: level == .muted) },
      channel: { $0.with(notificationLevel: level) },
      room: { $0.with(notificationLevel: level) }
    )
  }

  func setPinned(_ conversation: Conversation, isPinned: Bool) async throws {
    try await writePin(conversation, isPinned: isPinned, disableAnimation: false)
  }

  func togglePinned(_ conversation: Conversation, disableAnimation: Bool = false) async {
    guard let current = liveConversation(id: conversation.id) else { return }
    do {
      try await writePin(current, isPinned: !current.isPinned, disableAnimation: disableAnimation)
    } catch {
      errorMessage = error.userFacingMessage
    }
  }

  private func writePin(_ conversation: Conversation, isPinned: Bool, disableAnimation: Bool) async throws {
    let listed = liveConversation(id: conversation.id)
    let current = listed ?? conversation
    let original = current.isPinned
    guard listed == nil || original != isPinned else { return }
    guard let dataStore else { throw ChatPinError.storeUnavailable }

    let isListed = listed != nil
    if isListed {
      applyPinUpdate(current, isPinned: isPinned, disableAnimation: disableAnimation)
    }

    do {
      switch current {
      case let .direct(contact):
        try await dataStore.setContactPinned(contact.id, isPinned: isPinned)
      case let .channel(channel):
        try await dataStore.setChannelPinned(channel.id, isPinned: isPinned)
      case let .room(session):
        try await dataStore.setSessionPinned(session.id, isPinned: isPinned)
      }
    } catch {
      if isListed {
        applyPinUpdate(current, isPinned: original, disableAnimation: disableAnimation)
      }
      logger.error("Failed to save chat pin: \(error)")
      throw error
    }
  }

  private func applyPinUpdate(_ conversation: Conversation, isPinned: Bool, disableAnimation: Bool) {
    let update = {
      self.updateConversationPinState(conversation, isPinned: isPinned)
    }
    if disableAnimation {
      var transaction = Transaction()
      transaction.disablesAnimations = true
      withTransaction(transaction) {
        update()
      }
    } else {
      update()
    }
  }

  private func updateConversationPinState(_ conversation: Conversation, isPinned: Bool) {
    updateConversation(
      conversation,
      direct: { $0.with(isPinned: isPinned) },
      channel: { $0.with(isPinned: isPinned) },
      room: { $0.with(isPinned: isPinned) }
    )
  }

  private func updateConversation(
    _ conversation: Conversation,
    direct mapDirect: (ContactDTO) -> ContactDTO,
    channel mapChannel: (ChannelDTO) -> ChannelDTO,
    room mapRoom: (RoomMembershipDTO) -> RoomMembershipDTO
  ) {
    switch conversation {
    case let .direct(contact):
      if let index = conversations.firstIndex(where: { $0.id == contact.id }) {
        conversations[index] = mapDirect(conversations[index])
      }
    case let .channel(channel):
      if let index = channels.firstIndex(where: { $0.id == channel.id }) {
        channels[index] = mapChannel(channels[index])
      }
    case let .room(session):
      if let index = roomSessions.firstIndex(where: { $0.id == session.id }) {
        roomSessions[index] = mapRoom(roomSessions[index])
      }
    }
    recomputeSnapshot()
  }

  func clearConversations() {
    conversations = []
    channels = []
    roomSessions = []
    pendingRemovalIDs = []
    deletingIDs = []
    lastMessageCache = [:]
    meshSeqPreviewCache = [:]
    failedSendRefreshGeneration &+= 1
    failedSendConversationIDs = []
    retainingDirectContactIDs = nil
    recomputeSnapshot()
  }

  func isDeletePending(_ id: UUID) -> Bool {
    pendingRemovalIDs.contains(id) || deletingIDs.contains(id)
  }

  func removeConversation(_ conversation: Conversation) {
    pendingRemovalIDs.insert(conversation.id)
    withAnimation(.snappy) {
      switch conversation {
      case let .direct(contact):
        conversations = conversations.filter { $0.id != contact.id }
      case let .channel(channel):
        channels = channels.filter { $0.id != channel.id }
      case let .room(session):
        roomSessions = roomSessions.filter { $0.id != session.id }
      }
      recomputeSnapshot()
    }
  }

  func restoreConversation(_ conversation: Conversation) {
    pendingRemovalIDs.remove(conversation.id)
    withAnimation(.snappy) {
      switch conversation {
      case let .direct(contact):
        if !conversations.contains(where: { $0.id == contact.id }) {
          conversations.append(contact)
        }
      case let .channel(channel):
        if !channels.contains(where: { $0.id == channel.id }) {
          channels.append(channel)
        }
      case let .room(session):
        if !roomSessions.contains(where: { $0.id == session.id }) {
          roomSessions.append(session)
        }
      }
      recomputeSnapshot()
    }
  }

  func confirmDirectRemoval(_ contact: ContactDTO) {
    pendingRemovalIDs.remove(contact.id)
    conversations.removeAll { $0.id == contact.id }
    recomputeSnapshot()
  }

  func deleteDirectConversation(for contact: ContactDTO) async throws {
    guard connectionStateProvider() == .ready, let dataStore else {
      throw ConversationActionError.notConnected
    }

    try await dataStore.clearDirectConversation(radioID: contact.radioID, contactID: contact.id)
    await notificationService?.updateBadgeCount()
  }

  private func fetchRetainingDirectContactIDs(radioID: UUID) async -> Set<UUID>? {
    guard let dataStore else { return nil }
    do {
      return try await dataStore.fetchContactIDs(radioID: radioID)
    } catch {
      logger.error("fetchContactIDs failed: \(error.localizedDescription)")
      return nil
    }
  }

  @discardableResult
  func requestConversationReload() -> Task<Void, Never>? {
    reloadTask?.cancel()
    guard let radioID = currentRadioIDProvider() else {
      reloadTask = nil
      clearConversations()
      hasLoadedOnce = true
      return nil
    }
    let task = Task { @MainActor [weak self] in
      guard let self else { return }
      await performConversationReload(radioID: radioID)
    }
    reloadTask = task
    return task
  }

  private func performConversationReload(radioID: UUID) async {
    guard let dataStore else { return }
    isLoading = true
    defer { isLoading = false }

    async let contactIDsTask = fetchRetainingDirectContactIDs(radioID: radioID)

    let snapshot: ConversationListSnapshot?
    var banner: String?
    do {
      snapshot = try await dataStore.fetchConversationListSnapshot(radioID: radioID)
    } catch is CancellationError {
      return
    } catch {
      snapshot = nil
      banner = L10n.Chats.Chats.Error.loadConversationsFailed
      logger.error("performConversationReload fetchConversationListSnapshot failed: \(error.localizedDescription)")
    }
    if Task.isCancelled { return }

    let fetchedContactIDs = await contactIDsTask
    if Task.isCancelled { return }

    if let snapshot {
      conversations = snapshot.contacts
      channels = snapshot.channels
      roomSessions = snapshot.rooms
      var updatedLastMessages: [UUID: MessageDTO] = [:]
      updatedLastMessages.reserveCapacity(snapshot.lastMessagesByConversationID.count)
      for (conversationID, message) in snapshot.lastMessagesByConversationID {
        updatedLastMessages[conversationID] = message
      }
      lastMessageCache = updatedLastMessages
      applyFailedSendKeys(snapshot.failedSendKeys)
    }
    retainingDirectContactIDs = fetchedContactIDs
    errorBannerMessage = banner
    reconcilePendingRemovals()
    recomputeSnapshot()
    hasLoadedOnce = true
  }

  func lastMessagePreview(id: UUID) -> String? {
    guard let message = lastMessageCache[id] else { return nil }
    switch message.content {
    case .mcoImageBytes:
      return L10n.Chats.Chats.Mcoimg.image
    case let .meshSeqBytes(bytes):
      if let cached = meshSeqPreviewCache[id], cached.content == message.content {
        return cached.preview ?? L10n.Chats.Chats.Meshseq.sequence
      }
      let preview = MeshSeqCodec.fastSummary(
        bytes: bytes,
        fallbackTitle: L10n.Chats.Chats.Meshseq.sequence
      )
      meshSeqPreviewCache[id] = (content: message.content, preview: preview)
      return preview ?? L10n.Chats.Chats.Meshseq.sequence
    case let .text(text, hasInlineMedia):
      if hasInlineMedia {
        if MCOImageCodec.isMCOImageText(text) { return L10n.Chats.Chats.Mcoimg.image }
        if MeshSeqCodec.containsTextPrefix(text) {
          if let cached = meshSeqPreviewCache[id], cached.content == message.content {
            return cached.preview ?? MECPCatalog.displayText(text)
          }
          if let preview = MeshSeqCodec.fastDisplaySummaryText(
            for: text,
            fallbackTitle: L10n.Chats.Chats.Meshseq.sequence
          ) {
            meshSeqPreviewCache[id] = (content: message.content, preview: preview)
            return preview
          }
          meshSeqPreviewCache[id] = (content: message.content, preview: nil)
        }
      }
      return MECPCatalog.displayText(text)
    }
  }

  func loadLastMessagePreviews() async {
    guard let dataStore else { return }

    if !conversations.isEmpty {
      do {
        for (radioID, radioConversations) in Dictionary(grouping: conversations, by: \.radioID) {
          let contactMessages = try await lastMessagePreviewFetcher.fetchContactMessages(
            dataStore,
            radioID,
            radioConversations.map(\.id),
            Self.lastMessagePreviewFetchLimit
          )
          for contact in radioConversations {
            if let lastMessage = contactMessages[contact.id]?.last {
              lastMessageCache[contact.id] = lastMessage
            } else {
              lastMessageCache.removeValue(forKey: contact.id)
            }
          }
        }
      } catch {
        logger.warning("Failed to load contact message previews: \(error)")
      }
    }

    if !channels.isEmpty {
      do {
        let channelParams = channels.map { (radioID: $0.radioID, id: $0.id) }
        let channelMessages = try await lastMessagePreviewFetcher.fetchChannelMessages(
          dataStore,
          channelParams,
          Self.lastMessagePreviewFetchLimit
        )
        for channel in channels {
          guard let messages = channelMessages[channel.id] else { continue }

          if let lastMessage = messages.last {
            lastMessageCache[channel.id] = lastMessage
          } else {
            lastMessageCache.removeValue(forKey: channel.id)
          }
        }
      } catch {
        logger.warning("Failed to load channel message previews: \(error)")
      }
    }
  }

  func conversationHasFailedSend(_ id: UUID) -> Bool {
    failedSendConversationIDs.contains(id)
  }

  func applyFailedSendKeys(_ keys: FailedSendConversationKeys) {
    failedSendConversationIDs = keys.contactIDs
      .union(keys.channelIDs)
      .union(keys.roomMembershipIDs)
  }

  func refreshFailedSendIndicators() async {
    failedSendRefreshGeneration &+= 1
    let generation = failedSendRefreshGeneration
    guard let dataStore, let radioID = currentRadioIDProvider() else {
      failedSendConversationIDs = []
      return
    }
    do {
      let keys = try await dataStore.fetchFailedSendConversationKeys(radioID: radioID)
      guard generation == failedSendRefreshGeneration, !Task.isCancelled else { return }
      applyFailedSendKeys(keys)
    } catch is CancellationError {
      return
    } catch {
      guard generation == failedSendRefreshGeneration, !Task.isCancelled else { return }
      logger.warning("Failed to load failed-send indicators: \(error)")
    }
  }

  func shouldRefreshFailedSendIndicators(for event: MessageEvent) -> Bool {
    switch event {
    case .messageFailed, .messageResent, .roomMessageFailed:
      true
    case let .reactionStatusResolved(_, _, status, _, _, _):
      status.hasFailed || !failedSendConversationIDs.isEmpty
    case .reactionDeleted:
      !failedSendConversationIDs.isEmpty
    case .messageStatusResolved, .roomMessageStatusUpdated:
      !failedSendConversationIDs.isEmpty
    case .directMessageReceived, .channelMessageReceived, .roomMessageReceived,
         .messageRetrying, .heardRepeatRecorded, .reactionReceived,
         .messagesRegionUpdated, .routingChanged:
      false
    }
  }

  func setReadState(_ conversation: Conversation, isRead: Bool) async {
    let radioID = switch conversation {
    case let .direct(contact): contact.radioID
    case let .channel(channel): channel.radioID
    case let .room(session): session.radioID
    }
    let capturedStore = dataStore
    let ownsList: @MainActor () -> Bool = { [weak self] in
      guard let self else { return false }
      return currentRadioIDProvider() == radioID && dataStore === capturedStore
    }
    guard let capturedStore else {
      if !Task.isCancelled, ownsList() { errorMessage = L10n.Chats.Chats.Error.readStateSaveFailed }
      return
    }
    let kind: ReadStateConversationKind = switch conversation {
    case .direct: .direct
    case .channel: .channel
    case .room: .room
    }
    let key = ReadStateOperationKey(
      storeID: ObjectIdentifier(capturedStore), radioID: radioID, kind: kind, rowID: conversation.id
    )
    let operationID = UUID()
    Self.latestReadStateOperations[key] = operationID
    defer {
      if Self.latestReadStateOperations[key] == operationID { Self.latestReadStateOperations[key] = nil }
      if Self.pendingReadStateTasks[key]?.id == operationID { Self.pendingReadStateTasks[key] = nil }
    }

    let identifiers: [String] = if isRead {
      switch conversation {
      case let .direct(contact):
        await NotificationService.deliveredNotificationIdentifiers(
          forContactID: contact.id, systemOperations: notificationSystemOperations
        )
      case let .channel(channel):
        await NotificationService.deliveredNotificationIdentifiers(
          forChannelID: channel.id,
          radioID: radioID,
          legacyChannelIndex: channel.slotIndex,
          systemOperations: notificationSystemOperations
        )
      case let .room(session):
        await NotificationService.deliveredNotificationIdentifiers(
          forRoomSessionID: session.id, systemOperations: notificationSystemOperations
        )
      }
    } else {
      []
    }

    guard Self.latestReadStateOperations[key] == operationID else { return }
    let predecessor = Self.pendingReadStateTasks[key]?.task
    let task = Task { @MainActor in
      await predecessor?.value
      guard Self.latestReadStateOperations[key] == operationID else { return }

      do {
        switch conversation {
        case let .direct(contact):
          try await capturedStore.setContactReadState(contact.id, isRead: isRead)
        case let .channel(channel):
          try await capturedStore.setChannelReadState(channel.id, isRead: isRead)
        case let .room(session):
          try await capturedStore.setRoomReadState(session.id, isRead: isRead)
        }
      } catch {
        logger.error("Failed to save conversation read state: \(error)")
        if !Task.isCancelled, ownsList(), Self.latestReadStateOperations[key] == operationID {
          errorMessage = L10n.Chats.Chats.Error.readStateSaveFailed
        }
        return
      }

      if !identifiers.isEmpty {
        notificationSystemOperations.removeDeliveredNotifications(identifiers)
      }
      guard !Task.isCancelled, ownsList() else { return }
      let reload = requestConversationReload()
      await withTaskCancellationHandler {
        await reload?.value
      } onCancel: {
        reload?.cancel()
      }
      guard !Task.isCancelled, ownsList() else { return }
      await refreshReadStateBadge(dataStore: capturedStore, radioID: radioID)
    }
    Self.pendingReadStateTasks[key] = ReadStateTask(id: operationID, task: task)
    await withTaskCancellationHandler {
      await task.value
    } onCancel: {
      task.cancel()
    }
  }

  func refreshReadStateBadge(dataStore: DataStore, radioID: UUID) async {
    let capturedService = notificationService
    let shouldPublish: @MainActor () -> Bool = { [weak self] in
      guard let self else { return false }
      return currentRadioIDProvider() == radioID
        && self.dataStore === dataStore && notificationService === capturedService
    }
    guard !Task.isCancelled, shouldPublish() else { return }
    if let capturedService {
      await capturedService.updateBadgeCount(shouldPublish: shouldPublish)
      return
    }
    do {
      let counts = try await dataStore.getTotalUnreadCounts(radioID: radioID)
      guard !Task.isCancelled, shouldPublish() else { return }
      await NotificationService.updateAppIconBadge(
        unreadCounts: counts,
        notificationDefaults: notificationDefaults,
        systemOperations: notificationSystemOperations
      )
    } catch {
      logger.error("Failed to refresh app icon badge: \(error)")
    }
  }
}
