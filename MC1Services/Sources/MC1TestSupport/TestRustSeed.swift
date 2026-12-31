import CryptoKit
import Foundation
import MC1FFIBindings
@testable import MC1Services

public enum TestRustSeed {
  private static let uuidV5NSURL = UUID(uuidString: "6BA7B811-9DAD-11D1-80B4-00C04FD430C8")!
  private static let uuidV5NSRoom = deriveUUIDv5(
    namespace: uuidV5NSURL,
    parts: [Data("https://meshcoreone.com/ns/v1/room".utf8)]
  )

  public static func canonicalRadioID(publicKey: Data, legacyRadioID: UUID = UUID()) throws -> UUID {
    let bytes = try migrationDeriveRadioId(publicKey: publicKey, legacyRadioId: legacyRadioID.ffiBytes)
    guard let uuid = UUID(ffiBytes: bytes) else {
      throw PersistenceStoreError.invalidData
    }
    return uuid
  }

  public static func canonicalContactID(radioID: UUID, publicKey: Data) throws -> UUID {
    let bytes = try migrationDeriveContactId(canonicalRadioId: radioID.ffiBytes, contactPublicKey: publicKey)
    guard let uuid = UUID(ffiBytes: bytes) else {
      throw PersistenceStoreError.invalidData
    }
    return uuid
  }

  public static func canonicalChannelID(
    radioID: UUID,
    slotIndex: UInt8,
    name: String,
    secret: Data
  ) throws -> UUID {
    guard let bytes = try migrationDeriveChannelId(
      canonicalRadioId: radioID.ffiBytes,
      slotIndex: slotIndex,
      name: name,
      rawSecret: secret
    ), let uuid = UUID(ffiBytes: bytes) else {
      throw PersistenceStoreError.invalidData
    }
    return uuid
  }

  public static func canonicalRoomID(radioID: UUID, publicKey: Data) -> UUID {
    deriveUUIDv5(namespace: uuidV5NSRoom, parts: [radioID.ffiBytes, publicKey])
  }

  private static func deriveUUIDv5(namespace: UUID, parts: [Data]) -> UUID {
    var hasher = Insecure.SHA1()
    hasher.update(data: namespace.ffiBytes)
    for part in parts {
      hasher.update(data: part)
    }
    var bytes = Array(hasher.finalize().prefix(16))
    bytes[6] = (bytes[6] & 0x0F) | 0x50
    bytes[8] = (bytes[8] & 0x3F) | 0x80
    return UUID(ffiBytes: Data(bytes)) ?? UUID()
  }

  public struct ConnectionMethodWire: Encodable, Sendable {
    private struct BluetoothPayload: Encodable, Sendable {
      let displayName: String?
      let peripheralUUID: String
    }

    private struct WiFiPayload: Encodable, Sendable {
      let displayName: String?
      let host: String
      let port: UInt16
    }

    private let bluetooth: BluetoothPayload?
    private let wifi: WiFiPayload?

    public init(_ method: ConnectionMethod) {
      switch method {
      case let .bluetooth(peripheralUUID, displayName):
        bluetooth = BluetoothPayload(displayName: displayName, peripheralUUID: peripheralUUID.uuidString)
        wifi = nil
      case let .wifi(host, port, displayName):
        bluetooth = nil
        wifi = WiFiPayload(displayName: displayName, host: host, port: port)
      }
    }
  }

  public struct Device: Encodable, Sendable {
    public let id: String
    public let radio_id: String
    public let public_key: [UInt8]
    public let node_name: String
    public let firmware_version: UInt8
    public let firmware_version_string: String
    public let manufacturer_name: String
    public let build_date: String
    public let max_contacts: UInt16
    public let max_channels: UInt8
    public let frequency: UInt32
    public let bandwidth: UInt32
    public let spreading_factor: UInt8
    public let coding_rate: UInt8
    public let tx_power: Int8
    public let max_tx_power: Int8
    public let latitude: Double
    public let longitude: Double
    public let ble_pin: UInt32
    public let client_repeat: Bool
    public let path_hash_mode: UInt8
    public let default_flood_scope_name: String?
    public let pre_repeat_frequency: UInt32?
    public let pre_repeat_bandwidth: UInt32?
    public let pre_repeat_spreading_factor: UInt8?
    public let pre_repeat_coding_rate: UInt8?
    public let manual_add_contacts: Bool
    public let auto_add_config: UInt8
    public let auto_add_max_hops: UInt8
    public let multi_acks: UInt8
    public let telemetry_mode_base: UInt8
    public let telemetry_mode_loc: UInt8
    public let telemetry_mode_env: UInt8
    public let advert_location_policy: UInt8
    public let last_connected: Double
    public let last_contact_sync: UInt32
    public let is_active: Bool
    public let ocv_preset: String?
    public let applied_radio_preset_id: String?
    public let custom_ocv_array_string: String?
    public let connection_methods: [ConnectionMethodWire]
    public let known_regions: [String]

    public init(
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
      firmware_version_string = "1.15.0"
      manufacturer_name = "MC1Test"
      build_date = "2026-01-01"
      max_contacts = 100
      max_channels = 8
      frequency = 915_000
      bandwidth = 250_000
      spreading_factor = 10
      coding_rate = 5
      tx_power = 20
      max_tx_power = 22
      latitude = 0
      longitude = 0
      ble_pin = 123_456
      client_repeat = false
      path_hash_mode = 0
      default_flood_scope_name = nil
      pre_repeat_frequency = nil
      pre_repeat_bandwidth = nil
      pre_repeat_spreading_factor = nil
      pre_repeat_coding_rate = nil
      manual_add_contacts = false
      auto_add_config = 0
      auto_add_max_hops = 0
      multi_acks = 2
      telemetry_mode_base = 2
      telemetry_mode_loc = 0
      telemetry_mode_env = 0
      advert_location_policy = 0
      last_connected = 1_700_000_000
      last_contact_sync = 0
      is_active = isActive
      ocv_preset = nil
      applied_radio_preset_id = nil
      custom_ocv_array_string = nil
      connection_methods = []
      known_regions = []
    }

    public init(from dto: DeviceDTO) {
      id = (dto.bluetoothPeripheralID ?? dto.radioID).uuidString
      radio_id = dto.radioID.uuidString
      public_key = Array(dto.publicKey)
      node_name = dto.nodeName
      firmware_version = dto.firmwareVersion
      firmware_version_string = dto.firmwareVersionString
      manufacturer_name = dto.manufacturerName
      build_date = dto.buildDate
      max_contacts = dto.maxContacts
      max_channels = dto.maxChannels
      frequency = dto.frequency
      bandwidth = dto.bandwidth
      spreading_factor = dto.spreadingFactor
      coding_rate = dto.codingRate
      tx_power = dto.txPower
      max_tx_power = dto.maxTxPower
      latitude = dto.latitude
      longitude = dto.longitude
      ble_pin = dto.blePin
      client_repeat = dto.clientRepeat
      path_hash_mode = dto.pathHashMode
      default_flood_scope_name = dto.defaultFloodScopeName
      pre_repeat_frequency = dto.preRepeatFrequency
      pre_repeat_bandwidth = dto.preRepeatBandwidth
      pre_repeat_spreading_factor = dto.preRepeatSpreadingFactor
      pre_repeat_coding_rate = dto.preRepeatCodingRate
      manual_add_contacts = dto.manualAddContacts
      auto_add_config = dto.autoAddConfig
      auto_add_max_hops = dto.autoAddMaxHops
      multi_acks = dto.multiAcks
      telemetry_mode_base = dto.telemetryModeBase
      telemetry_mode_loc = dto.telemetryModeLoc
      telemetry_mode_env = dto.telemetryModeEnv
      advert_location_policy = dto.advertLocationPolicy
      last_connected = dto.lastConnected.timeIntervalSince1970
      last_contact_sync = dto.lastContactSync
      is_active = dto.pairingState == .paired
      ocv_preset = dto.ocvPreset
      applied_radio_preset_id = dto.appliedRadioPresetID
      custom_ocv_array_string = dto.customOCVArrayString
      connection_methods = dto.connectionMethods.map(ConnectionMethodWire.init)
      known_regions = dto.knownRegions
    }
  }

  public struct Contact: Encodable, Sendable {
    public let id: String
    public let radio_id: String
    public let text_rules_override = "inherit"
    public let public_key: [UInt8]
    public let name: String
    public let type_raw_value: UInt8
    public let flags: UInt8
    public let out_path_length: Int64
    public let out_path: [UInt8]
    public let last_advert_timestamp: UInt32
    public let latitude: Double
    public let longitude: Double
    public let last_modified: UInt32
    public let last_heard_timestamp: UInt32
    public let nickname: String?
    public let is_blocked: Bool
    public let is_muted: Bool
    public let is_favorite: Bool
    public let is_pinned: Bool
    public let last_message_date: Double?
    public let unread_count: Int64
    public let unread_mention_count: Int64
    public let ocv_preset: String?
    public let custom_ocv_array_string: String?
    public let is_my_node: Bool
    public let my_node_firmware_version: String?
    public let avatar_image_data: [UInt8]?

