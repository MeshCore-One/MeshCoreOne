import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

// MARK: - Test Helpers

private func createTestContact(
  radioID: UUID = UUID(),
  name: String = "TestContact",
  type: ContactType = .chat,
  isBlocked: Bool = false
) -> ContactDTO {
  let now = UInt32(Date().timeIntervalSince1970)
  return ContactDTO(
    id: UUID(),
    radioID: radioID,
    publicKey: Data((0..<ProtocolLimits.publicKeySize).map { _ in UInt8.random(in: 0...255) }),
    name: name,
    typeRawValue: type.rawValue,
    flags: 0,
    outPathLength: 2,
    outPath: Data([0x01, 0x02]),
    lastAdvertTimestamp: now,
    latitude: 0,
    longitude: 0,
    lastModified: now,
    lastHeardTimestamp: 0,
    nickname: nil,
    isBlocked: isBlocked,
    isMuted: false,
    isFavorite: false,
    lastMessageDate: nil,
    unreadCount: 0
  )
}

private func createTestMessage(
  timestamp: UInt32,
  createdAt: Date? = nil,
  sortDate: Date? = nil,
  text: String = "Test message"
) -> MessageDTO {
  let resolvedCreatedAt = createdAt ?? Date(timeIntervalSince1970: TimeInterval(timestamp))
  return MessageDTO(
    id: UUID(),
    radioID: UUID(),
    contactID: UUID(),
    channelIndex: nil,
    text: text,
    timestamp: timestamp,
    createdAt: resolvedCreatedAt,
    sortDate: sortDate,
    direction: .outgoing,
    status: .sent,
    textType: .plain,
    ackCode: nil,
    pathLength: 0,
    snr: nil,
    senderKeyPrefix: nil,
    senderNodeName: nil,
    isRead: false,
    replyToID: nil,
    roundTripTime: nil,
    heardRepeats: 0,
    retryAttempt: 0,
    maxRetryAttempts: 0
  )
}

private func createChannelMessage(
  timestamp: UInt32,
  createdAt: Date? = nil,
  senderName: String? = nil,
  isOutgoing: Bool = false,
  text: String = "Test message"
) -> MessageDTO {
  MessageDTO(
    id: UUID(),
    radioID: UUID(),
    contactID: nil, // nil = channel message
    channelIndex: 0,
    text: text,
    timestamp: timestamp,
    createdAt: createdAt ?? Date(timeIntervalSince1970: TimeInterval(timestamp)),
    direction: isOutgoing ? .outgoing : .incoming,
    status: isOutgoing ? .sent : .delivered,
    textType: .plain,
    ackCode: nil,
    pathLength: 0,
    snr: nil,
    senderKeyPrefix: nil, // Always nil for channel messages per MeshCore protocol
    senderNodeName: senderName,
    isRead: false,
    replyToID: nil,
    roundTripTime: nil,
    heardRepeats: 0,
    retryAttempt: 0,
    maxRetryAttempts: 0
  )
}

/// Builds a calendar date at a specific day and time in the current calendar.
private func makeDate(_ year: Int, _ month: Int, _ day: Int, _ hour: Int, _ minute: Int = 0) -> Date {
  Calendar.current.date(from: DateComponents(year: year, month: month, day: day, hour: hour, minute: minute))!
}

/// Sender-clock timestamp for a day/time. Day-divider detection keys on
/// `MessageDTO.senderDate`, which derives from `timestamp`, so this drives the real path.
private func makeTimestamp(_ year: Int, _ month: Int, _ day: Int, _ hour: Int, _ minute: Int = 0) -> UInt32 {
  UInt32(makeDate(year, month, day, hour, minute).timeIntervalSince1970)
}

private func envInputs(isDark: Bool, mapBasemapIsDark: Bool) -> EnvInputs {
  let base = EnvInputs.default
  return EnvInputs(
    autoPlayGIFs: base.autoPlayGIFs,
    showIncomingPath: base.showIncomingPath,
    showIncomingHopCount: base.showIncomingHopCount,
    showIncomingRegion: base.showIncomingRegion,
    showIncomingHeardCount: base.showIncomingHeardCount,
    showIncomingSendTime: base.showIncomingSendTime,
    previewsEnabled: base.previewsEnabled,
    isHighContrast: base.isHighContrast,
    isDark: isDark,
    mapBasemapIsDark: mapBasemapIsDark,
    showMapPreviews: base.showMapPreviews,
    isOffline: base.isOffline,
    currentUserName: base.currentUserName,
    themeID: base.themeID,
    contentSizeCategory: base.contentSizeCategory,
    preferredLanguageCode: base.preferredLanguageCode
  )
}

@MainActor
private func formattedBody(of viewModel: ChatViewModel) -> AttributedString? {
  guard let item = viewModel.items.first else { return nil }
  for fragment in item.content {
    if case let .text(payload) = fragment {
      return payload.formatted
    }
  }
  return nil
}

// MARK: - ChatViewModel Tests

@Suite("ChatViewModel Tests")
@MainActor
struct ChatViewModelTests {
  /// `ChatViewModel.makeBuildInputs` calls `MapSnapshotStore.shared.isResolved`,
  /// which lazily initializes the process-lifetime singleton. Swift Testing
  /// constructs a fresh suite instance per `@Test`, so resetting the singleton
  /// here keeps `resolvedKeys`, `imageEntries`, and `failed` from leaking
  /// between tests in this suite (and from earlier suites that touched it).
  init() {
    MapSnapshotStore.shared.clear()
  }

