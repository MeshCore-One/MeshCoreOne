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
    let store = RustDataStore(
      host: fixture.host,
      textRulesURL: fixture.rootDirectory.appending(path: "TextRules.json"),
      legacyTextRulesURL: nil
    )

    let target = "Привет メッシュコア"
    let sender = "👨‍👩‍👧‍👦 👩🏽‍🔬 🇯🇵 \(target) ⚡️"
    let body = "Start 👨‍👩‍👧‍👦 skin 👩🏽‍🔬 flag 🇯🇵 \(target) blocked-phrase и снова \(target) end"

    let link = TestMeshLink(nodeName: "BlockedUTF16Radio")
    _ = try await fixture.connectLink(link)

    await store.loadTextRules()
    try await store.updateTextRules {
      $0.append(TextRulesPreference.Rule(phrase: target, lookIn: .messageOrSender, match: .contains))
    }
    await store.pushTextRulesToRuntime()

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
    #expect(legacySummary.linkPreviewImageData == nil)
    #expect(legacySummary.linkPreviewIconData == nil)

    let migratedPreview = try #require(try await store.fetchLinkPreview(url: "https://meshcore.one/legacy"))
    #expect(migratedPreview.title == "Legacy Guide")
    #expect(migratedPreview.imageData == heroBytes)
    #expect(migratedPreview.iconData == iconBytes)

    let modernSummary = try #require(try await store.fetchMessage(id: modernMessageID))
    #expect(modernSummary.linkPreviewURL == "https://meshcore.one/modern")
    #expect(try await store.fetchLinkPreview(url: "https://meshcore.one/modern") == nil)
  }

  // MARK: - Bug-Locking Test #10c: ContactDTO.hasAvatar & Lazy Avatar Hydration

  @Test
  func `Bug-Locking #10c: ContactDTO reflects ContactDto.hasAvatar and lazy fetchContactAvatars loads and removes bytes`() async throws {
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
}