    public init(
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
      flags = 0
      out_path_length = 0xFF
      out_path = []
      last_advert_timestamp = 1_700_000_000
      latitude = 0
      longitude = 0
      last_modified = 1_700_000_000
      last_heard_timestamp = 1_700_000_000
      nickname = nil
      is_blocked = false
      is_muted = false
      is_favorite = false
      is_pinned = false
      last_message_date = nil
      unread_count = Int64(unreadCount)
      unread_mention_count = Int64(unreadMentionCount)
      ocv_preset = nil
      custom_ocv_array_string = nil
      is_my_node = isWatchlistMember
      my_node_firmware_version = nil
      avatar_image_data = nil
    }

    public init(from dto: ContactDTO) {
      id = dto.id.uuidString
      radio_id = dto.radioID.uuidString
      public_key = Array(dto.publicKey)
      name = dto.name
      type_raw_value = dto.nodeType.rawValue
      flags = dto.isFavorite ? (dto.flags | 0x01) : (dto.flags & ~0x01)
      out_path_length = Int64(dto.outPathLength)
      out_path = Array(dto.outPath)
      last_advert_timestamp = dto.lastAdvertTimestamp
      latitude = dto.latitude
      longitude = dto.longitude
      last_modified = dto.lastModified
      last_heard_timestamp = dto.lastHeardTimestamp ?? 0
      nickname = dto.nickname
      is_blocked = dto.isBlocked
      is_muted = dto.isMuted
      is_favorite = dto.isFavorite
      is_pinned = dto.isPinned
      last_message_date = dto.lastMessageDate?.timeIntervalSince1970
      unread_count = Int64(dto.unreadCount)
      unread_mention_count = Int64(dto.unreadMentionCount)
      ocv_preset = dto.ocvPreset
      custom_ocv_array_string = dto.customOCVArrayString
      is_my_node = dto.isMyNode
      my_node_firmware_version = dto.myNodeFirmwareVersion
      avatar_image_data = dto.avatarImageData.map(Array.init)
    }
  }

  public struct Channel: Encodable, Sendable {
    public let id: String
    public let radio_id: String
    public let text_rules_override = "inherit"
    public let channel_index: UInt8
    public let name: String
    public let secret: [UInt8]
    public let is_enabled: Bool
    public let last_message_date: Double?
    public let unread_count: Int64
    public let unread_mention_count: Int64
    public let notification_level: Int64
    public let legacy_is_muted: Bool? = nil
    public let is_pinned: Bool
    public let region_scope: String?
    public let flood_scope_mode_raw_value: String

    public init(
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
      is_enabled = true
      last_message_date = nil
      unread_count = Int64(unreadCount)
      unread_mention_count = Int64(unreadMentionCount)
      notification_level = 0
      is_pinned = false
      region_scope = nil
      flood_scope_mode_raw_value = "inherit"
    }

    public init(from dto: ChannelDTO) {
      let (mode, region) = ChannelFloodScopeStorage.decompose(dto.floodScope)
      id = dto.id.uuidString
      radio_id = dto.radioID.uuidString
      channel_index = dto.slotIndex ?? 0
      name = dto.name
      secret = Array(dto.secret)
      is_enabled = dto.isEnabled
      last_message_date = dto.lastMessageDate?.timeIntervalSince1970
      unread_count = Int64(dto.unreadCount)
      unread_mention_count = Int64(dto.unreadMentionCount)
      notification_level = Int64(dto.notificationLevel.rawValue)
      is_pinned = dto.isPinned
      region_scope = region
      flood_scope_mode_raw_value = mode.rawValue
    }
  }

  public struct Message: Encodable, Sendable {
    public let id: String
    public let radio_id: String
    public let contact_id: String?
    public let channel_index: UInt8?
    public let text: String
    public let timestamp: UInt32
    public let created_at: Double
    public let sort_date: Double
    public let direction_raw_value: Int64
    public let status_raw_value: Int64
    public let text_type_raw_value: Int64
    public let ack_code: UInt32? = nil
    public let path_length: UInt8 = 0xFF
    public let snr: Double? = nil
    public let rssi: Int64? = nil
    public let path_nodes: [UInt8]? = nil
    public let sender_key_prefix: [UInt8]? = nil
    public let sender_node_name: String?
    public let is_read = true
    public let reply_to_id: String? = nil
    public let round_trip_time: UInt32? = nil
    public let heard_repeats: Int64
    public let send_count: Int64 = 1
    public let retry_attempt: Int64 = 0
    public let max_retry_attempts: Int64 = 0
    public let deduplication_key: String? = nil
    public let link_preview_url: String? = nil
    public let link_preview_title: String? = nil
    public let link_preview_image_data: [UInt8]? = nil
    public let link_preview_icon_data: [UInt8]? = nil
    public let link_preview_fetched = false
    public let contains_self_mention = false
    public let mention_seen = false
    public let failure_seen: Bool
    public let timestamp_corrected = false
    public let sender_timestamp: UInt32? = nil
    public let reaction_summary: String?
    public let reaction_target_message_id: String? = nil
    public let reaction_sender_name: String? = nil
    public let route_type_raw_value: Int64 = -1
    public let region_scope: String? = nil
    public let region_scope_matches: [String] = []

    public init(
      id: UUID = UUID(),
      radioID: UUID,
      contactID: UUID? = nil,
      channelIndex: UInt8? = nil,
      text: String = "hello",
      timestamp: UInt32 = 1_700_000_100,
      direction: MessageDirection = .outgoing,
      status: MC1Services.MessageStatus? = nil,
      textType: Int = 0,
      senderNodeName: String? = nil,
      failureSeen: Bool = false,
      heardRepeats: Int = 0,
      reactionSummary: String? = nil
    ) {
      let resolvedStatus: MC1Services.MessageStatus = status ?? (
        direction == .incoming
          ? .received
          : (channelIndex != nil ? .channelOutgoing(.failed) : .dmOutgoing(.failed))
      )
      self.id = id.uuidString
      radio_id = radioID.uuidString
      contact_id = contactID?.uuidString
      channel_index = channelIndex
      self.text = text
      self.timestamp = timestamp
      created_at = Double(timestamp)
      sort_date = Double(timestamp)
      direction_raw_value = Int64(direction.rawValue)
      status_raw_value = legacyMigrationStatusRawValue(resolvedStatus)
      text_type_raw_value = Int64(textType)
      sender_node_name = senderNodeName
      failure_seen = failureSeen
      heard_repeats = Int64(heardRepeats)
      reaction_summary = reactionSummary
    }
  }

  public struct RemoteNodeSession: Encodable, Sendable {
    public let id: String
    public let radio_id: String
    public let text_rules_override = "inherit"
    public let public_key: [UInt8]
    public let name: String
    public let role_raw_value: UInt8
    public let latitude: Double
    public let longitude: Double
    public let is_connected: Bool
    public let permission_level_raw_value: UInt8
    public let last_connected_date: Double?
    public let last_battery_millivolts: UInt16?
    public let last_uptime_seconds: UInt32?
    public let last_noise_floor: Int16?
    public let unread_count: Int64
    public let notification_level: Int64
    public let legacy_is_muted: Bool? = nil
    public let is_pinned: Bool
    public let last_rx_airtime_seconds: UInt32?
    public let neighbor_count: Int64
    public let last_sync_timestamp: UInt32
    public let last_message_date: Double?

    public init(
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
      latitude = 0
      longitude = 0
      is_connected = false
      permission_level_raw_value = 1
      last_connected_date = nil
      last_battery_millivolts = nil
      last_uptime_seconds = nil
      last_noise_floor = nil
      unread_count = Int64(unreadCount)
      notification_level = 0
      is_pinned = false
      last_rx_airtime_seconds = nil
      neighbor_count = 0
      last_sync_timestamp = 0
      last_message_date = nil
    }

    init(from dto: RoomMembershipDTO) {
      id = dto.id.uuidString
      radio_id = dto.radioID.uuidString
      public_key = Array(dto.publicKey)
      name = dto.name
      role_raw_value = RemoteNodeRole.roomServer.rawValue
      latitude = dto.latitude
      longitude = dto.longitude
      is_connected = dto.isConnected
      permission_level_raw_value = dto.permissionLevel.rawValue
      last_connected_date = dto.lastConnectedDate?.timeIntervalSince1970
      last_battery_millivolts = nil
      last_uptime_seconds = nil
      last_noise_floor = nil
      unread_count = Int64(dto.unreadCount)
      notification_level = Int64(dto.notificationLevel.rawValue)
      is_pinned = dto.isPinned
      last_rx_airtime_seconds = nil
      neighbor_count = 0
      last_sync_timestamp = dto.lastSyncTimestamp
      last_message_date = dto.lastMessageDate?.timeIntervalSince1970
    }

