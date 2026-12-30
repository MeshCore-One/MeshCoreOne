import Foundation
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite(.serialized)
struct SimulatorRustRuntimeTests {
  private let radioID = MockDataProvider.simulatorDeviceID

  @Test(.timeLimit(.minutes(1)))
  func `demo mode seeds via backup and completes full Mc1Runtime handshake without pruning corpus`() async throws {
    let env = try TestRustRuntime()
    defer { env.shutdown() }

    let importResult = try await SimulatorConnectionMode.seedRuntime(env.host)
    #expect(importResult.counts[.devices]?.inserted == 1)
    #expect(importResult.counts[.contacts]?.inserted == MockDataProvider.contacts.count)
    #expect(importResult.counts[.channels]?.inserted == MockDataProvider.channels.count)

    let transport = SimulatorMockTransport(respondsToCommands: true)
    let states = env.host.connectionStates()
    let generation = try await env.bridge.attachLink(
      transport,
      endpoint: .bluetooth(peripheralUUID: radioID, displayName: MockDataProvider.simulatorDevice.nodeName)
    )

    var readyRadioID: UUID?
    var readyPublicKey: Data?
    for await state in states {
      if case let .ready(readyGen, readyRadio, publicKey, _, _) = state, readyGen == generation {
        readyRadioID = readyRadio.uuid
        readyPublicKey = publicKey.data
        break
      }
    }
    #expect(readyRadioID == radioID)
    #expect(readyPublicKey == MockDataProvider.simulatorDevice.publicKey)

    let store = RustDataStore(host: env.host)
    let contacts = try await store.fetchContacts(radioID: radioID)
    #expect(contacts.count == MockDataProvider.contacts.count)
    let alice = try #require(contacts.first { $0.id == MockDataProvider.aliceChenID })
    #expect(alice.unreadCount == 3)
    let eve = try #require(contacts.first { $0.id == MockDataProvider.eveThompsonID })
    #expect(eve.isBlocked)
    let frank = try #require(contacts.first { $0.id == MockDataProvider.frankWilsonID })
    #expect(frank.nickname == "Dad")

    let channels = try await store.fetchChannels(radioID: radioID)
    #expect(channels.count == MockDataProvider.channels.count)
    let muted = try #require(channels.first { $0.id == MockDataProvider.trailCrewChannelID })
    #expect(muted.notificationLevel == .muted)
    #expect(muted.slotIndex == MockDataProvider.trailCrewChannelIndex)
    let pinned = try #require(channels.first { $0.id == MockDataProvider.bayAreaChannelID })
    #expect(pinned.isPinned)
    #expect(pinned.slotIndex == MockDataProvider.bayAreaChannelIndex)

    let previewMsg = try #require(try await store.fetchMessage(id: MockDataProvider.aliceLinkPreviewMessageID))
    let previewURL = try #require(previewMsg.linkPreviewURL)
    #expect(previewMsg.linkPreviewTitle == "Skyline Ridge Trail Guide")
    let cachedPreview = try #require(try await store.fetchLinkPreview(url: previewURL))
    #expect(cachedPreview.imageData == MockDataProvider.demoImageData)

    let dmReacted = try #require(try await store.fetchMessage(id: MockDataProvider.aliceReactedMessageID))
    #expect(dmReacted.reactionSummary == "👍:2,❤️:1")
    let dmReactions = try await store.fetchReactions(for: MockDataProvider.aliceReactedMessageID)
    #expect(dmReactions.count == 3)

    let chReacted = try #require(try await store.fetchMessage(id: MockDataProvider.bayAreaReactedMessageID))
    #expect(chReacted.reactionSummary == "🎉:2")
    let chReactions = try await store.fetchReactions(for: MockDataProvider.bayAreaReactedMessageID)
    #expect(chReactions.count == 2)

    let frankRepeats = try await store.fetchMessageRepeats(messageID: MockDataProvider.frankRepeatMessageID)
    #expect(frankRepeats.count == 3)
    let aliceRepeats = try await store.fetchMessageRepeats(messageID: MockDataProvider.aliceMultiPathMessageID)
    #expect(aliceRepeats.count == MockDataProvider.incomingExtraPathCount)

    let uniqueFlood = try #require(try await store.fetchMessage(id: MockDataProvider.frankFloodUniqueMessageID))
    #expect(uniqueFlood.routeType == .tcFlood)
    #expect(uniqueFlood.regionScope == MockDataProvider.uniqueRegionName)
    #expect(uniqueFlood.regionScopeMatches == [MockDataProvider.uniqueRegionName])

    let ambiguousFlood = try #require(try await store.fetchMessage(id: MockDataProvider.publicAmbiguousRegionMessageID))
    #expect(ambiguousFlood.routeType == .tcFlood)
    #expect(ambiguousFlood.regionScope == nil)
    #expect(ambiguousFlood.regionScopeMatches == MockDataProvider.ambiguousRegionNames)

    let snapshots = try await store.fetchNodeStatusSnapshots(
      nodePublicKey: MockDataProvider.locationHistoryNodePublicKey,
      since: nil
    )
    #expect(snapshots.count == MockDataProvider.nodeStatusSnapshots.count)
    #expect(snapshots.contains { $0.latitude != nil && $0.longitude != nil })
  }

