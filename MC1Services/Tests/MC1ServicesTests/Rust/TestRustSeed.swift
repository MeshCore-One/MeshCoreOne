import Foundation
import MC1FFIBindings
@testable import MC1Services

enum TestRustSeed {
  struct Device: Encodable {
    let id: String
    let radio_id: String
    let public_key: [UInt8]
    let node_name: String
    let firmware_version: UInt8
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
    let latitude: Double = 0
    let longitude: Double = 0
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
    let is_active: Bool
    let ocv_preset: String? = nil
    let applied_radio_preset_id: String? = nil
    let custom_ocv_array_string: String? = nil
    let connection_methods: [String] = []
    let known_regions: [String] = []

    init(
      id: UUID = UUID(),
      radioID: UUID,
      publicKey: Data = Data(repeating: 0x11, count: 32),
      nodeName: String = "TestRadio",
      firmwareVersion: UInt8 = 11,
      isActive: Bool = true
    ) {
      self.id = id.uuidString
      radio_id = radioID.uuidString
      public_key = Array(publicKey)
      node_name = nodeName
      firmware_version = firmwareVersion
      self.is_active = isActive
    }
  }

  struct Contact: Encodable {
    let id: String
    let radio_id: String
    let text_rules_override = "inherit"
    let public_key: [UInt8]
    let name: String
    let type_raw_value: UInt8
    let flags: UInt8 = 0
    let out_path_length: Int64 = 0xFF
    let out_path: [UInt8] = []
    let last_advert_timestamp: UInt32 = 1_700_000_000
    let latitude: Double = 0
    let longitude: Double = 0
    let last_modified: UInt32 = 1_700_000_000
    let last_heard_timestamp: UInt32 = 1_700_000_000
    let nickname: String? = nil
    let is_blocked = false
    let is_muted = false
    let is_favorite = false
    let is_pinned = false
    let last_message_date: Double? = nil
    let unread_count: Int64
    let unread_mention_count: Int64
    let ocv_preset: String? = nil
    let custom_ocv_array_string: String? = nil
    let is_my_node: Bool
    let my_node_firmware_version: String? = nil
    let avatar_image_data: [UInt8]? = nil

    init(
      id: UUID = UUID(),
      radioID: UUID,
      publicKey: Data = Data(repeating: 0x22, count: 32),
      name: String = "Alice",
      typeRawValue: UInt8 = 1,
      unreadCount: Int = 0,
      unreadMentionCount: Int = 0,
      isWatchlistMember: Bool = false
    ) {
      self.id = id.uuidString
      radio_id = radioID.uuidString
      public_key = Array(publicKey)
      self.name = name
      type_raw_value = typeRawValue
      unread_count = Int64(unreadCount)
      unread_mention_count = Int64(unreadMentionCount)
      is_my_node = isWatchlistMember
    }
  }

  struct Channel: Encodable {
    let id: String
    let radio_id: String
    let text_rules_override = "inherit"
    let channel_index: UInt8
    let name: String
    let secret: [UInt8]
    let is_enabled = true
    let last_message_date: Double? = nil
    let unread_count: Int64
    let unread_mention_count: Int64
    let notification_level: Int64 = 0
    let legacy_is_muted: Bool? = nil
    let is_pinned = false
    let region_scope: String? = nil
    let flood_scope_mode_raw_value = "inherit"

    init(
      id: UUID = UUID(),
      radioID: UUID,
      index: UInt8,
      name: String = "Channel",
      secret: Data = Data(repeating: 0x33, count: 16),
      unreadCount: Int = 0,
      unreadMentionCount: Int = 0
    ) {
      self.id = id.uuidString
      radio_id = radioID.uuidString
      channel_index = index
      self.name = name
      self.secret = Array(secret)
      unread_count = Int64(unreadCount)
      unread_mention_count = Int64(unreadMentionCount)
    }
  }

  struct Message: Encodable {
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
    let text_type_raw_value: Int64
    let ack_code: UInt32? = nil
    let path_length: UInt8 = 0xFF
    let snr: Double? = nil
    let rssi: Int64? = nil
    let path_nodes: [UInt8]? = nil
    let sender_key_prefix: [UInt8]? = nil
    let sender_node_name: String?
    let is_read = true
    let reply_to_id: String? = nil
    let round_trip_time: UInt32? = nil
    let heard_repeats: Int64
    let send_count: Int64 = 1
    let retry_attempt: Int64 = 0
    let max_retry_attempts: Int64 = 0
    let deduplication_key: String? = nil
    let link_preview_url: String? = nil
    let link_preview_title: String? = nil
    let link_preview_image_data: [UInt8]? = nil
    let link_preview_icon_data: [UInt8]? = nil
    let link_preview_fetched = false
    let contains_self_mention = false
    let mention_seen = false
    let failure_seen: Bool
    let timestamp_corrected = false
    let sender_timestamp: UInt32? = nil
    let reaction_summary: String?
    let reaction_target_message_id: String? = nil
    let reaction_sender_name: String? = nil
    let route_type_raw_value: Int64 = -1
    let region_scope: String? = nil
    let region_scope_matches: [String] = []