    init(from dto: RemoteAdminTargetDTO) {
      id = dto.id.uuidString
      radio_id = dto.radioID.uuidString
      public_key = Array(dto.publicKey)
      name = dto.name
      role_raw_value = dto.role.rawValue
      latitude = dto.latitude
      longitude = dto.longitude
      is_connected = dto.isConnected
      permission_level_raw_value = dto.permissionLevel.rawValue
      last_connected_date = dto.lastConnectedDate?.timeIntervalSince1970
      last_battery_millivolts = nil
      last_uptime_seconds = nil
      last_noise_floor = nil
      unread_count = 0
      notification_level = 0
      is_pinned = false
      last_rx_airtime_seconds = nil
      neighbor_count = 0
      last_sync_timestamp = 0
      last_message_date = nil
    }
  }

  public struct RoomMessage: Encodable, Sendable {
    public let id: String
    public let session_id: String
    public let author_key_prefix: [UInt8]
    public let author_name: String? = nil
    public let text: String
    public let timestamp: UInt32
    public let created_at: Double
    public let is_from_self: Bool
    public let deduplication_key: String
    public let status_raw_value: Int64
    public let ack_code: UInt32? = nil
    public let round_trip_time: UInt32? = nil
    public let retry_attempt: Int64 = 0
    public let max_retry_attempts: Int64 = 0
    public let failure_seen: Bool

    public init(
      id: UUID = UUID(),
      sessionID: UUID,
      authorKeyPrefix: Data = Data(repeating: 0xAA, count: 4),
      text: String = "room message",
      timestamp: UInt32 = 1_700_000_100,
      isFromSelf: Bool = true,
      status: MC1Services.RoomMessageStatus? = nil,
      failureSeen: Bool = false
    ) {
      let resolvedStatus: MC1Services.RoomMessageStatus = status ?? (isFromSelf ? .outgoing(.failed) : .received)
      self.id = id.uuidString
      session_id = sessionID.uuidString
      author_key_prefix = Array(authorKeyPrefix)
      self.text = text
      self.timestamp = timestamp
      created_at = Double(timestamp)
      is_from_self = isFromSelf
      deduplication_key = "dedup-\(id.uuidString)"
      status_raw_value = legacyMigrationRoomStatusRawValue(resolvedStatus)
      failure_seen = failureSeen
    }
  }

  private static func writeSeedDatabase(
    rootDirectory: URL,
    devices: [Device],
    contacts: [Contact],
    channels: [Channel],
    messages: [Message],
    remoteNodeSessions: [RemoteNodeSession],
    roomMessages: [RoomMessage]
  ) throws {
    let paths = try RustRuntimeHost.configureStorageDirectories(rootDirectory: rootDirectory)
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
    try writeSeedDatabase(
      rootDirectory: root,
      devices: devices,
      contacts: contacts,
      channels: channels,
      messages: messages,
      remoteNodeSessions: remoteNodeSessions,
      roomMessages: roomMessages
    )
    let runtime = try TestRustRuntime(rootDirectory: root)
    return (runtime, RustDataStore(host: runtime.host))
  }

  public static func openContainer(
    rootDirectory: URL? = nil,
    devices: [DeviceDTO] = [],
    contacts: [ContactDTO] = [],
    channels: [ChannelDTO] = [],
    roomMemberships: [RoomMembershipDTO] = [],
    remoteAdminTargets: [RemoteAdminTargetDTO] = [],
    clock: any RustBridgeClock = SystemRustBridgeClock(),
    keychainStore: TestKeychainStore = TestKeychainStore()
  ) throws -> TestRustContainer {
    let ownsDirectory = rootDirectory == nil
    let root = rootDirectory ?? FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-rust-seed-\(UUID().uuidString)", isDirectory: true)
    var seedDevices = devices
    var presentRadios = Set(devices.map(\.radioID))
    let referencedRadios = Set(contacts.map(\.radioID))
      .union(channels.map(\.radioID))
      .union(roomMemberships.map(\.radioID))
      .union(remoteAdminTargets.map(\.radioID))
    for radioID in referencedRadios where !presentRadios.contains(radioID) {
      let raw = radioID.ffiBytes
      seedDevices.append(DeviceDTO.testFixture(
        radioID: radioID,
        publicKey: raw + raw,
        nodeName: "TestRadio",
        maxChannels: 16,
        pairingState: .ghost
      ))
      presentRadios.insert(radioID)
    }
    let seededSessions: [RemoteNodeSession] =
      roomMemberships.map(RemoteNodeSession.init(from:))
        + remoteAdminTargets.map(RemoteNodeSession.init(from:))
    try writeSeedDatabase(
      rootDirectory: root,
      devices: seedDevices.map(Device.init(from:)),
      contacts: contacts.map(Contact.init(from:)),
      channels: channels.map(Channel.init(from:)),
      messages: [],
      remoteNodeSessions: seededSessions,
      roomMessages: []
    )
    return try TestRustContainer(
      rootDirectory: root,
      ownsDirectory: ownsDirectory,
      clock: clock,
      keychainStore: keychainStore
    )
  }
}

private func seedEpochMs(_ date: Date) -> Int64 {
  Int64((date.timeIntervalSince1970 * 1000.0).rounded())
}

private func seedOptEpochMs(_ date: Date?) -> Int64? {
  date.map(seedEpochMs)
}

private struct SeedBackupManifest: Encodable {
  let blockedChannelSenderCount: UInt64
  let channelCount: UInt64
  let contactCount: UInt64
  let deviceCount: UInt64
  let discoveredNodeCount: UInt64
  let mediaBlobCount: UInt64
  let messageCount: UInt64
  let messageRepeatCount: UInt64
  let nodeStatusSnapshotCount: UInt64
  let radioChannelSlotCount: UInt64
  let radioKeyAliasCount: UInt64
  let radioWifiEndpointCount: UInt64
  let reactionCount: UInt64
  let remoteAdminTargetCount: UInt64
  let roomMembershipCount: UInt64
  let roomMessageCount: UInt64
  let savedTracePathCount: UInt64
  let textRuleCount: UInt64
  let userPreferenceCount: UInt64
}

private struct SeedBackupRadioChannelSlot: Encodable {
  let channelID: String
  let radioID: String
  let slotIndex: UInt8
  let updatedAtMs: Int64
}

private struct SeedBackupRadioWifiEndpoint: Encodable {
  let displayName: String?
  let host: String
  let hostNorm: String
  let port: UInt16
  let radioID: String
  let sortOrder: Int64
  let updatedAtMs: Int64
}

private struct SeedBackupMediaBlob: Encodable {
  let byteLen: UInt64
  let createdAtMs: Int64
  let data: Data
  let mediaKind: String
  let sha256: Data
}

private struct SeedBackupDevice: Encodable {
  let buildDate: String
  let configUpdatedAtMs: Int64
  let customOCVArrayString: String?
  let defaultFloodScopeName: String?
  let firmwareVersion: UInt8
  let firmwareVersionString: String
  let knownRegions: [String]
  let lastConnectedMs: Int64
  let lastContactSyncSecs: UInt32
  let manufacturerName: String
  let maxChannels: UInt8
  let maxContacts: UInt16
  let nodeName: String
  let ocvPreset: String?
  let publicKey: Data
  let radioID: String
  let userUpdatedAtMs: Int64
  let wifiEndpoints: [SeedBackupRadioWifiEndpoint]

  private enum CodingKeys: String, CodingKey {
    case buildDate, configUpdatedAtMs, customOCVArrayString, defaultFloodScopeName
    case firmwareVersion, firmwareVersionString, knownRegions, lastConnectedMs
    case lastContactSyncSecs, manufacturerName, maxChannels, maxContacts
    case nodeName, ocvPreset, publicKey, radioID, userUpdatedAtMs
  }

  init(_ dto: DeviceDTO) {
    buildDate = dto.buildDate
    configUpdatedAtMs = 0
    customOCVArrayString = dto.customOCVArrayString
    defaultFloodScopeName = dto.defaultFloodScopeName
    firmwareVersion = dto.firmwareVersion
    firmwareVersionString = dto.firmwareVersionString
    knownRegions = dto.knownRegions
    lastConnectedMs = seedEpochMs(dto.lastConnected)
    lastContactSyncSecs = dto.lastContactSync
    manufacturerName = dto.manufacturerName
    maxChannels = dto.maxChannels
    maxContacts = dto.maxContacts
    nodeName = dto.nodeName
    ocvPreset = dto.ocvPreset
    publicKey = dto.publicKey
    radioID = dto.radioID.uuidString
    userUpdatedAtMs = 0
    wifiEndpoints = dto.connectionMethods.enumerated().compactMap { idx, method in
      guard case let .wifi(host, port, displayName) = method else { return nil }
      return SeedBackupRadioWifiEndpoint(
        displayName: displayName,
        host: host,
        hostNorm: host.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
        port: port,
        radioID: dto.radioID.uuidString,
        sortOrder: Int64(idx),
        updatedAtMs: seedEpochMs(dto.lastConnected)
      )
    }
  }