  // MARK: - Timestamp Logic Tests

  @Test(arguments: [
    (nil as UInt32?, UInt32(1000), true),
    (1000, 1000, false),
    (1000, 1060, false),
    (1000, 1300, false),
    (1000, 1301, true),
    (1000, 87400, true)
  ])
  func `Timestamp visibility follows the 5-minute send-time threshold`(
    previousTimestamp: UInt32?,
    currentTimestamp: UInt32,
    expectedShowTimestamp: Bool
  ) {
    let previous = previousTimestamp.map { createTestMessage(timestamp: $0) }
    let current = createTestMessage(timestamp: currentTimestamp)
    let flags = ChatMessageBakeState.computeDisplayFlags(for: current, previous: previous, next: nil)
    #expect(flags.showTimestamp == expectedShowTimestamp)
  }

  @Test
  func `Divider grouping keys on send time rather than sortDate or createdAt drain anchors`() {
    let sharedAnchor = Date(timeIntervalSince1970: 5_000_000)
    let earlier = createTestMessage(timestamp: 1000, sortDate: sharedAnchor)
    let later = createTestMessage(timestamp: 1600, sortDate: sharedAnchor)
    #expect(ChatMessageBakeState.computeDisplayFlags(for: later, previous: earlier, next: nil).showTimestamp == true)

    let splitSort1 = createTestMessage(timestamp: 1000, sortDate: Date(timeIntervalSince1970: 1_000_000))
    let splitSort2 = createTestMessage(timestamp: 1001, sortDate: Date(timeIntervalSince1970: 1_000_600))
    #expect(ChatMessageBakeState.computeDisplayFlags(for: splitSort2, previous: splitSort1, next: nil).showTimestamp == false)

    let splitDrain1 = createTestMessage(timestamp: 1000, createdAt: Date(timeIntervalSince1970: 2_000_000))
    let splitDrain2 = createTestMessage(timestamp: 1001, createdAt: Date(timeIntervalSince1970: 2_000_600))
    #expect(ChatMessageBakeState.computeDisplayFlags(for: splitDrain2, previous: splitDrain1, next: nil).showTimestamp == false)
  }

  @Test
  @MainActor
  func `Unread divider lands on the first unread row of the recent block`() {
    // Block-at-reconnect layout: older already-read rows, then a recent unread block
    // at the tail. The positional divider must land on the block's first row. This also
    // guards against a regression to a first(where: { !$0.isRead }) scan — every row here
    // has the default isRead == false, so such a scan would wrongly pick index 0.
    let vm = ChatViewModel()
    let readCount = 8
    let unreadCount = 12
    var messages: [MessageDTO] = []
    let readBase = Date(timeIntervalSince1970: 1_000_000)
    for i in 0..<readCount {
      messages.append(createTestMessage(
        timestamp: UInt32(1000 + i),
        sortDate: readBase.addingTimeInterval(TimeInterval(i)),
        text: "read \(i)"
      ))
    }
    let anchor = Date(timeIntervalSince1970: 2_000_000)
    for i in 0..<unreadCount {
      messages.append(createTestMessage(
        timestamp: UInt32(5000 + i),
        sortDate: anchor,
        text: "unread \(i)"
      ))
    }
    let firstUnread = messages[readCount]

    vm.bake.computeDividerPosition(from: messages, unreadCount: unreadCount, isDM: true)

    #expect(vm.bake.newMessagesDividerMessageID == firstUnread.id)
  }

  @Test
  @MainActor
  func `Divider id advances past a filtered-out outgoing reaction at the boundary`() {
    // The positional boundary can land on a sent outgoing reaction, which
    // filterOutgoingReactionMessages drops before buildItems. Keying the divider on that
    // id yields a visible-but-dead button (scrollToItem early-returns on the missing id), so
    // the divider must advance to the next visible row.
    let vm = ChatViewModel()
    let unreadCount = 11
    var messages: [MessageDTO] = []
    for i in 0..<2 {
      messages.append(createTestMessage(timestamp: UInt32(1000 + i), text: "older \(i)"))
    }
    // boundaryIndex = count(13) - unreadCount(11) = 2 → this hidden reaction row.
    let reaction = createTestMessage(timestamp: 1002, text: "👍\nABCDEFGH")
    messages.append(reaction)
    let firstVisibleUnread = createTestMessage(timestamp: 1003, text: "unread visible")
    messages.append(firstVisibleUnread)
    for i in 0..<9 {
      messages.append(createTestMessage(timestamp: UInt32(1004 + i), text: "unread \(i)"))
    }
    // Guard the fixture: the boundary row must actually be a hidden outgoing reaction.
    #expect(vm.bake.isHiddenOutgoingReaction(reaction, isDM: true))

    vm.bake.computeDividerPosition(from: messages, unreadCount: unreadCount, isDM: true)

    #expect(vm.bake.newMessagesDividerMessageID == firstVisibleUnread.id)
  }

