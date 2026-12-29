import Foundation
import MC1FFIBindings
@testable import MC1Services
@testable import MC1TestSupport
import Synchronization
import Testing
import UserNotifications

@Suite("SyncCoordinator Tests")
struct SyncCoordinatorTests {
  private final class CallbackRecorder: Sendable {
    private struct State: Sendable {
      var startedCount = 0
      var endedResults: [Bool] = []
      var phases: [SyncPhase?] = []
    }

    private let state = Mutex(State())

    func recordStarted() {
      state.withLock { $0.startedCount += 1 }
    }

    func recordEnded(_ succeeded: Bool) {
      state.withLock { $0.endedResults.append(succeeded) }
    }

    func recordPhase(_ phase: SyncPhase?) {
      state.withLock { $0.phases.append(phase) }
    }

    var startedCount: Int {
      state.withLock { $0.startedCount }
    }

    var endedResults: [Bool] {
      state.withLock { $0.endedResults }
    }

    var phases: [SyncPhase?] {
      state.withLock { $0.phases }
    }
  }

  @MainActor
  private final class NotificationRecorder {
    let suite = "SyncCoordinatorTests.\(UUID().uuidString)"
    let defaults: UserDefaults
    let service: NotificationService
    var badgeCounts: [Int] = []
    var badgeLookupCount = 0
    var unreadContactCount = 1

    init() throws {
      defaults = try #require(UserDefaults(suiteName: suite))
      for key in [
        AppStorageKey.notificationBadgeEnabled,
        .notifyContactMessages,
        .notifyChannelMessages,
        .notifyRoomMessages
      ] {
        defaults.set(true, forKey: key.rawValue)
      }
      var captured: NotificationRecorder?
      service = NotificationService(
        notificationDefaults: defaults,
        systemOperations: .init(
          setBadgeCount: { count in
            captured?.badgeCounts.append(count)
          },
          deliveredRequests: { [] },
          removeDeliveredNotifications: { _ in }
        ),
        badgeUpdateDebounce: .zero
      )
      captured = self
      service.getBadgeCount = { [weak self] in
        await MainActor.run {
          self?.badgeLookupCount += 1
          return (self?.unreadContactCount ?? 0, 0, 0)
        }
      }
    }

    func flushPendingBadgeUpdates() async throws {
      for _ in 0..<3 {
        await Task { @MainActor in }.value
        await Task.detached(priority: .low) {}.value
        await Task { @MainActor in }.value
      }
      if badgeLookupCount > badgeCounts.count {
        let expected = badgeLookupCount
        try await waitUntil("pending badge update should finish writing badge count") {
          self.badgeCounts.count >= expected
        }
      }
    }

    func cleanup() {
      defaults.removePersistentDomain(forName: suite)
    }
  }

  private static func contactFrame(
    publicKey: Data,
    name: String,
    type: MC1Services.ContactType = .chat,
    flags: UInt8 = 0,
    unixSeconds: UInt32 = TestMeshLink.defaultUnixSeconds
  ) -> Data {
    var frame = Data([ResponseCode.contact.rawValue])
    frame.append(publicKey.prefix(ProtocolLimits.publicKeySize))
    frame.append(type.rawValue)
    frame.append(flags)
    frame.append(ProtocolLimits.floodPathSentinel)
    frame.append(Data(repeating: 0, count: ProtocolLimits.maxPathSize))
    frame.append(TestMeshLink.paddedUTF8(name, length: ProtocolLimits.maxNameLength))
    frame.append(TestMeshLink.littleEndianBytes(unixSeconds))
    frame.append(TestMeshLink.littleEndianBytes(Int32(0)))
    frame.append(TestMeshLink.littleEndianBytes(Int32(0)))
    frame.append(TestMeshLink.littleEndianBytes(unixSeconds))
    return frame
  }

  private static func inboundDMFrame(
    senderKey: Data,
    text: String,
    timestamp: UInt32 = TestMeshLink.defaultUnixSeconds + 10
  ) -> Data {
    var frame = Data([ResponseCode.contactMessageReceived.rawValue])
    frame.append(senderKey.prefix(ProtocolLimits.publicKeyPrefixSize))
    frame.append(0)
    frame.append(TextType.plain.rawValue)
    frame.append(TestMeshLink.littleEndianBytes(timestamp))
    frame.append(Data(text.utf8))
    return frame
  }

  private static func inboundChannelFrame(
    channelIndex: UInt8,
    text: String,
    timestamp: UInt32 = TestMeshLink.defaultUnixSeconds + 20
  ) -> Data {
    var frame = Data([ResponseCode.channelMessageReceived.rawValue, channelIndex, 0, TextType.plain.rawValue])
    frame.append(TestMeshLink.littleEndianBytes(timestamp))
    frame.append(Data(text.utf8))
    return frame
  }