  static func placeholder(radioID: UUID) -> SeedBackupDevice {
    let raw = radioID.ffiBytes
    let publicKey = raw + raw
    return SeedBackupDevice(DeviceDTO.testFixture(
      radioID: radioID,
      publicKey: publicKey,
      nodeName: "TestRadio",
      maxChannels: 16,
      pairingState: .ghost
    ))
  }
}

private func legacyMigrationStatusRawValue(_ status: MC1Services.MessageStatus) -> Int64 {
  switch status {
  case .received: 3
  case .dmOutgoing(.pending), .channelOutgoing(.pending): 0
  case .dmOutgoing(.sent), .channelOutgoing(.sent): 2
  case .dmOutgoing(.delivered): 3
  case .dmOutgoing(.failed), .channelOutgoing(.failed): 4
  }
}

private func legacyMigrationRoomStatusRawValue(_ status: MC1Services.RoomMessageStatus) -> Int64 {
  switch status {
  case .received: 3
  case .outgoing(.pending): 0
  case .outgoing(.sent): 2
  case .outgoing(.failed): 4
  }
}

private struct SeedBackupContact: Encodable {
  let avatarImageData: Data?
  let customOCVArrayString: String?
  let flags: UInt8
  let hasUnreadReminder: Bool
  let id: String
  let isBlocked: Bool
  let isMuted: Bool
  let isMyNode: Bool
  let isPinned: Bool
  let lastAdvertTimestamp: UInt32
  let lastHeardTimestamp: UInt32?
  let lastMessageDateMs: Int64?
  let lastReadMessageID: String?
  let lastReadSortDateMs: Int64?
  let latitude: Double
  let longitude: Double
  let myNodeFirmwareVersion: String?
  let name: String
  let nickname: String?
  let ocvPreset: String?
  let outPath: Data
  let outPathLength: UInt8
  let publicKey: Data
  let radioID: String
  let rfLastModifiedSecs: UInt32
  let typeRawValue: UInt8
  let unreadCount: Int64
  let unreadMentionCount: Int64
  let userUpdatedAtMs: Int64

  init(
    _ dto: ContactDTO,
    lastReadSortDateMs: Int64? = nil,
    lastReadMessageID: String? = nil
  ) {
    avatarImageData = dto.avatarImageData
    customOCVArrayString = dto.customOCVArrayString
    flags = dto.isFavorite ? (dto.flags | 0x01) : (dto.flags & ~0x01)
    hasUnreadReminder = false
    id = dto.id.uuidString
    isBlocked = dto.isBlocked
    isMuted = dto.isMuted
    isMyNode = dto.isMyNode
    isPinned = dto.isPinned
    lastAdvertTimestamp = dto.lastAdvertTimestamp
    lastHeardTimestamp = dto.lastHeardTimestamp
    lastMessageDateMs = seedOptEpochMs(dto.lastMessageDate)
    self.lastReadMessageID = lastReadMessageID
    self.lastReadSortDateMs = lastReadSortDateMs
    latitude = dto.latitude
    longitude = dto.longitude
    myNodeFirmwareVersion = dto.myNodeFirmwareVersion
    name = dto.name
    nickname = dto.nickname
    ocvPreset = dto.ocvPreset
    outPath = dto.outPath
    outPathLength = dto.outPathLength
    publicKey = dto.publicKey
    radioID = dto.radioID.uuidString
    rfLastModifiedSecs = dto.lastModified
    typeRawValue = dto.nodeType.rawValue
    unreadCount = Int64(dto.unreadCount)
    unreadMentionCount = Int64(dto.unreadMentionCount)
    userUpdatedAtMs = 0
  }
}

private struct SeedBackupFloodScope: Encodable {
  let mode: String
  let name: String?

  init(_ scope: MC1Services.FloodScope) {
    switch scope {
    case .inherit:
      mode = "inherit"
      name = nil
    case .unscoped:
      mode = "unscoped"
      name = nil
    case let .named(regionName):
      mode = "named"
      name = regionName
    }
  }
}

private struct SeedBackupChannel: Encodable {
  let floodScope: SeedBackupFloodScope
  let hasUnreadReminder: Bool
  let id: String
  let isPinned: Bool
  let kind: String
  let lastMessageDateMs: Int64?
  let lastReadMessageID: String?
  let lastReadSortDateMs: Int64?
  let name: String
  let notificationLevel: UInt8
  let radioID: String
  let secret: Data
  let slotIndex: UInt8?
  let unreadCount: Int64
  let unreadMentionCount: Int64
  let userUpdatedAtMs: Int64

  private enum CodingKeys: String, CodingKey {
    case floodScope, hasUnreadReminder, id, isPinned, kind, lastMessageDateMs
    case lastReadMessageID, lastReadSortDateMs
    case name, notificationLevel, radioID, secret, unreadCount, unreadMentionCount, userUpdatedAtMs
  }

  init(
    _ dto: ChannelDTO,
    lastReadSortDateMs: Int64? = nil,
    lastReadMessageID: String? = nil
  ) {
    floodScope = SeedBackupFloodScope(dto.floodScope)
    hasUnreadReminder = false
    id = dto.id.uuidString
    isPinned = dto.isPinned
    kind = dto.kind.rawValue
    lastMessageDateMs = seedOptEpochMs(dto.lastMessageDate)
    self.lastReadMessageID = lastReadMessageID
    self.lastReadSortDateMs = lastReadSortDateMs
    name = dto.name
    notificationLevel = UInt8(clamping: dto.notificationLevel.rawValue)
    radioID = dto.radioID.uuidString
    secret = dto.secret
    slotIndex = dto.slotIndex
    unreadCount = Int64(dto.unreadCount)
    unreadMentionCount = Int64(dto.unreadMentionCount)
    userUpdatedAtMs = 0
  }
}

private struct SeedBackupMessage: Encodable {
  let ackCode: UInt32?
  let channelID: String?
  let contactID: String?
  let containsSelfMention: Bool
  let createdAtMs: Int64
  let deduplicationKey: String
  let direction: Int64
  let failureSeen: Bool
  let hasWireSendTime: Bool
  let heardRepeats: Int64
  let id: String
  let linkPreviewTitle: String?
  let linkPreviewURL: String?
  let maxRetryAttempts: Int64
  let mediaBlobData: Data?
  let mediaKind: String?
  let mediaSha256: Data?
  let mentionSeen: Bool
  let pathLength: UInt8
  let pathNodes: Data?
  let payloadKind: String
  let radioID: String
  let reactionSummary: String?
  let regionScope: String?
  let regionScopeMatches: [String]
  let replyToID: String?
  let retryAttempt: Int64
  let roundTripTime: UInt32?
  let routeType: UInt8?
  let rssi: Int64?
  let sendCount: Int64
  let senderKeyPrefix: Data?
  let senderNodeName: String?
  let senderTimestamp: UInt32?
  let snr: Double?
  let sortDateMs: Int64
  let status: MC1Services.MessageStatus
  let text: String
  let textType: UInt8
  let timestamp: UInt32
  let timestampCorrected: Bool
  let transportRawValue: UInt8?
  let updatedAtMs: Int64

  private enum CodingKeys: String, CodingKey {
    case ackCode, channelID, contactID, containsSelfMention, createdAtMs
    case deduplicationKey, direction, failureSeen, hasWireSendTime, heardRepeats
    case id, linkPreviewTitle, linkPreviewURL, maxRetryAttempts, mediaSha256
    case mentionSeen, pathLength, pathNodes, payloadKind, radioID, reactionSummary
    case regionScope, regionScopeMatches, replyToID, retryAttempt, roundTripTime
    case routeType, rssi, sendCount, senderKeyPrefix, senderNodeName, senderTimestamp
    case snr, sortDateMs, status, text, textType, timestamp, timestampCorrected
    case transportRawValue, updatedAtMs
  }