  @Test(arguments: [
    (5, 0, nil as Int?),
    (5, 1, 4),
    (30, 50, 0)
  ])
  @MainActor
  func `Divider position handles zero, single, and clamped-overflow unread counts`(
    messageCount: Int,
    unreadCount: Int,
    expectedIndex: Int?
  ) {
    let vm = ChatViewModel()
    let messages = (0..<messageCount).map { createTestMessage(timestamp: UInt32(1000 + $0), text: "m\($0)") }

    vm.bake.computeDividerPosition(from: messages, unreadCount: unreadCount, isDM: true)

    #expect(vm.bake.newMessagesDividerMessageID == expectedIndex.map { messages[$0].id })
  }

  @Test
  func `buildItems with empty messages produces empty output`() async {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)
    coordinator.seedMessages([])
    viewModel.buildItems()
    await coordinator.buildItemsTask?.value

    #expect(viewModel.items.isEmpty)
    #expect(viewModel.messagesByID.isEmpty)
    #expect(viewModel.itemIndexByID.isEmpty)
  }

  @Test
  func `buildItems clears stale mapPreviewRequestIndex so theme-toggle keys do not leak`() async throws {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)

    // Incoming so the mention run bakes identity color from chrome darkness.
    let message = createChannelMessage(
      timestamp: 1000,
      text: "see 37.7749, -122.4194 @[Ada]"
    )
    viewModel.appendMessageIfNew(message)

    let lightOnline = MapSnapshotRequest(latitude: 37.7749, longitude: -122.4194, isDark: false, isOffline: false)
    #expect(viewModel.bake.mapPreviewRequestIndex[lightOnline]?.contains(message.id) == true)
    let lightMention = try #require(formattedBody(of: viewModel))

    viewModel.applyEnvInputs(envInputs(isDark: false, mapBasemapIsDark: true))
    await coordinator.buildItemsTask?.value

    let darkOnline = MapSnapshotRequest(latitude: 37.7749, longitude: -122.4194, isDark: true, isOffline: false)
    #expect(viewModel.bake.mapPreviewRequestIndex[lightOnline] == nil)
    #expect(viewModel.bake.mapPreviewRequestIndex[darkOnline]?.contains(message.id) == true)
    #expect(formattedBody(of: viewModel) == lightMention)

    viewModel.applyEnvInputs(envInputs(isDark: true, mapBasemapIsDark: false))
    await coordinator.buildItemsTask?.value

    #expect(viewModel.bake.mapPreviewRequestIndex[darkOnline] == nil)
    #expect(viewModel.bake.mapPreviewRequestIndex[lightOnline]?.contains(message.id) == true)
    let darkMention = try #require(formattedBody(of: viewModel))
    #expect(darkMention != lightMention)
  }

  @Test
  func `a themeID-only EnvInputs change rebuilds items with newly baked theme colors`() async throws {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)

    // The hashtag run bakes hashtagColor, which differs between default and ember, so a
    // themeID change must produce a different MessageItem. This guards the deliberate baking of
    // bubble colors into MessageItem that defeats the theme-switch-needs-chat-reconfigure
    // landmine, easy to miss because most themes share white outgoing text.
    let message = createTestMessage(timestamp: 1000, text: "ping #news")
    viewModel.appendMessageIfNew(message)
    let before = try #require(viewModel.items.first)

    let emberEnv = EnvInputs(
      autoPlayGIFs: EnvInputs.default.autoPlayGIFs,
      showIncomingPath: EnvInputs.default.showIncomingPath,
      showIncomingHopCount: EnvInputs.default.showIncomingHopCount,
      showIncomingRegion: EnvInputs.default.showIncomingRegion,
      showIncomingHeardCount: EnvInputs.default.showIncomingHeardCount,
      showIncomingSendTime: EnvInputs.default.showIncomingSendTime,
      previewsEnabled: EnvInputs.default.previewsEnabled,
      isHighContrast: EnvInputs.default.isHighContrast,
      isDark: EnvInputs.default.isDark,
      mapBasemapIsDark: EnvInputs.default.mapBasemapIsDark,
      showMapPreviews: EnvInputs.default.showMapPreviews,
      isOffline: EnvInputs.default.isOffline,
      currentUserName: EnvInputs.default.currentUserName,
      themeID: Theme.ember.id,
      contentSizeCategory: EnvInputs.default.contentSizeCategory,
      preferredLanguageCode: EnvInputs.default.preferredLanguageCode
    )
    viewModel.applyEnvInputs(emberEnv)
    await coordinator.buildItemsTask?.value

    let after = try #require(viewModel.items.first)
    #expect(after.id == before.id)
    #expect(after != before)
  }

  // MARK: - Conversation Filtering Tests

  @Test
  func `allConversations excludes repeaters`() {
    let viewModel = ConversationListViewModel()
    let radioID = UUID()

    // Create a mix of contact types
    let chatContact = createTestContact(radioID: radioID, name: "Alice", type: .chat)
    let chatContact2 = createTestContact(radioID: radioID, name: "Bob", type: .chat)
    let repeaterContact = createTestContact(radioID: radioID, name: "Repeater 1", type: .repeater)
    let anotherRepeater = createTestContact(radioID: radioID, name: "Repeater 2", type: .repeater)

    // Set conversations to include repeaters
    viewModel.conversations = [chatContact, chatContact2, repeaterContact, anotherRepeater]
    viewModel.recomputeSnapshot()

    // Verify allConversations excludes repeaters
    let conversations = viewModel.allConversations
    #expect(conversations.count == 2)

    // Verify only chat contacts are included
    let names = conversations.compactMap { conversation -> String? in
      if case let .direct(contact) = conversation {
        return contact.displayName
      }
      return nil
    }
    #expect(names.contains("Alice"))
    #expect(names.contains("Bob"))
    #expect(!names.contains("Repeater 1"))
    #expect(!names.contains("Repeater 2"))
  }

  @Test
  func `allConversations returns empty when only repeaters exist`() {
    let viewModel = ConversationListViewModel()
    let radioID = UUID()

    // Only repeaters in conversations
    viewModel.conversations = [
      createTestContact(radioID: radioID, name: "Repeater 1", type: .repeater),
      createTestContact(radioID: radioID, name: "Repeater 2", type: .repeater)
    ]
    viewModel.recomputeSnapshot()

    let conversations = viewModel.allConversations
    #expect(conversations.isEmpty)
  }

  // MARK: - Loading State Tests

  @Test
  func `requestConversationReload with nil currentRadioID clears conversations and marks loaded`() {
    let viewModel = ConversationListViewModel()
    viewModel.conversations = [createTestContact(name: "Alice")]
    viewModel.recomputeSnapshot()
    #expect(!viewModel.allConversations.isEmpty)
    #expect(!viewModel.hasLoadedOnce)

    let task = viewModel.requestConversationReload()

    #expect(task == nil)
    #expect(viewModel.conversations.isEmpty)
    #expect(viewModel.allConversations.isEmpty)
    #expect(viewModel.hasLoadedOnce)
  }

  @Test
  func `renderState.phase is .loaded after replaceAll on bound coordinator`() {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)

    coordinator.seedMessages([])

    #expect(viewModel.renderState.phase == .loaded)
    #expect(viewModel.messages.isEmpty)
  }

  @Test
  func `loadMessages settles phase to .loaded when dataStore is nil`() async {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)

    await viewModel.loadMessages(for: createTestContact(), populateMode: .replace)

    #expect(viewModel.renderState.phase == .loaded)
  }

  @Test
  func `loadChannelMessages settles phase to .loaded when dataStore is nil`() async {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)

    let channel = ChannelDTO(
      id: UUID(),
      radioID: UUID(),
      index: 1,
      name: "Test",
      secret: Data(),
      isEnabled: true,
      lastMessageDate: nil,
      unreadCount: 0
    )
    await viewModel.loadChannelMessages(for: channel, populateMode: .replace)

    #expect(viewModel.renderState.phase == .loaded)
  }

  // MARK: - Sender Resolution Tests

  @Test
  func `senderResolutionFor uses message.channelIndex, not currentChannel`() {
    let viewModel = ChatViewModel()
    // Resolution must dispatch on intrinsic message data, not on
    // transient view-model state that may not be set during a rebuild.
    #expect(viewModel.currentChannel == nil)

    let channelMessage = createChannelMessage(
      timestamp: 1_700_000_000,
      senderName: "Alice"
    )

    let resolution = viewModel.bake.senderResolutionFor(channelMessage, senderTables: viewModel.currentSenderTables())

    #expect(resolution.displayName == "Alice")
    #expect(resolution.matchKind == .exact)
  }

  @Test
  func `senderResolutionFor returns wire name for channel msg without senderNodeName via hex fallback`() {
    let viewModel = ChatViewModel()
    #expect(viewModel.currentChannel == nil)

    let prefixBytes = Data([0xAB, 0xCD])
    let message = MessageDTO(
      id: UUID(),
      radioID: UUID(),
      contactID: nil,
      channelIndex: 0,
      text: "hi",
      timestamp: 1_700_000_000,
      createdAt: Date(timeIntervalSince1970: 1_700_000_000),
      direction: .incoming,
      status: .delivered,
      textType: .plain,
      ackCode: nil,
      pathLength: 0,
      snr: nil,
      senderKeyPrefix: prefixBytes,
      senderNodeName: nil,
      isRead: false,
      replyToID: nil,
      roundTripTime: nil,
      heardRepeats: 0,
      retryAttempt: 0,
      maxRetryAttempts: 0
    )

    let resolution = viewModel.bake.senderResolutionFor(message, senderTables: viewModel.currentSenderTables())

    #expect(resolution.displayName == "ABCD")
    #expect(resolution.matchKind == .unresolved)
  }

  // MARK: - Inline Image URL Classification

  @Test
  func `makeBuildInputs classifies an image-extension URL as an inline image`() throws {
    let viewModel = ChatViewModel()
    let message = createTestMessage(timestamp: 1000)
    let imageURL = try #require(URL(string: "https://example.com/photo.png"))
    viewModel.bake.cachedURLs[message.id] = imageURL

    let inputs = viewModel.makeBuildInputs(for: message, previous: nil, next: nil)

    #expect(inputs.isInlineImageURL == true)
  }

  @Test
  func `makeBuildInputs reroutes a URL discovered to serve a page off the inline-image path`() throws {
    // Once the fetch path records an image-extension URL as serving HTML
    // (imageURLsServingPages), the build input must classify it as a link
    // preview, not an inline image, so it neither refetches nor reserves a frame.
    let viewModel = ChatViewModel()
    let message = createTestMessage(timestamp: 1000)
    let pageURL = try #require(URL(string: "https://example.com/photo.png"))
    viewModel.bake.cachedURLs[message.id] = pageURL
    viewModel.bake.imageURLsServingPages.insert(pageURL.absoluteString)

    let inputs = viewModel.makeBuildInputs(for: message, previous: nil, next: nil)

    #expect(inputs.isInlineImageURL == false)
  }

  @Test
  func `senderResolutionFor returns Unknown sentinel for DM messages`() {
    let viewModel = ChatViewModel()
    let dmMessage = createTestMessage(timestamp: 1_700_000_000)

    let resolution = viewModel.bake.senderResolutionFor(dmMessage, senderTables: viewModel.currentSenderTables())

    #expect(resolution.displayName == L10n.Chats.Chats.Message.Sender.unknown)
    #expect(resolution.matchKind == .unresolved)
  }
}