    init(
      id: UUID = UUID(),
      radioID: UUID,
      contactID: UUID? = nil,
      channelIndex: UInt8? = nil,
      text: String = "hello",
      timestamp: UInt32 = 1_700_000_100,
      direction: MessageDirection = .outgoing,
      status: MessageStatus = .failed,
      textType: Int = 0,
      senderNodeName: String? = nil,
      failureSeen: Bool = false,
      heardRepeats: Int = 0,
      reactionSummary: String? = nil
    ) {
      self.id = id.uuidString
      radio_id = radioID.uuidString
      contact_id = contactID?.uuidString
      channel_index = channelIndex
      self.text = text
      self.timestamp = timestamp
      created_at = Double(timestamp)
      sort_date = Double(timestamp)
      direction_raw_value = Int64(direction.rawValue)
      status_raw_value = Int64(status.rawValue)
      text_type_raw_value = Int64(textType)
      sender_node_name = senderNodeName
      failure_seen = failureSeen
      heard_repeats = Int64(heardRepeats)
      reaction_summary = reactionSummary
    }
  }

  struct RemoteNodeSession: Encodable {
    let id: String
    let radio_id: String
    let text_rules_override = "inherit"
    let public_key: [UInt8]
    let name: String
    let role_raw_value: UInt8
    let latitude: Double = 0
    let longitude: Double = 0
    let is_connected = false
    let permission_level_raw_value: UInt8 = 1
    let last_connected_date: Double? = nil
    let last_battery_millivolts: UInt16? = nil
    let last_uptime_seconds: UInt32? = nil
    let last_noise_floor: Int16? = nil
    let unread_count: Int64
    let notification_level: Int64 = 0
    let legacy_is_muted: Bool? = nil
    let is_pinned = false
    let last_rx_airtime_seconds: UInt32? = nil
    let neighbor_count: Int64 = 0
    let last_sync_timestamp: UInt32 = 0
    let last_message_date: Double? = nil

    init(
      id: UUID = UUID(),
      radioID: UUID,
      publicKey: Data = Data(repeating: 0xAA, count: 32),
      name: String = "Room",
      role: RemoteNodeRole = .roomServer,
      unreadCount: Int = 0
    ) {
      self.id = id.uuidString
      radio_id = radioID.uuidString
      public_key = Array(publicKey)
      self.name = name
      role_raw_value = role.rawValue
      unread_count = Int64(unreadCount)
    }
  }

  struct RoomMessage: Encodable {
    let id: String
    let session_id: String
    let author_key_prefix: [UInt8]
    let author_name: String? = nil
    let text: String
    let timestamp: UInt32
    let created_at: Double
    let is_from_self: Bool
    let deduplication_key: String
    let status_raw_value: Int64
    let ack_code: UInt32? = nil
    let round_trip_time: UInt32? = nil
    let retry_attempt: Int64 = 0
    let max_retry_attempts: Int64 = 0
    let failure_seen: Bool

    init(
      id: UUID = UUID(),
      sessionID: UUID,
      authorKeyPrefix: Data = Data(repeating: 0xAA, count: 4),
      text: String = "room message",
      timestamp: UInt32 = 1_700_000_100,
      isFromSelf: Bool = true,
      status: MessageStatus = .failed,
      failureSeen: Bool = false
    ) {
      self.id = id.uuidString
      session_id = sessionID.uuidString
      author_key_prefix = Array(authorKeyPrefix)
      self.text = text
      self.timestamp = timestamp
      created_at = Double(timestamp)
      is_from_self = isFromSelf
      deduplication_key = "dedup-\(id.uuidString)"
      status_raw_value = Int64(status.rawValue)
      failure_seen = failureSeen
    }
  }

  static func open(
    devices: [Device] = [],
    contacts: [Contact] = [],
    channels: [Channel] = [],
    messages: [Message] = [],
    remoteNodeSessions: [RemoteNodeSession] = [],
    roomMessages: [RoomMessage] = []
  ) throws -> (TestRustRuntime, RustDataStore) {
    let root = FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-rust-seed-\(UUID().uuidString)", isDirectory: true)
    let paths = try RustRuntimeHost.configureStorageDirectories(rootDirectory: root)
    let writer = try FfiLocalMigrationWriter.create(
      dbDir: paths.dbDirectory.path,
      stagingDir: paths.stagingDirectory.path,
      nowSecs: 1_700_000_000
    )
    let cancel = FfiCancelToken()
    let encoder = JSONEncoder()
    func ingest(_ table: FfiMigrationTable, _ rows: [some Encodable]) throws {
      guard !rows.isEmpty else { return }
      let json = try String(decoding: encoder.encode(rows), as: UTF8.self)
      _ = try writer.ingestJsonBatch(table: table, rowsJson: json, cancel: cancel)
    }
    try ingest(.devices, devices)
    try ingest(.contacts, contacts)
    try ingest(.channels, channels)
    try ingest(.messages, messages)
    try ingest(.remoteNodeSessions, remoteNodeSessions)
    try ingest(.roomMessages, roomMessages)
    try writer.finalize(
      fingerprint: "test-seed-\(UUID().uuidString)",
      cancel: cancel
    )
    let runtime = try TestRustRuntime(rootDirectory: root)
    return (runtime, RustDataStore(host: runtime.host))
  }
}