  init(_ dto: MessageDTO) {
    ackCode = dto.ackCode
    channelID = dto.channelID?.uuidString
    contactID = dto.contactID?.uuidString
    containsSelfMention = dto.containsSelfMention
    createdAtMs = seedEpochMs(dto.createdAt)
    deduplicationKey = dto.deduplicationKey.flatMap { $0.isEmpty ? nil : $0 } ?? "seed:\(dto.id.uuidString)"
    direction = Int64(dto.direction.rawValue)
    failureSeen = dto.failureSeen
    hasWireSendTime = dto.hasWireSendTime
    heardRepeats = Int64(dto.heardRepeats)
    id = dto.id.uuidString
    linkPreviewTitle = dto.linkPreviewTitle
    linkPreviewURL = dto.linkPreviewURL
    maxRetryAttempts = Int64(dto.maxRetryAttempts)
    if let blob = dto.mediaBlob {
      mediaBlobData = blob
      mediaKind = dto.payloadKind == .meshSeq ? "mesh_seq" : "mco_image"
      mediaSha256 = Data(SHA256.hash(data: blob))
    } else {
      mediaBlobData = nil
      mediaKind = nil
      mediaSha256 = nil
    }
    mentionSeen = dto.mentionSeen
    pathLength = dto.pathLength
    pathNodes = dto.pathNodes
    payloadKind = switch dto.payloadKind {
    case .text: "text"
    case .mcoImage: "mcoImage"
    case .meshSeq: "meshSeq"
    }
    radioID = dto.radioID.uuidString
    reactionSummary = dto.reactionSummary
    regionScope = dto.regionScope
    regionScopeMatches = dto.regionScopeMatches
    replyToID = dto.replyToID?.uuidString
    retryAttempt = Int64(dto.retryAttempt)
    roundTripTime = dto.roundTripTime
    routeType = dto.routeType.map { UInt8($0.rawValue) }
    rssi = dto.rssi.map(Int64.init)
    sendCount = Int64(dto.sendCount)
    senderKeyPrefix = dto.senderKeyPrefix
    senderNodeName = dto.senderNodeName
    senderTimestamp = dto.senderTimestamp
    snr = dto.snr
    sortDateMs = seedEpochMs(dto.sortDate)
    status = dto.status
    text = dto.text
    textType = dto.textType.rawValue
    timestamp = dto.timestamp
    timestampCorrected = dto.timestampCorrected
    transportRawValue = dto.transportRawValue
    updatedAtMs = 0
  }
}

private struct SeedBackupRoomMembership: Encodable {
  let hasUnreadReminder: Bool
  let id: String
  let isPinned: Bool
  let lastConnectedMs: Int64?
  let lastMessageDateMs: Int64?
  let lastSyncTimestampSecs: UInt32
  let latitude: Double
  let longitude: Double
  let name: String
  let notificationLevel: UInt8
  let permissionLevel: UInt8
  let publicKey: Data
  let radioID: String
  let unreadCount: Int64
  let userUpdatedAtMs: Int64

  init(_ dto: RoomMembershipDTO) {
    hasUnreadReminder = false
    id = dto.id.uuidString
    isPinned = dto.isPinned
    lastConnectedMs = seedOptEpochMs(dto.lastConnectedDate)
    lastMessageDateMs = seedOptEpochMs(dto.lastMessageDate)
    lastSyncTimestampSecs = dto.lastSyncTimestamp
    latitude = dto.latitude
    longitude = dto.longitude
    name = dto.name
    notificationLevel = UInt8(clamping: dto.notificationLevel.rawValue)
    permissionLevel = dto.permissionLevel.rawValue
    publicKey = dto.publicKey
    radioID = dto.radioID.uuidString
    unreadCount = Int64(dto.unreadCount)
    userUpdatedAtMs = 0
  }
}

private struct SeedBackupRemoteAdminTarget: Encodable {
  let id: String
  let lastConnectedMs: Int64?
  let latitude: Double
  let longitude: Double
  let name: String
  let permissionLevel: UInt8
  let publicKey: Data
  let radioID: String
  let role: UInt8
  let updatedAtMs: Int64

  init(_ dto: RemoteAdminTargetDTO) {
    id = dto.id.uuidString
    lastConnectedMs = seedOptEpochMs(dto.lastConnectedDate)
    latitude = dto.latitude
    longitude = dto.longitude
    name = dto.name
    permissionLevel = dto.permissionLevel.rawValue
    publicKey = dto.publicKey
    radioID = dto.radioID.uuidString
    role = dto.role.rawValue
    updatedAtMs = 0
  }
}

private enum SeedBackupRoomPostAuthor: Encodable {
  case selfLocal
  case remote(prefix: Data?)

  private enum CodingKeys: String, CodingKey {
    case remote
  }

  private enum RemoteKeys: String, CodingKey {
    case prefix
  }

  init(_ author: MC1Services.RoomPostAuthor) {
    switch author {
    case .selfLocal: self = .selfLocal
    case let .remote(prefix): self = .remote(prefix: prefix)
    }
  }

  func encode(to encoder: Encoder) throws {
    switch self {
    case .selfLocal:
      var container = encoder.singleValueContainer()
      try container.encode("selfLocal")
    case let .remote(prefix):
      var container = encoder.container(keyedBy: CodingKeys.self)
      var nested = container.nestedContainer(keyedBy: RemoteKeys.self, forKey: .remote)
      try nested.encodeIfPresent(prefix, forKey: .prefix)
    }
  }
}

private struct SeedBackupRoomMessage: Encodable {
  let ackCode: UInt32?
  let author: SeedBackupRoomPostAuthor
  let authorName: String?
  let createdAtMs: Int64
  let deduplicationKey: String
  let failureSeen: Bool
  let id: String
  let maxRetryAttempts: Int64
  let retryAttempt: Int64
  let roomMembershipID: String
  let roundTripTime: UInt32?
  let status: MC1Services.RoomMessageStatus
  let text: String
  let timestamp: UInt32
  let updatedAtMs: Int64

  init(_ dto: RoomMessageDTO) {
    ackCode = dto.ackCode
    author = SeedBackupRoomPostAuthor(dto.author)
    authorName = dto.authorName
    createdAtMs = seedEpochMs(dto.createdAt)
    deduplicationKey = dto.deduplicationKey
    failureSeen = dto.failureSeen
    id = dto.id.uuidString
    maxRetryAttempts = Int64(dto.maxRetryAttempts)
    retryAttempt = Int64(dto.retryAttempt)
    roomMembershipID = dto.roomMembershipID.uuidString
    roundTripTime = dto.roundTripTime
    status = dto.status
    text = dto.text
    timestamp = dto.timestamp
    updatedAtMs = 0
  }
}

private struct SeedBackupMessageRepeat: Encodable {
  let id: String
  let messageID: String
  let pathLength: UInt8
  let pathNodes: Data
  let receivedAtMs: Int64
  let rssi: Int64?
  let rxLogEntryID: String?
  let snr: Double?

  init(_ dto: MessageRepeatDTO) {
    id = dto.id.uuidString
    messageID = dto.messageID.uuidString
    pathLength = UInt8(clamping: dto.pathLength)
    pathNodes = dto.pathNodes
    receivedAtMs = seedEpochMs(dto.receivedAt)
    rssi = dto.rssi.map(Int64.init)
    rxLogEntryID = dto.rxLogEntryID?.uuidString
    snr = dto.snr
  }
}

private struct SeedBackupReaction: Encodable {
  let contactID: String?
  let emoji: String
  let failureSeen: Bool
  let id: String
  let messageHash: String
  let messageID: String
  let radioID: String
  let rawText: String
  let receivedAtMs: Int64
  let senderName: String
  let status: String
  let updatedAtMs: Int64

  init(_ dto: ReactionDTO) {
    contactID = dto.contactID?.uuidString
    emoji = dto.emoji
    failureSeen = dto.failureSeen
    id = dto.id.uuidString
    messageHash = dto.messageHash
    messageID = dto.messageID.uuidString
    radioID = dto.radioID.uuidString
    rawText = dto.rawText
    receivedAtMs = seedEpochMs(dto.receivedAt)
    senderName = dto.senderName
    status = switch dto.status {
    case .incoming: "incoming"
    case .outgoingPending: "outgoingPending"
    case .outgoingSent: "outgoingSent"
    case .outgoingDelivered: "outgoingDelivered"
    case .outgoingFailed: "outgoingFailed"
    }
    updatedAtMs = 0
  }
}

private struct SeedBackupNeighborSnapshotEntry: Encodable {
  let publicKeyPrefix: Data
  let secondsAgo: Int64
  let snr: Double

  init(_ entry: NeighborSnapshotEntry) {
    publicKeyPrefix = entry.publicKeyPrefix
    secondsAgo = Int64(entry.secondsAgo)
    snr = entry.snr
  }
}

private struct SeedBackupTelemetrySnapshotEntry: Encodable {
  let channel: Int64
  let isMcuTemperature: Bool
  let sensorType: String
  let value: Double

  init(_ entry: TelemetrySnapshotEntry) {
    channel = Int64(entry.channel)
    isMcuTemperature = entry.isMcuTemperature
    sensorType = entry.sensorType.wireName
    value = entry.value
  }
}