// MARK: - Blocked Contact Filtering Tests

@Suite("Blocked Contact Filtering")
@MainActor
struct BlockedContactFilteringTests {
  @Test
  func `Blocked contacts are excluded from allConversations`() {
    let radioID = UUID()
    let viewModel = ConversationListViewModel()

    // Create contacts - one blocked, one not
    let normalContact = createTestContact(
      radioID: radioID,
      name: "Normal",
      type: .chat,
      isBlocked: false
    )
    let blockedContact = createTestContact(
      radioID: radioID,
      name: "Blocked",
      type: .chat,
      isBlocked: true
    )

    viewModel.conversations = [normalContact, blockedContact]
    viewModel.recomputeSnapshot()

    let conversations = viewModel.allConversations
    #expect(conversations.count == 1)
    if case let .direct(contact) = conversations.first {
      #expect(contact.name == "Normal")
    } else {
      Issue.record("Expected direct conversation")
    }
  }

  @Test
  func `allConversations returns empty when all contacts are blocked`() {
    let radioID = UUID()
    let viewModel = ConversationListViewModel()

    viewModel.conversations = [
      createTestContact(radioID: radioID, name: "Blocked1", type: .chat, isBlocked: true),
      createTestContact(radioID: radioID, name: "Blocked2", type: .chat, isBlocked: true)
    ]
    viewModel.recomputeSnapshot()

    let conversations = viewModel.allConversations
    #expect(conversations.isEmpty)
  }

