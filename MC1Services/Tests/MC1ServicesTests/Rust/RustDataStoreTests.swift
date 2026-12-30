import Darwin
import Foundation
import MC1FFIBindings
@testable import MC1Services
@testable import MC1TestSupport
import Synchronization
import Testing

private struct MigrationSeedDevice: Encodable {
  let id: String
  let radio_id: String
  let public_key: [UInt8]
  let node_name: String
  let firmware_version: UInt8 = 11
  let firmware_version_string = "1.15.0"
  let manufacturer_name = "MC1Test"
  let build_date = "2026-01-01"
  let max_contacts: UInt16 = 100
  let max_channels: UInt8 = 8
  let frequency: UInt32 = 915_000
  let bandwidth: UInt32 = 250_000
  let spreading_factor: UInt8 = 10
  let coding_rate: UInt8 = 5
  let tx_power: Int8 = 20
  let max_tx_power: Int8 = 22
  let latitude: Double = 37.7749
  let longitude: Double = -122.4194
  let ble_pin: UInt32 = 123_456
  let client_repeat = false
  let path_hash_mode: UInt8 = 0
  let default_flood_scope_name: String? = nil
  let pre_repeat_frequency: UInt32? = nil
  let pre_repeat_bandwidth: UInt32? = nil
  let pre_repeat_spreading_factor: UInt8? = nil
  let pre_repeat_coding_rate: UInt8? = nil
  let manual_add_contacts = false
  let auto_add_config: UInt8 = 0
  let auto_add_max_hops: UInt8 = 0
  let multi_acks: UInt8 = 2
  let telemetry_mode_base: UInt8 = 2
  let telemetry_mode_loc: UInt8 = 0
  let telemetry_mode_env: UInt8 = 0
  let advert_location_policy: UInt8 = 0
  let last_connected: Double = 1_700_000_000
  let last_contact_sync: UInt32 = 0
  let is_active = true
  let ocv_preset: String? = nil
  let applied_radio_preset_id: String? = nil
  let custom_ocv_array_string: String? = nil
  let connection_methods: [String] = []
  let known_regions: [String] = ["#west"]
}

private struct MigrationSeedContact: Encodable {
  let id: String
  let radio_id: String
  let text_rules_override = "inherit"
  let public_key: [UInt8]
  let name: String
  let type_raw_value: UInt8 = 1
  let flags: UInt8 = 0
  let out_path_length: Int64 = 0xFF
  let out_path: [UInt8] = []
  let last_advert_timestamp: UInt32 = 1_700_000_000
  let latitude: Double = 0
  let longitude: Double = 0
  let last_modified: UInt32 = 1_700_000_000
  let last_heard_timestamp: UInt32 = 1_700_000_000
  let nickname: String?
  let is_blocked = false
  let is_muted = false
  let is_favorite = false
  let is_pinned = false
  let last_message_date: Double? = 1_700_000_500
  let unread_count: Int64 = 1
  let unread_mention_count: Int64 = 0
  let ocv_preset: String? = nil
  let custom_ocv_array_string: String? = nil
  let is_my_node = false
  let my_node_firmware_version: String? = nil
  let avatar_image_data: [UInt8]? = nil
}

private struct MigrationSeedChannel: Encodable {
  let id: String
  let radio_id: String
  let text_rules_override = "inherit"
  let channel_index: UInt8
  let name: String
  let secret: [UInt8]
  let is_enabled = true
  let last_message_date: Double? = 1_700_000_500
  let unread_count: Int64 = 2
  let unread_mention_count: Int64 = 1
  let notification_level: Int64 = 0
  let legacy_is_muted: Bool? = nil
  let is_pinned = false
  let region_scope: String? = nil
  let flood_scope_mode_raw_value = "inherit"
}

private struct MigrationSeedMessage: Encodable {
  let id: String
  let radio_id: String
  let contact_id: String?
  let channel_index: UInt8?
  let text: String
  let timestamp: UInt32
  let created_at: Double
  let sort_date: Double
  let direction_raw_value: Int64
  let status_raw_value: Int64
  let text_type_raw_value: Int64 = 0
  let ack_code: UInt32? = nil
  let path_length: UInt8 = 0xFF
  let snr: Double? = 6.5
  let rssi: Int64? = -72
  let path_nodes: [UInt8]? = nil
  let sender_key_prefix: [UInt8]? = nil
  let sender_node_name: String?
  let is_read: Bool
  let reply_to_id: String? = nil
  let round_trip_time: UInt32? = nil
  let heard_repeats: Int64 = 0
  let send_count: Int64 = 1
  let retry_attempt: Int64 = 0
  let max_retry_attempts: Int64 = 0
  let deduplication_key: String? = nil
  let link_preview_url: String?
  let link_preview_title: String?
  let link_preview_image_data: [UInt8]?
  let link_preview_icon_data: [UInt8]?
  let link_preview_fetched: Bool
  let contains_self_mention: Bool
  let mention_seen: Bool
  let failure_seen = false
  let timestamp_corrected = false
  let sender_timestamp: UInt32? = nil
  let reaction_summary: String? = nil
  let reaction_target_message_id: String? = nil
  let reaction_sender_name: String? = nil
  let route_type_raw_value: Int64 = -1
  let region_scope: String? = nil
  let region_scope_matches: [String] = []
}

@Suite("RustDataStore, DTO Projections, Backup & Service Facades Tests")
struct RustDataStoreTests {
  private static func encodeJSON(_ value: some Encodable) throws -> String {
    let data = try JSONEncoder().encode(value)
    return String(decoding: data, as: UTF8.self)
  }

  private static func makeSeededRoot(
    configure: (FfiLocalMigrationWriter, FfiCancelToken) throws -> Void
  ) throws -> URL {
    let root = FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-rust-datastore-\(UUID().uuidString)", isDirectory: true)
    let paths = try RustRuntimeHost.configureStorageDirectories(rootDirectory: root)
    let writer = try FfiLocalMigrationWriter.create(
      dbDir: paths.dbDirectory.path,
      stagingDir: paths.stagingDirectory.path,
      nowSecs: 1_700_000_000
    )
    let cancel = FfiCancelToken()
    try configure(writer, cancel)
    try writer.finalize(
      fingerprint: "slice-3c-seed-\(UUID().uuidString)",
      cancel: cancel
    )
    return root
  }

  // MARK: - Bug-Locking Test #10a: RecentlyBlockedMessageDTO UTF-16 NSRange Alignment

  @Test
  func `Bug-Locking #10a: RecentlyBlockedMessageDTO highlight NSRanges align across ZWJ emoji Cyrillic and CJK`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let store = RustDataStore(host: fixture.host)

    let target = "Привет メッシュコア"
    let sender = "👨‍👩‍👧‍👦 👩🏽‍🔬 🇯🇵 \(target) ⚡️"
    let body = "Start 👨‍👩‍👧‍👦 skin 👩🏽‍🔬 flag 🇯🇵 \(target) blocked-phrase и снова \(target) end"

    let link = TestMeshLink(nodeName: "BlockedUTF16Radio")
    _ = try await fixture.connectLink(link)

    await store.loadTextRules()
    try await store.updateTextRules {
      $0.append(TextRulesPreference.Rule(phrase: target, lookIn: .messageOrSender, match: .contains))
    }