private struct SeedBackupNodeStatusSnapshot: Encodable {
  let altitude: Double?
  let batteryMillivolts: UInt16?
  let directDuplicates: UInt32?
  let floodDuplicates: UInt32?
  let id: String
  let lastRSSI: Int16?
  let lastSNR: Double?
  let latitude: Double?
  let longitude: Double?
  let neighborSnapshots: [SeedBackupNeighborSnapshotEntry]?
  let nodePublicKey: Data
  let noiseFloor: Int16?
  let packetsReceived: UInt32?
  let packetsSent: UInt32?
  let postPushCount: UInt16?
  let postedCount: UInt16?
  let receiveErrors: UInt32?
  let receivedDirect: UInt32?
  let receivedFlood: UInt32?
  let rxAirtimeSeconds: UInt32?
  let sampleKind: String
  let selfRadioID: String?
  let sentDirect: UInt32?
  let sentFlood: UInt32?
  let telemetryEntries: [SeedBackupTelemetrySnapshotEntry]?
  let timestampMs: Int64
  let uptimeSeconds: UInt32?

  init(_ dto: NodeStatusSnapshotDTO) {
    altitude = dto.altitude
    batteryMillivolts = dto.batteryMillivolts
    directDuplicates = dto.directDuplicates
    floodDuplicates = dto.floodDuplicates
    id = dto.id.uuidString
    lastRSSI = dto.lastRSSI
    lastSNR = dto.lastSNR
    latitude = dto.latitude
    longitude = dto.longitude
    neighborSnapshots = dto.neighborSnapshots?.map(SeedBackupNeighborSnapshotEntry.init)
    nodePublicKey = dto.nodePublicKey
    noiseFloor = dto.noiseFloor
    packetsReceived = dto.packetsReceived
    packetsSent = dto.packetsSent
    postPushCount = dto.postPushCount
    postedCount = dto.postedCount
    receiveErrors = dto.receiveErrors
    receivedDirect = dto.receivedDirect
    receivedFlood = dto.receivedFlood
    rxAirtimeSeconds = dto.rxAirtimeSeconds
    sampleKind = dto.sampleKind.rawValue
    selfRadioID = dto.selfRadioID?.uuidString
    sentDirect = dto.sentDirect
    sentFlood = dto.sentFlood
    telemetryEntries = dto.telemetryEntries?.map(SeedBackupTelemetrySnapshotEntry.init)
    timestampMs = seedEpochMs(dto.timestamp)
    uptimeSeconds = dto.uptimeSeconds
  }
}

private struct SeedBackupDiscoveredNode: Encodable {
  let id: String
  let inboundHopAdvertTimestamp: UInt32?
  let inboundHopCount: Int64?
  let lastAdvertTimestamp: UInt32
  let lastHeardMs: Int64
  let latitude: Double
  let longitude: Double
  let name: String
  let outPath: Data
  let outPathLength: UInt8
  let publicKey: Data
  let radioID: String
  let typeRawValue: UInt8

  init(_ dto: DiscoveredNodeDTO) {
    id = dto.id.uuidString
    inboundHopAdvertTimestamp = dto.inboundHopAdvertTimestamp
    inboundHopCount = dto.inboundHopCount.map(Int64.init)
    lastAdvertTimestamp = dto.lastAdvertTimestamp
    lastHeardMs = seedEpochMs(dto.lastHeard)
    latitude = dto.latitude
    longitude = dto.longitude
    name = dto.name
    outPath = dto.outPath
    outPathLength = dto.outPathLength
    publicKey = dto.publicKey
    radioID = dto.radioID.uuidString
    typeRawValue = dto.nodeType.rawValue
  }
}

private struct SeedBackupEnvelope: Encodable {
  let version = 3
  let exportDateMs: Int64
  let appVersion = "2.0.0"
  let appBuild = "1"
  let manifest: SeedBackupManifest
  let devices: [SeedBackupDevice]
  let radioChannelSlots: [SeedBackupRadioChannelSlot]
  let radioWifiEndpoints: [SeedBackupRadioWifiEndpoint]
  let radioKeyAliases: [String] = []
  let mediaBlobs: [SeedBackupMediaBlob]
  let textRules: [String] = []
  let userPreferences: [String] = []
  let contacts: [SeedBackupContact]
  let channels: [SeedBackupChannel]
  let messages: [SeedBackupMessage]
  let messageRepeats: [SeedBackupMessageRepeat]
  let reactions: [SeedBackupReaction]
  let roomMessages: [SeedBackupRoomMessage]
  let roomMemberships: [SeedBackupRoomMembership]
  let remoteAdminTargets: [SeedBackupRemoteAdminTarget]
  let savedTracePaths: [String] = []
  let blockedChannelSenders: [String] = []
  let nodeStatusSnapshots: [SeedBackupNodeStatusSnapshot]
  let discoveredNodes: [SeedBackupDiscoveredNode]
}

public extension RustDataStore {
  private func commitSeedEnvelope(
    devices: [SeedBackupDevice] = [],
    contacts: [SeedBackupContact] = [],
    channels: [SeedBackupChannel] = [],
    messages: [SeedBackupMessage] = [],
    messageRepeats: [SeedBackupMessageRepeat] = [],
    reactions: [SeedBackupReaction] = [],
    roomMessages: [SeedBackupRoomMessage] = [],
    roomMemberships: [SeedBackupRoomMembership] = [],
    remoteAdminTargets: [SeedBackupRemoteAdminTarget] = [],
    nodeStatusSnapshots: [SeedBackupNodeStatusSnapshot] = [],
    discoveredNodes: [SeedBackupDiscoveredNode] = [],
    ensureRadioIDs: [UUID] = [],
    nowUnix: UInt32? = nil
  ) async throws {
    let host = try requireHost(isWrite: true)
    var resolvedDevices = devices
    var includedRadioIDs = Set(devices.map(\.radioID))
    for radioID in ensureRadioIDs where !includedRadioIDs.contains(radioID.uuidString) {
      if try await fetchDevice(radioID: radioID) == nil {
        resolvedDevices.append(.placeholder(radioID: radioID))
        includedRadioIDs.insert(radioID.uuidString)
      }
    }
    let resolvedNow = nowUnix ?? UInt32(max(1_700_000_100, Int64(Date().timeIntervalSince1970)))
    let resolvedNowMs = Int64(resolvedNow) * 1000
    let wifiEndpoints = resolvedDevices.flatMap(\.wifiEndpoints)
    let channelSlots: [SeedBackupRadioChannelSlot] = channels.compactMap { ch in
      guard let slotIndex = ch.slotIndex else { return nil }
      return SeedBackupRadioChannelSlot(
        channelID: ch.id,
        radioID: ch.radioID,
        slotIndex: slotIndex,
        updatedAtMs: resolvedNowMs
      )
    }
    var mediaBySHA: [Data: SeedBackupMediaBlob] = [:]
    for msg in messages {
      guard let sha = msg.mediaSha256, let data = msg.mediaBlobData, let kind = msg.mediaKind else { continue }
      if mediaBySHA[sha] == nil {
        mediaBySHA[sha] = SeedBackupMediaBlob(
          byteLen: UInt64(data.count),
          createdAtMs: msg.createdAtMs,
          data: data,
          mediaKind: kind,
          sha256: sha
        )
      }
    }
    let mediaBlobs = Array(mediaBySHA.values)
    let envelope = SeedBackupEnvelope(
      exportDateMs: resolvedNowMs,
      manifest: SeedBackupManifest(
        blockedChannelSenderCount: 0,
        channelCount: UInt64(channels.count),
        contactCount: UInt64(contacts.count),
        deviceCount: UInt64(resolvedDevices.count),
        discoveredNodeCount: UInt64(discoveredNodes.count),
        mediaBlobCount: UInt64(mediaBlobs.count),
        messageCount: UInt64(messages.count),
        messageRepeatCount: UInt64(messageRepeats.count),
        nodeStatusSnapshotCount: UInt64(nodeStatusSnapshots.count),
        radioChannelSlotCount: UInt64(channelSlots.count),
        radioKeyAliasCount: 0,
        radioWifiEndpointCount: UInt64(wifiEndpoints.count),
        reactionCount: UInt64(reactions.count),
        remoteAdminTargetCount: UInt64(remoteAdminTargets.count),
        roomMembershipCount: UInt64(roomMemberships.count),
        roomMessageCount: UInt64(roomMessages.count),
        savedTracePathCount: 0,
        textRuleCount: 0,
        userPreferenceCount: 0
      ),
      devices: resolvedDevices,
      radioChannelSlots: channelSlots,
      radioWifiEndpoints: wifiEndpoints,
      mediaBlobs: mediaBlobs,
      contacts: contacts,
      channels: channels,
      messages: messages,
      messageRepeats: messageRepeats,
      reactions: reactions,
      roomMessages: roomMessages,
      roomMemberships: roomMemberships,
      remoteAdminTargets: remoteAdminTargets,
      nodeStatusSnapshots: nodeStatusSnapshots,
      discoveredNodes: discoveredNodes
    )
    let encoder = JSONEncoder()
    encoder.outputFormatting = .sortedKeys
    let jsonData = try encoder.encode(envelope)
    let compressed = try (jsonData as NSData).compressed(using: .zlib) as Data
    let archiveURL = host.paths.stagingDirectory
      .appendingPathComponent("test-seed-\(UUID().uuidString).mc1backup")
    try compressed.write(to: archiveURL, options: .atomic)
    defer { try? FileManager.default.removeItem(at: archiveURL) }

    _ = try await host.runCancellableBackup { runtime, cancel in
      let staged = try runtime.stageBackupFromPath(path: archiveURL.path, cancel: cancel)
      return try runtime.commitStagedBackup(
        staged: staged,
        nowUnix: resolvedNow,
        localUserDefaults: nil,
        cancel: cancel
      )
    }
  }