  @Test
  func `Blocked repeaters are also excluded`() {
    let radioID = UUID()
    let viewModel = ConversationListViewModel()

    // Mix of blocked chat, normal chat, and repeater (blocked or not)
    viewModel.conversations = [
      createTestContact(radioID: radioID, name: "Normal", type: .chat, isBlocked: false),
      createTestContact(radioID: radioID, name: "BlockedChat", type: .chat, isBlocked: true),
      createTestContact(radioID: radioID, name: "Repeater", type: .repeater, isBlocked: false),
      createTestContact(radioID: radioID, name: "BlockedRepeater", type: .repeater, isBlocked: true)
    ]
    viewModel.recomputeSnapshot()

    let conversations = viewModel.allConversations
    #expect(conversations.count == 1)
    if case let .direct(contact) = conversations.first {
      #expect(contact.name == "Normal")
    } else {
      Issue.record("Expected direct conversation with Normal contact")
    }
  }
}

// MARK: - Display Flags Tests

@Suite("Display Flags")
@MainActor
struct DisplayFlagsTests {
  struct SenderGroupingCase: Sendable {
    let prevSender: String?
    let prevOutgoing: Bool
    let prevTimestamp: UInt32?
    let currSender: String?
    let currOutgoing: Bool
    let currTimestamp: UInt32
    let expectedShowSender: Bool
  }

  @Test(arguments: [
    SenderGroupingCase(prevSender: nil, prevOutgoing: false, prevTimestamp: nil, currSender: "Alice", currOutgoing: false, currTimestamp: 1000, expectedShowSender: true),
    SenderGroupingCase(prevSender: "Alice", prevOutgoing: false, prevTimestamp: 1000, currSender: "Alice", currOutgoing: false, currTimestamp: 1060, expectedShowSender: false),
    SenderGroupingCase(prevSender: "Alice", prevOutgoing: false, prevTimestamp: 1000, currSender: "Alice", currOutgoing: false, currTimestamp: 1300, expectedShowSender: false),
    SenderGroupingCase(prevSender: "Alice", prevOutgoing: false, prevTimestamp: 1000, currSender: "Alice", currOutgoing: false, currTimestamp: 1301, expectedShowSender: true),
    SenderGroupingCase(prevSender: "Alice", prevOutgoing: false, prevTimestamp: 1000, currSender: "Bob", currOutgoing: false, currTimestamp: 1060, expectedShowSender: true),
    SenderGroupingCase(prevSender: "Alice", prevOutgoing: false, prevTimestamp: 1000, currSender: nil, currOutgoing: true, currTimestamp: 1060, expectedShowSender: false),
    SenderGroupingCase(prevSender: nil, prevOutgoing: true, prevTimestamp: 1060, currSender: "Alice", currOutgoing: false, currTimestamp: 1120, expectedShowSender: true),
    SenderGroupingCase(prevSender: nil, prevOutgoing: true, prevTimestamp: 1000, currSender: nil, currOutgoing: true, currTimestamp: 1060, expectedShowSender: false),
    SenderGroupingCase(prevSender: "Alice", prevOutgoing: false, prevTimestamp: 1000, currSender: nil, currOutgoing: false, currTimestamp: 1060, expectedShowSender: true),
    SenderGroupingCase(prevSender: "Alice", prevOutgoing: false, prevTimestamp: 1000, currSender: "", currOutgoing: false, currTimestamp: 1060, expectedShowSender: true)
  ])
  func `Channel sender grouping respects sender identity, direction, and 5-minute window`(
    _ tc: SenderGroupingCase
  ) {
    let previous = tc.prevTimestamp.map {
      createChannelMessage(timestamp: $0, senderName: tc.prevSender, isOutgoing: tc.prevOutgoing)
    }
    let current = createChannelMessage(
      timestamp: tc.currTimestamp,
      senderName: tc.currSender,
      isOutgoing: tc.currOutgoing
    )
    #expect(ChatMessageBakeState.computeDisplayFlags(for: current, previous: previous, next: nil).showSenderName == tc.expectedShowSender)
  }