  private static func inboundRoomFrame(
    roomKey: Data,
    authorPrefix: Data,
    text: String,
    timestamp: UInt32 = TestMeshLink.defaultUnixSeconds + 30
  ) -> Data {
    var frame = Data([ResponseCode.contactMessageReceived.rawValue])
    frame.append(roomKey.prefix(ProtocolLimits.publicKeyPrefixSize))
    frame.append(0)
    frame.append(TextType.signedPlain.rawValue)
    frame.append(TestMeshLink.littleEndianBytes(timestamp))
    frame.append(authorPrefix.prefix(4))
    frame.append(Data(text.utf8))
    return frame
  }

  @Test
  func `replays active sync stage on late attachment and completes through pollingMessages`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    let contactsArrived = TestAsyncGate()
    let contactsRelease = TestAsyncGate()
    let messagesArrived = TestAsyncGate()
    let messagesRelease = TestAsyncGate()

    let link = TestMeshLink(nodeName: "StageReplayRadio")
    link.setCommandInterceptor { command, _ in
      switch command {
      case TestMeshLink.cmdGetContacts:
        await contactsArrived.open()
        await contactsRelease.wait()
        return nil
      case TestMeshLink.cmdGetMessage:
        await messagesArrived.open()
        await messagesRelease.wait()
        return nil
      default:
        return nil
      }
    }

    let transportID = UUID()
    let connectTask = Task {
      try await fixture.connectLink(link, transportID: transportID)
    }

    await contactsArrived.wait()
    try await waitUntil {
      fixture.host.connectionState.radioIDOrNil != nil
    }
    let activeRadioID = try #require(fixture.host.connectionState.radioIDOrNil)

    let firstCoordinator = SyncCoordinator(host: fixture.host, radioID: activeRadioID)
    #expect(firstCoordinator.initialSyncStage == .contactsAndChannels)

    let firstRecorder = CallbackRecorder()
    await firstCoordinator.setSyncActivityCallbacks(
      onStarted: { firstRecorder.recordStarted() },
      onEnded: { firstRecorder.recordEnded($0) },
      onPhaseChanged: { firstRecorder.recordPhase($0) }
    )
    #expect(firstRecorder.startedCount == 1)

    await contactsRelease.open()
    await messagesArrived.wait()
    try await waitUntil {
      firstRecorder.endedResults == [true] && firstRecorder.phases == [.messages]
    }

    let lateCoordinator = SyncCoordinator(host: fixture.host, radioID: activeRadioID)
    #expect(lateCoordinator.initialSyncStage == .pollingMessages)

    let lateRecorder = CallbackRecorder()
    await lateCoordinator.setSyncActivityCallbacks(
      onStarted: { lateRecorder.recordStarted() },
      onEnded: { lateRecorder.recordEnded($0) },
      onPhaseChanged: { lateRecorder.recordPhase($0) }
    )
    #expect(lateRecorder.startedCount == 0)
    #expect(lateRecorder.phases == [.messages])

    let events = firstCoordinator.dataEvents()
    let eventCollector = Task { () -> (sawContacts: Bool, sawConversations: Bool) in
      var sawContacts = false
      var sawConversations = false
      for await event in events {
        switch event {
        case .contactsChanged:
          sawContacts = true
        case .conversationsChanged:
          sawConversations = true
        default:
          break
        }
        if sawContacts, sawConversations {
          return (true, true)
        }
      }
      return (sawContacts, sawConversations)
    }

    await messagesRelease.open()
    _ = try await connectTask.value

    try await waitUntil {
      firstRecorder.phases.last == .some(nil) && lateRecorder.phases.last == .some(nil)
    }
    let collected = await eventCollector.value
    #expect(collected.sawContacts)
    #expect(collected.sawConversations)