  func exportBackupJSON() async throws -> Data {
    let host = try requireHost()
    let archiveURL = host.paths.stagingDirectory
      .appendingPathComponent("test-export-\(UUID().uuidString).mc1backup")
    defer { try? FileManager.default.removeItem(at: archiveURL) }
    _ = try await host.runCancellableBackup { runtime, cancel in
      try runtime.exportBackupToPath(
        outputPath: archiveURL.path,
        exportDate: Date().timeIntervalSince1970,
        appVersion: "2.0.0",
        appBuild: "1",
        userDefaults: nil,
        cancel: cancel
      )
    }
    let compressed = try Data(contentsOf: archiveURL)
    return try (compressed as NSData).decompressed(using: .zlib) as Data
  }

  func saveDevice(_ dto: DeviceDTO) async throws {
    if let existing = try await fetchDevice(radioID: dto.radioID) {
      try await deleteDevice(radioID: existing.radioID)
    }
    try await commitSeedEnvelope(devices: [SeedBackupDevice(dto)])
  }

  func saveContact(_ dto: ContactDTO) async throws {
    if let existing = try await fetchContact(radioID: dto.radioID, publicKey: dto.publicKey) {
      try await deleteContact(id: existing.id)
    }
    let nowUnix = max(
      UInt32(max(1_700_000_100, Int64(Date().timeIntervalSince1970))),
      dto.lastHeardTimestamp ?? 0
    )
    try await commitSeedEnvelope(
      contacts: [SeedBackupContact(dto)],
      ensureRadioIDs: [dto.radioID],
      nowUnix: nowUnix
    )
  }

  @discardableResult
  func saveContact(radioID: UUID, from frame: ContactFrame) async throws -> ContactDTO {
    let existing = try await fetchContact(radioID: radioID, publicKey: frame.publicKey)
    let dto = ContactDTO(
      id: existing?.id ?? UUID(),
      radioID: radioID,
      publicKey: frame.publicKey,
      name: frame.name,
      nodeType: frame.nodeType,
      flags: frame.flags,
      outPathLength: frame.outPathLength,
      outPath: frame.outPath,
      lastAdvertTimestamp: frame.lastAdvertTimestamp,
      latitude: frame.latitude,
      longitude: frame.longitude,
      lastModified: frame.lastModified,
      lastHeardTimestamp: existing?.lastHeardTimestamp,
      nickname: existing?.nickname,
      isBlocked: existing?.isBlocked ?? false,
      isMuted: existing?.isMuted ?? false,
      isFavorite: (frame.flags & 0x01) != 0,
      isPinned: existing?.isPinned ?? false,
      lastMessageDate: existing?.lastMessageDate,
      unreadCount: existing?.unreadCount ?? 0,
      unreadMentionCount: existing?.unreadMentionCount ?? 0
    )
    try await saveContact(dto)
    return dto
  }

  func saveChannel(_ dto: ChannelDTO) async throws {
    try await commitSeedEnvelope(
      channels: [SeedBackupChannel(dto)],
      ensureRadioIDs: [dto.radioID]
    )
  }

  @discardableResult
  func saveChannel(radioID: UUID, from info: ChannelInfo) async throws -> ChannelDTO {
    let existing = try await fetchChannel(radioID: radioID, index: info.index)
    let dto = ChannelDTO(
      id: existing?.id ?? UUID(),
      radioID: radioID,
      slotIndex: info.index,
      name: info.name,
      secret: info.secret,
      isEnabled: existing?.isEnabled ?? true,
      lastMessageDate: existing?.lastMessageDate,
      unreadCount: existing?.unreadCount ?? 0,
      unreadMentionCount: existing?.unreadMentionCount ?? 0,
      notificationLevel: existing?.notificationLevel ?? .all,
      isPinned: existing?.isPinned ?? false
    )
    try await saveChannel(dto)
    return try await fetchChannel(id: dto.id) ?? dto
  }

  private static func seedWatermark(
    messages: [MessageDTO],
    unreadCount: Int,
    isDM: Bool
  ) -> (sortDateMs: Int64?, messageID: String?) {
    let incoming = messages
      .filter { $0.direction == .incoming && !ReactionParser.isReactionText($0.text, isDM: isDM) }
      .sorted { lhs, rhs in
        let lhsMs = seedEpochMs(lhs.sortDate)
        let rhsMs = seedEpochMs(rhs.sortDate)
        if lhsMs != rhsMs { return lhsMs < rhsMs }
        return lhs.id.uuidString < rhs.id.uuidString
      }
    let readCount = incoming.count - max(0, unreadCount)
    guard readCount > 0 else { return (nil, nil) }
    let watermark = incoming[readCount - 1]
    return (seedEpochMs(watermark.sortDate), watermark.id.uuidString)
  }

  private static func placeholderSeedContact(id: UUID, radioID: UUID) -> ContactDTO {
    let raw = id.ffiBytes
    let digest = Data(SHA256.hash(data: raw + radioID.ffiBytes))
    return ContactDTO(
      id: id,
      radioID: radioID,
      publicKey: digest,
      name: "Contact",
      nodeType: .chat,
      flags: 0,
      outPathLength: 0xFF,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: nil,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0
    )
  }

  func saveMessage(_ dto: MessageDTO) async throws {
    if try await fetchMessage(id: dto.id) != nil {
      try await deleteMessage(id: dto.id)
    }
    let isIncomingContent = dto.direction == .incoming && !ReactionParser.isReactionText(dto.text, isDM: dto.channelID == nil)
    let dtoSortMs = seedEpochMs(dto.sortDate)
    var contacts: [SeedBackupContact] = []
    if let contactID = dto.contactID {
      if let contact = try await fetchContact(id: contactID) {
        let shouldAdvanceRead = isIncomingContent && contact.unreadCount == 0
        contacts = [SeedBackupContact(
          contact,
          lastReadSortDateMs: shouldAdvanceRead ? dtoSortMs : nil,
          lastReadMessageID: shouldAdvanceRead ? dto.id.uuidString : nil
        )]
      } else {
        let placeholder = Self.placeholderSeedContact(id: contactID, radioID: dto.radioID)
        contacts = [SeedBackupContact(
          placeholder,
          lastReadSortDateMs: isIncomingContent ? dtoSortMs : nil,
          lastReadMessageID: isIncomingContent ? dto.id.uuidString : nil
        )]
      }
    }
    var channels: [SeedBackupChannel] = []
    if let channelID = dto.channelID, let channel = try await fetchChannel(id: channelID) {
      let shouldAdvanceRead = isIncomingContent && channel.unreadCount == 0
      channels = [SeedBackupChannel(
        channel,
        lastReadSortDateMs: shouldAdvanceRead ? dtoSortMs : nil,
        lastReadMessageID: shouldAdvanceRead ? dto.id.uuidString : nil
      )]
    }
    try await commitSeedEnvelope(
      contacts: contacts,
      channels: channels,
      messages: [SeedBackupMessage(dto)],
      ensureRadioIDs: [dto.radioID]
    )
  }

  func saveMessages(
    _ dtos: [MessageDTO],
    contact: ContactDTO? = nil,
    channel: ChannelDTO? = nil
  ) async throws {
    let radioIDs = Set(dtos.map(\.radioID) + [contact?.radioID, channel?.radioID].compactMap(\.self))
    var seedContacts: [SeedBackupContact] = []
    var coveredContactIDs: Set<UUID> = []
    if let contact {
      let dmMessages = dtos.filter { $0.contactID == contact.id && $0.channelID == nil }
      let wm = Self.seedWatermark(messages: dmMessages, unreadCount: contact.unreadCount, isDM: true)
      seedContacts.append(SeedBackupContact(contact, lastReadSortDateMs: wm.sortDateMs, lastReadMessageID: wm.messageID))
      coveredContactIDs.insert(contact.id)
    }
    for dto in dtos {
      guard let contactID = dto.contactID, coveredContactIDs.insert(contactID).inserted else { continue }
      if let existing = try await fetchContact(id: contactID) {
        seedContacts.append(SeedBackupContact(existing))
      } else {
        seedContacts.append(SeedBackupContact(Self.placeholderSeedContact(id: contactID, radioID: dto.radioID)))
      }
    }
    var seedChannels: [SeedBackupChannel] = []
    var coveredChannelIDs: Set<UUID> = []
    if let channel {
      let chMessages = dtos.filter { $0.channelID == channel.id }
      let wm = Self.seedWatermark(messages: chMessages, unreadCount: channel.unreadCount, isDM: false)
      seedChannels.append(SeedBackupChannel(channel, lastReadSortDateMs: wm.sortDateMs, lastReadMessageID: wm.messageID))
      coveredChannelIDs.insert(channel.id)
    }
    for dto in dtos {
      guard let channelID = dto.channelID, coveredChannelIDs.insert(channelID).inserted else { continue }
      if let existing = try await fetchChannel(id: channelID) {
        seedChannels.append(SeedBackupChannel(existing))
      }
    }
    try await commitSeedEnvelope(
      contacts: seedContacts,
      channels: seedChannels,
      messages: dtos.map(SeedBackupMessage.init),
      ensureRadioIDs: Array(radioIDs)
    )
  }