  @Test
  func `Direct messages always show sender flag and direction changes set direction gap`() {
    let dm = createTestMessage(timestamp: 1000, text: "Test")
    #expect(ChatMessageBakeState.computeDisplayFlags(for: dm, previous: nil, next: nil).showSenderName == true)

    let m0 = createChannelMessage(timestamp: 1000, senderName: "Alice")
    let m1 = createChannelMessage(timestamp: 1060, senderName: "Alice", isOutgoing: true)
    let m2 = createChannelMessage(timestamp: 1120, senderName: "Alice")
    #expect(ChatMessageBakeState.computeDisplayFlags(for: m0, previous: nil, next: nil).showDirectionGap == false)
    #expect(ChatMessageBakeState.computeDisplayFlags(for: m1, previous: m0, next: nil).showDirectionGap == true)
    #expect(ChatMessageBakeState.computeDisplayFlags(for: m2, previous: m1, next: nil).showDirectionGap == true)
  }

  @Test(arguments: [
    (nil as UInt32?, makeTimestamp(2024, 5, 1, 10), false, true),
    (makeTimestamp(2024, 5, 1, 10, 0), makeTimestamp(2024, 5, 1, 10, 1), false, false),
    (makeTimestamp(2024, 5, 1, 10), makeTimestamp(2024, 5, 2, 10), false, true),
    (makeTimestamp(2024, 5, 1, 10), makeTimestamp(2024, 5, 2, 10), true, true),
    (makeTimestamp(2024, 5, 1, 23, 58), makeTimestamp(2024, 5, 2, 0, 1), false, true)
  ])
  func `Day divider follows send-time calendar day`(
    prevTimestamp: UInt32?,
    currTimestamp: UInt32,
    sharedReceiveDay: Bool,
    expectedShowDayDivider: Bool
  ) {
    let receiveDay = sharedReceiveDay ? makeDate(2024, 6, 2, 14) : nil
    let prev = prevTimestamp.map { createTestMessage(timestamp: $0, createdAt: receiveDay) }
    let curr = createTestMessage(timestamp: currTimestamp, createdAt: receiveDay)
    #expect(ChatMessageBakeState.computeDisplayFlags(for: curr, previous: prev, next: nil).showDayDivider == expectedShowDayDivider)
  }
}

// MARK: - Inline Image Master + Scope Gating

@Suite("ChatViewModel inline image gating")
@MainActor
struct ChatViewModelImageGatingTests {
  /// Master toggle applied to `EnvInputs`. Only `previewsEnabled` matters here;
  /// the rest mirror `EnvInputs.default`.
  private func makeEnv(previewsEnabled: Bool) -> EnvInputs {
    EnvInputs(
      autoPlayGIFs: true,
      showIncomingPath: false,
      showIncomingHopCount: false,
      showIncomingRegion: false,
      showIncomingHeardCount: false,
      showIncomingSendTime: false,
      previewsEnabled: previewsEnabled,
      isHighContrast: false,
      isDark: false,
      mapBasemapIsDark: false,
      showMapPreviews: false,
      isOffline: false,
      currentUserName: "Me",
      themeID: EnvInputs.defaultThemeID,
      contentSizeCategory: EnvInputs.defaultContentSizeCategory,
      preferredLanguageCode: EnvInputs.defaultPreferredLanguageCode
    )
  }

  /// Scratch `UserDefaults` suite so scope state never leaks into `.standard`.
  private func scratchPreferences(enabled: Bool, autoResolveDM: Bool) -> LinkPreviewPreferences {
    let suite = UserDefaults(suiteName: "ChatVMImageGating-\(UUID().uuidString)")!
    suite.set(enabled, forKey: AppStorageKey.linkPreviewsEnabled.rawValue)
    suite.set(autoResolveDM, forKey: AppStorageKey.linkPreviewsAutoResolveDM.rawValue)
    return LinkPreviewPreferences(defaults: suite)
  }