    let pendingFrame = Mutex<Data?>(
      Data([ResponseCode.channelMessageReceived.rawValue, 0x00, 0x01, 0x00])
        + TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds + 200)
        + Data("\(sender): \(body)".utf8)
    )
    link.setCommandInterceptor { command, _ in
      guard command == TestMeshLink.cmdGetMessage else { return nil }
      if let frame = pendingFrame.withLock({ let next = $0; $0 = nil; return next }) {
        return [frame]
      }
      return [Data([TestMeshLink.respNoMoreMessages])]
    }

    let updates = store.recentlyBlockedUpdates()
    let sawUpdate = Mutex(false)
    let updateObserver = Task {
      for await _ in updates {
        sawUpdate.withLock { $0 = true }
        break
      }
    }
    defer { updateObserver.cancel() }
    for _ in 0..<10 { await Task.yield() }

    link.pushInboundFrame(Data([0x83]))

    try await waitUntil("runtime should persist blocked message and notify recentlyBlockedUpdates") {
      sawUpdate.withLock { $0 }
    }
    let blocked = try await store.recentlyBlockedMessages()

    let entry = try #require(blocked.first)
    #expect(blocked.count == 1)
    #expect(entry.body == body)
    #expect(entry.sender == sender)
    #expect(entry.match.bodyHighlights.count == 2)
    #expect(entry.match.senderHighlights.count == 1)

    for highlight in entry.match.bodyHighlights {
      #expect((body as NSString).substring(with: highlight.nsRange) == target)
      let swiftRange = try #require(highlight.range(in: body))
      #expect(String(body[swiftRange]) == target)
    }

    let senderHighlight = try #require(entry.match.senderHighlights.first)
    #expect((sender as NSString).substring(with: senderHighlight.nsRange) == target)
    let senderSwiftRange = try #require(senderHighlight.range(in: sender))
    #expect(String(sender[senderSwiftRange]) == target)

    let validEmojiSpan = RustUtf8HighlightBridge.utf8SpanToUtf16Range(
      in: "👨‍👩‍👧‍👦",
      byteOffset: 0,
      byteLength: UInt32("👨‍👩‍👧‍👦".utf8.count)
    )
    #expect(validEmojiSpan == NSRange(location: 0, length: ("👨‍👩‍👧‍👦" as NSString).length))
    #expect(RustUtf8HighlightBridge.utf8SpanToUtf16Range(in: body, byteOffset: 7, byteLength: 4) == nil)
    #expect(RustUtf8HighlightBridge.utf8SpanToUtf16Range(in: body, byteOffset: 0, byteLength: 0) == nil)
    #expect(
      RustUtf8HighlightBridge.utf8SpanToUtf16Range(
        in: body,
        byteOffset: UInt32(body.utf8.count),
        byteLength: 4
      ) == nil
    )
    #expect(
      RustUtf8HighlightBridge.utf8SpanToUtf16Range(
        in: body,
        byteOffset: UInt32.max - 2,
        byteLength: 10
      ) == nil
    )
  }

  @Test
  func `Migrated inline link preview blobs populate link_preview_data`() async throws {
    let radioID = UUID()
    let deviceID = UUID()
    let contactID = UUID()
    let legacyMessageID = UUID()
    let modernMessageID = UUID()
    let heroBytes = Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0xAA, 0xBB])
    let iconBytes = Data([0x00, 0x00, 0x01, 0x00, 0xCC, 0xDD])

    let root = try Self.makeSeededRoot { writer, cancel in
      _ = try writer.ingestJsonBatch(
        table: .devices,
        rowsJson: Self.encodeJSON([
          MigrationSeedDevice(
            id: deviceID.uuidString,
            radio_id: radioID.uuidString,
            public_key: Array(repeating: 0x11, count: 32),
            node_name: "PreviewNode"
          )
        ]),
        cancel: cancel
      )
      _ = try writer.ingestJsonBatch(
        table: .contacts,
        rowsJson: Self.encodeJSON([
          MigrationSeedContact(
            id: contactID.uuidString,
            radio_id: radioID.uuidString,
            public_key: Array(repeating: 0x22, count: 32),
            name: "Alice",
            nickname: nil
          )
        ]),
        cancel: cancel
      )
      _ = try writer.ingestJsonBatch(
        table: .messages,
        rowsJson: Self.encodeJSON([
          MigrationSeedMessage(
            id: legacyMessageID.uuidString,
            radio_id: radioID.uuidString,
            contact_id: contactID.uuidString,
            channel_index: nil,
            text: "Check https://meshcore.one/legacy",
            timestamp: 1_700_000_100,
            created_at: 1_700_000_100,
            sort_date: 1_700_000_100,
            direction_raw_value: Int64(MessageDirection.incoming.rawValue),
            status_raw_value: 3,
            sender_node_name: "Alice",
            is_read: true,
            link_preview_url: "https://meshcore.one/legacy",
            link_preview_title: "Legacy Guide",
            link_preview_image_data: Array(heroBytes),
            link_preview_icon_data: Array(iconBytes),
            link_preview_fetched: true,
            contains_self_mention: false,
            mention_seen: false
          ),
          MigrationSeedMessage(
            id: modernMessageID.uuidString,
            radio_id: radioID.uuidString,
            contact_id: contactID.uuidString,
            channel_index: nil,
            text: "Check https://meshcore.one/modern",
            timestamp: 1_700_000_200,
            created_at: 1_700_000_200,
            sort_date: 1_700_000_200,
            direction_raw_value: Int64(MessageDirection.incoming.rawValue),
            status_raw_value: 3,
            sender_node_name: "Alice",
            is_read: true,
            link_preview_url: "https://meshcore.one/modern",
            link_preview_title: "Modern Guide",
            link_preview_image_data: nil,
            link_preview_icon_data: nil,
            link_preview_fetched: true,
            contains_self_mention: false,
            mention_seen: false
          )
        ]),
        cancel: cancel
      )
    }

    let fixture = try TestRustRuntime(rootDirectory: root)
    defer { fixture.shutdown() }
    let store = RustDataStore(host: fixture.host)

    let canonicalRadioID = try TestRustSeed.canonicalRadioID(publicKey: Data(repeating: 0x11, count: 32), legacyRadioID: radioID)
    let canonicalContactID = try TestRustSeed.canonicalContactID(radioID: canonicalRadioID, publicKey: Data(repeating: 0x22, count: 32))
    let migratedMessages = try await store.fetchMessages(radioID: canonicalRadioID, contactID: canonicalContactID)
    let legacySummary = try #require(migratedMessages.first { $0.linkPreviewURL == "https://meshcore.one/legacy" })
    #expect(legacySummary.linkPreviewURL == "https://meshcore.one/legacy")
    #expect(legacySummary.linkPreviewTitle == "Legacy Guide")
    #expect(legacySummary.linkPreviewImageData == nil)
    #expect(legacySummary.linkPreviewIconData == nil)

    let migratedPreview = try #require(try await store.fetchLinkPreview(url: "https://meshcore.one/legacy"))
    #expect(migratedPreview.title == "Legacy Guide")
    #expect(migratedPreview.imageData == heroBytes)
    #expect(migratedPreview.iconData == iconBytes)

    let modernSummary = try #require(migratedMessages.first { $0.linkPreviewURL == "https://meshcore.one/modern" })
    #expect(modernSummary.linkPreviewURL == "https://meshcore.one/modern")
    #expect(try await store.fetchLinkPreview(url: "https://meshcore.one/modern") == nil)
  }

  // MARK: - Bug-Locking Test #10c: ContactDTO.hasAvatar & Lazy Avatar Hydration

  @Test
  func `Bug-Locking #10c: ContactDTO reflects ContactDto.hasAvatar and lazy fetchContactAvatars loads and removes bytes`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let store = RustDataStore(host: fixture.host)

    let rawRadioID = UUID()
    let rawContactID = UUID()
    let radioKey = Data(repeating: 0x11, count: TestMeshLink.publicKeyLength)
    let contactKey = Data(repeating: 0x7A, count: TestMeshLink.publicKeyLength)
    let avatarBytes = Data([0xFF, 0xD8, 0xFF, 0xE0, 0x01, 0x02, 0x03, 0x04])
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioKey, legacyRadioID: rawRadioID)
    let contactID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: contactKey)

    _ = try await fixture.seedBackup(
      devices: [TestRustRuntime.SeedDevice(radioID: rawRadioID, publicKey: radioKey, nodeName: "AvatarHost")],
      contacts: [
        TestRustRuntime.SeedContact(
          id: rawContactID,
          radioID: rawRadioID,
          publicKey: contactKey,
          name: "Sierra"
        )
      ]
    )

    let initialContacts = try await store.fetchContacts(radioID: radioID)
    let initial = try #require(initialContacts.first)
    #expect(initial.hasAvatar == false)
    #expect(initial.avatarUpdatedAt == nil)
    #expect(initial.avatarImageData == nil)
    #expect(try await store.fetchContactAvatars(publicKeys: [contactKey]).isEmpty)

    fixture.clock.setUnixSeconds(1_700_005_000)
    let mutated = try await store.updateContactAvatar(contactID: contactID, imageData: avatarBytes)
    #expect(mutated.hasAvatar == true)
    #expect(mutated.avatarImageData == avatarBytes)

    let summaryAfterSet = try #require(try await store.fetchContact(id: contactID))
    #expect(summaryAfterSet.hasAvatar == true)
    #expect(summaryAfterSet.avatarUpdatedAt == Date(timeIntervalSince1970: 1_700_005_000))
    #expect(summaryAfterSet.avatarImageData == nil)

    let loadedMap = try await store.fetchContactAvatars(publicKeys: [contactKey])
    #expect(loadedMap[contactKey] == avatarBytes)

    let hydratedList = try await store.hydrateAvatars(for: [summaryAfterSet])
    #expect(hydratedList.first?.avatarImageData == avatarBytes)
    #expect(hydratedList.first?.hasAvatar == true)

    let cleared = try await store.updateContactAvatar(contactID: contactID, imageData: nil)
    #expect(cleared.hasAvatar == false)
    #expect(cleared.avatarImageData == nil)

    let summaryAfterRemove = try #require(try await store.fetchContact(id: contactID))
    #expect(summaryAfterRemove.hasAvatar == false)
    #expect(summaryAfterRemove.avatarUpdatedAt == nil)
    #expect(try await store.fetchContactAvatars(publicKeys: [contactKey]).isEmpty)
  }

  // MARK: - Search Post-Filtering (FTS5 + MECP/)

  @Test
  func `Search post-filtering combines FTS5 hits and decoded MECP candidates sorted descending and capped to limit`() async throws {
    let radioID = UUID()
    let deviceID = UUID()
    let contactID = UUID()
    let channelID = UUID()
    let mecpWire = "MECP/0/M01"
    let mecpDisplay = MECPCatalog.displayText(mecpWire)
    let mecpToken = try #require(mecpDisplay.split(whereSeparator: \.isWhitespace).first.map(String.init))

    let proseMatchOlderID = UUID()
    let mecpNewerID = UUID()
    let dmProseNewestID = UUID()
    let mcoImageIgnoredID = UUID()

    let root = try Self.makeSeededRoot { writer, cancel in
      _ = try writer.ingestJsonBatch(
        table: .devices,
        rowsJson: Self.encodeJSON([
          MigrationSeedDevice(
            id: deviceID.uuidString,
            radio_id: radioID.uuidString,
            public_key: Array(repeating: 0x33, count: 32),
            node_name: "SearchNode"
          )
        ]),
        cancel: cancel
      )
      _ = try writer.ingestJsonBatch(
        table: .contacts,
        rowsJson: Self.encodeJSON([
          MigrationSeedContact(
            id: contactID.uuidString,
            radio_id: radioID.uuidString,
            public_key: Array(repeating: 0x44, count: 32),
            name: "MedicOne",
            nickname: nil
          )
        ]),
        cancel: cancel
      )
      _ = try writer.ingestJsonBatch(
        table: .channels,
        rowsJson: Self.encodeJSON([
          MigrationSeedChannel(
            id: channelID.uuidString,
            radio_id: radioID.uuidString,
            channel_index: 0,
            name: "Public",
            secret: Array(TestMeshLink.publicChannelSecret)
          )
        ]),
        cancel: cancel
      )
      _ = try writer.ingestJsonBatch(
        table: .messages,
        rowsJson: Self.encodeJSON([
          MigrationSeedMessage(
            id: proseMatchOlderID.uuidString,
            radio_id: radioID.uuidString,
            contact_id: nil,
            channel_index: 0,
            text: "Field report: \(mecpToken) team staged at ridge",
            timestamp: 1_700_000_100,
            created_at: 1_700_000_100,
            sort_date: 1_700_000_100,
            direction_raw_value: Int64(MessageDirection.incoming.rawValue),
            status_raw_value: 3,
            sender_node_name: "Scout",
            is_read: true,
            link_preview_url: nil,
            link_preview_title: nil,
            link_preview_image_data: nil,
            link_preview_icon_data: nil,
            link_preview_fetched: false,
            contains_self_mention: true,
            mention_seen: false
          ),
          MigrationSeedMessage(
            id: mecpNewerID.uuidString,
            radio_id: radioID.uuidString,
            contact_id: nil,
            channel_index: 0,
            text: mecpWire,
            timestamp: 1_700_000_200,
            created_at: 1_700_000_200,
            sort_date: 1_700_000_200,
            direction_raw_value: Int64(MessageDirection.incoming.rawValue),
            status_raw_value: 3,
            sender_node_name: "Dispatch",
            is_read: false,
            link_preview_url: nil,
            link_preview_title: nil,
            link_preview_image_data: nil,
            link_preview_icon_data: nil,
            link_preview_fetched: false,
            contains_self_mention: false,
            mention_seen: false
          ),
          MigrationSeedMessage(
            id: dmProseNewestID.uuidString,
            radio_id: radioID.uuidString,
            contact_id: contactID.uuidString,
            channel_index: nil,
            text: "\(mecpToken) kit confirmed by @[MedicOne]",
            timestamp: 1_700_000_300,
            created_at: 1_700_000_300,
            sort_date: 1_700_000_300,
            direction_raw_value: Int64(MessageDirection.incoming.rawValue),
            status_raw_value: 3,
            sender_node_name: "MedicOne",
            is_read: false,
            link_preview_url: nil,
            link_preview_title: nil,
            link_preview_image_data: nil,
            link_preview_icon_data: nil,
            link_preview_fetched: false,
            contains_self_mention: false,
            mention_seen: false
          ),
          MigrationSeedMessage(
            id: mcoImageIgnoredID.uuidString,
            radio_id: radioID.uuidString,
            contact_id: nil,
            channel_index: 0,
            text: "im3:AAAAAA\(mecpToken)",
            timestamp: 1_700_000_400,
            created_at: 1_700_000_400,
            sort_date: 1_700_000_400,
            direction_raw_value: Int64(MessageDirection.incoming.rawValue),
            status_raw_value: 3,
            sender_node_name: "CameraNode",
            is_read: true,
            link_preview_url: nil,
            link_preview_title: nil,
            link_preview_image_data: nil,
            link_preview_icon_data: nil,
            link_preview_fetched: false,
            contains_self_mention: false,
            mention_seen: false
          )
        ]),
        cancel: cancel
      )
    }

    let fixture = try TestRustRuntime(rootDirectory: root)
    defer { fixture.shutdown() }
    let store = RustDataStore(host: fixture.host)

    let canonicalRadioID = try TestRustSeed.canonicalRadioID(publicKey: Data(repeating: 0x33, count: 32), legacyRadioID: radioID)
    let canonicalContactID = try TestRustSeed.canonicalContactID(radioID: canonicalRadioID, publicKey: Data(repeating: 0x44, count: 32))
    let canonicalChannelID = try TestRustSeed.canonicalChannelID(radioID: canonicalRadioID, slotIndex: 0, name: "Public", secret: TestMeshLink.publicChannelSecret)
    let chMessages = try await store.fetchMessages(radioID: canonicalRadioID, channelID: canonicalChannelID)
    let dmMessages = try await store.fetchMessages(radioID: canonicalRadioID, contactID: canonicalContactID)
    let canonicalProseOlderID = try #require(chMessages.first { $0.timestamp == 1_700_000_100 }?.id)
    let canonicalMecpNewerID = try #require(chMessages.first { $0.timestamp == 1_700_000_200 }?.id)
    let canonicalDmProseNewestID = try #require(dmMessages.first { $0.timestamp == 1_700_000_300 }?.id)

    let query = ChatSearchQuery(rawQuery: mecpToken)
    let channelHits = try await store.searchChannelMessages(
      radioID: canonicalRadioID,
      channelID: canonicalChannelID,
      query: query,
      limit: 10
    )
    #expect(channelHits.map(\.id) == [canonicalMecpNewerID, canonicalProseOlderID])
    #expect(channelHits.first?.displayText == mecpDisplay)

    let globalCapped = try await store.searchAllMessages(
      radioID: canonicalRadioID,
      query: query,
      includeDirect: true,
      includeChannels: true,
      includeRooms: true,
      limit: 2
    )
    #expect(globalCapped.map(\.id) == [canonicalDmProseNewestID, canonicalMecpNewerID])
    #expect(globalCapped.first?.displayText == "\(mecpToken) kit confirmed by @MedicOne")
    #expect(globalCapped.last?.displayText == mecpDisplay)

    let markedMentions = try await store.markMentionsSeen(radioID: canonicalRadioID, channelID: canonicalChannelID)
    #expect(markedMentions == [canonicalProseOlderID])
    try await store.clearChannelUnreadCount(channelID: canonicalChannelID)
    let refreshedChannel = try #require(try await store.fetchChannel(id: canonicalChannelID))
    #expect(refreshedChannel.unreadCount == 0)
    #expect(refreshedChannel.unreadMentionCount == 0)
  }

  // MARK: - ChannelId Wave 2 FFI Contracts (bySecret, fetchRadioChannelSlots, deleteChannel, channelNotSlotted)

  @Test
  func `ChannelId FFI contracts support secret lookup, slot bindings, unslotted send rejection, and slotted vs unslotted delete`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let store = RustDataStore(host: fixture.host)

    let link = TestMeshLink(nodeName: "ChannelIdRadio")
    let seededRadioID = UUID()
    let unslottedID = UUID()
    let unslottedSecret = Data(repeating: 0x7E, count: 16)
    try await store.saveDevice(
      DeviceDTO.testFixture(
        radioID: seededRadioID,
        publicKey: link.publicKey,
        nodeName: "ChannelIdRadio"
      )
    )
    try await store.saveChannel(
      ChannelDTO(
        id: unslottedID,
        radioID: seededRadioID,
        slotIndex: nil,
        kind: .private,
        name: "OfflineArchive",
        secret: unslottedSecret,
        isEnabled: true,
        lastMessageDate: nil,
        unreadCount: 0
      )
    )

    let (_, radioID) = try await fixture.connectLink(link)
    #expect(radioID == seededRadioID)

    let channelService = ChannelService(host: fixture.host, dataStore: store)
    let messageService = MessageService(host: fixture.host, radioID: radioID, dataStore: store)

    let publicBySecret = try #require(
      try await store.fetchChannel(radioID: radioID, secret: ChannelService.publicChannelSecret)
    )
    #expect(publicBySecret.kind == .public)
    #expect(publicBySecret.slotIndex == 0)
    #expect(try await store.fetchRadioChannelSlots(radioID: radioID)[0] == publicBySecret.id)

    let hashtagSecret = ChannelService.hashSecret("#trail")
    try await channelService.setChannelWithSecret(
      radioID: radioID,
      index: 1,
      name: "#trail",
      secret: hashtagSecret
    )
    let slottedHashtag = try #require(try await store.fetchChannel(radioID: radioID, secret: hashtagSecret))
    #expect(slottedHashtag.kind == .hashtag)
    #expect(slottedHashtag.slotIndex == 1)
    #expect(try await store.fetchRadioChannelSlots(radioID: radioID)[1] == slottedHashtag.id)

    let fetchedUnslotted = try #require(try await store.fetchChannel(radioID: radioID, secret: unslottedSecret))
    #expect(fetchedUnslotted.id == unslottedID)
    #expect(fetchedUnslotted.slotIndex == nil)
    #expect(fetchedUnslotted.kind == .private)

    do {
      _ = try await messageService.enqueueChannelMessage(text: "Blocked", to: fetchedUnslotted)
      Issue.record("Expected sending to an unslotted channel to throw MessageServiceError.channelNotSlotted")
    } catch MessageServiceError.channelNotSlotted {}

    let sentBeforeDelete = link.sentFrames.count
    try await channelService.deleteChannel(radioID: radioID, channelID: slottedHashtag.id)
    #expect(link.sentFrames.dropFirst(sentBeforeDelete).contains { $0.first == CommandCode.setChannel.rawValue })
    #expect(try await store.fetchChannel(id: slottedHashtag.id) == nil)
    #expect(try await store.fetchRadioChannelSlots(radioID: radioID)[1] == nil)

    try await fixture.host.dispatch(.requestDisconnect(failPendingAcks: true))
    try await waitUntil("host should disconnect before offline unslotted delete") {
      fixture.host.connectionState.radioIDOrNil == nil
    }

    try await store.deleteChannel(radioID: radioID, channelID: unslottedID)
    #expect(try await store.fetchChannel(id: unslottedID) == nil)

    do {
      try await store.deleteChannel(radioID: radioID, channelID: publicBySecret.id)
      Issue.record("Expected deleting a slotted channel while disconnected to throw ChannelServiceError.notConnected")
    } catch ChannelServiceError.notConnected {}
  }

  // MARK: - RustBackupService Staging Export & Coordinated Import Round-Trip

  @Test
  func `RustBackupService stages export inside stagingDir avoiding sibling tmp in read-only parent and round-trips coordinated import`() async throws {
    let sourceFixture = try TestRustRuntime()
    defer { sourceFixture.shutdown() }

    let sourceSuiteName = "com.mc1.test.backup.source.\(UUID().uuidString)"
    let targetSuiteName = "com.mc1.test.backup.target.\(UUID().uuidString)"
    let sourceDefaults = try #require(UserDefaults(suiteName: sourceSuiteName))
    let targetDefaults = try #require(UserDefaults(suiteName: targetSuiteName))
    defer {
      sourceDefaults.removePersistentDomain(forName: sourceSuiteName)
      targetDefaults.removePersistentDomain(forName: targetSuiteName)
    }
    sourceDefaults.set(true, forKey: AppStorageKey.showIncomingHopCount.rawValue)
    sourceDefaults.set(4, forKey: AppStorageKey.dmDirectAttempts.rawValue)

    let radioID = UUID()
    let contactID = UUID()
    let radioKey = Data(repeating: 0x91, count: TestMeshLink.publicKeyLength)
    let contactKey = Data(repeating: 0x92, count: TestMeshLink.publicKeyLength)
    _ = try await sourceFixture.seedBackup(
      devices: [TestRustRuntime.SeedDevice(radioID: radioID, publicKey: radioKey, nodeName: "BackupAlpha")],
      contacts: [TestRustRuntime.SeedContact(id: contactID, radioID: radioID, publicKey: contactKey, name: "Bravo")],
      channels: [TestRustRuntime.SeedChannel(radioID: radioID, index: 0, name: "Public")]
    )

    let sourceBackup = RustBackupService(host: sourceFixture.host)
    let exportDir = FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-backup-export-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)
    let destinationFile = exportDir.appendingPathComponent("export.mc1backup")
    defer {
      try? FileManager.default.removeItem(at: exportDir)
    }

    let exported = try await sourceBackup.export(
      defaults: sourceDefaults,
      appVersion: "2.0.0",
      appBuild: "42"
    )
    #expect(exported.manifest.deviceCount == 1)
    #expect(exported.manifest.contactCount == 1)
    #expect(exported.manifest.channelCount == 1)
    #expect(!exported.data.isEmpty)
    try exported.data.write(to: destinationFile, options: .atomic)

    let stagingEntriesAfterExport = try FileManager.default.contentsOfDirectory(
      atPath: sourceFixture.host.paths.stagingDirectory.path
    )
    #expect(stagingEntriesAfterExport.filter { $0 != ".mc1-staging.lock" }.isEmpty)

    let targetFixture = try TestRustRuntime()
    defer { targetFixture.shutdown() }
    let targetBackup = RustBackupService(host: targetFixture.host)
    let targetStore = RustDataStore(host: targetFixture.host)

    let previewed = try await targetBackup.stageImport(from: destinationFile)
    #expect(previewed.preview.appVersion == "2.0.0")
    #expect(previewed.preview.appBuild == "42")
    #expect(previewed.preview.manifest.deviceCount == 1)
    #expect(previewed.preview.userDefaults?.showIncomingHopCount == true)
    #expect(previewed.preview.userDefaults?.dmDirectAttempts == 4)
    previewed.discard()
    #expect(previewed.isConsumed == true)
    #expect(try await targetStore.fetchDevices().isEmpty)

    let stagedForCommit = try await targetBackup.stageImport(from: destinationFile)
    let (commitResult, restoredDevices) = try await targetBackup.commitImport(
      stagedForCommit,
      defaults: targetDefaults
    )
    #expect(commitResult.totalInserted == 3)
    #expect(commitResult.userDefaultsRestored == true)
    #expect(restoredDevices.map(\.nodeName) == ["BackupAlpha"])
    #expect(targetDefaults.bool(forKey: AppStorageKey.showIncomingHopCount.rawValue) == true)
    #expect(targetDefaults.integer(forKey: AppStorageKey.dmDirectAttempts.rawValue) == 4)

    let canonicalRadioID = try TestRustSeed.canonicalRadioID(publicKey: radioKey, legacyRadioID: radioID)
    let restoredContacts = try await targetStore.fetchContacts(radioID: canonicalRadioID)
    #expect(restoredContacts.count == 1)
    #expect(restoredContacts.first?.name == "Bravo")
    #expect(restoredContacts.first?.publicKey == contactKey)

    let diskFullMapped = RustBackupService.mapImportError(FfiError.DiskFull)
    if case let .importFailed(underlying) = diskFullMapped {
      #expect((underlying as? RustBackupFailureReason) == .diskFull)
    } else {
      Issue.record("Expected .importFailed(RustBackupFailureReason.diskFull), got \(diskFullMapped)")
    }
  }

  // MARK: - Wave 3A.4b: Binary Channel Datagrams & Structured Outgoing Reactions

  @Test
  func `Binary channel datagram send and resend project bytes content and reaction target`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let store = RustDataStore(host: fixture.host)
    let link = TestMeshLink(nodeName: "Wave3Radio", firmwareVersion: 11)
    let (_, radioID) = try await fixture.connectLink(link)
    let messageService = MessageService(host: fixture.host, radioID: radioID, dataStore: store)

    let publicChannel = try #require(try await store.fetchChannel(radioID: radioID, index: 0))

    var pixels = [UInt16](repeating: 0, count: 16 * 16)
    pixels[0] = 2
    let encodedImg = try MCOImageCodec.encodeRaster(
      MCOImageRaster(width: 16, height: 16, profile: 2, pixels: pixels),
      transport: .channelData,
      senderNameByteCount: "Wave3Radio".utf8.count,
      nonce: 42
    )
    let imgMessage = try await messageService.enqueueChannelMessage(
      text: encodedImg.text,
      to: publicChannel
    )
    #expect(imgMessage.payloadKind == MC1Services.MessagePayloadKind.mcoImage)
    #expect(imgMessage.text.isEmpty)
    #expect(imgMessage.mediaBlob != nil)
    #expect(!imgMessage.hasInlineMedia)
    if case let .mcoImageBytes(appBytes) = imgMessage.content {
      #expect(!appBytes.isEmpty)
      if case let .document(doc) = MCOImageCodec.decode(bytes: appBytes) {
        #expect(doc.width == 16)
        #expect(doc.height == 16)
      } else {
        Issue.record("Expected decoded MCOImage document")
      }
    } else {
      Issue.record("Expected .mcoImageBytes content, got \(String(describing: imgMessage.content))")
    }
    let imgTarget = try #require(imgMessage.channelReactionTarget(localNodeName: "Wave3Radio"))
    #expect(imgTarget.senderName == "Wave3Radio")
    #expect(!imgTarget.messageHash.isEmpty)

    try await waitUntil("MCOImage datagram should reach sent status") {
      try await store.fetchMessage(id: imgMessage.id)?.status == .channelOutgoing(.sent)
    }

    let resendEnvelope = ChannelMessageEnvelope(
      messageID: imgMessage.id,
      channelID: publicChannel.id,
      isResend: true,
      messageText: "",
      messageTimestamp: imgMessage.timestamp,
      localNodeName: "Wave3Radio"
    )
    try await messageService.enqueueChannel(resendEnvelope)
    try await waitUntil("MCOImage datagram resend should increment sendCount") {
      try await (store.fetchMessage(id: imgMessage.id)?.sendCount ?? 0) >= 2
    }

    let ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
    let seqBlob = try MeshSeqTransport.dataField(
      text: ringtone,
      senderName: "Wave3Radio",
      sendTime: TestMeshLink.defaultUnixSeconds + 31
    )
    let seqMessage = try await messageService.enqueueChannelDatagram(
      payloadKind: .meshSeq,
      mediaBlob: seqBlob,
      to: publicChannel
    )
    #expect(seqMessage.payloadKind == MC1Services.MessagePayloadKind.meshSeq)
    #expect(seqMessage.text.isEmpty)
    #expect(seqMessage.mediaBlob?.count == seqBlob.count)
    #expect(seqMessage.hasWireSendTime)
    if case let .meshSeqBytes(rawBytes) = seqMessage.content {
      let summary = try #require(MeshSeqCodec.parse(bytes: rawBytes))
      #expect(summary.isPlayable)
      #expect(summary.canonicalText == ringtone)
    } else {
      Issue.record("Expected .meshSeqBytes content, got \(String(describing: seqMessage.content))")
    }
    #expect(seqMessage.meshSeq != nil)
    let seqTarget = try #require(seqMessage.channelReactionTarget(localNodeName: "Wave3Radio"))
    #expect(seqTarget.senderName == "Wave3Radio")
  }

  @Test
  @MainActor
  func `Structured outgoing reactions track failed status retry and delete through ServiceContainer`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let store = RustDataStore(host: fixture.host)
    let peerKey = Data(repeating: 0x74, count: TestMeshLink.publicKeyLength)
    let link = TestMeshLink(nodeName: "ReactionRadio", firmwareVersion: 11)
    let (generation, radioID) = try await fixture.connectLink(link)

    let container = ServiceContainer.forTesting(
      host: fixture.host,
      radioID: radioID,
      connectionGeneration: generation,
      dataStore: store
    )
    defer {
      Task { await container.tearDown() }
    }

    let peerFrame = ContactFrame(
      publicKey: peerKey,
      nodeType: .chat,
      flags: 0,
      outPathLength: 1,
      outPath: Data([0x11]),
      name: "Peer",
      lastAdvertTimestamp: TestMeshLink.defaultUnixSeconds,
      latitude: 0,
      longitude: 0,
      lastModified: TestMeshLink.defaultUnixSeconds
    )
    try await container.contactService.addOrUpdateContact(radioID: radioID, contact: peerFrame)
    let peer = try #require(try await store.fetchContact(radioID: radioID, publicKey: peerKey))

    let dmAckCode = Data([0x01, 0x02, 0x03, 0x04])
    let reactionBehavior = Mutex<Int>(0)
    link.setCommandInterceptor { command, _ in
      guard command == CommandCode.sendMessage.rawValue else { return nil }
      let call = reactionBehavior.withLock { count -> Int in
        count += 1
        return count
      }
      switch call {
      case 1:
        return [
          TestMeshLink.sentFrame(tag: dmAckCode, suggestedTimeoutMs: 5000),
          Data([0x82]) + dmAckCode
        ]
      case 2:
        return [Data([TestMeshLink.respErr, 0x04])]
      default:
        return [TestMeshLink.sentFrame(tag: Data([0xAA, 0xBB, 0xCC, 0xDD]), suggestedTimeoutMs: 5000)]
      }
    }

    let targetMessage = try await container.messageService.enqueueDirectMessage(
      text: "Hello peer",
      to: peer
    )
    try await waitUntil("target DM should reach delivered") {
      try await store.fetchMessage(id: targetMessage.id)?.status == .dmOutgoing(.delivered)
    }

    let statusStream = container.messageService.statusEvents()
    let observedEvents = Mutex<[MessageStatusEvent]>([])
    let eventTask = Task {
      for await event in statusStream {
        observedEvents.withLock { $0.append(event) }
      }
    }
    defer { eventTask.cancel() }
    for _ in 0..<5 { await Task.yield() }

    let reaction = try #require(
      try await container.messageService.enqueueReaction(
        to: targetMessage,
        emoji: "🔥",
        senderName: "ReactionRadio"
      )
    )
    #expect(reaction.messageID == targetMessage.id)
    #expect(reaction.emoji == "🔥")
    #expect(try await store.fetchMessage(id: reaction.id) == nil)

    try await waitUntil("reaction should resolve to outgoingFailed on radio error") {
      observedEvents.withLock { events in
        events.contains { event in
          if case let .reactionStatusResolved(reactionID, messageID, status, _, _, _) = event {
            return reactionID == reaction.id && messageID == targetMessage.id && status == .outgoingFailed
          }
          return false
        }
      }
    }
    let activeFailed = try await store.fetchActiveOutgoingReactions(radioID: radioID)
    #expect(activeFailed.map(\.id) == [reaction.id])
    #expect(activeFailed.first?.status == .outgoingFailed)
    #expect(try await store.fetchReactionSummary(for: targetMessage.id).isEmpty)

    try await container.messageService.retryReaction(id: reaction.id)
    try await waitUntil("retried reaction should resolve to outgoingSent with summary") {
      observedEvents.withLock { events in
        events.contains { event in
          if case let .reactionStatusResolved(reactionID, messageID, status, summary, _, _) = event {
            return reactionID == reaction.id
              && messageID == targetMessage.id
              && status == .outgoingSent
              && summary == [ReactionSummaryItem(emoji: "🔥", count: 1)]
          }
          return false
        }
      }
    }
    #expect(try await store.fetchActiveOutgoingReactions(radioID: radioID).isEmpty)
    #expect(try await store.fetchReactionSummary(for: targetMessage.id) == [
      ReactionSummaryItem(emoji: "🔥", count: 1)
    ])

    try await container.messageService.deleteReaction(id: reaction.id)
    try await waitUntil("deleted reaction should publish reactionDeleted with empty summary") {
      observedEvents.withLock { events in
        events.contains { event in
          if case let .reactionDeleted(reactionID, messageID, summary, _, _) = event {
            return reactionID == reaction.id && messageID == targetMessage.id && summary.isEmpty
          }
          return false
        }
      }
    }
    #expect(try await store.fetchReactionSummary(for: targetMessage.id).isEmpty)
  }

  @Test
  func `watermarks, admittedSeq, split room status, and clearRoomConversation round-trip`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let contactPK = Data(repeating: 0x22, count: 32)
    let sessionPK = Data(repeating: 0xAA, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let contactID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: contactPK)
    let channelID = try TestRustSeed.canonicalChannelID(radioID: radioID, slotIndex: 0, name: "Public", secret: Data(repeating: 0x33, count: 16))
    let sessionID = TestRustSeed.canonicalRoomID(radioID: radioID, publicKey: sessionPK)
    let dmFirstID = UUID()
    let dmSecondID = UUID()
    let roomIncomingID = UUID()
    let roomOutgoingID = UUID()

    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      contacts: [.init(id: UUID(), radioID: rawRadioID, publicKey: contactPK, name: "Peer")],
      channels: [.init(id: UUID(), radioID: rawRadioID, index: 0, name: "Public")],
      messages: [
        .init(
          id: dmFirstID,
          radioID: rawRadioID,
          contactID: contactID,
          text: "first",
          timestamp: 1_700_000_100,
          direction: .incoming,
          status: .received
        ),
        .init(
          id: dmSecondID,
          radioID: rawRadioID,
          contactID: contactID,
          text: "second",
          timestamp: 1_700_000_200,
          direction: .outgoing,
          status: .dmOutgoing(.delivered)
        )
      ],
      remoteNodeSessions: [.init(id: sessionID, radioID: rawRadioID, publicKey: sessionPK, name: "Room", role: .roomServer)],
      roomMessages: [
        .init(
          id: roomIncomingID,
          sessionID: sessionID,
          text: "incoming room post",
          timestamp: 1_700_000_150,
          isFromSelf: false,
          status: .received
        ),
        .init(
          id: roomOutgoingID,
          sessionID: sessionID,
          text: "outgoing room post",
          timestamp: 1_700_000_250,
          isFromSelf: true,
          status: .outgoing(.sent)
        )
      ]
    )
    defer { runtime.shutdown() }

    let dmMessages = try await store.fetchMessages(radioID: radioID, contactID: contactID)
    let dmFirst = try #require(dmMessages.first { $0.text == "first" })
    let dmSecond = try #require(dmMessages.first { $0.text == "second" })
    #expect(dmFirst.status == .received)
    #expect(dmSecond.status == .dmOutgoing(.delivered))
    #expect(dmFirst.admittedSeq > 0)
    #expect(dmSecond.admittedSeq > dmFirst.admittedSeq)

    try await store.setContactReadState(contactID, isRead: false)
    let unreadContact = try #require(try await store.fetchContact(id: contactID))
    #expect(unreadContact.hasUnreadReminder)
    try await store.clearUnreadCount(contactID: contactID)
    let readContact = try #require(try await store.fetchContact(id: contactID))
    #expect(!readContact.hasUnreadReminder)
    #expect(readContact.lastReadWatermark == dmSecond.admittedSeq)

    try await store.setChannelReadState(channelID, isRead: false)
    let unreadChannel = try #require(try await store.fetchChannel(id: channelID))
    #expect(unreadChannel.hasUnreadReminder)
    try await store.clearChannelUnreadCount(channelID: channelID)
    let readChannel = try #require(try await store.fetchChannel(id: channelID))
    #expect(!readChannel.hasUnreadReminder)

    let roomMessages = try await store.fetchRoomMessages(radioID: radioID, roomMembershipID: sessionID)
    let roomIncoming = try #require(roomMessages.first { $0.text == "incoming room post" })
    let roomOutgoing = try #require(roomMessages.first { $0.text == "outgoing room post" })
    #expect(roomIncoming.status == .received)
    #expect(roomOutgoing.status == .outgoing(.sent))
    #expect(roomIncoming.admittedSeq > 0)
    #expect(roomOutgoing.admittedSeq > roomIncoming.admittedSeq)

    try await store.setRoomReadState(sessionID, isRead: false)
    let unreadSession = try #require(try await store.fetchRoomMembership(id: sessionID))
    #expect(unreadSession.hasUnreadReminder)
    try await store.resetRoomUnreadCount(sessionID)
    let readSession = try #require(try await store.fetchRoomMembership(id: sessionID))
    #expect(!readSession.hasUnreadReminder)
    #expect(readSession.lastReadWatermark == roomOutgoing.admittedSeq)

    try await store.clearRoomConversation(sessionID: sessionID)
    let afterClear = try await store.fetchRoomMessages(radioID: radioID, roomMembershipID: sessionID)
    #expect(afterClear.isEmpty)
  }

  @Test
  func `channelSenderDisplayName helper normalizes and matches names`() {
    let normalized = MC1Services.ChannelSenderDisplayName.normalize("  Alice  ")
    #expect(normalized?.display == "Alice")
    #expect(MC1Services.ChannelSenderDisplayName.matches("Alice", "  Alice  "))
  }

  @Test
  func `fetchContactByPrefix distinguishes none unique and ambiguous matches`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let keyUnique = Data([0x11, 0x22, 0x33, 0x44, 0x55, 0x66]) + Data(repeating: 0x01, count: 26)
    let uniqueID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: keyUnique)
    let keyAmbigA = Data([0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0x01]) + Data(repeating: 0x02, count: 26)
    let keyAmbigB = Data([0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0x02]) + Data(repeating: 0x03, count: 26)

    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      contacts: [
        .init(id: UUID(), radioID: rawRadioID, publicKey: keyUnique, name: "Solo"),
        .init(id: UUID(), radioID: rawRadioID, publicKey: keyAmbigA, name: "TwinA"),
        .init(id: UUID(), radioID: rawRadioID, publicKey: keyAmbigB, name: "TwinB")
      ]
    )
    defer { runtime.shutdown() }

    let noneMatch = try await store.fetchContactByPrefix(radioID: radioID, publicKeyPrefix: Data([0xFF, 0xFE]))
    #expect(noneMatch == .none)

    let uniqueMatch = try await store.fetchContactByPrefix(radioID: radioID, publicKeyPrefix: Data([0x11, 0x22, 0x33]))
    if case let .unique(contact) = uniqueMatch {
      #expect(contact.id == uniqueID)
      #expect(contact.name == "Solo")
    } else {
      Issue.record("Expected unique contact match, got \(uniqueMatch)")
    }

    let ambiguousMatch = try await store.fetchContactByPrefix(radioID: radioID, publicKeyPrefix: Data([0xAA, 0xBB, 0xCC]))
    #expect(ambiguousMatch == .ambiguous)
  }

  @Test
  func `updateContactLocalFields applies FieldPatch unchanged clear and set semantics`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let key = Data(repeating: 0x55, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let contactID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: key)
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      contacts: [.init(id: UUID(), radioID: rawRadioID, publicKey: key, name: "Relay")]
    )
    defer { runtime.shutdown() }

    try await store.updateContactLocalFields(
      contactID: contactID,
      nickname: .set("Summit"),
      ocv: .set(OCVPatchValue(preset: "liIon", customArray: nil))
    )
    var contact = try #require(try await store.fetchContact(id: contactID))
    #expect(contact.nickname == "Summit")
    #expect(contact.ocvPreset == "liIon")

    try await store.updateContactLocalFields(
      contactID: contactID,
      nickname: .unchanged,
      isFavorite: true,
      ocv: .unchanged
    )
    contact = try #require(try await store.fetchContact(id: contactID))
    #expect(contact.nickname == "Summit")
    #expect(contact.ocvPreset == "liIon")
    #expect(contact.isFavorite)

    try await store.updateContactLocalFields(
      contactID: contactID,
      nickname: .clear,
      ocv: .clear
    )
    contact = try #require(try await store.fetchContact(id: contactID))
    #expect(contact.nickname == nil)
    #expect(contact.ocvPreset == nil)
    #expect(contact.customOCVArrayString == nil)
    #expect(contact.isFavorite)
  }

  @Test
  func `RoomMembershipDTO and RemoteAdminTargetDTO partition cleanly and RoomPostAuthor round trips`() async throws {
    let radioID = UUID()
    let roomID = UUID()
    let adminID = UUID()
    let roomKey = Data(repeating: 0x71, count: 32)
    let adminKey = Data(repeating: 0x72, count: 32)
    let remotePrefix = Data([0x12, 0x34, 0x56, 0x78])

    let (runtime, store) = try TestRustSeed.open(devices: [.init(radioID: radioID)])
    defer { runtime.shutdown() }

    let membershipDTO = RoomMembershipDTO(
      id: roomID,
      radioID: radioID,
      publicKey: roomKey,
      name: "Lobby",
      permissionLevel: .readWrite,
      unreadCount: 3,
      isPinned: true
    )
    let targetDTO = RemoteAdminTargetDTO(
      id: adminID,
      radioID: radioID,
      publicKey: adminKey,
      name: "RidgeRepeater",
      role: .repeater,
      permissionLevel: .admin
    )
    try await store.saveRoomMembershipDTO(membershipDTO)
    try await store.saveRemoteAdminTargetDTO(targetDTO)

    let fetchedRooms = try await store.fetchRoomMemberships(radioID: radioID)
    let fetchedTargets = try await store.fetchRemoteAdminTargets(radioID: radioID)
    #expect(fetchedRooms.map(\.id) == [roomID])
    #expect(fetchedRooms.first?.isPinned == true)
    #expect(fetchedRooms.first?.unreadCount == 3)
    #expect(fetchedTargets.map(\.id) == [adminID])
    #expect(fetchedTargets.first?.role == .repeater)
    #expect(fetchedTargets.first?.isAdmin == true)

    let selfMsgID = UUID()
    let remoteMsgID = UUID()
    let anonMsgID = UUID()
    try await store.saveRoomMessage(RoomMessageDTO(
      id: selfMsgID,
      roomMembershipID: roomID,
      author: .selfLocal,
      text: "mine",
      timestamp: 1_700_001_000,
      status: .outgoing(.sent)
    ))
    try await store.saveRoomMessage(RoomMessageDTO(
      id: remoteMsgID,
      roomMembershipID: roomID,
      author: .remote(prefix: remotePrefix),
      authorName: "Alice",
      text: "hers",
      timestamp: 1_700_001_010,
      status: .received
    ))
    try await store.saveRoomMessage(RoomMessageDTO(
      id: anonMsgID,
      roomMembershipID: roomID,
      author: .remote(prefix: nil),
      text: "anon",
      timestamp: 1_700_001_020,
      status: .received
    ))

    let messages = try await store.fetchRoomMessages(radioID: radioID, roomMembershipID: roomID)
    let selfMsg = try #require(messages.first { $0.id == selfMsgID })
    let remoteMsg = try #require(messages.first { $0.id == remoteMsgID })
    let anonMsg = try #require(messages.first { $0.id == anonMsgID })
    #expect(selfMsg.author == .selfLocal)
    #expect(selfMsg.isFromSelf)
    #expect(selfMsg.roomMembershipID == roomID)
    #expect(remoteMsg.author == .remote(prefix: remotePrefix))
    #expect(remoteMsg.authorKeyPrefix == remotePrefix)
    #expect(anonMsg.author == .remote(prefix: nil))
    #expect(anonMsg.authorKeyPrefix.isEmpty)
  }

  @Test
  func `NodeStatusSnapshotHistory sampleKind telemetry entries and battery snapshot queries stay exact`() async throws {
    let radioID = UUID()
    let nodeKey = Data(repeating: 0x88, count: 32)
    let emptyKey = Data(repeating: 0x89, count: 32)
    let (runtime, store) = try TestRustSeed.open(devices: [.init(radioID: radioID)])
    defer { runtime.shutdown() }

    let statusDate = Date(timeIntervalSince1970: 1_700_000_000)
    let telemetryDate = Date(timeIntervalSince1970: 1_700_002_000)
    let statusID = UUID()
    let telemetryID = UUID()

    try await store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      id: statusID,
      timestamp: statusDate,
      nodePublicKey: nodeKey,
      sampleKind: .status,
      batteryMillivolts: 3900
    ))
    try await store.saveNodeStatusSnapshot(NodeStatusSnapshotDTO(
      id: telemetryID,
      timestamp: telemetryDate,
      nodePublicKey: nodeKey,
      sampleKind: .telemetry,
      batteryMillivolts: 4100,
      telemetryEntries: [
        TelemetrySnapshotEntry(channel: 1, sensorType: .temperature, value: 42.5, isMcuTemperature: true),
        TelemetrySnapshotEntry(channel: 1, sensorType: .voltage, value: 4.1, isMcuTemperature: false)
      ]
    ))

    let filteredHistory = try await store.fetchNodeStatusSnapshotHistory(
      nodePublicKey: nodeKey,
      since: Date(timeIntervalSince1970: 1_700_005_000)
    )
    #expect(filteredHistory.snapshots.isEmpty)
    #expect(filteredHistory.hasAnyHistory)

    let emptyHistory = try await store.fetchNodeStatusSnapshotHistory(nodePublicKey: emptyKey)
    #expect(emptyHistory.snapshots.isEmpty)
    #expect(!emptyHistory.hasAnyHistory)

    let latestStatus = try #require(
      try await store.fetchLatestNodeStatusSnapshotByKind(nodePublicKey: nodeKey, sampleKind: .status)
    )
    let latestTelemetry = try #require(
      try await store.fetchLatestNodeStatusSnapshotByKind(nodePublicKey: nodeKey, sampleKind: .telemetry)
    )
    #expect(latestStatus.id == statusID)
    #expect(latestStatus.sampleKind == .status)
    #expect(latestTelemetry.id == telemetryID)
    #expect(latestTelemetry.sampleKind == .telemetry)
    let mcuEntry = try #require(latestTelemetry.telemetryEntries?.first { $0.sensorType == .temperature })
    #expect(mcuEntry.isMcuTemperature)
    #expect(mcuEntry.value == 42.5)

    let batteries = try await store.fetchLatestBatterySnapshots(nodePublicKeys: [nodeKey])
    let telemetryBatteries = try await store.fetchLatestTelemetryBatterySnapshots(nodePublicKeys: [nodeKey])
    #expect(batteries[nodeKey]?.batteryMillivolts == 4100)
    #expect(telemetryBatteries[nodeKey]?.id == telemetryID)

    let encodedEntry = try JSONEncoder().encode(mcuEntry)
    let decodedEntry = try JSONDecoder().decode(TelemetrySnapshotEntry.self, from: encodedEntry)
    #expect(decodedEntry == mcuEntry)
  }

  @Test
  func `StatusTail and BackupManifest preserve lossless FFI shapes`() {
    let unresolvedBytes = Data([1, 2, 3, 4, 5, 6, 7, 8])
    let baseStatus = MC1FFIBindings.StatusResponse(
      publicKeyPrefix: Data(repeating: 0xAA, count: 6),
      batteryMv: 4000,
      txQueueLength: 1,
      noiseFloor: -95,
      lastRssi: -70,
      packetsReceived: 10,
      packetsSent: 5,
      airtime: 100,
      uptime: 200,
      sentFlood: 2,
      sentDirect: 3,
      receivedFlood: 4,
      receivedDirect: 6,
      fullEvents: 0,
      lastSnrQuarterDb: 20,
      directDuplicates: 0,
      floodDuplicates: 0,
      tail: .legacy48
    )
    #expect(StatusResponse(ffi: baseStatus).tail == .legacy48)

    var roomStatus = baseStatus
    roomStatus.tail = .room52(postedCount: 12, postPushCount: 9)
    #expect(StatusResponse(ffi: roomStatus).tail == .room52(postedCount: 12, postPushCount: 9))

    var repeaterStatus = baseStatus
    repeaterStatus.tail = .repeater56(rxAirtime: 55, receiveErrors: 3)
    #expect(StatusResponse(ffi: repeaterStatus).tail == .repeater56(rxAirtime: 55, receiveErrors: 3))

    var unresolvedStatus = baseStatus
    unresolvedStatus.tail = .unresolved(unresolvedBytes)
    #expect(StatusResponse(ffi: unresolvedStatus).tail == .unresolved(unresolvedBytes))

    let ffiManifest = MC1FFIBindings.BackupManifest(
      blockedChannelSenderCount: 1,
      channelCount: 2,
      contactCount: 3,
      deviceCount: 4,
      discoveredNodeCount: 5,
      messageCount: 6,
      messageRepeatCount: 7,
      nodeStatusSnapshotCount: 8,
      reactionCount: 9,
      remoteAdminTargetCount: 10,
      roomMembershipCount: 11,
      roomMessageCount: 12,
      savedTracePathCount: 13
    )
    let manifest = BackupManifest(ffi: ffiManifest)
    #expect(manifest.count(for: .remoteAdminTargets) == 10)
    #expect(manifest.count(for: .roomMemberships) == 11)
    #expect(BackupModelKind(ffi: .remoteAdminTargets) == .remoteAdminTargets)
    #expect(BackupModelKind(ffi: .roomMemberships) == .roomMemberships)
  }

  @Test
  func `MeshNodeDirectory, ContactNodeType.unknown, SavedTracePathDTO, and FloodScope round-trip`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let store = RustDataStore(host: fixture.host)

    let radioID = UUID()
    let deviceID = UUID()
    let contactKey = Data([0xAA, 0xBB] + Array(repeating: 0x11, count: 30))
    let discoveredKey = Data([0xAA, 0xCC] + Array(repeating: 0x22, count: 30))
    let unknownKey = Data([0x77, 0x88] + Array(repeating: 0x33, count: 30))
    let channelID = UUID()
    let savedPathID = UUID()

    try await store.saveDevice(
      DeviceDTO.testFixture(radioID: radioID, publicKey: Data(repeating: 0x01, count: 32), nodeName: "DirRadio")
    )
    try await store.saveContact(
      ContactDTO(
        id: deviceID,
        radioID: radioID,
        publicKey: contactKey,
        name: "SavedAlpha",
        nodeType: .repeater,
        flags: 0,
        outPathLength: ProtocolLimits.floodPathSentinel,
        outPath: Data(),
        lastAdvertTimestamp: 1_700_000_000,
        latitude: 37.7,
        longitude: -122.4,
        lastModified: 1_700_000_000,
        lastHeardTimestamp: 1_700_000_010,
        nickname: nil,
        isBlocked: false,
        isMuted: false,
        isFavorite: true,
        lastMessageDate: nil,
        unreadCount: 0
      )
    )
    try await store.saveContact(
      ContactDTO(
        id: UUID(),
        radioID: radioID,
        publicKey: unknownKey,
        name: "FutureType",
        nodeType: .unknown(0x7F),
        flags: 0,
        outPathLength: ProtocolLimits.floodPathSentinel,
        outPath: Data(),
        lastAdvertTimestamp: 1_700_000_000,
        latitude: 0,
        longitude: 0,
        lastModified: 1_700_000_000,
        lastHeardTimestamp: nil,
        nickname: nil,
        isBlocked: false,
        isMuted: false,
        isFavorite: false,
        lastMessageDate: nil,
        unreadCount: 0
      )
    )
    let unknownContact = try #require(try await store.fetchContact(radioID: radioID, publicKey: unknownKey))
    #expect(unknownContact.nodeType == .unknown(0x7F))
    #expect(!unknownContact.supportsWatchlist)
    #expect(!unknownContact.showsRemoteCLI(localRadioSupportsCLI: true))

    let discoveredFrame = ContactFrame(
      publicKey: discoveredKey,
      nodeType: .unknown(0x42),
      flags: 0,
      outPathLength: ProtocolLimits.floodPathSentinel,
      outPath: Data(),
      name: "DiscoveredBeta",
      lastAdvertTimestamp: 1_700_000_005,
      latitude: 0,
      longitude: 0,
      lastModified: 1_700_000_005
    )
    _ = try await store.upsertDiscoveredNode(radioID: radioID, from: discoveredFrame)

    let directory = try await store.fetchMeshNodeDirectory(radioID: radioID)
    #expect(directory.radioID == radioID)
    #expect(directory.entries.count == 3)

    let fetched = try #require(try await store.fetchMeshNodeByPublicKey(radioID: radioID, publicKey: discoveredKey))
    #expect(fetched.source == .discoveredOnly)
    #expect(fetched.nodeType == .unknown(0x42))
    #expect(fetched.outboundRoute == .flood)

    let noneMatch = try await store.fetchMeshNodeByPrefix(radioID: radioID, publicKeyPrefix: Data([0xEE]))
    #expect(noneMatch == .none)
    let uniqueMatch = try await store.fetchMeshNodeByPrefix(radioID: radioID, publicKeyPrefix: Data([0xAA, 0xBB]))
    if case let .unique(entry) = uniqueMatch {
      #expect(entry.publicKey == contactKey)
      #expect(entry.source == .savedContact)
      #expect(entry.nodeType == .repeater)
    } else {
      Issue.record("Expected unique MeshNodePrefixMatch")
    }
    let ambiguousMatch = try await store.fetchMeshNodeByPrefix(radioID: radioID, publicKeyPrefix: Data([0xAA]))
    if case let .ambiguous(entries) = ambiguousMatch {
      #expect(entries.count == 2)
    } else {
      Issue.record("Expected ambiguous MeshNodePrefixMatch")
    }

    try await store.saveChannel(
      ChannelDTO(
        id: channelID,
        radioID: radioID,
        slotIndex: 0,
        name: "Public",
        secret: Data(repeating: 0x10, count: 16),
        isEnabled: true,
        lastMessageDate: nil,
        unreadCount: 0,
        floodScope: .unscoped
      )
    )
    let initialChannel = try #require(try await store.fetchChannel(id: channelID))
    #expect(initialChannel.floodScope == .unscoped)
    try await store.setChannelFloodScope(channelID, floodScope: .named("us-west"))
    #expect(try await store.fetchChannel(id: channelID)?.floodScope == .named("us-west"))
    try await store.setChannelFloodScope(channelID, floodScope: .unscoped)
    #expect(try await store.fetchChannel(id: channelID)?.floodScope == .unscoped)

    let createdPath = try await store.createSavedTracePath(
      id: savedPathID,
      radioID: radioID,
      name: "FourByteAuto",
      pathBytes: Data([0x01, 0x02, 0x03, 0x04]),
      hashWidth: .fourByte,
      isAutoReturn: true
    )
    #expect(createdPath.hashWidth == .fourByte)
    #expect(createdPath.hashSize == 4)
    #expect(createdPath.isAutoReturn == true)
    let reloadedPath = try #require(try await store.fetchSavedTracePath(id: savedPathID))
    #expect(reloadedPath.hashWidth == .fourByte)
    #expect(reloadedPath.isAutoReturn == true)
  }

  @Test
  func `BackupUserDefaults preserves sacred 1.x UserDefaults keys across PresetLocation and TranslationTargetPreference`() throws {
    let suiteName = "mc1.backup.prefs.\(UUID().uuidString)"
    let sourceDefaults = try #require(UserDefaults(suiteName: suiteName))
    defer { sourceDefaults.removePersistentDomain(forName: suiteName) }

    let location = PresetLocation(
      countryCode: "US",
      administrativeAreaCode: "US-CA",
      countyKey: "los angeles",
      source: .manual
    )
    BackupUserDefaults.persistPresetLocation(location, to: sourceDefaults)
    sourceDefaults.set("da", forKey: "translationTargetLanguage")
    sourceDefaults.set(false, forKey: "useDefaultTranslationApp")

    let snapshot = BackupUserDefaults.snapshot(from: sourceDefaults)
    #expect(snapshot.presetLocation == location)
    #expect(snapshot.translationTargetPreference == .language("da"))

    let roundTripped = BackupUserDefaults(ffi: snapshot.ffiValue)
    #expect(roundTripped.presetLocation == location)
    #expect(roundTripped.translationTargetPreference == .language("da"))

    let targetSuiteName = "mc1.backup.prefs.restore.\(UUID().uuidString)"
    let targetDefaults = try #require(UserDefaults(suiteName: targetSuiteName))
    defer { targetDefaults.removePersistentDomain(forName: targetSuiteName) }

    let written = roundTripped.restore(to: targetDefaults)
    #expect(written.contains("userPrefs.region"))
    #expect(written.contains("translationTargetLanguage"))
    #expect(written.contains("useDefaultTranslationApp"))
    #expect(BackupUserDefaults.loadPresetLocation(from: targetDefaults) == location)
    #expect(targetDefaults.string(forKey: "translationTargetLanguage") == "da")
    #expect(targetDefaults.bool(forKey: "useDefaultTranslationApp") == false)
  }
}