    await firstCoordinator.retire()
    await lateCoordinator.retire()
  }

  @Test
  @MainActor
  func `notification suppression resets on syncCompleted disconnected and retire`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let notifications = try NotificationRecorder()
    defer { notifications.cleanup() }

    let contactsArrived = TestAsyncGate()
    let contactsRelease = TestAsyncGate()
    let shouldHoldContacts = Mutex(false)

    let link = TestMeshLink(nodeName: "SuppressionRadio")
    link.setCommandInterceptor { command, _ in
      if command == TestMeshLink.cmdGetContacts, shouldHoldContacts.withLock({ $0 }) {
        await contactsArrived.open()
        await contactsRelease.wait()
      }
      return nil
    }

    let (_, radioID) = try await fixture.connectLink(link)
    let coordinator = SyncCoordinator(
      host: fixture.host,
      radioID: radioID,
      notificationService: notifications.service
    )

    shouldHoldContacts.withLock { $0 = true }
    try await fixture.host.dispatch(.triggerFullSync(forceFullSync: true))
    await contactsArrived.wait()
    try await waitUntil { notifications.service.isSuppressingNotifications }
    #expect(notifications.service.isSuppressingNotifications)

    await contactsRelease.open()
    try await waitUntil { !notifications.service.isSuppressingNotifications }
    #expect(!notifications.service.isSuppressingNotifications)

    let secondArrived = TestAsyncGate()
    let secondRelease = TestAsyncGate()
    link.setCommandInterceptor { command, _ in
      if command == TestMeshLink.cmdGetContacts {
        await secondArrived.open()
        await secondRelease.wait()
      }
      return nil
    }

    let recorder = CallbackRecorder()
    await coordinator.setSyncActivityCallbacks(
      onStarted: { recorder.recordStarted() },
      onEnded: { recorder.recordEnded($0) },
      onPhaseChanged: { recorder.recordPhase($0) }
    )
    try await fixture.host.dispatch(.triggerFullSync(forceFullSync: true))
    await secondArrived.wait()
    try await waitUntil { notifications.service.isSuppressingNotifications }
    #expect(notifications.service.isSuppressingNotifications)

    await coordinator.retire()
    #expect(!notifications.service.isSuppressingNotifications)

    let secondDoneStream = fixture.host.pushEvents()
    let secondDoneTask = Task { () -> Bool in
      for await event in secondDoneStream {
        if case let .syncCompleted(eventRadioID, _) = event, eventRadioID.uuid == radioID {
          return true
        }
      }
      return false
    }
    await secondRelease.open()
    #expect(await secondDoneTask.value)

    let thirdArrived = TestAsyncGate()
    let thirdRelease = TestAsyncGate()
    let disconnectCoordinator = SyncCoordinator(
      host: fixture.host,
      radioID: radioID,
      notificationService: notifications.service
    )
    let disconnectRecorder = CallbackRecorder()
    await disconnectCoordinator.setSyncActivityCallbacks(
      onStarted: { disconnectRecorder.recordStarted() },
      onEnded: { disconnectRecorder.recordEnded($0) },
      onPhaseChanged: { disconnectRecorder.recordPhase($0) }
    )
    link.setCommandInterceptor { command, _ in
      if command == TestMeshLink.cmdGetContacts {
        await thirdArrived.open()
        await thirdRelease.wait()
      }
      return nil
    }

    try await fixture.host.dispatch(.triggerFullSync(forceFullSync: true))
    await thirdArrived.wait()
    try await waitUntil { notifications.service.isSuppressingNotifications }

    link.drop(reason: .connectionLost)
    await thirdRelease.open()
    try await waitUntil {
      !notifications.service.isSuppressingNotifications && disconnectRecorder.phases.last == .some(nil)
    }
    #expect(!notifications.service.isSuppressingNotifications)
    await disconnectCoordinator.retire()
  }

  @Test
  @MainActor
  func `notification suppression resets on syncExhausted`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let notifications = try NotificationRecorder()
    defer { notifications.cleanup() }

    let failContacts = Mutex(false)
    let contactAttempts = Mutex(0)
    let link = TestMeshLink(nodeName: "ExhaustedSyncRadio")
    link.setCommandInterceptor { command, _ in
      if command == TestMeshLink.cmdGetContacts, failContacts.withLock({ $0 }) {
        contactAttempts.withLock { $0 += 1 }
        return [Data([ResponseCode.error.rawValue, 0x05])]
      }
      return nil
    }

    let (_, radioID) = try await fixture.connectLink(link)
    let coordinator = SyncCoordinator(
      host: fixture.host,
      radioID: radioID,
      notificationService: notifications.service
    )
    let recorder = CallbackRecorder()
    await coordinator.setSyncActivityCallbacks(
      onStarted: { recorder.recordStarted() },
      onEnded: { recorder.recordEnded($0) },
      onPhaseChanged: { recorder.recordPhase($0) }
    )

    failContacts.withLock { $0 = true }
    let completedCount = Mutex(0)
    let sawExhausted = Mutex(false)
    let pushStream = fixture.host.pushEvents()
    let pushWatcher = Task {
      for await event in pushStream {
        switch event {
        case let .syncCompleted(eventRadioID, _) where eventRadioID.uuid == radioID:
          completedCount.withLock { $0 += 1 }
        case let .syncExhausted(eventRadioID, _) where eventRadioID.uuid == radioID:
          sawExhausted.withLock { $0 = true }
          return
        default:
          break
        }
      }
    }
    defer { pushWatcher.cancel() }

    try await fixture.host.dispatch(.triggerFullSync(forceFullSync: true))

    for attempt in 1...4 {
      try await waitUntil { completedCount.withLock { $0 >= attempt } }
      if attempt <= 3 {
        await fixture.clock.waitForSleeper(minCount: 1)
        fixture.clock.advance(milliseconds: 2000)
      }
    }

    await pushWatcher.value
    #expect(sawExhausted.withLock { $0 })
    #expect(contactAttempts.withLock { $0 } >= 4)
    try await waitUntil {
      !notifications.service.isSuppressingNotifications && recorder.phases.last == .some(nil)
    }
    #expect(recorder.startedCount >= 4)
    #expect(!notifications.service.isSuppressingNotifications)
    await coordinator.retire()
  }

  @Test
  @MainActor
  func `inbound DM channel and room notifications honor blocked and self-echo gating`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let notifications = try NotificationRecorder()
    defer { notifications.cleanup() }

    let aliceKey = Data(repeating: 0x31, count: ProtocolLimits.publicKeySize)
    let blockedKey = Data(repeating: 0x32, count: ProtocolLimits.publicKeySize)
    let roomKey = Data(repeating: 0x33, count: ProtocolLimits.publicKeySize)
    let otherAuthorPrefix = Data([0x99, 0x88, 0x77, 0x66])
    let messageQueue = Mutex<[Data]>([])

    let link = TestMeshLink(nodeName: "InboundGatingRadio")
    link.setCommandInterceptor { command, _ in
      switch command {
      case TestMeshLink.cmdGetContacts:
        return [
          Data([TestMeshLink.respContactsStart]) + TestMeshLink.littleEndianBytes(UInt32(0)),
          Self.contactFrame(publicKey: aliceKey, name: "Alice", type: .chat),
          Self.contactFrame(publicKey: blockedKey, name: "BlockedBob", type: .chat),
          Self.contactFrame(publicKey: roomKey, name: "Lounge", type: .room),
          Data([TestMeshLink.respEndOfContacts]) + TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds)
        ]
      case TestMeshLink.cmdGetMessage:
        if let next = messageQueue.withLock({ queue -> Data? in
          queue.isEmpty ? nil : queue.removeFirst()
        }) {
          return [next]
        }
        return [Data([TestMeshLink.respNoMoreMessages])]
      default:
        return nil
      }
    }

    let (_, radioID) = try await fixture.connectLink(link)
    let store = RustDataStore(host: fixture.host)
    let blockedContact = try #require(try await store.fetchContact(radioID: radioID, publicKey: blockedKey))
    try await store.updateContactLocalPreferences(
      contactID: blockedContact.id,
      nickname: .unchanged,
      isBlocked: true,
      isFavorite: nil,
      clearRemoteCLI: false
    )

    let roomContact = try #require(try await store.fetchContact(radioID: radioID, publicKey: roomKey))
    let roomService = RoomServerService(host: fixture.host, dataStore: store, radioID: radioID)
    _ = try await roomService.joinRoom(radioID: radioID, contact: roomContact, password: "roompw")

    let coordinator = SyncCoordinator(
      host: fixture.host,
      dataStore: store,
      radioID: radioID,
      notificationService: notifications.service
    )
    let recordedEvents = Mutex<[SyncDataEvent]>([])
    let eventStream = coordinator.dataEvents()
    let collector = Task {
      for await event in eventStream {
        recordedEvents.withLock { $0.append(event) }
      }
    }
    defer { collector.cancel() }

    messageQueue.withLock {
      $0.append(Self.inboundDMFrame(senderKey: aliceKey, text: "Hello Alice"))
    }
    link.pushInboundFrame(Data([ResponseCode.messagesWaiting.rawValue]))
    try await waitUntil {
      recordedEvents.withLock { events in
        events.contains {
          if case let .directMessageReceived(message, contact, _) = $0 {
            return message.text == "Hello Alice" && contact.publicKey == aliceKey
          }
          return false
        }
      }
    }
    try await waitUntil { !notifications.badgeCounts.isEmpty }
    try await notifications.flushPendingBadgeUpdates()
    let badgesAfterAlice = notifications.badgeCounts.count
    let lookupsAfterAlice = notifications.badgeLookupCount

    messageQueue.withLock {
      $0.append(Self.inboundDMFrame(senderKey: blockedKey, text: "From Blocked", timestamp: TestMeshLink.defaultUnixSeconds + 11))
    }
    link.pushInboundFrame(Data([ResponseCode.messagesWaiting.rawValue]))
    try await waitUntil {
      recordedEvents.withLock { events in
        events.contains {
          if case let .directMessageReceived(message, contact, _) = $0 {
            return message.text == "From Blocked" && contact.publicKey == blockedKey
          }
          return false
        }
      }
    }
    try await notifications.flushPendingBadgeUpdates()
    #expect(notifications.badgeLookupCount == lookupsAfterAlice)
    #expect(notifications.badgeCounts.count == badgesAfterAlice)

    let publicChannel = try #require(try await store.fetchChannel(radioID: radioID, index: 0))
    messageQueue.withLock {
      $0.append(Self.inboundChannelFrame(channelIndex: 0, text: "Alice: Channel hello"))
    }
    link.pushInboundFrame(Data([ResponseCode.messagesWaiting.rawValue]))
    try await waitUntil {
      recordedEvents.withLock { events in
        events.contains {
          if case let .channelMessageReceived(message, channelID, _) = $0 {
            return channelID == publicChannel.id && message.text == "Channel hello"
          }
          return false
        }
      }
    }
    try await waitUntil { notifications.badgeCounts.count > badgesAfterAlice }
    try await notifications.flushPendingBadgeUpdates()
    let badgesAfterChannel = notifications.badgeCounts.count
    let lookupsAfterChannel = notifications.badgeLookupCount

    messageQueue.withLock {
      $0.append(Self.inboundRoomFrame(
        roomKey: roomKey,
        authorPrefix: Data(link.publicKey.prefix(4)),
        text: "Self room echo",
        timestamp: TestMeshLink.defaultUnixSeconds + 31
      ))
    }
    link.pushInboundFrame(Data([ResponseCode.messagesWaiting.rawValue]))
    try await waitUntil {
      recordedEvents.withLock { events in
        events.contains {
          if case let .roomMessageReceived(message, _, _) = $0 {
            return message.text == "Self room echo" && message.isFromSelf
          }
          return false
        }
      }
    }
    try await notifications.flushPendingBadgeUpdates()
    #expect(notifications.badgeLookupCount == lookupsAfterChannel)
    #expect(notifications.badgeCounts.count == badgesAfterChannel)

    messageQueue.withLock {
      $0.append(Self.inboundRoomFrame(
        roomKey: roomKey,
        authorPrefix: otherAuthorPrefix,
        text: "Peer room post",
        timestamp: TestMeshLink.defaultUnixSeconds + 32
      ))
    }
    link.pushInboundFrame(Data([ResponseCode.messagesWaiting.rawValue]))
    try await waitUntil {
      recordedEvents.withLock { events in
        events.contains {
          if case let .roomMessageReceived(message, _, _) = $0 {
            return message.text == "Peer room post" && !message.isFromSelf
          }
          return false
        }
      }
    }
    try await waitUntil { notifications.badgeCounts.count > badgesAfterChannel }
    await coordinator.retire()
  }

  @Test
  @MainActor
  func `orphan DM adoption and ReceiveScope fencing gate notifications and data events`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let notifications = try NotificationRecorder()
    defer { notifications.cleanup() }

    let aliceKey = Data(repeating: 0x35, count: ProtocolLimits.publicKeySize)
    let orphanKey = Data(repeating: 0x34, count: ProtocolLimits.publicKeySize)
    let messageQueue = Mutex<[Data]>([])
    let includeOrphanContact = Mutex(false)

    let link = TestMeshLink(nodeName: "ScopeFencingRadio")
    link.setCommandInterceptor { command, _ in
      switch command {
      case TestMeshLink.cmdGetContacts:
        var frames = [
          Data([TestMeshLink.respContactsStart]) + TestMeshLink.littleEndianBytes(UInt32(0)),
          Self.contactFrame(publicKey: aliceKey, name: "Alice", type: .chat)
        ]
        if includeOrphanContact.withLock({ $0 }) {
          frames.append(Self.contactFrame(publicKey: orphanKey, name: "OrphanEve", type: .chat))
        }
        frames.append(
          Data([TestMeshLink.respEndOfContacts]) + TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds)
        )
        return frames
      case TestMeshLink.cmdGetMessage:
        if let next = messageQueue.withLock({ queue -> Data? in
          queue.isEmpty ? nil : queue.removeFirst()
        }) {
          return [next]
        }
        return [Data([TestMeshLink.respNoMoreMessages])]
      default:
        return nil
      }
    }

    let (_, radioID) = try await fixture.connectLink(link)
    let store = RustDataStore(host: fixture.host)
    let aliceContact = try #require(try await store.fetchContact(radioID: radioID, publicKey: aliceKey))

    let liveLifetime = CancellationToken()
    let partitionLifetime = CancellationToken()
    let scope = ReceiveScope(radioID: radioID, link: liveLifetime, partition: partitionLifetime)
    let coordinator = SyncCoordinator(
      host: fixture.host,
      dataStore: store,
      radioID: radioID,
      notificationService: notifications.service,
      receiveScope: scope
    )

    let recordedEvents = Mutex<[SyncDataEvent]>([])
    let eventStream = coordinator.dataEvents()
    let collector = Task {
      for await event in eventStream {
        recordedEvents.withLock { $0.append(event) }
      }
    }
    defer { collector.cancel() }

    let drainCountBeforeOrphan = link.sentFrames.count { $0.first == TestMeshLink.cmdGetMessage }
    messageQueue.withLock {
      $0.append(Self.inboundDMFrame(
        senderKey: orphanKey,
        text: "Orphan hello",
        timestamp: TestMeshLink.defaultUnixSeconds + 40
      ))
    }
    link.pushInboundFrame(Data([ResponseCode.messagesWaiting.rawValue]))
    try await waitUntil {
      messageQueue.withLock(\.isEmpty)
        && link.sentFrames.count { $0.first == TestMeshLink.cmdGetMessage } >= drainCountBeforeOrphan + 2
    }

    includeOrphanContact.withLock { $0 = true }
    try await fixture.host.dispatch(.triggerFullSync(forceFullSync: true))
    try await waitUntil {
      guard let adoptedContact = try? await store.fetchContact(radioID: radioID, publicKey: orphanKey) else {
        return false
      }
      let messages = await (try? store.fetchMessages(radioID: radioID, contactID: adoptedContact.id, limit: 50)) ?? []
      return messages.contains { $0.text == "Orphan hello" }
    }
    try await waitUntil { !notifications.badgeCounts.isEmpty }
    try await notifications.flushPendingBadgeUpdates()
    let conversationsBeforeRetire = recordedEvents.withLock { events in
      events.count {
        if case .conversationsChanged = $0 { return true }
        return false
      }
    }

    liveLifetime.cancel()
    coordinator.notifyConversationsChanged(scope: scope)
    await Task { @MainActor in }.value
    let conversationsAfterRetiredNotify = recordedEvents.withLock { events in
      events.count {
        if case .conversationsChanged = $0 { return true }
        return false
      }
    }
    #expect(conversationsAfterRetiredNotify == conversationsBeforeRetire)

    messageQueue.withLock {
      $0.append(Self.inboundDMFrame(
        senderKey: aliceKey,
        text: "Fenced under retired scope",
        timestamp: TestMeshLink.defaultUnixSeconds + 50
      ))
    }
    link.pushInboundFrame(Data([ResponseCode.messagesWaiting.rawValue]))
    try await waitUntil {
      let messages = await (try? store.fetchMessages(radioID: radioID, contactID: aliceContact.id, limit: 50)) ?? []
      return messages.contains { $0.text == "Fenced under retired scope" }
    }

    let contactsEventsBeforeBarrier = recordedEvents.withLock { events in
      events.count {
        if case .contactsChanged = $0 { return true }
        return false
      }
    }
    let badgesBeforeBarrier = notifications.badgeCounts.count
    try await fixture.host.dispatch(.triggerFullSync(forceFullSync: true))
    try await waitUntil {
      recordedEvents.withLock { events in
        events.count {
          if case .contactsChanged = $0 { return true }
          return false
        } > contactsEventsBeforeBarrier
      }
    }
    try await waitUntil { notifications.badgeCounts.count > badgesBeforeBarrier }
    try await notifications.flushPendingBadgeUpdates()
    let badgesAfterFullSyncBarrier = notifications.badgeCounts.count

    let freshScope = ReceiveScope(
      radioID: radioID,
      link: CancellationToken(),
      partition: partitionLifetime
    )
    await coordinator.setReceiveScope(freshScope)
    messageQueue.withLock {
      $0.append(Self.inboundDMFrame(
        senderKey: aliceKey,
        text: "Admitted under fresh scope",
        timestamp: TestMeshLink.defaultUnixSeconds + 51
      ))
    }
    link.pushInboundFrame(Data([ResponseCode.messagesWaiting.rawValue]))
    try await waitUntil {
      recordedEvents.withLock { events in
        events.contains {
          if case let .directMessageReceived(message, _, _) = $0 {
            return message.text == "Admitted under fresh scope"
          }
          return false
        }
      }
    }
    try await waitUntil { notifications.badgeCounts.count > badgesAfterFullSyncBarrier }

    let receivedTexts = recordedEvents.withLock { events in
      events.compactMap { event -> String? in
        if case let .directMessageReceived(message, _, _) = event {
          return message.text
        }
        return nil
      }
    }
    #expect(!receivedTexts.contains("Fenced under retired scope"))
    #expect(receivedTexts.contains("Admitted under fresh scope"))

    await coordinator.retire()
  }

  @Test
  @MainActor
  func `dirty epoch updates for messages channels and rooms publish conversationsChanged and retire fences further events`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    let roomKey = Data(repeating: 0x3A, count: ProtocolLimits.publicKeySize)
    let link = TestMeshLink(nodeName: "DirtyEpochRadio")
    link.setCommandInterceptor { command, _ in
      switch command {
      case TestMeshLink.cmdGetContacts:
        [
          Data([TestMeshLink.respContactsStart]) + TestMeshLink.littleEndianBytes(UInt32(0)),
          Self.contactFrame(publicKey: roomKey, name: "EpochRoom", type: .room),
          Data([TestMeshLink.respEndOfContacts]) + TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds)
        ]
      default:
        nil
      }
    }

    let (_, radioID) = try await fixture.connectLink(link)
    let store = RustDataStore(host: fixture.host)
    let publicChannel = try #require(try await store.fetchChannel(radioID: radioID, index: 0))
    let roomContact = try #require(try await store.fetchContact(radioID: radioID, publicKey: roomKey))
    let roomService = RoomServerService(host: fixture.host, dataStore: store, radioID: radioID)
    let joinedRoom = try await roomService.joinRoom(radioID: radioID, contact: roomContact, password: "roompw")

    let linkLifetime = CancellationToken()
    let scope = ReceiveScope(radioID: radioID, link: linkLifetime, partition: CancellationToken())
    let coordinator = SyncCoordinator(
      host: fixture.host,
      dataStore: store,
      radioID: radioID,
      receiveScope: scope
    )
    let conversationEvents = Mutex(0)
    let streamFinished = Mutex(false)
    let eventStream = coordinator.dataEvents()
    let collector = Task {
      for await event in eventStream {
        if case .conversationsChanged = event {
          conversationEvents.withLock { $0 += 1 }
        }
      }
      streamFinished.withLock { $0 = true }
    }
    defer { collector.cancel() }

    let beforeMessages = conversationEvents.withLock { $0 }
    try await store.saveLinkPreview(
      LinkPreviewDataDTO(
        url: "https://meshcore.one/epoch-msg",
        title: "Epoch Witness",
        imageData: nil,
        iconData: nil,
        imageWidth: nil,
        imageHeight: nil,
        fetchedAt: Date(timeIntervalSince1970: 1_700_000_000)
      )
    )
    try await waitUntil("messages dirty epoch should publish conversationsChanged") {
      conversationEvents.withLock { $0 } > beforeMessages
    }

    let beforeChannels = conversationEvents.withLock { $0 }
    try await store.setChannelNotificationLevel(publicChannel.id, level: .muted)
    try await waitUntil("channels dirty epoch should publish conversationsChanged") {
      conversationEvents.withLock { $0 } > beforeChannels
    }

    let beforeRooms = conversationEvents.withLock { $0 }
    try await store.setSessionNotificationLevel(joinedRoom.id, level: .muted)
    try await waitUntil("rooms dirty epoch should publish conversationsChanged") {
      conversationEvents.withLock { $0 } > beforeRooms
    }

    await coordinator.retire()
    #expect(!scope.isCurrent)
    try await waitUntil("retired coordinator should close its dataEvents stream") {
      streamFinished.withLock { $0 }
    }
    let countAtRetire = conversationEvents.withLock { $0 }
    coordinator.notifyConversationsChanged()
    try await store.setChannelNotificationLevel(publicChannel.id, level: .all)
    await Task { @MainActor in }.value
    #expect(conversationEvents.withLock { $0 } == countAtRetire)
  }

  @Test
  @MainActor
  func `ServiceContainer syncs active conversation to Rust to suppress and restore DM unread counts`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    let aliceKey = Data(repeating: 0x41, count: ProtocolLimits.publicKeySize)
    let messageQueue = Mutex<[Data]>([])
    let link = TestMeshLink(nodeName: "ActiveConvRadio")
    link.setCommandInterceptor { command, _ in
      switch command {
      case TestMeshLink.cmdGetContacts:
        return [
          Data([TestMeshLink.respContactsStart]) + TestMeshLink.littleEndianBytes(UInt32(0)),
          Self.contactFrame(publicKey: aliceKey, name: "Alice", type: .chat),
          Data([TestMeshLink.respEndOfContacts]) + TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds)
        ]
      case TestMeshLink.cmdGetMessage:
        if let next = messageQueue.withLock({ queue -> Data? in
          queue.isEmpty ? nil : queue.removeFirst()
        }) {
          return [next]
        }
        return [Data([TestMeshLink.respNoMoreMessages])]
      default:
        return nil
      }
    }

    let (generation, radioID) = try await fixture.connectLink(link)
    let store = RustDataStore(host: fixture.host)
    let alice = try #require(try await store.fetchContact(radioID: radioID, publicKey: aliceKey))
    let services = ServiceContainer.forTesting(
      host: fixture.host,
      radioID: radioID,
      connectionGeneration: generation,
      dataStore: store
    )
    let receivedTexts = Mutex<[String]>([])
    let stream = services.syncCoordinator.dataEvents()
    let collector = Task {
      for await event in stream {
        if case let .directMessageReceived(message, contact, _) = event, contact.id == alice.id {
          receivedTexts.withLock { $0.append(message.text) }
        }
      }
    }
    defer { collector.cancel() }

    services.notificationService.setActiveConversation(contactID: alice.id)
    await Task.yield()
    await Task.yield()
    try await fixture.host.runWrite { _ in }

    messageQueue.withLock {
      $0.append(Self.inboundDMFrame(senderKey: aliceKey, text: "While viewing", timestamp: TestMeshLink.defaultUnixSeconds + 10))
    }
    link.pushInboundFrame(Data([ResponseCode.messagesWaiting.rawValue]))
    try await waitUntil("inbound DM while viewing should be persisted") {
      receivedTexts.withLock { $0.contains("While viewing") }
    }
    let aliceWhileViewing = try #require(try await store.fetchContact(id: alice.id))
    #expect(aliceWhileViewing.unreadCount == 0)

    services.notificationService.setActiveConversation()
    await Task.yield()
    await Task.yield()
    try await fixture.host.runWrite { _ in }

    messageQueue.withLock {
      $0.append(Self.inboundDMFrame(senderKey: aliceKey, text: "After leaving", timestamp: TestMeshLink.defaultUnixSeconds + 20))
    }
    link.pushInboundFrame(Data([ResponseCode.messagesWaiting.rawValue]))
    try await waitUntil("inbound DM after leaving should be persisted") {
      receivedTexts.withLock { $0.contains("After leaving") }
    }
    let aliceAfterLeaving = try #require(try await store.fetchContact(id: alice.id))
    #expect(aliceAfterLeaving.unreadCount == 1)

    await services.tearDown()
  }

  @Test
  @MainActor
  func `ServiceContainer cancellation token tears down mid-sync stage callbacks notifications and sibling services`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let notifications = try NotificationRecorder()
    defer { notifications.cleanup() }

    let contactsArrived = TestAsyncGate()
    let contactsRelease = TestAsyncGate()
    let messagesArrived = TestAsyncGate()
    let messagesRelease = TestAsyncGate()

    let link = TestMeshLink(nodeName: "ContainerCancelRadio")
    link.setCommandInterceptor { command, _ in
      switch command {
      case TestMeshLink.cmdGetContacts:
        await contactsArrived.open()
        await contactsRelease.wait()
        return nil
      case TestMeshLink.cmdGetMessage:
        await messagesArrived.open()
        await messagesRelease.wait()
        return nil
      default:
        return nil
      }
    }

    let connectTask = Task {
      try await fixture.connectLink(link)
    }

    await contactsArrived.wait()
    try await waitUntil { fixture.host.connectionState.radioIDOrNil != nil }
    let activeRadioID = try #require(fixture.host.connectionState.radioIDOrNil)

    let container = ServiceContainer.forTesting(
      host: fixture.host,
      radioID: activeRadioID,
      notificationService: notifications.service
    )
    #expect(container.syncCoordinator.initialSyncStage == .contactsAndChannels)
    #expect(notifications.service.isSuppressingNotifications)

    let containerRecorder = CallbackRecorder()
    await container.syncCoordinator.setSyncActivityCallbacks(
      onStarted: { containerRecorder.recordStarted() },
      onEnded: { containerRecorder.recordEnded($0) },
      onPhaseChanged: { containerRecorder.recordPhase($0) }
    )
    #expect(containerRecorder.startedCount == 1)

    let dataStreamFinished = Mutex(false)
    let containerEvents = container.syncCoordinator.dataEvents()
    let eventCollector = Task {
      for await _ in containerEvents {}
      dataStreamFinished.withLock { $0 = true }
    }
    defer { eventCollector.cancel() }

    await contactsRelease.open()
    await messagesArrived.wait()
    try await waitUntil {
      containerRecorder.endedResults == [true] && containerRecorder.phases == [.messages]
    }

    let lateCoordinator = SyncCoordinator(host: fixture.host, radioID: activeRadioID)
    #expect(lateCoordinator.initialSyncStage == .pollingMessages)
    let lateRecorder = CallbackRecorder()
    await lateCoordinator.setSyncActivityCallbacks(
      onStarted: { lateRecorder.recordStarted() },
      onEnded: { lateRecorder.recordEnded($0) },
      onPhaseChanged: { lateRecorder.recordPhase($0) }
    )
    #expect(lateRecorder.phases == [.messages])

    await container.tearDown()
    #expect(container.cancellationToken.isCancelled)
    #expect(!container.isAcceptingRuntimeWork)
    #expect(!notifications.service.isSuppressingNotifications)
    try await waitUntil("torn-down container should close SyncCoordinator dataEvents") {
      dataStreamFinished.withLock { $0 }
    }

    await #expect(throws: CancellationError.self) {
      _ = try await container.nodeConfigService.exportConfig(sections: ConfigSections(nodeIdentity: true))
    }
    await #expect(throws: SettingsServiceError.self) {
      _ = try await container.settingsService.getBattery()
    }

    let phasesAtTearDown = containerRecorder.phases
    await messagesRelease.open()
    _ = try await connectTask.value

    try await waitUntil("surviving coordinator should observe idle stage after sync finishes") {
      lateRecorder.phases.last == .some(nil)
    }
    #expect(containerRecorder.phases == phasesAtTearDown)
    await lateCoordinator.retire()
  }
}