  private func makeViewModel(
    message: MessageDTO,
    imageURL: URL,
    previewsEnabled: Bool,
    scopeOn: Bool
  ) -> ChatViewModel {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)
    viewModel.appendMessageIfNew(message)
    viewModel.bake.cachedURLs[message.id] = imageURL
    viewModel.envInputs = makeEnv(previewsEnabled: previewsEnabled)
    viewModel.linkPreviewPreferences = scratchPreferences(enabled: previewsEnabled, autoResolveDM: scopeOn)
    return viewModel
  }

  @Test
  func `requestImageFetch parks at disabled when scope is off`() throws {
    let message = createTestMessage(timestamp: 1000, text: "see https://example.com/cat.png")
    let url = try #require(URL(string: "https://example.com/cat.png"))
    let viewModel = makeViewModel(message: message, imageURL: url, previewsEnabled: true, scopeOn: false)

    viewModel.requestImageFetch(for: message.id)

    #expect(viewModel.bake.previewStates[message.id] == .disabled)
    #expect(viewModel.imageFetchTasks[message.id] == nil)
  }

  @Test
  func `requestImageFetch starts a fetch when scope is on`() throws {
    let message = createTestMessage(timestamp: 1000, text: "see https://example.com/cat.png")
    let url = try #require(URL(string: "https://example.com/cat.png"))
    let viewModel = makeViewModel(message: message, imageURL: url, previewsEnabled: true, scopeOn: true)

    viewModel.requestImageFetch(for: message.id)

    #expect(viewModel.imageFetchTasks[message.id] != nil)
    #expect(viewModel.bake.previewStates[message.id] != .disabled)
    viewModel.cancelImageFetch(for: message.id)
  }

  @Test
  func `requestImageFetch is a no-op when link content is off`() throws {
    let message = createTestMessage(timestamp: 1000, text: "see https://example.com/cat.png")
    let url = try #require(URL(string: "https://example.com/cat.png"))
    let viewModel = makeViewModel(message: message, imageURL: url, previewsEnabled: false, scopeOn: true)

    viewModel.requestImageFetch(for: message.id)

    #expect(viewModel.bake.previewStates[message.id] == nil)
    #expect(viewModel.imageFetchTasks[message.id] == nil)
  }

  @Test
  func `shouldRequestImageFetch is false when link content is off`() throws {
    let message = createTestMessage(timestamp: 1000, text: "see https://example.com/cat.png")
    let url = try #require(URL(string: "https://example.com/cat.png"))
    let viewModel = makeViewModel(message: message, imageURL: url, previewsEnabled: false, scopeOn: true)

    #expect(viewModel.shouldRequestImageFetch(for: message.id) == false)
  }

  @Test
  func `shouldRequestImageFetch is true for an image url when link content is on regardless of scope`() throws {
    let message = createTestMessage(timestamp: 1000, text: "see https://example.com/cat.png")
    let url = try #require(URL(string: "https://example.com/cat.png"))
    let viewModel = makeViewModel(message: message, imageURL: url, previewsEnabled: true, scopeOn: false)

    #expect(viewModel.shouldRequestImageFetch(for: message.id) == true)
  }

  @Test
  func `manualFetchImage bypasses the scope gate from a disabled state`() throws {
    let message = createTestMessage(timestamp: 1000, text: "see https://example.com/cat.png")
    let url = try #require(URL(string: "https://example.com/cat.png"))
    let viewModel = makeViewModel(message: message, imageURL: url, previewsEnabled: true, scopeOn: false)

    // Scope-off parks the state at the tap-to-load placeholder.
    viewModel.requestImageFetch(for: message.id)
    #expect(viewModel.bake.previewStates[message.id] == .disabled)

    // The tap fires the fetch despite scope being off.
    viewModel.manualFetchImage(for: message.id)
    #expect(viewModel.imageFetchTasks[message.id] != nil)
    viewModel.cancelImageFetch(for: message.id)
  }

  @Test
  func `manualFetchImage is a no-op when the state is not disabled`() throws {
    let message = createTestMessage(timestamp: 1000, text: "see https://example.com/cat.png")
    let url = try #require(URL(string: "https://example.com/cat.png"))
    let viewModel = makeViewModel(message: message, imageURL: url, previewsEnabled: true, scopeOn: false)

    // Fresh state (nil), not `.disabled`: manualFetchImage must not fire.
    viewModel.manualFetchImage(for: message.id)
    #expect(viewModel.imageFetchTasks[message.id] == nil)
  }

  @Test
  func `retryImageFetch is a no-op when link content is off`() async throws {
    let message = createTestMessage(timestamp: 1000, text: "see https://example.com/cat.png")
    let url = try #require(URL(string: "https://example.com/cat.png"))
    let viewModel = makeViewModel(message: message, imageURL: url, previewsEnabled: false, scopeOn: true)

    await viewModel.retryImageFetch(for: message.id)

    #expect(viewModel.imageFetchTasks[message.id] == nil)
  }

  @Test
  func `retryImageFetch bypasses the scope gate and fetches directly`() async throws {
    let message = createTestMessage(timestamp: 1000, text: "see https://example.com/cat.png")
    let url = try #require(URL(string: "https://example.com/cat.png"))
    let viewModel = makeViewModel(message: message, imageURL: url, previewsEnabled: true, scopeOn: false)

    // A visible retry is an explicit user action: scope off must not bounce it
    // to the tap-to-load placeholder, it must start a fetch directly.
    await viewModel.retryImageFetch(for: message.id)

    #expect(viewModel.imageFetchTasks[message.id] != nil)
    #expect(viewModel.bake.previewStates[message.id] != .disabled)
    viewModel.cancelImageFetch(for: message.id)
  }

  @Test
  func `retryImageFetch is a no-op for a malware-flagged message`() async throws {
    let message = createTestMessage(timestamp: 1000, text: "see https://example.com/cat.png")
    let url = try #require(URL(string: "https://example.com/cat.png"))
    let viewModel = makeViewModel(message: message, imageURL: url, previewsEnabled: true, scopeOn: true)
    viewModel.bake.previewStates[message.id] = .malwareWarning

    await viewModel.retryImageFetch(for: message.id)

    #expect(viewModel.imageFetchTasks[message.id] == nil)
    #expect(viewModel.bake.previewStates[message.id] == .malwareWarning)
  }

  @Test
  func `manualFetchPreview sets malwareWarning on normalized blocked host`() async throws {
    let tempFile = FileManager.default.temporaryDirectory
      .appendingPathComponent("malware-hosts-\(UUID().uuidString).txt")
    try "0.0.0.0 malware-test.example\n".write(to: tempFile, atomically: true, encoding: .utf8)
    defer { try? FileManager.default.removeItem(at: tempFile) }

    let filter = MalwareDomainFilter(cacheFileURL: tempFile, refreshesFromNetwork: false)
    let url = try #require(URL(string: "https://MALWARE-TEST.EXAMPLE./bad"))
    let message = createTestMessage(timestamp: 1000, text: "see \(url.absoluteString)")
    let viewModel = ChatViewModel(isMalwareHost: { await filter.isBlocked($0) })
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)
    viewModel.appendMessageIfNew(message)
    viewModel.bake.cachedURLs[message.id] = url
    viewModel.envInputs = makeEnv(previewsEnabled: false)
    let container = try PersistenceStore.createContainer(inMemory: true)
    let dataStore = PersistenceStore(modelContainer: container)
    viewModel.configure(
      dependencies: .testDefaults(dataStore: { dataStore }),
      onNavigateToMap: nil,
      linkPreviewCache: LinkPreviewCache(),
      chatCoordinatorRegistry: nil,
      conversation: nil
    )
    viewModel.linkPreviewPreferences = scratchPreferences(enabled: false, autoResolveDM: false)

    await viewModel.manualFetchPreview(for: message.id)

    #expect(viewModel.bake.previewStates[message.id] == .malwareWarning)
  }
}