  @Test(.timeLimit(.minutes(1)))
  func `reseeding Rust runtime is idempotent and preserves user-set avatar`() async throws {
    let env = try TestRustRuntime()
    defer { env.shutdown() }

    let firstNow = Date(timeIntervalSince1970: 1_700_000_000)
    try await SimulatorConnectionMode.seedRuntime(env.host, now: firstNow)

    let store = RustDataStore(host: env.host)
    let avatarBytes = Data(repeating: 0xCD, count: 16)
    let alice = try #require(try await store.fetchContact(id: MockDataProvider.aliceChenID))
    _ = try await store.updateContactAvatar(contactID: alice.id, imageData: avatarBytes)
    #expect(try await store.fetchContactAvatar(publicKey: alice.publicKey) == avatarBytes)

    let dmCountBefore = try await store.fetchMessages(radioID: radioID, contactID: alice.id, limit: 200).count
    let channelCountBefore = try await store.fetchMessages(
      radioID: radioID,
      channelID: MockDataProvider.publicChannelID,
      limit: 200
    ).count

    let secondResult = try await SimulatorConnectionMode.seedRuntime(env.host, now: firstNow.addingTimeInterval(3600))
    #expect(secondResult.totalInserted == 0)

    #expect(try await store.fetchContactAvatar(publicKey: alice.publicKey) == avatarBytes)
    #expect(try await store.fetchContacts(radioID: radioID).count == MockDataProvider.contacts.count)
    #expect(try await store.fetchChannels(radioID: radioID).count == MockDataProvider.channels.count)
    #expect(try await store.fetchMessages(radioID: radioID, contactID: alice.id, limit: 200).count == dmCountBefore)
    #expect(
      try await store.fetchMessages(
        radioID: radioID,
        channelID: MockDataProvider.publicChannelID,
        limit: 200
      ).count == channelCountBefore
    )
    #expect(try await store.fetchMessageRepeats(messageID: MockDataProvider.frankRepeatMessageID).count == 3)
    #expect(try await store.fetchReactions(for: MockDataProvider.aliceReactedMessageID).count == 3)
    #expect(
      try await store.fetchNodeStatusSnapshots(
        nodePublicKey: MockDataProvider.locationHistoryNodePublicKey,
        since: nil
      ).count == MockDataProvider.nodeStatusSnapshots.count
    )
  }

  @Test
  func `mock transport emits valid handshake wire frames`() async throws {
    let fixedTime: UInt32 = 1_700_000_123
    let transport = SimulatorMockTransport(
      respondsToCommands: true,
      currentUnixTime: { fixedTime }
    )
    try await transport.connect()
    var iterator = await transport.receivedData.makeAsyncIterator()

    try await transport.send(Data([0x16, 0x03]))
    let deviceInfo = try #require(await iterator.next())
    #expect(deviceInfo[0] == 0x0D)
    #expect(deviceInfo[1] == MockDataProvider.simulatorDevice.firmwareVersion)
    #expect(deviceInfo[2] == UInt8(MockDataProvider.simulatorDevice.maxContacts / 2))
    #expect(deviceInfo[3] == MockDataProvider.simulatorDevice.maxChannels)
    #expect(deviceInfo.count == 80)

    try await transport.send(Data([0x01, 0x03, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20]))
    let selfInfo = try #require(await iterator.next())
    #expect(selfInfo[0] == 0x05)
    #expect(Data(selfInfo[4..<36]) == MockDataProvider.simulatorDevice.publicKey)

    try await transport.send(Data([0x04]))
    let contactsStart = try #require(await iterator.next())
    #expect(contactsStart[0] == 0x02)
    #expect(contactsStart.count == 5)
    var contactFrames: [Data] = []
    for _ in 0..<MockDataProvider.contacts.count {
      let frame = try #require(await iterator.next())
      #expect(frame[0] == 0x03)
      #expect(frame.count == 148)
      contactFrames.append(frame)
    }
    let contactsEnd = try #require(await iterator.next())
    #expect(contactsEnd[0] == 0x04)
    #expect(contactsEnd.count == 5)
    #expect(contactFrames.count == MockDataProvider.contacts.count)

    try await transport.send(Data([0x1F, MockDataProvider.publicChannelIndex]))
    let publicChannel = try #require(await iterator.next())
    #expect(publicChannel[0] == 0x12)
    #expect(publicChannel[1] == MockDataProvider.publicChannelIndex)
    #expect(publicChannel.count == 50)

    try await transport.send(Data([0x1F, 7]))
    let emptyChannel = try #require(await iterator.next())
    #expect(emptyChannel[0] == 0x12)
    #expect(emptyChannel[1] == 7)
    #expect(emptyChannel[2] == 0)
    #expect(emptyChannel.count == 50)

    try await transport.send(Data([0x1F, MockDataProvider.simulatorDevice.maxChannels]))
    let outOfRange = try #require(await iterator.next())
    #expect(Array(outOfRange) == [0x01, 0x02])

    try await transport.send(Data([0x05]))
    let currTime = try #require(await iterator.next())
    #expect(currTime[0] == 0x09)
    let decodedTime = currTime[1..<5].enumerated().reduce(UInt32(0)) { acc, pair in
      acc | (UInt32(pair.element) << (pair.offset * 8))
    }
    #expect(decodedTime == fixedTime)

    try await transport.send(Data([0x06, 0x01, 0x02, 0x03, 0x04]))
    let setTimeAck = try #require(await iterator.next())
    #expect(Array(setTimeAck) == [0x00])

    await transport.disconnect()
  }
}