  func updateMessageStatus(id: UUID, status: MC1Services.MessageStatus) async throws {
    guard let existing = try await fetchMessage(id: id) else { return }
    let updated = existing.copy { $0.status = status }
    if status.isSent,
       let targetID = existing.reactionTargetMessageID,
       let target = try await fetchMessage(id: targetID),
       let emoji = ReactionParser.parse(existing.text)?.emoji ?? parseDmReaction(text: existing.text)?.emoji {
      let existingSummary = target.reactionSummary
      let nextSummary = if let existingSummary, !existingSummary.isEmpty {
        "\(existingSummary),\(emoji):1"
      } else {
        "\(emoji):1"
      }
      let updatedTarget = target.copy { $0.reactionSummary = nextSummary }
      try await deleteMessage(id: target.id)
      if try await fetchMessage(id: existing.id) != nil {
        try await deleteMessage(id: existing.id)
      }
      var channels: [SeedBackupChannel] = []
      if let channelID = existing.channelID, let channel = try await fetchChannel(id: channelID) {
        channels = [SeedBackupChannel(channel)]
      }
      try await commitSeedEnvelope(
        channels: channels,
        messages: [SeedBackupMessage(updatedTarget), SeedBackupMessage(updated)],
        ensureRadioIDs: [existing.radioID]
      )
      return
    }
    try await saveMessage(updated)
  }

  func saveMessageRepeat(_ dto: MessageRepeatDTO) async throws {
    try await commitSeedEnvelope(messageRepeats: [SeedBackupMessageRepeat(dto)])
  }

  func saveReaction(_ dto: ReactionDTO) async throws {
    let targetMessage = try await fetchMessage(id: dto.messageID)
    let targetMessages = targetMessage.map { [SeedBackupMessage($0)] } ?? []
    var channels: [SeedBackupChannel] = []
    if let channelID = targetMessage?.channelID, let channel = try await fetchChannel(id: channelID) {
      channels = [SeedBackupChannel(channel)]
    }
    try await commitSeedEnvelope(
      channels: channels,
      messages: targetMessages,
      reactions: [SeedBackupReaction(dto)],
      ensureRadioIDs: [dto.radioID]
    )
  }

  func saveRoomMembershipDTO(_ dto: RoomMembershipDTO) async throws {
    try await commitSeedEnvelope(
      roomMemberships: [SeedBackupRoomMembership(dto)],
      ensureRadioIDs: [dto.radioID]
    )
  }

  func saveRemoteAdminTargetDTO(_ dto: RemoteAdminTargetDTO) async throws {
    try await commitSeedEnvelope(
      remoteAdminTargets: [SeedBackupRemoteAdminTarget(dto)],
      ensureRadioIDs: [dto.radioID]
    )
  }

  func saveRoomMessage(_ dto: RoomMessageDTO) async throws {
    let membership = try await fetchRoomMembership(id: dto.roomMembershipID)
    try await commitSeedEnvelope(
      roomMessages: [SeedBackupRoomMessage(dto)],
      roomMemberships: membership.map { [SeedBackupRoomMembership($0)] } ?? [],
      ensureRadioIDs: membership.map { [$0.radioID] } ?? []
    )
  }

  func saveNodeStatusSnapshot(_ dto: NodeStatusSnapshotDTO) async throws {
    let radioIDs = dto.selfRadioID.map { [$0] } ?? []
    try await commitSeedEnvelope(
      nodeStatusSnapshots: [SeedBackupNodeStatusSnapshot(dto)],
      ensureRadioIDs: radioIDs
    )
  }

  @discardableResult
  func saveNodeStatusSnapshot(
    nodePublicKey: Data,
    batteryMillivolts: UInt16?,
    lastSNR: Double?,
    lastRSSI: Int16?,
    noiseFloor: Int16?,
    uptimeSeconds: UInt32?,
    rxAirtimeSeconds: UInt32?,
    packetsSent: UInt32?,
    packetsReceived: UInt32?,
    receiveErrors: UInt32?
  ) async throws -> UUID {
    let dto = NodeStatusSnapshotDTO(
      nodePublicKey: nodePublicKey,
      batteryMillivolts: batteryMillivolts,
      lastSNR: lastSNR,
      lastRSSI: lastRSSI,
      noiseFloor: noiseFloor,
      uptimeSeconds: uptimeSeconds,
      rxAirtimeSeconds: rxAirtimeSeconds,
      packetsSent: packetsSent,
      packetsReceived: packetsReceived,
      receiveErrors: receiveErrors
    )
    try await saveNodeStatusSnapshot(dto)
    return dto.id
  }

  func saveDiscoveredNode(_ dto: DiscoveredNodeDTO) async throws {
    try await deleteDiscoveredNode(radioID: dto.radioID, publicKey: dto.publicKey)
    try await commitSeedEnvelope(
      discoveredNodes: [SeedBackupDiscoveredNode(dto)],
      ensureRadioIDs: [dto.radioID]
    )
  }

  @discardableResult
  func upsertDiscoveredNode(
    radioID: UUID,
    from frame: ContactFrame,
    receivedAt: Date = Date()
  ) async throws -> (node: DiscoveredNodeDTO, isNew: Bool) {
    let existing = try await fetchDiscoveredNodes(radioID: radioID)
      .first { $0.publicKey == frame.publicKey }
    let dto = DiscoveredNodeDTO(
      id: existing?.id ?? UUID(),
      radioID: radioID,
      publicKey: frame.publicKey,
      name: frame.name,
      nodeType: frame.nodeType,
      lastHeard: receivedAt,
      lastAdvertTimestamp: frame.lastAdvertTimestamp,
      latitude: frame.latitude,
      longitude: frame.longitude,
      outPathLength: frame.outPathLength,
      outPath: frame.outPath,
      inboundHopCount: existing?.inboundHopCount,
      inboundHopAdvertTimestamp: existing?.inboundHopAdvertTimestamp
    )
    try await saveDiscoveredNode(dto)
    return (node: dto, isNew: existing == nil)
  }

  @discardableResult
  func updateWatchlistMembership(
    contactID: UUID,
    radioID: UUID,
    isMember: Bool
  ) async throws -> ContactDTO {
    if !isMember {
      try await removeContactFromWatchlist(radioID: radioID, contactID: contactID)
    } else if let existing = try await fetchContact(id: contactID) {
      let updated = ContactDTO(
        id: existing.id,
        radioID: existing.radioID,
        publicKey: existing.publicKey,
        name: existing.name,
        nodeType: existing.nodeType,
        flags: existing.flags,
        outPathLength: existing.outPathLength,
        outPath: existing.outPath,
        lastAdvertTimestamp: existing.lastAdvertTimestamp,
        latitude: existing.latitude,
        longitude: existing.longitude,
        lastModified: existing.lastModified,
        lastHeardTimestamp: existing.lastHeardTimestamp,
        nickname: existing.nickname,
        isBlocked: existing.isBlocked,
        isMuted: existing.isMuted,
        isFavorite: existing.isFavorite,
        isPinned: existing.isPinned,
        lastMessageDate: existing.lastMessageDate,
        unreadCount: existing.unreadCount,
        unreadMentionCount: existing.unreadMentionCount,
        ocvPreset: existing.ocvPreset,
        customOCVArrayString: existing.customOCVArrayString,
        avatarImageData: existing.avatarImageData,
        isMyNode: true,
        myNodeFirmwareVersion: existing.myNodeFirmwareVersion,
        hasAvatar: existing.hasAvatar,
        avatarUpdatedAt: existing.avatarUpdatedAt
      )
      try await commitSeedEnvelope(
        contacts: [SeedBackupContact(updated)],
        ensureRadioIDs: [radioID]
      )
    }
    guard let updated = try await fetchContact(id: contactID) else {
      throw PersistenceStoreError.contactNotFound
    }
    return updated
  }
}