// MARK: - Orphaned Loading Recovery

@Suite("ChatViewModel orphaned loading recovery")
@MainActor
struct ChatViewModelOrphanRecoveryTests {
  private func makeEnv() -> EnvInputs {
    EnvInputs(
      autoPlayGIFs: true,
      showIncomingPath: false,
      showIncomingHopCount: false,
      showIncomingRegion: false,
      showIncomingHeardCount: false,
      showIncomingSendTime: false,
      previewsEnabled: true,
      isHighContrast: false,
      isDark: false,
      mapBasemapIsDark: false,
      showMapPreviews: false,
      isOffline: false,
      currentUserName: "Me",
      themeID: EnvInputs.defaultThemeID,
      contentSizeCategory: EnvInputs.defaultContentSizeCategory,
      preferredLanguageCode: EnvInputs.defaultPreferredLanguageCode
    )
  }

  private func item(_ coordinator: ChatCoordinator, _ messageID: UUID) -> MessageItem? {
    coordinator.renderState.items.first { $0.id == messageID }
  }

  @Test
  func `recovering an orphaned loading row rearms the cell's fetch`() async throws {
    let viewModel = ChatViewModel()
    let coordinator = ChatCoordinator.makeTestFixture()
    viewModel.bindTestCoordinator(coordinator)
    viewModel.envInputs = makeEnv()

    let message = createTestMessage(
      timestamp: 1000,
      text: "see https://example.com/\(UUID().uuidString)"
    )
    coordinator.replaceAll([message], owner: viewModel.timeline)
    viewModel.buildItems()
    await coordinator.buildItemsTask?.value

    // Orphan the row the way a bailed fetch does: `.loading` with no task in
    // either fetch table. A `.loading` bake carries no fetch-task id, so the
    // cell cannot re-fire on its own.
    viewModel.bake.previewStates[message.id] = .loading
    viewModel.rebuildDisplayItem(for: message.id)
    let orphaned = try #require(item(coordinator, message.id))
    #expect(orphaned.previewFetchTaskID == nil)

    // No data store and no preview cache, so `fetchPreview` returns before it
    // can write a state of its own: recovery is the last write the row sees,
    // and the item must reflect it.
    viewModel.requestPreviewFetch(for: message.id)
    await viewModel.previewFetchTasks[message.id]?.value

    #expect(viewModel.bake.previewStates[message.id] == .idle)
    let recovered = try #require(item(coordinator, message.id))
    #expect(
      recovered.previewFetchTaskID == message.id,
      "a row recovered to `.idle` must rebake so its cell re-arms the fetch"
    )
  }
}
