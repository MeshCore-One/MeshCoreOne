import Darwin
import Foundation
import MC1FFIBindings
@testable import MC1Services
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

    let seededRadioID = UUID()
    _ = try await fixture.seedBackup(
      devices: [TestRustRuntime.SeedDevice(radioID: seededRadioID, nodeName: "CompanionOne")],
      channels: [TestRustRuntime.SeedChannel(radioID: seededRadioID, index: 0, name: "#mesh-global")]
    )
    let seededDevice = try #require(try await store.fetchDevices().first)
    let radioID = seededDevice.radioID
    let seededChannel = try #require(try await store.fetchChannel(radioID: radioID, index: 0))
    let conversationID = seededChannel.id
    let sender = "👨‍👩‍👧‍👦 Привет 👩🏽‍🔬 🇯🇵 МешКор-ノード ⚡️"
    let body = "Start 👨‍👩‍👧‍👦 skin 👩🏽‍🔬 flag 🇯🇵 Привет メッシュコア blocked-phrase и снова Привет メッシュコア end"

    let bodyTarget = "Привет メッシュコア"
    let senderTarget = "🇯🇵 МешКор-ノード"

    var bodyPref = TextRulesPreference()
    bodyPref.append(
      TextRulesPreference.Rule(
        phrase: bodyTarget,
        lookIn: .message,
        match: .contains
      )
    )
    let ffiBodyMatch = try #require(
      matchTextRules(preference: bodyPref.ffiValue, body: body, sender: sender)
    )
    #expect(ffiBodyMatch.bodyHighlights.count == 2)

    var senderPref = TextRulesPreference()
    senderPref.append(
      TextRulesPreference.Rule(
        phrase: senderTarget,
        lookIn: .sender,
        match: .contains
      )
    )
    let ffiSenderMatch = try #require(
      matchTextRules(preference: senderPref.ffiValue, body: body, sender: sender)
    )
    #expect(ffiSenderMatch.senderHighlights.count == 1)

    let combinedFfiMatch = MC1FFIBindings.TextRuleMatch(
      rule: ffiBodyMatch.rule,
      bodyHighlights: ffiBodyMatch.bodyHighlights,
      senderHighlights: ffiSenderMatch.senderHighlights
    )

    let projectedMatch = TextRulesPreference.RuleMatch(
      ffi: combinedFfiMatch,
      body: body,
      sender: sender
    )
    #expect(projectedMatch.bodyHighlights.count == 2)
    #expect(projectedMatch.senderHighlights.count == 1)

    for highlight in projectedMatch.bodyHighlights {
      let nsExtracted = (body as NSString).substring(with: highlight.nsRange)
      let swiftRange = try #require(highlight.range(in: body))
      #expect(nsExtracted == bodyTarget)
      #expect(String(body[swiftRange]) == bodyTarget)
    }

    let senderHighlight = try #require(projectedMatch.senderHighlights.first)
    #expect((sender as NSString).substring(with: senderHighlight.nsRange) == senderTarget)
    let senderSwiftRange = try #require(senderHighlight.range(in: sender))
    #expect(String(sender[senderSwiftRange]) == senderTarget)

    let entryID = UUID()
    let entry = RecentlyBlockedMessageDTO(
      id: entryID,
      identity: RecentlyBlockedMessageDTO.Identity(
        radioID: radioID,
        conversationID: conversationID,
        senderPrefix: Data([0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF]),
        senderTimestamp: 1_700_000_123,
        textType: TextType.plain.rawValue,
        wireText: Data(body.utf8)
      ),
      arrivedAt: Date(timeIntervalSince1970: 1_700_000_125),
      body: body,
      sender: sender,
      conversationName: "#mesh-global",
      radioName: "CompanionOne",
      match: projectedMatch,
      contactID: nil
    )

    let updates = store.recentlyBlockedUpdates()
    try await store.recordRecentlyBlockedMessage(entry)
    let receivedNotification: Bool = await withTaskGroup(of: Bool.self) { group in
      group.addTask {
        for await _ in updates {
          return true
        }
        return false
      }
      group.addTask {
        try? await Task.sleep(for: .seconds(2))
        return false
      }
      let first = await group.next() ?? false
      group.cancelAll()
      return first
    }
    #expect(receivedNotification == true)

    let storedEntries = try await store.recentlyBlockedMessages()
    #expect(storedEntries.count == 1)
    let roundTripped = try #require(storedEntries.first)
    #expect(roundTripped.id == entryID)
    #expect(roundTripped.match.bodyHighlights.count == 2)
    #expect(roundTripped.match.senderHighlights.count == 1)

    for highlight in roundTripped.match.bodyHighlights {
      #expect((roundTripped.body as NSString).substring(with: highlight.nsRange) == bodyTarget)
    }
    let storedSenderText = try #require(roundTripped.sender)
    let storedSenderHighlight = try #require(roundTripped.match.senderHighlights.first)
    #expect((storedSenderText as NSString).substring(with: storedSenderHighlight.nsRange) == senderTarget)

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
            status_raw_value: Int64(MessageStatus.delivered.rawValue),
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
            status_raw_value: Int64(MessageStatus.delivered.rawValue),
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

    let legacySummary = try #require(try await store.fetchMessage(id: legacyMessageID))
    #expect(legacySummary.linkPreviewURL == "https://meshcore.one/legacy")
    #expect(legacySummary.linkPreviewTitle == "Legacy Guide")
    #expect(legacySummary.hasLegacyPreviewBlobs == false)
    #expect(legacySummary.linkPreviewImageData == nil)
    #expect(legacySummary.linkPreviewIconData == nil)

    let migratedPreview = try #require(try await store.fetchLinkPreview(url: "https://meshcore.one/legacy"))
    #expect(migratedPreview.title == "Legacy Guide")
    #expect(migratedPreview.imageData == heroBytes)
    #expect(migratedPreview.iconData == iconBytes)

    let modernSummary = try #require(try await store.fetchMessage(id: modernMessageID))
    #expect(modernSummary.linkPreviewURL == "https://meshcore.one/modern")
    #expect(modernSummary.hasLegacyPreviewBlobs == false)
    #expect(try await store.fetchLinkPreview(url: "https://meshcore.one/modern") == nil)
  }

  // MARK: - Bug-Locking Test #10c: ContactDTO.hasAvatar & Lazy Avatar Hydration

  @Test
  func `Bug-Locking #10c: ContactDTO reflects ContactWithAvatarMeta.hasAvatar and lazy fetchContactAvatars loads and removes bytes`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let store = RustDataStore(host: fixture.host)

    let radioID = UUID()
    let contactID = UUID()
    let contactKey = Data(repeating: 0x7A, count: TestMeshLink.publicKeyLength)
    let avatarBytes = Data([0xFF, 0xD8, 0xFF, 0xE0, 0x01, 0x02, 0x03, 0x04])

    _ = try await fixture.seedBackup(
      devices: [TestRustRuntime.SeedDevice(radioID: radioID, nodeName: "AvatarHost")],
      contacts: [
        TestRustRuntime.SeedContact(
          id: contactID,
          radioID: radioID,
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
            status_raw_value: Int64(MessageStatus.delivered.rawValue),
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
            status_raw_value: Int64(MessageStatus.delivered.rawValue),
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
            status_raw_value: Int64(MessageStatus.delivered.rawValue),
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
            status_raw_value: Int64(MessageStatus.delivered.rawValue),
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

    let query = ChatSearchQuery(rawQuery: mecpToken)
    let channelHits = try await store.searchChannelMessages(
      radioID: radioID,
      channelIndex: 0,
      query: query,
      limit: 10
    )
    #expect(channelHits.map(\.id) == [mecpNewerID, proseMatchOlderID])
    #expect(channelHits.first?.displayText == mecpDisplay)

    let globalCapped = try await store.searchAllMessages(
      radioID: radioID,
      query: query,
      includeDirect: true,
      includeChannels: true,
      includeRooms: true,
      limit: 2
    )
    #expect(globalCapped.map(\.id) == [dmProseNewestID, mecpNewerID])
    #expect(globalCapped.first?.displayText == "\(mecpToken) kit confirmed by @MedicOne")
    #expect(globalCapped.last?.displayText == mecpDisplay)

    let markedMentions = try await store.markMentionsSeen(radioID: radioID, channelIndex: 0)
    #expect(markedMentions == [proseMatchOlderID])
    try await store.clearChannelUnreadCount(channelID: channelID)
    let refreshedChannel = try #require(try await store.fetchChannel(id: channelID))
    #expect(refreshedChannel.unreadCount == 0)
    #expect(refreshedChannel.unreadMentionCount == 0)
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
    #expect(stagingEntriesAfterExport.isEmpty)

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

    let restoredContacts = try await targetStore.fetchContacts(radioID: radioID)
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

  // MARK: - Domain Services, Prefix Guards & Cancellable Ops

  @Test
  func `domain services prefix guards DataStore mutations and cancellable ops work end to end`() async throws {
    #expect(!MCOImageCodec.isMCOImageText("hello mesh"))
    #expect(!MessageService.hasLeadingMeshSeqPrefix("hello mesh"))
    #expect(MCOImageCodec.isMCOImageText("  im4:AbCdEf"))
    #expect(MessageService.hasLeadingMeshSeqPrefix("  sq1:AAAA"))
    #expect(!MessageService.hasLeadingMeshSeqPrefix("tune sq1:AAAA"))

    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let store = RustDataStore(host: fixture.host)
    let messageService = MessageService(host: fixture.host, dataStore: store)

    let plainMessage = MessageDTO(
      id: UUID(),
      radioID: UUID(),
      contactID: UUID(),
      channelIndex: nil,
      text: "Plain prose skips FFI resend prep",
      timestamp: 1_700_000_000,
      createdAt: Date(timeIntervalSince1970: 1_700_000_000),
      direction: .outgoing,
      status: .failed,
      textType: .plain,
      ackCode: nil,
      pathLength: 0xFF,
      snr: nil,
      senderKeyPrefix: nil,
      senderNodeName: nil,
      isRead: true,
      replyToID: nil,
      roundTripTime: nil,
      heardRepeats: 0,
      retryAttempt: 0,
      maxRetryAttempts: 0
    )
    let untouched = try await messageService.prepareMCOImageForResend(plainMessage)
    #expect(untouched == plainMessage)

    let link = TestMeshLink(nodeName: "FacadeRadio", batteryMillivolts: 4095)
    link.setLoginBehavior(.stallAfterSentAck(suggestedTimeoutMs: 10000))
    let (_, liveRadioID) = try await fixture.connectLink(link)

    let settingsService = SettingsService(host: fixture.host, radioID: liveRadioID, dataStore: store)
    let remoteService = RemoteNodeService(host: fixture.host, dataStore: store)
    let battery = try await settingsService.getBattery()
    #expect(battery.level == 4095)
    let capabilities = try await settingsService.queryDevice()
    #expect(capabilities.maxChannels == Int(TestMeshLink.defaultMaxChannels))

    let run = TracePathRunDTO(
      id: UUID(),
      date: Date(timeIntervalSince1970: 1_700_001_000),
      success: true,
      roundTripMs: 185,
      hopsSNR: [7.5, -2.25]
    )
    let createdPath = try await store.createSavedTracePath(
      radioID: liveRadioID,
      name: "Ridge Loop",
      pathBytes: Data([0xA1, 0xB2]),
      hashSize: 1,
      createdDate: Date(timeIntervalSince1970: 1_700_000_900),
      initialRun: run
    )
    #expect(createdPath.runs.count == 1)
    try await store.updateSavedTracePathName(id: createdPath.id, name: "Ridge Loop North")
    let renamedPath = try #require(try await store.fetchSavedTracePath(id: createdPath.id))
    #expect(renamedPath.name == "Ridge Loop North")

    let preview = LinkPreviewDataDTO(
      url: "https://meshcore.one",
      title: "MeshCore One",
      imageData: Data([0x01, 0x02]),
      iconData: Data([0x03]),
      imageWidth: 640,
      imageHeight: 360,
      fetchedAt: Date(timeIntervalSince1970: 1_700_002_000)
    )
    try await store.saveLinkPreview(preview)
    let loadedPreview = try #require(try await store.fetchLinkPreview(url: "https://meshcore.one"))
    #expect(loadedPreview.title == "MeshCore One")
    #expect(loadedPreview.imageWidth == 640)

    let remoteKey = Data(repeating: 0xCC, count: TestMeshLink.publicKeyLength)
    let remoteContact = ContactDTO.testContact(
      radioID: liveRadioID,
      publicKey: remoteKey,
      name: "StalledRepeater",
      typeRawValue: MC1Services.ContactType.repeater.rawValue
    )
    let loginTask = Task {
      try await remoteService.loginContact(
        radioID: liveRadioID,
        contact: remoteContact,
        password: "secret"
      )
    }
    await fixture.clock.waitForSleeper(minCount: 1)
    loginTask.cancel()
    await #expect(throws: CancellationError.self) {
      _ = try await loginTask.value
    }
  }

  @Test
  func `debug logs preserve newest-first order and clearDiagnosticsLogRing on clear`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let store = RustDataStore(host: fixture.host)

    let base = Date(timeIntervalSince1970: 1_700_000_000)
    let oldest = DebugLogEntryDTO(
      id: UUID(),
      timestamp: base,
      level: .info,
      subsystem: "com.mc1",
      category: "Test",
      message: "oldest"
    )
    let newest = DebugLogEntryDTO(
      id: UUID(),
      timestamp: base.addingTimeInterval(60),
      level: .warning,
      subsystem: "com.mc1",
      category: "Test",
      message: "newest"
    )
    try await store.saveDebugLogEntries([oldest, newest])
    let fetched = try await store.fetchDebugLogEntries(since: base.addingTimeInterval(-1), limit: 10)
    #expect(fetched.map(\.message) == ["newest", "oldest"])

    let link = TestMeshLink(nodeName: "LogRingRadio")
    link.setCommandInterceptor { command, _ in
      command == TestMeshLink.cmdGetTime ? [Data([TestMeshLink.respErr, 0x7E])] : nil
    }
    _ = try await fixture.connectLink(link)
    let preClearSnapshot = RustRuntimeHost.diagnosticsLogSnapshot()
    let sentinel = try #require(preClearSnapshot.last)

    try await store.clearDebugLogEntries()
    #expect(try await store.countDebugLogEntries() == 0)
    #expect(!RustRuntimeHost.diagnosticsLogSnapshot().contains(sentinel))
  }

  @Test
  func `error boundary never leaks MC1FFIBindings errors and maps rateLimited and cancelled to sendFailed`() async throws {
    func assertNotFfiError(_ error: any Error, context: String) {
      let typeName = String(reflecting: type(of: error))
      #expect(!typeName.contains("MC1FFIBindings"), "\(context) leaked \(typeName)")
      if case let MessageServiceError.persistenceError(underlying) = error {
        let nestedName = String(reflecting: type(of: underlying))
        #expect(!nestedName.contains("MC1FFIBindings"), "\(context) nested persistenceError leaked \(nestedName)")
      }
      if case let AppBackupError.exportFailed(underlying) = error {
        let nestedName = String(reflecting: type(of: underlying))
        #expect(!nestedName.contains("MC1FFIBindings"), "\(context) exportFailed leaked \(nestedName)")
      }
      if case let AppBackupError.importFailed(underlying) = error {
        let nestedName = String(reflecting: type(of: underlying))
        #expect(!nestedName.contains("MC1FFIBindings"), "\(context) importFailed leaked \(nestedName)")
      }
    }

    let unbound = RustDataStore(host: nil)
    do {
      _ = try unbound.requireHost()
      Issue.record("Expected requireHost on unbound store to throw")
    } catch {
      assertNotFfiError(error, context: "unbound.requireHost")
    }
    do {
      _ = try await unbound.fetchDevices()
      Issue.record("Expected fetchDevices on unbound store to throw")
    } catch {
      assertNotFfiError(error, context: "unbound.fetchDevices")
    }
    do {
      try await unbound.clearDebugLogEntries()
      Issue.record("Expected clearDebugLogEntries on unbound store to throw")
    } catch {
      assertNotFfiError(error, context: "unbound.clearDebugLogEntries")
    }

    let sampleErrors: [FfiError] = [
      .Closed,
      .DeviceLocked,
      .DiskFull,
      .RadioConnected,
      .RadioErasePending,
      .Storage(detail: "db error"),
      .Backup(detail: "backup error"),
      .Io(detail: "io error"),
      .Crypto(detail: "crypto error"),
      .InvalidState(detail: "bad state"),
      .UnsupportedSchemaVersion(found: 99, maxSupported: 10),
      .BackgroundDrainTimeout(activeReaders: 2),
      .Op(error: .storageError("disk fail")),
      .Op(error: .invalidOutPath(name: "Alpha")),
      .Op(error: .contactCapacityExceeded(needed: 5, available: 2)),
      .Op(error: .identityImportFailed(.staleSource)),
      .Op(error: .sensorSettingRejected)
    ]

    for sample in sampleErrors {
      assertNotFfiError(RustErrorBridge.mapMeshCoreError(sample), context: "mapMeshCoreError")
      assertNotFfiError(RustErrorBridge.mapSettingsError(sample), context: "mapSettingsError")
      assertNotFfiError(RustErrorBridge.mapContactError(sample), context: "mapContactError")
      assertNotFfiError(RustErrorBridge.mapChannelError(sample), context: "mapChannelError")
      assertNotFfiError(RustErrorBridge.mapRemoteNodeError(sample), context: "mapRemoteNodeError")
      assertNotFfiError(RustErrorBridge.mapMessageError(sample), context: "mapMessageError")
      assertNotFfiError(RustErrorBridge.mapNodeConfigError(sample), context: "mapNodeConfigError")
      assertNotFfiError(RustErrorBridge.mapPersistenceError(sample, isWrite: false), context: "mapPersistenceError(read)")
      assertNotFfiError(RustErrorBridge.mapPersistenceError(sample, isWrite: true), context: "mapPersistenceError(write)")
      assertNotFfiError(RustBackupService.mapExportError(sample), context: "mapExportError")
      assertNotFfiError(RustBackupService.mapImportError(sample), context: "mapImportError")
    }

    if case .sendFailed = RegionDiscoveryService.Outcome(ffi: .rateLimited) {
    } else {
      Issue.record("Expected .rateLimited to map to .sendFailed")
    }
    if case .sendFailed = RegionDiscoveryService.Outcome(ffi: .cancelled) {
    } else {
      Issue.record("Expected .cancelled to map to .sendFailed")
    }
  }

  @Test
  func `search post-filter preserves Rust rank on ties and restricts fallbackHexPrefix to unnamed incoming`() throws {
    let firstID = try #require(UUID(uuidString: "00000000-0000-0000-0000-000000000001"))
    let secondID = try #require(UUID(uuidString: "FFFFFFFF-FFFF-FFFF-FFFF-FFFFFFFFFFFF"))
    let convID = UUID()
    let prefix = Data([0xDE, 0xAD, 0xBE, 0xEF])

    let convQuery = ChatSearchQuery(rawQuery: "beacon")
    let convTies = [
      MC1FFIBindings.ConversationSearchHit(
        id: firstID.ffiBytes,
        sortDate: 100.0,
        timestamp: 100,
        text: "beacon one",
        senderName: nil,
        authorKeyPrefix: nil,
        isOutgoing: false
      ),
      MC1FFIBindings.ConversationSearchHit(
        id: secondID.ffiBytes,
        sortDate: 100.0,
        timestamp: 100,
        text: "beacon two",
        senderName: nil,
        authorKeyPrefix: nil,
        isOutgoing: false
      )
    ]
    let convTieResult = try RustSearchProjections.postFilterConversationHits(
      rawHits: convTies,
      query: convQuery,
      limit: 10
    )
    #expect(convTieResult.map(\.id) == [firstID, secondID])

    let globalTies = convTies.map {
      MC1FFIBindings.GlobalMessageSearchHit(
        id: $0.id,
        conversationId: convID.ffiBytes,
        conversationKind: .channel,
        channelIndex: 0,
        conversationTitle: "Public",
        senderName: nil,
        authorKeyPrefix: nil,
        isOutgoing: false,
        text: $0.text,
        sortDate: $0.sortDate,
        timestamp: $0.timestamp
      )
    }
    let globalTieResult = try RustSearchProjections.postFilterGlobalHits(
      rawHits: globalTies,
      query: convQuery,
      limit: 10
    )
    #expect(globalTieResult.map(\.id) == [firstID, secondID])

    let hexQuery = ChatSearchQuery(rawQuery: "DEADBEEF")
    let unnamedIncomingID = UUID()
    let outgoingID = UUID()
    let namedIncomingID = UUID()
    let prefixCandidates = [
      MC1FFIBindings.ConversationSearchHit(
        id: unnamedIncomingID.ffiBytes,
        sortDate: 300.0,
        timestamp: 300,
        text: "hello",
        senderName: nil,
        authorKeyPrefix: prefix,
        isOutgoing: false
      ),
      MC1FFIBindings.ConversationSearchHit(
        id: outgoingID.ffiBytes,
        sortDate: 200.0,
        timestamp: 200,
        text: "hello",
        senderName: nil,
        authorKeyPrefix: prefix,
        isOutgoing: true
      ),
      MC1FFIBindings.ConversationSearchHit(
        id: namedIncomingID.ffiBytes,
        sortDate: 100.0,
        timestamp: 100,
        text: "hello",
        senderName: "Alice",
        authorKeyPrefix: prefix,
        isOutgoing: false
      )
    ]
    let convHexResult = try RustSearchProjections.postFilterConversationHits(
      rawHits: prefixCandidates,
      query: hexQuery,
      limit: 10
    )
    #expect(convHexResult.map(\.id) == [unnamedIncomingID])

    let globalHexCandidates = prefixCandidates.map {
      MC1FFIBindings.GlobalMessageSearchHit(
        id: $0.id,
        conversationId: convID.ffiBytes,
        conversationKind: .channel,
        channelIndex: 0,
        conversationTitle: "Public",
        senderName: $0.senderName,
        authorKeyPrefix: $0.authorKeyPrefix,
        isOutgoing: $0.isOutgoing,
        text: $0.text,
        sortDate: $0.sortDate,
        timestamp: $0.timestamp
      )
    }
    let globalHexResult = try RustSearchProjections.postFilterGlobalHits(
      rawHits: globalHexCandidates,
      query: hexQuery,
      limit: 10
    )
    #expect(globalHexResult.map(\.id) == [unnamedIncomingID])
  }

  // MARK: - Domain Service & Facade Remediation Invariants

  @Test
  func `blocking a contact with remote CLI allowed revokes permission on live radio and tolerates contactNotFound`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    let cliKey = Data(repeating: 0x51, count: ProtocolLimits.publicKeySize)
    let missingOnRadioKey = Data(repeating: 0x52, count: ProtocolLimits.publicKeySize)
    let cliAllowedFlags = ContactFlags.remoteCLIAllowed.rawValue

    let updateFlagsByKey = Mutex<[Data: [UInt8]]>([:])
    let queriedContactKeys = Mutex<[Data]>([])
    let returnNotFoundForMissingKey = Mutex(true)

    let makeContact: @Sendable (Data, String) -> Data = { key, name in
      var out = Data([ResponseCode.contact.rawValue])
      out.append(key.prefix(ProtocolLimits.publicKeySize))
      out.append(MC1Services.ContactType.chat.rawValue)
      out.append(cliAllowedFlags)
      out.append(ProtocolLimits.floodPathSentinel)
      out.append(Data(repeating: 0, count: ProtocolLimits.maxPathSize))
      out.append(TestMeshLink.paddedUTF8(name, length: ProtocolLimits.maxNameLength))
      out.append(TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds))
      out.append(TestMeshLink.littleEndianBytes(Int32(0)))
      out.append(TestMeshLink.littleEndianBytes(Int32(0)))
      out.append(TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds))
      return out
    }

    let link = TestMeshLink(nodeName: "BlockCLIRadio")
    link.setCommandInterceptor { command, frame in
      switch command {
      case TestMeshLink.cmdGetContacts:
        return [
          Data([TestMeshLink.respContactsStart]) + TestMeshLink.littleEndianBytes(UInt32(0)),
          makeContact(cliKey, "CLIUser"),
          makeContact(missingOnRadioKey, "EvictedUser"),
          Data([TestMeshLink.respEndOfContacts]) + TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds)
        ]
      case CommandCode.getContactByKey.rawValue:
        guard frame.count >= 33 else { return [Data([TestMeshLink.respErr, 0x01])] }
        let key = Data(frame[1..<33])
        queriedContactKeys.withLock { $0.append(key) }
        if key == cliKey {
          return [makeContact(cliKey, "CLIUser")]
        }
        if key == missingOnRadioKey, returnNotFoundForMissingKey.withLock({ $0 }) {
          return [Data([TestMeshLink.respErr, TestMeshLink.errNotFound])]
        }
        return [Data([TestMeshLink.respErr, TestMeshLink.errNotFound])]
      case CommandCode.updateContact.rawValue:
        guard frame.count >= 35 else { return [Data([TestMeshLink.respErr, 0x01])] }
        let key = Data(frame[1..<33])
        let flags = frame[34]
        updateFlagsByKey.withLock { $0[key, default: []].append(flags) }
        return [Data([TestMeshLink.respOk])]
      default:
        return nil
      }
    }

    let (_, radioID) = try await fixture.connectLink(link)
    let store = RustDataStore(host: fixture.host)
    let contactService = ContactService(host: fixture.host, dataStore: store)

    let cliContact = try #require(try await store.fetchContact(radioID: radioID, publicKey: cliKey))
    #expect(ContactService.hasRemoteCLIAllowed(flags: cliContact.flags))
    try await contactService.updateContactPreferences(contactID: cliContact.id, isBlocked: true)

    let sentFlags = updateFlagsByKey.withLock { $0[cliKey] ?? [] }
    #expect(sentFlags.count == 1)
    #expect(!ContactService.hasRemoteCLIAllowed(flags: sentFlags[0]))
    let updatedCLI = try #require(try await store.fetchContact(id: cliContact.id))
    #expect(updatedCLI.isBlocked)
    #expect(!ContactService.hasRemoteCLIAllowed(flags: updatedCLI.flags))

    let missingContact = try #require(try await store.fetchContact(radioID: radioID, publicKey: missingOnRadioKey))
    try await contactService.updateContactPreferences(contactID: missingContact.id, isBlocked: true)
    #expect(queriedContactKeys.withLock { $0.contains(missingOnRadioKey) })
    #expect(updateFlagsByKey.withLock { $0[missingOnRadioKey] ?? [] }.isEmpty)
    let updatedMissing = try #require(try await store.fetchContact(id: missingContact.id))
    #expect(updatedMissing.isBlocked)
    #expect(!ContactService.hasRemoteCLIAllowed(flags: updatedMissing.flags))
  }

  @Test
  func `service dispatch errors never leak MC1FFIBindings errors`() async throws {
    let fixture = try TestRustRuntime()
    let store = RustDataStore(host: fixture.host)
    let contactService = ContactService(host: fixture.host, dataStore: store)
    let remoteService = RemoteNodeService(host: fixture.host, dataStore: store)
    let settingsService = SettingsService(host: fixture.host, radioID: UUID(), dataStore: store)
    fixture.shutdown()

    func expectMapped<E: Error>(_ expectedType: E.Type, _ op: () async throws -> Void) async {
      do {
        try await op()
        Issue.record("Expected \(expectedType) to be thrown on shut-down host")
      } catch {
        let reflected = String(reflecting: type(of: error))
        #expect(!reflected.contains("MC1FFIBindings"), "Leaked FFI error type: \(reflected)")
        #expect(error is E, "Expected \(expectedType), got \(reflected)")
      }
    }

    await expectMapped(ContactServiceError.self) {
      try await contactService.startWatchlistRefreshAll()
    }
    await expectMapped(ContactServiceError.self) {
      try await contactService.startWatchlistRefreshSkippingFailed()
    }
    await expectMapped(ContactServiceError.self) {
      try await contactService.startWatchlistRefreshFailedOnly()
    }
    await expectMapped(ContactServiceError.self) {
      try await contactService.startWatchlistRefresh(contactIDs: [UUID()])
    }
    await expectMapped(ContactServiceError.self) {
      try await contactService.cancelWatchlistRefresh()
    }
    await expectMapped(ContactServiceError.self) {
      try await contactService.clearWatchlistFailure(radioID: UUID(), contactID: UUID())
    }
    await expectMapped(ContactServiceError.self) {
      try await fixture.host.clearWatchlistFailure(radioID: UUID(), contactID: UUID())
    }
    await expectMapped(RemoteNodeError.self) {
      try await remoteService.logout(sessionID: UUID())
    }
    await expectMapped(RemoteNodeError.self) {
      try await remoteService.removeSession(id: UUID(), publicKey: Data())
    }
    await expectMapped(SettingsServiceError.self) {
      _ = try await settingsService.getBattery()
    }
  }

  @Test
  func `remote node login enforces stored passwords when nil and preserves stored passwords on one-off logins`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    let repeaterKey = Data(repeating: 0x61, count: ProtocolLimits.publicKeySize)
    let sensorKey = Data(repeating: 0x62, count: ProtocolLimits.publicKeySize)
    let roomKey = Data(repeating: 0x63, count: ProtocolLimits.publicKeySize)
    let loginFrameCount = Mutex(0)

    let link = TestMeshLink(nodeName: "RemoteAuthRadio")
    link.setCommandInterceptor { command, _ in
      switch command {
      case TestMeshLink.cmdGetContacts:
        let makeContact: (Data, String, MC1Services.ContactType) -> Data = { key, name, type in
          var out = Data([ResponseCode.contact.rawValue])
          out.append(key.prefix(ProtocolLimits.publicKeySize))
          out.append(type.rawValue)
          out.append(0)
          out.append(ProtocolLimits.floodPathSentinel)
          out.append(Data(repeating: 0, count: ProtocolLimits.maxPathSize))
          out.append(TestMeshLink.paddedUTF8(name, length: ProtocolLimits.maxNameLength))
          out.append(TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds))
          out.append(TestMeshLink.littleEndianBytes(Int32(0)))
          out.append(TestMeshLink.littleEndianBytes(Int32(0)))
          out.append(TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds))
          return out
        }
        return [
          Data([TestMeshLink.respContactsStart]) + TestMeshLink.littleEndianBytes(UInt32(0)),
          makeContact(repeaterKey, "RepeaterOne", .repeater),
          makeContact(sensorKey, "SensorOne", .sensor),
          makeContact(roomKey, "GuestRoom", .room),
          Data([TestMeshLink.respEndOfContacts]) + TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds)
        ]
      case TestMeshLink.cmdSendLogin:
        loginFrameCount.withLock { $0 += 1 }
        return nil
      default:
        return nil
      }
    }

    let (_, radioID) = try await fixture.connectLink(link)
    let store = RustDataStore(host: fixture.host)
    let remoteService = RemoteNodeService(host: fixture.host, dataStore: store)
    let repeaterAdmin = RepeaterAdminService(
      host: fixture.host,
      remoteNodeService: remoteService,
      dataStore: store,
      radioID: radioID
    )
    let roomServer = RoomServerService(host: fixture.host, dataStore: store, radioID: radioID)

    let repeater = try #require(try await store.fetchContact(radioID: radioID, publicKey: repeaterKey))
    let sensor = try #require(try await store.fetchContact(radioID: radioID, publicKey: sensorKey))
    let room = try #require(try await store.fetchContact(radioID: radioID, publicKey: roomKey))

    await #expect {
      _ = try await remoteService.loginContact(
        radioID: radioID,
        contact: repeater,
        password: nil
      )
    } throws: { error in
      if case RemoteNodeError.passwordNotFound = error { return true }
      return false
    }
    await #expect {
      _ = try await remoteService.connectSensor(radioID: radioID, contact: sensor, password: nil)
    } throws: { error in
      if case RemoteNodeError.passwordNotFound = error { return true }
      return false
    }
    #expect(loginFrameCount.withLock { $0 } == 0)

    _ = try await roomServer.joinRoom(radioID: radioID, contact: room, password: nil)
    #expect(loginFrameCount.withLock { $0 } == 1)

    try await remoteService.storePassword("saved-secret", forNodeKey: repeaterKey)
    #expect(await remoteService.retrievePassword(forNodeKey: repeaterKey) == "saved-secret")

    _ = try await remoteService.loginContact(
      radioID: radioID,
      contact: repeater,
      password: "one-off-pass",
      rememberPassword: false
    )
    #expect(await remoteService.retrievePassword(forNodeKey: repeaterKey) == "saved-secret")

    _ = try await remoteService.loginContact(
      radioID: radioID,
      contact: repeater,
      password: "second-one-off",
      rememberPassword: false
    )
    #expect(await remoteService.retrievePassword(forNodeKey: repeaterKey) == "saved-secret")

    _ = try await repeaterAdmin.connectAsAdmin(
      radioID: radioID,
      contact: repeater,
      password: "forget-pass",
      rememberPassword: false
    )
    #expect(await remoteService.retrievePassword(forNodeKey: repeaterKey) == nil)
  }

  @Test
  func `prepareMCOImageForResend uses stored senderNodeName budget and preserves group text when nil`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    var v4Bits = [Int](repeating: 0, count: 15)
    let appendBits: (Int, Int) -> Void = { value, count in
      for shift in 0..<count {
        v4Bits.append((value >> shift) & 1)
      }
    }
    for _ in 0..<147 {
      appendBits(4, 4)
      appendBits(1, 2)
      appendBits(1, 2)
    }
    appendBits(0, 4)
    var v4Bytes = [UInt8](repeating: 0, count: (v4Bits.count + 7) / 8)
    for (index, bit) in v4Bits.enumerated() where bit != 0 {
      v4Bytes[index / 8] |= 1 << (index % 8)
    }
    let v4Payload = Data([MCOImageCodec.v4Subtype, 0] + v4Bytes)
    let v4Text = try MCOImageCodec.text(fromAppPayload: v4Payload)
    #expect(MCOImageCodec.content(from: v4Text) != nil)
    #expect(MCOImageTransport.framedByteCount(appPayloadByteCount: v4Payload.count, senderNameByteCount: 2) <= MCOImageWireBudget.maximumChannelDataBytes)
    #expect(MCOImageTransport.framedByteCount(appPayloadByteCount: v4Payload.count, senderNameByteCount: 20) > MCOImageWireBudget.maximumChannelDataBytes)

    let v3Payload = try #require(Data(base64Encoded: "E3oBjQBCvgE="))
    let v3Text = try MCOImageCodec.text(fromAppPayload: v3Payload)
    #expect(v3Text.hasPrefix("im3:"))

    let longRadioID = UUID()
    let dmContactID = UUID()
    let shortSenderMsgID = UUID()
    let groupTextMsgID = UUID()
    let dmMsgID = UUID()
    let dmPeerKey = Data(repeating: 0x72, count: ProtocolLimits.publicKeySize)
    let longPublicKey = Data(repeating: 0x71, count: ProtocolLimits.publicKeySize)
    let (seededFixture, seededStore) = try TestRustSeed.open(
      devices: [
        .init(
          radioID: longRadioID,
          publicKey: longPublicKey,
          nodeName: "VeryLongCurrentName!",
          firmwareVersion: 14
        )
      ],
      contacts: [
        .init(id: dmContactID, radioID: longRadioID, publicKey: dmPeerKey, name: "Peer")
      ],
      channels: [
        .init(radioID: longRadioID, index: 0, name: "Public", secret: TestMeshLink.publicChannelSecret)
      ],
      messages: [
        .init(
          id: shortSenderMsgID,
          radioID: longRadioID,
          channelIndex: 0,
          text: v4Text,
          timestamp: 1_700_000_000,
          status: .failed,
          senderNodeName: "Al"
        ),
        .init(
          id: groupTextMsgID,
          radioID: longRadioID,
          channelIndex: 0,
          text: v3Text,
          timestamp: 1_700_000_001,
          status: .failed,
          senderNodeName: nil
        ),
        .init(
          id: dmMsgID,
          radioID: longRadioID,
          contactID: dmContactID,
          text: v3Text,
          timestamp: 1_700_000_002,
          status: .failed
        )
      ]
    )
    defer { seededFixture.shutdown() }

    let longNameLink = TestMeshLink(
      publicKey: longPublicKey,
      nodeName: "VeryLongCurrentName!",
      firmwareVersion: 14
    )
    longNameLink.setCommandInterceptor { command, _ in
      guard command == TestMeshLink.cmdGetContacts else { return nil }
      var contactFrame = Data([ResponseCode.contact.rawValue])
      contactFrame.append(dmPeerKey)
      contactFrame.append(MC1Services.ContactType.chat.rawValue)
      contactFrame.append(0)
      contactFrame.append(ProtocolLimits.floodPathSentinel)
      contactFrame.append(Data(repeating: 0, count: ProtocolLimits.maxPathSize))
      contactFrame.append(TestMeshLink.paddedUTF8("Peer", length: ProtocolLimits.maxNameLength))
      contactFrame.append(TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds))
      contactFrame.append(TestMeshLink.littleEndianBytes(Int32(0)))
      contactFrame.append(TestMeshLink.littleEndianBytes(Int32(0)))
      contactFrame.append(TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds))
      return [
        Data([TestMeshLink.respContactsStart]) + TestMeshLink.littleEndianBytes(UInt32(1)),
        contactFrame,
        Data([TestMeshLink.respEndOfContacts]) + TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds)
      ]
    }
    let (_, connectedLongRadioID) = try await seededFixture.connectLink(longNameLink)
    #expect(connectedLongRadioID == longRadioID)
    let seededMessageService = MessageService(host: seededFixture.host, dataStore: seededStore)

    let shortSenderMessage = try #require(try await seededStore.fetchMessage(id: shortSenderMsgID))
    let preparedShort = try await seededMessageService.prepareMCOImageForResend(shortSenderMessage)
    #expect(preparedShort.text != v4Text)
    #expect(preparedShort.text.hasPrefix("im4:"))
    #expect(try await seededStore.fetchMessage(id: shortSenderMsgID)?.text == v4Text)

    let groupTextMessage = try #require(try await seededStore.fetchMessage(id: groupTextMsgID))
    let preparedGroupText = try await seededMessageService.prepareMCOImageForResend(groupTextMessage)
    #expect(preparedGroupText.text != v3Text)
    #expect(preparedGroupText.text.hasPrefix("im3:"))
    #expect(try await seededStore.fetchMessage(id: groupTextMsgID)?.text == v3Text)

    let dmMessage = try #require(try await seededStore.fetchMessage(id: dmMsgID))
    let preparedDM = try await seededMessageService.prepareMCOImageForResend(dmMessage)
    #expect(preparedDM.text != v3Text)
    #expect(preparedDM.text.hasPrefix("im3:"))
    #expect(try await seededStore.fetchMessage(id: dmMsgID)?.text == v3Text)

    let shortNameFixture = try TestRustRuntime()
    defer { shortNameFixture.shutdown() }
    let shortNameLink = TestMeshLink(nodeName: "Al", firmwareVersion: 14)
    let (_, shortRadioID) = try await shortNameFixture.connectLink(shortNameLink)
    let shortMessageService = MessageService(host: shortNameFixture.host)

    let oversizedSenderMessage = MessageDTO.testChannelMessage(
      radioID: shortRadioID,
      channelIndex: 0,
      text: v4Text,
      timestamp: 1_700_000_003,
      senderNodeName: "VeryLongStoredAuthor"
    )
    await #expect {
      _ = try await shortMessageService.prepareMCOImageForResend(oversizedSenderMessage)
    } throws: { error in
      if case MessageServiceError.messageTooLong = error { return true }
      return false
    }
  }

  @Test
  func `active radioID guards reject cross-radio mutations across services`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    let link = TestMeshLink(nodeName: "ActiveRadio")
    let (_, activeRadioID) = try await fixture.connectLink(link)
    let foreignRadioID = UUID()
    let store = RustDataStore(host: fixture.host)

    let foreignSettings = SettingsService(host: fixture.host, radioID: foreignRadioID, dataStore: store)

    func isSettingsNotConnected(_ error: any Error) -> Bool {
      if case SettingsServiceError.notConnected = error { return true }
      return false
    }

    await #expect(performing: { _ = try await foreignSettings.setRadioFrequencyVerified(frequencyKHz: 915_000) }, throws: isSettingsNotConnected)
    await #expect(performing: { _ = try await foreignSettings.setTxPowerVerified(10) }, throws: isSettingsNotConnected)
    await #expect(performing: { _ = try await foreignSettings.setNodeNameVerified("Wrong") }, throws: isSettingsNotConnected)
    await #expect(performing: { _ = try await foreignSettings.setLocationVerified(latitude: 1.0, longitude: 2.0) }, throws: isSettingsNotConnected)
    await #expect(performing: { try await foreignSettings.setOtherParamsVerified(autoAddContacts: true) }, throws: isSettingsNotConnected)
    await #expect(performing: { try await foreignSettings.setBlePin(123_456) }, throws: isSettingsNotConnected)
    await #expect(performing: { _ = try await foreignSettings.readRadioWiFiStatus() }, throws: isSettingsNotConnected)
    await #expect(performing: { try await foreignSettings.setRadioWiFiEnabled(true) }, throws: isSettingsNotConnected)
    await #expect(performing: { _ = try await foreignSettings.runCliCommand("ver") }, throws: isSettingsNotConnected)
    await #expect(performing: { try await foreignSettings.powerOff() }, throws: isSettingsNotConnected)
    await #expect(performing: { try await foreignSettings.reboot() }, throws: isSettingsNotConnected)
    await #expect(performing: { _ = try await foreignSettings.getDeviceGPSState() }, throws: isSettingsNotConnected)
    await #expect(performing: { _ = try await foreignSettings.setDeviceGPSEnabledVerified(true) }, throws: isSettingsNotConnected)

    let messageService = MessageService(host: fixture.host, dataStore: store)
    let foreignContact = ContactDTO.testContact(
      radioID: foreignRadioID,
      publicKey: Data(repeating: 0x77, count: ProtocolLimits.publicKeySize),
      name: "ForeignPeer"
    )
    await #expect {
      _ = try await messageService.sendDirectMessage(text: "Blocked cross-radio", to: foreignContact)
    } throws: { error in
      if case MessageServiceError.notConnected = error { return true }
      return false
    }

    let contactService = ContactService(host: fixture.host, dataStore: store)
    await #expect {
      _ = try await contactService.syncContactsForRefresh(radioID: foreignRadioID)
    } throws: { error in
      if case ContactServiceError.notConnected = error { return true }
      return false
    }

    let channelService = ChannelService(host: fixture.host, dataStore: store)
    await #expect {
      try await channelService.setChannelWithSecret(
        radioID: foreignRadioID,
        index: 1,
        name: "CrossRadio",
        secret: Data(repeating: 0x11, count: 16)
      )
    } throws: { error in
      if case ChannelServiceError.notConnected = error { return true }
      return false
    }
    await #expect {
      try await channelService.clearChannel(radioID: foreignRadioID, index: 1)
    } throws: { error in
      if case ChannelServiceError.notConnected = error { return true }
      return false
    }

    let container = await MainActor.run {
      ServiceContainer.forTesting(host: fixture.host, radioID: activeRadioID, dataStore: store)
    }
    let framesBefore = link.sentFrames.count
    let outcome = await container.discoverRegions(radioID: foreignRadioID, knownRegions: ["#west"])
    if case .sendFailed = outcome {} else {
      Issue.record("Expected .sendFailed for cross-radio discoverRegions, got \(outcome)")
    }
    await #expect {
      _ = try await container.messageService.sendChannelMessage(text: "Cross-radio channel", channelIndex: 0, radioID: foreignRadioID)
    } throws: { error in
      if case MessageServiceError.notConnected = error { return true }
      return false
    }
    await #expect {
      try await container.nodeConfigService.importConfig(
        MeshCoreNodeConfig(),
        sections: ConfigSections(),
        radioID: foreignRadioID
      )
    } throws: { error in
      isSettingsNotConnected(error)
    }
    await #expect {
      _ = try await container.remoteNodeService.loginContact(radioID: foreignRadioID, contact: foreignContact, password: "pw")
    } throws: { error in
      if case RemoteNodeError.notConnected = error { return true }
      return false
    }
    #expect(link.sentFrames.count == framesBefore)

    await container.tearDown()

    let offlineRadioID = UUID()
    let offlineContactID = UUID()
    let (offlineRuntime, offlineStore) = try TestRustSeed.open(
      devices: [.init(radioID: offlineRadioID, nodeName: "OfflineRadio")],
      contacts: [
        .init(
          id: offlineContactID,
          radioID: offlineRadioID,
          publicKey: Data(repeating: 0x7A, count: ProtocolLimits.publicKeySize),
          name: "OfflinePeer",
          typeRawValue: MC1Services.ContactType.repeater.rawValue,
          isWatchlistMember: true
        )
      ]
    )
    defer { offlineRuntime.shutdown() }
    let offlineContactService = ContactService(host: offlineRuntime.host, dataStore: offlineStore)

    let removedFromWatchlist = try await offlineContactService.setWatchlistMembership(
      contactID: offlineContactID,
      radioID: offlineRadioID,
      isMember: false
    )
    #expect(!removedFromWatchlist.isMyNode)

    await #expect {
      _ = try await offlineContactService.setWatchlistMembership(
        contactID: offlineContactID,
        radioID: offlineRadioID,
        isMember: true
      )
    } throws: { error in
      if case ContactServiceError.notConnected = error { return true }
      return false
    }

    try await offlineContactService.updateContactPreferences(
      contactID: offlineContactID,
      nickname: "OfflineNick",
      isBlocked: true
    )
    let updatedOffline = try #require(try await offlineStore.fetchContact(id: offlineContactID))
    #expect(updatedOffline.nickname == "OfflineNick")
    #expect(updatedOffline.isBlocked)

    await #expect {
      try await offlineContactService.updateContactPreferences(
        contactID: offlineContactID,
        isFavorite: true
      )
    } throws: { error in
      if case ContactServiceError.notConnected = error { return true }
      return false
    }
  }

  @Test
  func `transportRawValue drives datagram classification reaction target and resend across fw versions`() async throws {
    let v3Payload = try #require(Data(base64Encoded: "E3oBjQBCvgE="))
    let v3Text = try MCOImageCodec.text(fromAppPayload: v3Payload)
    let v4Payload = try MCOImageCodec.channelAppPayload(fromText: v3Text)
    let v4Text = try MCOImageCodec.text(fromAppPayload: v4Payload)
    let sq1Text = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""

    func queuedMessage(_ admission: ChatSendAdmission) throws -> MessageDTO {
      guard case let .queued(message) = admission else {
        Issue.record("Expected queued channel message")
        throw CancellationError()
      }
      return message
    }

    let publicKey = Data(repeating: 0x73, count: ProtocolLimits.publicKeySize)
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let store = RustDataStore(host: fixture.host)

    let fw10Link = TestMeshLink(publicKey: publicKey, nodeName: "Alice", firmwareVersion: 10)
    let (_, connectedID) = try await fixture.connectLink(fw10Link)
    let queue10 = ChatSendQueueService(radioID: connectedID, host: fixture.host, dataStore: store)
    let msgService10 = MessageService(host: fixture.host, dataStore: store)
    let channel = ChannelDTO.testChannel(radioID: connectedID, index: 0, name: "Public", secret: TestMeshLink.publicChannelSecret)

    let sq1Row = try await queuedMessage(queue10.enqueueChannelMessage(text: sq1Text, to: channel))
    let im3Row = try await queuedMessage(queue10.enqueueChannelMessage(text: v3Text, to: channel))
    #expect(sq1Row.transportRawValue == MC1Services.MessageTransport.text.rawValue)
    #expect(!sq1Row.isDatagramMeshSeq && !sq1Row.isChannelDatagram)
    #expect(sq1Row.channelReactionTarget(localNodeName: "Alice") == ChannelReactionTarget(senderName: "Alice", text: sq1Row.text, timestamp: sq1Row.timestamp))
    #expect(im3Row.transportRawValue == MC1Services.MessageTransport.text.rawValue)
    #expect(!im3Row.isDatagramMCOImage && !im3Row.isChannelDatagram)

    let forcedIm4 = MessageDTO.testChannelMessage(radioID: connectedID, channelIndex: 0, text: v4Text, timestamp: 1_700_000_050, senderNodeName: "Alice").copy {
      $0.transportRawValue = MC1Services.MessageTransport.text.rawValue
    }
    #expect(!forcedIm4.isDatagramMCOImage && !forcedIm4.isChannelDatagram)
    #expect(forcedIm4.channelReactionTarget(localNodeName: nil) == ChannelReactionTarget(senderName: "Alice", text: v4Text, timestamp: 1_700_000_050))
    let preparedForcedIm4 = try await msgService10.prepareMCOImageForResend(forcedIm4)
    #expect(preparedForcedIm4.text.hasPrefix("im4:") && preparedForcedIm4.text != v4Text)

    fw10Link.drop()
    let fw14Link = TestMeshLink(publicKey: publicKey, nodeName: "Alice", firmwareVersion: 14)
    let (_, reconnectedID) = try await fixture.connectLink(fw14Link)
    #expect(reconnectedID == connectedID)

    let queue14 = ChatSendQueueService(radioID: reconnectedID, host: fixture.host, dataStore: store)
    let msgService14 = MessageService(host: fixture.host, dataStore: store)
    let resentIm3 = try await msgService14.prepareMCOImageForResend(im3Row)
    #expect(resentIm3.text.hasPrefix("im3:") && resentIm3.text != v3Text)

    let framesBefore = fw14Link.sentFrames.count
    try await queue14.enqueueChannel(ChannelMessageEnvelope(messageID: sq1Row.id, channelIndex: 0, isResend: true, messageText: sq1Row.text, messageTimestamp: sq1Row.timestamp, localNodeName: "Alice"))
    try await queue14.enqueueChannel(ChannelMessageEnvelope(messageID: im3Row.id, channelIndex: 0, isResend: true, messageText: resentIm3.text, messageTimestamp: im3Row.timestamp, localNodeName: "Alice"))
    try await waitUntil { fw14Link.sentFrames.count >= framesBefore + 2 }
    let sentResendCodes = fw14Link.sentFrames.dropFirst(framesBefore).compactMap(\.first)
    #expect(sentResendCodes.allSatisfy { $0 == CommandCode.sendChannelMessage.rawValue })
    #expect(try await store.fetchMessage(id: im3Row.id)?.transportRawValue == MC1Services.MessageTransport.text.rawValue)
    #expect(try await store.fetchMessage(id: sq1Row.id)?.transportRawValue == MC1Services.MessageTransport.text.rawValue)

    var tightV4Bits = [Int](repeating: 0, count: 15)
    for _ in 0..<144 {
      tightV4Bits += [0, 0, 1, 0, 1, 0, 1, 0]
    }
    tightV4Bits += [0, 0, 0, 0]
    var tightV4Bytes = [UInt8](repeating: 0, count: (tightV4Bits.count + 7) / 8)
    for (index, bit) in tightV4Bits.enumerated() where bit != 0 {
      tightV4Bytes[index / 8] |= 1 << (index % 8)
    }
    let tightV4Payload = Data([MCOImageCodec.v4Subtype, 0] + tightV4Bytes)
    let tightV4Text = try MCOImageCodec.text(fromAppPayload: tightV4Payload)
    let renamedNodeName = "VeryLongRenamedNode!"
    #expect(MCOImageTransport.framedByteCount(appPayloadByteCount: tightV4Payload.count, senderNameByteCount: "Alice".utf8.count) <= MCOImageWireBudget.maximumChannelDataBytes)
    #expect(MCOImageTransport.framedByteCount(appPayloadByteCount: tightV4Payload.count, senderNameByteCount: renamedNodeName.utf8.count) > MCOImageWireBudget.maximumChannelDataBytes)

    let datagramSq1 = try await queuedMessage(queue14.enqueueChannelMessage(text: sq1Text, to: channel))
    let datagramIm4 = try await queuedMessage(queue14.enqueueChannelMessage(text: tightV4Text, to: channel))
    #expect(datagramSq1.transportRawValue == MC1Services.MessageTransport.channelDataMeshSeq.rawValue)
    #expect(datagramSq1.isDatagramMeshSeq && datagramSq1.isChannelDatagram)
    #expect(datagramIm4.transportRawValue == MC1Services.MessageTransport.channelDataMCOImage.rawValue)
    #expect(datagramIm4.isDatagramMCOImage && datagramIm4.isChannelDatagram)
    try await waitUntil {
      let sq1Status = try await store.fetchMessage(id: datagramSq1.id)?.status
      let im4Status = try await store.fetchMessage(id: datagramIm4.id)?.status
      return sq1Status == .sent && im4Status == .sent
    }

    fw14Link.drop()
    let renamedFw14Link = TestMeshLink(publicKey: publicKey, nodeName: renamedNodeName, firmwareVersion: 14)
    let (_, renamedID) = try await fixture.connectLink(renamedFw14Link)
    #expect(renamedID == connectedID)
    #expect(try await store.fetchDevice(radioID: renamedID)?.nodeName == renamedNodeName)

    let renamedQueue14 = ChatSendQueueService(radioID: renamedID, host: fixture.host, dataStore: store)
    let datagramResendFramesBefore = renamedFw14Link.sentFrames.count
    try await renamedQueue14.enqueueChannel(ChannelMessageEnvelope(messageID: datagramSq1.id, channelIndex: 0, isResend: true, messageText: datagramSq1.text, messageTimestamp: datagramSq1.timestamp, localNodeName: renamedNodeName))
    try await renamedQueue14.enqueueChannel(ChannelMessageEnvelope(messageID: datagramIm4.id, channelIndex: 0, isResend: true, messageText: datagramIm4.text, messageTimestamp: datagramIm4.timestamp, localNodeName: renamedNodeName))
    try await waitUntil { renamedFw14Link.sentFrames.count >= datagramResendFramesBefore + 2 }
    let datagramResendCodes = renamedFw14Link.sentFrames.dropFirst(datagramResendFramesBefore).compactMap(\.first)
    #expect(datagramResendCodes.allSatisfy { $0 == CommandCode.sendChannelData.rawValue })
    #expect(try await store.fetchMessage(id: datagramSq1.id)?.transportRawValue == MC1Services.MessageTransport.channelDataMeshSeq.rawValue)
    #expect(try await store.fetchMessage(id: datagramIm4.id)?.transportRawValue == MC1Services.MessageTransport.channelDataMCOImage.rawValue)
  }

  @Test
  func `remote and binary protocol actors enforce active radioID scoping`() async throws {
    let activeRadioID = UUID()
    let foreignRadioID = UUID()
    let activeKey = Data(repeating: 0x81, count: ProtocolLimits.publicKeySize)
    let foreignContactID = UUID()
    let foreignRepeaterSessionID = UUID()
    let foreignRoomSessionID = UUID()
    let foreignSensorSessionID = UUID()
    let foreignRoomMsgID = UUID()
    let peerKey = Data(repeating: 0x82, count: ProtocolLimits.publicKeySize)

    let (fixture, store) = try TestRustSeed.open(
      devices: [
        .init(radioID: activeRadioID, publicKey: activeKey, nodeName: "ActiveRadio"),
        .init(radioID: foreignRadioID, publicKey: Data(repeating: 0x83, count: ProtocolLimits.publicKeySize), nodeName: "ForeignRadio", isActive: false)
      ],
      contacts: [
        .init(id: foreignContactID, radioID: foreignRadioID, publicKey: peerKey, name: "ForeignNode", typeRawValue: MC1Services.ContactType.repeater.rawValue)
      ],
      remoteNodeSessions: [
        .init(id: foreignRepeaterSessionID, radioID: foreignRadioID, publicKey: peerKey, name: "ForeignRepeater", role: .repeater),
        .init(id: foreignRoomSessionID, radioID: foreignRadioID, publicKey: Data(repeating: 0x84, count: ProtocolLimits.publicKeySize), name: "ForeignRoom", role: .roomServer),
        .init(id: foreignSensorSessionID, radioID: foreignRadioID, publicKey: Data(repeating: 0x85, count: ProtocolLimits.publicKeySize), name: "ForeignSensor", role: .sensor)
      ],
      roomMessages: [
        .init(id: foreignRoomMsgID, sessionID: foreignRoomSessionID, text: "StaleRoomMsg")
      ]
    )
    defer { fixture.shutdown() }

    let link = TestMeshLink(publicKey: activeKey, nodeName: "ActiveRadio")
    let (_, connectedID) = try await fixture.connectLink(link)
    #expect(connectedID == activeRadioID)
    let framesBefore = link.sentFrames.count

    let remote = RemoteNodeService(host: fixture.host, dataStore: store)
    let repeater = RepeaterAdminService(host: fixture.host, remoteNodeService: remote, dataStore: store, radioID: activeRadioID)
    let roomAdmin = RoomAdminService(host: fixture.host, remoteNodeService: remote, dataStore: store, radioID: activeRadioID)
    let roomServer = RoomServerService(host: fixture.host, dataStore: store, radioID: activeRadioID)
    let foreignBinary = BinaryProtocolService(host: fixture.host, radioID: foreignRadioID)
    let foreignContact = try #require(try await store.fetchContact(id: foreignContactID))

    func isRemoteNotConnected(_ error: any Error) -> Bool {
      if case RemoteNodeError.notConnected = error { return true }
      return false
    }
    func isRoomNotConnected(_ error: any Error) -> Bool {
      if case RoomServerError.notConnected = error { return true }
      return false
    }
    func isBinaryNotConnected(_ error: any Error) -> Bool {
      if case BinaryProtocolError.notConnected = error { return true }
      return false
    }

    await #expect(performing: { _ = try await remote.requireSensorAdmin(sessionID: foreignSensorSessionID) }, throws: isRemoteNotConnected)
    await #expect(performing: { _ = try await remote.sendCLICommand(sessionID: foreignRepeaterSessionID, command: "ver") }, throws: isRemoteNotConnected)
    await #expect(performing: { _ = try await remote.sendRawCLICommand(sessionID: foreignRepeaterSessionID, command: "ver") }, throws: isRemoteNotConnected)
    await #expect(performing: { _ = try await remote.sendContactCLICommand(contactID: foreignContactID, command: "ver") }, throws: isRemoteNotConnected)
    await #expect(performing: { _ = try await remote.requestStatus(sessionID: foreignRepeaterSessionID) }, throws: isRemoteNotConnected)
    await #expect(performing: { _ = try await remote.requestTelemetry(sessionID: foreignRepeaterSessionID) }, throws: isRemoteNotConnected)
    await #expect(performing: { _ = try await remote.requestOwnerInfo(sessionID: foreignRepeaterSessionID) }, throws: isRemoteNotConnected)
    await #expect(performing: { _ = try await repeater.connectAsAdmin(radioID: foreignRadioID, contact: foreignContact, password: "pw") }, throws: isRemoteNotConnected)
    await #expect(performing: { _ = try await repeater.requestNeighbors(sessionID: foreignRepeaterSessionID) }, throws: isRemoteNotConnected)
    await #expect(performing: { _ = try await repeater.fetchAllNeighbors(sessionID: foreignRepeaterSessionID) }, throws: isRemoteNotConnected)
    await #expect(performing: { _ = try await repeater.requestStatus(sessionID: foreignRepeaterSessionID) }, throws: isRemoteNotConnected)
    await #expect(performing: { _ = try await roomAdmin.requestTelemetry(sessionID: foreignRoomSessionID) }, throws: isRemoteNotConnected)
    await #expect(performing: { _ = try await roomAdmin.sendCommand(sessionID: foreignRoomSessionID, command: "ver") }, throws: isRemoteNotConnected)
    await #expect(performing: { _ = try await roomServer.joinRoom(radioID: foreignRadioID, contact: foreignContact, password: "pw") }, throws: isRoomNotConnected)
    await #expect(performing: { _ = try await roomServer.reconnectRoom(sessionID: foreignRoomSessionID) }, throws: isRoomNotConnected)
    await #expect(performing: { try await roomServer.leaveRoom(sessionID: foreignRoomSessionID, publicKey: peerKey) }, throws: isRoomNotConnected)
    await #expect(performing: { _ = try await roomServer.postMessage(sessionID: foreignRoomSessionID, text: "blocked") }, throws: isRoomNotConnected)
    await #expect(performing: { _ = try await roomServer.retryMessage(id: foreignRoomMsgID) }, throws: isRoomNotConnected)
    await #expect(performing: { _ = try await foreignBinary.getSelfTelemetry() }, throws: isBinaryNotConnected)
    await #expect(performing: { _ = try await foreignBinary.requestTelemetry(from: peerKey) }, throws: isBinaryNotConnected)
    await #expect(performing: { _ = try await foreignBinary.sendTrace(path: Data([0xAA])) }, throws: isBinaryNotConnected)
    #expect(link.sentFrames.count == framesBefore)
  }

  @Test
  func `radio WiFi status, writes, and media prefix guard align with Rust core`() async throws {
    #expect(MCOImageCodec.isMCOImageText("  im4:AbCdEf"))
    #expect(!MCOImageCodec.isMCOImageText("im99:AbCdEf"))
    #expect(!MCOImageCodec.isMCOImageText("im4:bad space"))

    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    let replies = Mutex<[String: String]>([
      "get wifi.enabled": "> 1",
      "get wifi.ssid": "> HomeNet",
      "get wifi.status": "> connected",
      "get wifi.ip": "> 10.0.0.8",
      "get wifi.pwd": "> secret",
    ])
    let nextWriteReply = Mutex<String>("> OK")
    let link = TestMeshLink(nodeName: "CLIDriftRadio")
    link.setCommandInterceptor { command, frame in
      guard command == CommandCode.runCliCommand.rawValue else { return nil }
      let rawCommand = String(decoding: frame.dropFirst(), as: UTF8.self)
      let hasPrefix = rawCommand.count >= 3
        && rawCommand[rawCommand.index(rawCommand.startIndex, offsetBy: 2)] == "|"
      let prefix = hasPrefix ? String(rawCommand.prefix(3)) : ""
      let body = hasPrefix ? String(rawCommand.dropFirst(3)) : rawCommand
      let reply = prefix + (replies.withLock { $0[body] } ?? nextWriteReply.withLock { $0 })
      return [Data([ResponseCode.cliReply.rawValue]) + Data(reply.utf8)]
    }

    let (_, radioID) = try await fixture.connectLink(link)
    let settings = SettingsService(host: fixture.host, radioID: radioID)

    let status = try await settings.readRadioWiFiStatus()
    #expect(status == .supported(enabled: true, networkName: "HomeNet", associated: true, ipAddress: "10.0.0.8"))

    let creds = try await settings.readRadioWiFiCredentials()
    #expect(creds == RustRadioWiFiCredentials(ssid: "HomeNet", password: "secret"))

    nextWriteReply.withLock { $0 = "> OK" }
    try await settings.setRadioWiFiEnabled(false)

    for rejectedReply in ["??:wifi.enabled", "unknown config: wifi.enabled", "Unknown command", "ERR: denied"] {
      nextWriteReply.withLock { $0 = rejectedReply }
      await #expect {
        try await settings.setRadioWiFiEnabled(false)
      } throws: { error in
        if case SettingsServiceError.radioCLIRejected = error { return true }
        return false
      }
    }

    replies.withLock { $0["get wifi.enabled"] = "Unknown command" }
    #expect(try await settings.readRadioWiFiStatus() == .unavailable)
  }
}
