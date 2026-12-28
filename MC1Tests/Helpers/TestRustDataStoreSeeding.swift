import Foundation
@testable import MC1Services
import SQLite3
import Synchronization

private let sqliteTransient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)

enum PendingSendKind: Int {
  case dm = 0
  case channel = 1
}

struct PendingSendDTO: Sendable, Hashable, Identifiable {
  let id: UUID
  let radioID: UUID
  let messageID: UUID
  let kind: PendingSendKind
  let contactID: UUID?
  let channelIndex: UInt8?
  let isResend: Bool
  let isSingleAttempt: Bool
  let messageText: String
  let messageTimestamp: UInt32
  let localNodeName: String?
  let sequence: Int
  let enqueuedAt: Date
  let attemptCount: Int?
  let nextWireAttempt: UInt8
  let ackCodes: [Data]?
  let ackSentAt: Date?
  let ackDeadline: Date?

  init(
    id: UUID,
    radioID: UUID,
    messageID: UUID,
    kind: PendingSendKind,
    contactID: UUID?,
    channelIndex: UInt8?,
    isResend: Bool,
    messageText: String,
    messageTimestamp: UInt32,
    localNodeName: String?,
    sequence: Int,
    enqueuedAt: Date,
    attemptCount: Int? = 0,
    nextWireAttempt: UInt8 = 0,
    ackCodes: [Data]? = nil,
    ackSentAt: Date? = nil,
    ackDeadline: Date? = nil,
    isSingleAttempt: Bool = false
  ) {
    self.id = id
    self.radioID = radioID
    self.messageID = messageID
    self.kind = kind
    self.contactID = contactID
    self.channelIndex = channelIndex
    self.isResend = isResend
    self.isSingleAttempt = isSingleAttempt
    self.messageText = messageText
    self.messageTimestamp = messageTimestamp
    self.localNodeName = localNodeName
    self.sequence = sequence
    self.enqueuedAt = enqueuedAt
    self.attemptCount = attemptCount
    self.nextWireAttempt = nextWireAttempt
    self.ackCodes = ackCodes
    self.ackSentAt = ackSentAt
    self.ackDeadline = ackDeadline
  }

  init(
    id: UUID = UUID(),
    envelope: ChannelMessageEnvelope,
    radioID: UUID,
    enqueuedAt: Date = Date()
  ) {
    self.init(
      id: id,
      radioID: radioID,
      messageID: envelope.messageID,
      kind: .channel,
      contactID: nil,
      channelIndex: envelope.channelIndex,
      isResend: envelope.isResend,
      messageText: envelope.messageText,
      messageTimestamp: envelope.messageTimestamp,
      localNodeName: envelope.localNodeName,
      sequence: 0,
      enqueuedAt: enqueuedAt
    )
  }
}

private enum TestSQLiteError: Error, LocalizedError {
  case hostDetached
  case sqlite(code: Int32, message: String)

  var errorDescription: String? {
    switch self {
    case .hostDetached:
      "RustDataStore has no attached RustRuntimeHost."
    case let .sqlite(code, message):
      "SQLite test seed error (\(code)): \(message)"
    }
  }
}

enum TestSQLiteSentinelRegistry {
  private final class Handle: @unchecked Sendable {
    let db: OpaquePointer

    init(db: OpaquePointer) {
      self.db = db
    }

    deinit {
      sqlite3_close(db)
    }
  }

  private static let handles = Mutex<[ObjectIdentifier: Handle]>([:])

  /// Keeps one `/usr/lib/libsqlite3.dylib` handle open per host so closing temporary
  /// handles never drops its separate `nShared` count to zero and truncates `mc1.sqlite-shm`.
  static func ensureOpen(for host: RustRuntimeHost, path: String) {
    guard !host.isClosed else { return }
    let key = ObjectIdentifier(host)
    if handles.withLock({ $0[key] != nil }) {
      return
    }
    var db: OpaquePointer?
    let rc = sqlite3_open_v2(path, &db, SQLITE_OPEN_READONLY | SQLITE_OPEN_NOMUTEX, nil)
    guard rc == SQLITE_OK, let db else {
      if let db { sqlite3_close(db) }
      return
    }
    sqlite3_busy_timeout(db, 5000)
    var stmt: OpaquePointer?
    if sqlite3_prepare_v2(db, "PRAGMA schema_version;", -1, &stmt, nil) == SQLITE_OK, let stmt {
      _ = sqlite3_step(stmt)
      sqlite3_finalize(stmt)
    }
    let handle = Handle(db: db)
    let discarded = handles.withLock { current -> Handle? in
      guard !host.isClosed, current[key] == nil else {
        return handle
      }
      current[key] = handle
      return nil
    }
    _ = discarded
  }

  static func close(for hostID: ObjectIdentifier) {
    let removed = handles.withLock { $0.removeValue(forKey: hostID) }
    _ = removed
  }

  static func close(for host: RustRuntimeHost) {
    close(for: ObjectIdentifier(host))
  }
}

private final class SQLiteTestConnection {
  private var db: OpaquePointer?

  init(path: String) throws {
    let flags = SQLITE_OPEN_READWRITE | SQLITE_OPEN_FULLMUTEX
    let rc = sqlite3_open_v2(path, &db, flags, nil)
    guard rc == SQLITE_OK, let db else {
      let msg = db.flatMap { String(cString: sqlite3_errmsg($0)) } ?? "open failed"
      if let db { sqlite3_close(db) }
      throw TestSQLiteError.sqlite(code: rc, message: msg)
    }
    sqlite3_busy_timeout(db, 5000)
    try exec("PRAGMA foreign_keys = ON;")
  }

  deinit {
    if let db {
      sqlite3_close(db)
    }
  }

  func exec(_ sql: String) throws {
    guard let db else { throw TestSQLiteError.sqlite(code: SQLITE_MISUSE, message: "closed") }
    var errMsg: UnsafeMutablePointer<CChar>?
    let rc = sqlite3_exec(db, sql, nil, nil, &errMsg)
    if rc != SQLITE_OK {
      let msg = errMsg.map { String(cString: $0) } ?? String(cString: sqlite3_errmsg(db))
      if let errMsg { sqlite3_free(errMsg) }
      throw TestSQLiteError.sqlite(code: rc, message: msg)
    }
  }

  func transaction(_ body: (SQLiteTestConnection) throws -> Void) throws {
    try exec("BEGIN IMMEDIATE;")
    do {
      try body(self)
      try exec("COMMIT;")
    } catch {
      try? exec("ROLLBACK;")
      throw error
    }
  }

  func run(_ sql: String, bind: (OpaquePointer) throws -> Void) throws {
    guard let db else { throw TestSQLiteError.sqlite(code: SQLITE_MISUSE, message: "closed") }
    var stmt: OpaquePointer?
    let prep = sqlite3_prepare_v2(db, sql, -1, &stmt, nil)
    guard prep == SQLITE_OK, let stmt else {
      throw TestSQLiteError.sqlite(code: prep, message: String(cString: sqlite3_errmsg(db)))
    }
    defer { sqlite3_finalize(stmt) }
    try bind(stmt)
    let step = sqlite3_step(stmt)
    guard step == SQLITE_DONE || step == SQLITE_ROW else {
      throw TestSQLiteError.sqlite(code: step, message: String(cString: sqlite3_errmsg(db)))
    }
  }

  func exists(_ sql: String, bind: (OpaquePointer) throws -> Void) throws -> Bool {
    guard let db else { throw TestSQLiteError.sqlite(code: SQLITE_MISUSE, message: "closed") }
    var stmt: OpaquePointer?
    let prep = sqlite3_prepare_v2(db, sql, -1, &stmt, nil)
    guard prep == SQLITE_OK, let stmt else {
      throw TestSQLiteError.sqlite(code: prep, message: String(cString: sqlite3_errmsg(db)))
    }
    defer { sqlite3_finalize(stmt) }
    try bind(stmt)
    return sqlite3_step(stmt) == SQLITE_ROW
  }

  func queryTargetIDForReaction(messageID: Data) throws -> Data? {
    guard let db else { throw TestSQLiteError.sqlite(code: SQLITE_MISUSE, message: "closed") }
    var stmt: OpaquePointer?
    let sql = "SELECT reaction_target_message_id FROM messages WHERE id = ?1 LIMIT 1;"
    let prep = sqlite3_prepare_v2(db, sql, -1, &stmt, nil)
    guard prep == SQLITE_OK, let stmt else {
      throw TestSQLiteError.sqlite(code: prep, message: String(cString: sqlite3_errmsg(db)))
    }
    defer { sqlite3_finalize(stmt) }
    bindBlob(stmt, 1, messageID)
    guard sqlite3_step(stmt) == SQLITE_ROW,
          sqlite3_column_type(stmt, 0) != SQLITE_NULL,
          let ptr = sqlite3_column_blob(stmt, 0) else {
      return nil
    }
    return Data(bytes: ptr, count: Int(sqlite3_column_bytes(stmt, 0)))
  }

  func recomputeReactionSummary(targetID: Data) throws {
    guard let db else { throw TestSQLiteError.sqlite(code: SQLITE_MISUSE, message: "closed") }
    var stmt: OpaquePointer?
    let sql = """
    SELECT text FROM messages
    WHERE reaction_target_message_id = ?1 AND status_raw_value IN (2, 3)
    ORDER BY created_at ASC;
    """
    let prep = sqlite3_prepare_v2(db, sql, -1, &stmt, nil)
    guard prep == SQLITE_OK, let stmt else {
      throw TestSQLiteError.sqlite(code: prep, message: String(cString: sqlite3_errmsg(db)))
    }
    defer { sqlite3_finalize(stmt) }
    bindBlob(stmt, 1, targetID)
    var order: [String] = []
    var counts: [String: Int] = [:]
    while sqlite3_step(stmt) == SQLITE_ROW {
      guard sqlite3_column_type(stmt, 0) != SQLITE_NULL,
            let cstr = sqlite3_column_text(stmt, 0) else { continue }
      let text = String(cString: cstr)
      guard let emoji = ReactionParser.parse(text)?.emoji
        ?? ReactionParser.parseDM(text)?.emoji else { continue }
      if counts[emoji] == nil {
        order.append(emoji)
      }
      counts[emoji, default: 0] += 1
    }
    let summary: String? = order.isEmpty
      ? nil
      : order.compactMap { emoji in counts[emoji].map { "\(emoji):\($0)" } }.joined(separator: ",")
    try run("UPDATE messages SET reaction_summary = ?1 WHERE id = ?2;") { updateStmt in
      bindText(updateStmt, 1, summary)
      bindBlob(updateStmt, 2, targetID)
    }
  }

  func ensureRadioExists(radioID: UUID) throws {
    let found = try exists("SELECT 1 FROM radios WHERE radio_id = ?1 LIMIT 1;") { stmt in
      bindBlob(stmt, 1, radioID.ffiBytes)
    }
    guard !found else { return }
    let stubKey = radioID.ffiBytes + Data(repeating: 0xEE, count: 16)
    let sql = """
    INSERT INTO radios (
      device_id, radio_id, public_key, node_name, firmware_version, firmware_version_string,
      manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth,
      spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, ble_pin,
      client_repeat, path_hash_mode, manual_add_contacts, auto_add_config, auto_add_max_hops,
      multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env,
      advert_location_policy, last_connected, last_contact_sync, is_active
    ) VALUES (
      ?1, ?2, ?3, 'Stub', 14, '1.18.0', 'Test', '2026-01-01', 100, 16, 915000, 250000,
      10, 5, 20, 22, 0.0, 0.0, 0, 0, 0, 0, 0, 0, 2, 2, 0, 0, 0, 1700000000.0, 0, 0
    );
    """
    try run(sql) { stmt in
      bindBlob(stmt, 1, UUID().ffiBytes)
      bindBlob(stmt, 2, radioID.ffiBytes)
      bindBlob(stmt, 3, stubKey)
    }
  }
}

private func bindBlob(_ stmt: OpaquePointer, _ index: Int32, _ data: Data?) {
  guard let data else {
    sqlite3_bind_null(stmt, index)
    return
  }
  data.withUnsafeBytes { raw in
    let ptr = raw.baseAddress ?? UnsafeRawPointer(bitPattern: 1)
    sqlite3_bind_blob(stmt, index, ptr, Int32(data.count), sqliteTransient)
  }
}

private func bindText(_ stmt: OpaquePointer, _ index: Int32, _ value: String?) {
  guard let value else {
    sqlite3_bind_null(stmt, index)
    return
  }
  _ = value.withCString { cstr in
    sqlite3_bind_text(stmt, index, cstr, -1, sqliteTransient)
  }
}

private func bindInt(_ stmt: OpaquePointer, _ index: Int32, _ value: Int64?) {
  guard let value else {
    sqlite3_bind_null(stmt, index)
    return
  }
  sqlite3_bind_int64(stmt, index, value)
}

private func bindBool(_ stmt: OpaquePointer, _ index: Int32, _ value: Bool) {
  sqlite3_bind_int64(stmt, index, value ? 1 : 0)
}

private func bindDouble(_ stmt: OpaquePointer, _ index: Int32, _ value: Double?) {
  guard let value else {
    sqlite3_bind_null(stmt, index)
    return
  }
  sqlite3_bind_double(stmt, index, value)
}

private func bindDate(_ stmt: OpaquePointer, _ index: Int32, _ value: Date?) {
  bindDouble(stmt, index, value?.timeIntervalSince1970)
}

extension RustDataStore {
  private func withTestSQLite(_ body: (SQLiteTestConnection) throws -> Void) throws {
    guard let host = attachedHost else { throw TestSQLiteError.hostDetached }
    let path = host.paths.dbDirectory.appendingPathComponent(RustRuntimeHost.sqliteFilePrefix).path
    let conn = try SQLiteTestConnection(path: path)
    TestSQLiteSentinelRegistry.ensureOpen(for: host, path: path)
    try conn.transaction(body)
  }

  func saveDevice(_ dto: DeviceDTO) async throws {
    try withTestSQLite { conn in
      if dto.isActive {
        try conn.run("UPDATE radios SET is_active = 0 WHERE is_active != 0 AND radio_id != ?1;") { stmt in
          bindBlob(stmt, 1, dto.radioID.ffiBytes)
        }
      }
      let sql = """
      INSERT INTO radios (
        device_id, radio_id, public_key, node_name, firmware_version, firmware_version_string,
        manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth,
        spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, ble_pin,
        client_repeat, path_hash_mode, default_flood_scope_name, pre_repeat_frequency,
        pre_repeat_bandwidth, pre_repeat_spreading_factor, pre_repeat_coding_rate,
        manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks,
        telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy,
        last_connected, last_contact_sync, is_active, ocv_preset, applied_radio_preset_id,
        custom_ocv_array_string
      ) VALUES (
        ?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,
        ?21,?22,?23,?24,?25,?26,?27,?28,?29,?30,?31,?32,?33,?34,?35,?36,?37,?38,?39,?40
      )
      ON CONFLICT(radio_id) DO UPDATE SET
        device_id = excluded.device_id,
        public_key = excluded.public_key,
        node_name = excluded.node_name,
        firmware_version = excluded.firmware_version,
        firmware_version_string = excluded.firmware_version_string,
        manufacturer_name = excluded.manufacturer_name,
        build_date = excluded.build_date,
        max_contacts = excluded.max_contacts,
        max_channels = excluded.max_channels,
        frequency = excluded.frequency,
        bandwidth = excluded.bandwidth,
        spreading_factor = excluded.spreading_factor,
        coding_rate = excluded.coding_rate,
        tx_power = excluded.tx_power,
        max_tx_power = excluded.max_tx_power,
        latitude = excluded.latitude,
        longitude = excluded.longitude,
        ble_pin = excluded.ble_pin,
        client_repeat = excluded.client_repeat,
        path_hash_mode = excluded.path_hash_mode,
        default_flood_scope_name = excluded.default_flood_scope_name,
        pre_repeat_frequency = excluded.pre_repeat_frequency,
        pre_repeat_bandwidth = excluded.pre_repeat_bandwidth,
        pre_repeat_spreading_factor = excluded.pre_repeat_spreading_factor,
        pre_repeat_coding_rate = excluded.pre_repeat_coding_rate,
        manual_add_contacts = excluded.manual_add_contacts,
        auto_add_config = excluded.auto_add_config,
        auto_add_max_hops = excluded.auto_add_max_hops,
        multi_acks = excluded.multi_acks,
        telemetry_mode_base = excluded.telemetry_mode_base,
        telemetry_mode_loc = excluded.telemetry_mode_loc,
        telemetry_mode_env = excluded.telemetry_mode_env,
        advert_location_policy = excluded.advert_location_policy,
        last_connected = excluded.last_connected,
        last_contact_sync = excluded.last_contact_sync,
        is_active = excluded.is_active,
        ocv_preset = excluded.ocv_preset,
        applied_radio_preset_id = excluded.applied_radio_preset_id,
        custom_ocv_array_string = excluded.custom_ocv_array_string;
      """
      try conn.run(sql) { stmt in
        bindBlob(stmt, 1, dto.id.ffiBytes)
        bindBlob(stmt, 2, dto.radioID.ffiBytes)
        bindBlob(stmt, 3, dto.publicKey)
        bindText(stmt, 4, dto.nodeName)
        bindInt(stmt, 5, Int64(dto.firmwareVersion))
        bindText(stmt, 6, dto.firmwareVersionString)
        bindText(stmt, 7, dto.manufacturerName)
        bindText(stmt, 8, dto.buildDate)
        bindInt(stmt, 9, Int64(dto.maxContacts))
        bindInt(stmt, 10, Int64(dto.maxChannels))
        bindInt(stmt, 11, Int64(dto.frequency))
        bindInt(stmt, 12, Int64(dto.bandwidth))
        bindInt(stmt, 13, Int64(dto.spreadingFactor))
        bindInt(stmt, 14, Int64(dto.codingRate))
        bindInt(stmt, 15, Int64(dto.txPower))
        bindInt(stmt, 16, Int64(dto.maxTxPower))
        bindDouble(stmt, 17, dto.latitude)
        bindDouble(stmt, 18, dto.longitude)
        bindInt(stmt, 19, Int64(dto.blePin))
        bindBool(stmt, 20, dto.clientRepeat)
        bindInt(stmt, 21, Int64(dto.pathHashMode))
        bindText(stmt, 22, dto.defaultFloodScopeName)
        bindInt(stmt, 23, dto.preRepeatFrequency.map(Int64.init))
        bindInt(stmt, 24, dto.preRepeatBandwidth.map(Int64.init))
        bindInt(stmt, 25, dto.preRepeatSpreadingFactor.map(Int64.init))
        bindInt(stmt, 26, dto.preRepeatCodingRate.map(Int64.init))
        bindBool(stmt, 27, dto.manualAddContacts)
        bindInt(stmt, 28, Int64(dto.autoAddConfig))
        bindInt(stmt, 29, Int64(dto.autoAddMaxHops))
        bindInt(stmt, 30, Int64(dto.multiAcks))
        bindInt(stmt, 31, Int64(dto.telemetryModeBase))
        bindInt(stmt, 32, Int64(dto.telemetryModeLoc))
        bindInt(stmt, 33, Int64(dto.telemetryModeEnv))
        bindInt(stmt, 34, Int64(dto.advertLocationPolicy))
        bindDate(stmt, 35, dto.lastConnected)
        bindInt(stmt, 36, Int64(dto.lastContactSync))
        bindBool(stmt, 37, dto.isActive)
        bindText(stmt, 38, dto.ocvPreset)
        bindText(stmt, 39, dto.appliedRadioPresetID)
        bindText(stmt, 40, dto.customOCVArrayString)
      }
      try conn.run("DELETE FROM radio_endpoints WHERE radio_id = ?1;") { stmt in
        bindBlob(stmt, 1, dto.radioID.ffiBytes)
      }
      for method in ConnectionMethod.canonicalized(dto.connectionMethods) {
        switch method {
        case let .bluetooth(peripheralUUID, displayName):
          try conn.run(
            "INSERT INTO radio_endpoints (radio_id, transport_kind, peripheral_uuid, display_name) VALUES (?1, 'bluetooth', ?2, ?3);"
          ) { stmt in
            bindBlob(stmt, 1, dto.radioID.ffiBytes)
            bindBlob(stmt, 2, peripheralUUID.ffiBytes)
            bindText(stmt, 3, displayName)
          }
        case let .wifi(host, port, displayName):
          try conn.run(
            "INSERT INTO radio_endpoints (radio_id, transport_kind, host, port, display_name) VALUES (?1, 'wifi', ?2, ?3, ?4);"
          ) { stmt in
            bindBlob(stmt, 1, dto.radioID.ffiBytes)
            bindText(stmt, 2, host)
            bindInt(stmt, 3, Int64(port))
            bindText(stmt, 4, displayName)
          }
        }
      }
      try conn.run("DELETE FROM radio_regions WHERE radio_id = ?1;") { stmt in
        bindBlob(stmt, 1, dto.radioID.ffiBytes)
      }
      for region in dto.knownRegions {
        try conn.run("INSERT OR IGNORE INTO radio_regions (radio_id, name) VALUES (?1, ?2);") { stmt in
          bindBlob(stmt, 1, dto.radioID.ffiBytes)
          bindText(stmt, 2, region)
        }
      }
    }
  }

  func saveContact(_ dto: ContactDTO) async throws {
    try withTestSQLite { conn in
      try conn.ensureRadioExists(radioID: dto.radioID)
      let effectiveFlags = dto.isFavorite ? (dto.flags | 0x01) : (dto.flags & ~0x01)
      let sql = """
      INSERT INTO contacts (
        id, radio_id, public_key, name, type_raw_value, flags, out_path_length, out_path,
        last_advert_timestamp, latitude, longitude, last_modified, last_heard_timestamp,
        nickname, is_blocked, is_muted, is_pinned, last_message_date, unread_count,
        unread_mention_count, ocv_preset, custom_ocv_array_string, is_my_node,
        my_node_firmware_version, text_rules_override
      ) VALUES (
        ?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25
      )
      ON CONFLICT(radio_id, public_key) DO UPDATE SET
        name = excluded.name,
        type_raw_value = excluded.type_raw_value,
        flags = excluded.flags,
        out_path_length = excluded.out_path_length,
        out_path = excluded.out_path,
        last_advert_timestamp = excluded.last_advert_timestamp,
        latitude = excluded.latitude,
        longitude = excluded.longitude,
        last_modified = excluded.last_modified,
        last_heard_timestamp = excluded.last_heard_timestamp,
        nickname = excluded.nickname,
        is_blocked = excluded.is_blocked,
        is_muted = excluded.is_muted,
        is_pinned = excluded.is_pinned,
        last_message_date = excluded.last_message_date,
        unread_count = excluded.unread_count,
        unread_mention_count = excluded.unread_mention_count,
        ocv_preset = excluded.ocv_preset,
        custom_ocv_array_string = excluded.custom_ocv_array_string,
        is_my_node = excluded.is_my_node,
        my_node_firmware_version = excluded.my_node_firmware_version,
        text_rules_override = excluded.text_rules_override;
      """
      try conn.run(sql) { stmt in
        bindBlob(stmt, 1, dto.id.ffiBytes)
        bindBlob(stmt, 2, dto.radioID.ffiBytes)
        bindBlob(stmt, 3, dto.publicKey)
        bindText(stmt, 4, dto.name)
        bindInt(stmt, 5, Int64(dto.typeRawValue))
        bindInt(stmt, 6, Int64(effectiveFlags))
        bindInt(stmt, 7, Int64(dto.outPathLength))
        bindBlob(stmt, 8, dto.outPath)
        bindInt(stmt, 9, Int64(dto.lastAdvertTimestamp))
        bindDouble(stmt, 10, dto.latitude)
        bindDouble(stmt, 11, dto.longitude)
        bindInt(stmt, 12, Int64(dto.lastModified))
        bindInt(stmt, 13, Int64(dto.lastHeardTimestamp ?? 0))
        bindText(stmt, 14, dto.nickname)
        bindBool(stmt, 15, dto.isBlocked)
        bindBool(stmt, 16, dto.isMuted)
        bindBool(stmt, 17, dto.isPinned)
        bindDate(stmt, 18, dto.lastMessageDate)
        bindInt(stmt, 19, Int64(dto.unreadCount))
        bindInt(stmt, 20, Int64(dto.unreadMentionCount))
        bindText(stmt, 21, dto.ocvPreset)
        bindText(stmt, 22, dto.customOCVArrayString)
        bindBool(stmt, 23, dto.isMyNode)
        bindText(stmt, 24, dto.myNodeFirmwareVersion)
        bindText(stmt, 25, dto.textRulesOverride == .inherit ? nil : dto.textRulesOverride.rawValue)
      }
      if let avatar = dto.avatarImageData {
        try conn.run(
          "INSERT OR REPLACE INTO contact_avatars (public_key, updated_at, image_data) VALUES (?1, ?2, ?3);"
        ) { stmt in
          bindBlob(stmt, 1, dto.publicKey)
          bindDate(stmt, 2, dto.avatarUpdatedAt ?? Date())
          bindBlob(stmt, 3, avatar)
        }
      }
    }
  }

  @discardableResult
  func saveContact(radioID: UUID, from frame: ContactFrame) async throws -> ContactDTO {
    let existing = try await fetchContact(radioID: radioID, publicKey: frame.publicKey)
    let dto = ContactDTO(
      id: existing?.id ?? UUID(),
      radioID: radioID,
      publicKey: frame.publicKey,
      name: frame.name,
      typeRawValue: frame.type.rawValue,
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
    try withTestSQLite { conn in
      try conn.ensureRadioExists(radioID: dto.radioID)
      let sql = """
      INSERT INTO channels (
        id, radio_id, channel_index, name, secret, is_enabled, last_message_date,
        unread_count, unread_mention_count, notification_level, is_pinned,
        region_scope, flood_scope_mode_raw_value, text_rules_override
      ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14)
      ON CONFLICT(radio_id, channel_index) DO UPDATE SET
        name = excluded.name,
        secret = excluded.secret,
        is_enabled = excluded.is_enabled,
        last_message_date = excluded.last_message_date,
        unread_count = excluded.unread_count,
        unread_mention_count = excluded.unread_mention_count,
        notification_level = excluded.notification_level,
        is_pinned = excluded.is_pinned,
        region_scope = excluded.region_scope,
        flood_scope_mode_raw_value = excluded.flood_scope_mode_raw_value,
        text_rules_override = excluded.text_rules_override;
      """
      try conn.run(sql) { stmt in
        bindBlob(stmt, 1, dto.id.ffiBytes)
        bindBlob(stmt, 2, dto.radioID.ffiBytes)
        bindInt(stmt, 3, Int64(dto.index))
        bindText(stmt, 4, dto.name)
        bindBlob(stmt, 5, dto.secret)
        bindBool(stmt, 6, dto.isEnabled)
        bindDate(stmt, 7, dto.lastMessageDate)
        bindInt(stmt, 8, Int64(dto.unreadCount))
        bindInt(stmt, 9, Int64(dto.unreadMentionCount))
        bindInt(stmt, 10, Int64(dto.notificationLevel.rawValue))
        bindBool(stmt, 11, dto.isPinned)
        bindText(stmt, 12, dto.regionScope)
        bindText(stmt, 13, dto.floodScopeModeRawValue)
        bindText(stmt, 14, dto.textRulesOverride == .inherit ? nil : dto.textRulesOverride.rawValue)
      }
    }
  }

  @discardableResult
  func saveChannel(radioID: UUID, from info: ChannelInfo) async throws -> ChannelDTO {
    let existing = try await fetchChannel(radioID: radioID, index: info.index)
    let dto = ChannelDTO(
      id: existing?.id ?? UUID(),
      radioID: radioID,
      index: info.index,
      name: info.name,
      secret: info.secret,
      isEnabled: !info.name.isEmpty || info.secret.contains { $0 != 0 },
      lastMessageDate: existing?.lastMessageDate,
      unreadCount: existing?.unreadCount ?? 0,
      unreadMentionCount: existing?.unreadMentionCount ?? 0,
      notificationLevel: existing?.notificationLevel ?? .all,
      isPinned: existing?.isPinned ?? false,
      floodScope: existing?.floodScope ?? .inherit
    )
    try await saveChannel(dto)
    return dto
  }

  func deleteChannel(id: UUID) async throws {
    try withTestSQLite { conn in
      try conn.run("DELETE FROM channels WHERE id = ?1;") { stmt in
        bindBlob(stmt, 1, id.ffiBytes)
      }
    }
  }

  @discardableResult
  func batchSaveContacts(radioID: UUID, from frames: [ContactFrame]) async throws -> Int {
    for frame in frames {
      try await saveContact(radioID: radioID, from: frame)
    }
    return frames.count
  }

  func updateConnectionDevice(id: UUID, _ mutate: @Sendable (DeviceDTO) -> DeviceDTO) async throws {
    guard let existing = try await fetchDevice(id: id) else { return }
    try await saveDevice(mutate(existing))
  }

  func saveMessage(_ dto: MessageDTO) async throws {
    try withTestSQLite { conn in
      try conn.ensureRadioExists(radioID: dto.radioID)
      let matchesJSON = try String(decoding: JSONEncoder().encode(dto.regionScopeMatches), as: UTF8.self)
      let sql = """
      INSERT OR REPLACE INTO messages (
        id, radio_id, contact_id, channel_index, text, timestamp, created_at, sort_date,
        direction_raw_value, status_raw_value, text_type_raw_value, ack_code, path_length,
        snr, rssi, path_nodes, sender_key_prefix, sender_node_name, is_read, reply_to_id,
        round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts,
        deduplication_key, link_preview_url, link_preview_title, contains_self_mention,
        mention_seen, failure_seen, timestamp_corrected, sender_timestamp, reaction_summary,
        reaction_target_message_id, reaction_sender_name, route_type_raw_value, region_scope,
        region_scope_matches_json, transport_raw_value
      ) VALUES (
        ?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,
        ?21,?22,?23,?24,?25,?26,?27,?28,?29,?30,?31,?32,?33,?34,?35,?36,?37,?38,?39,?40
      );
      """
      try conn.run(sql) { stmt in
        bindBlob(stmt, 1, dto.id.ffiBytes)
        bindBlob(stmt, 2, dto.radioID.ffiBytes)
        bindBlob(stmt, 3, dto.contactID?.ffiBytes)
        bindInt(stmt, 4, dto.channelIndex.map(Int64.init))
        bindText(stmt, 5, dto.text)
        bindInt(stmt, 6, Int64(dto.timestamp))
        bindDate(stmt, 7, dto.createdAt)
        bindDate(stmt, 8, dto.sortDate)
        bindInt(stmt, 9, Int64(dto.direction.rawValue))
        bindInt(stmt, 10, Int64(dto.status.rawValue))
        bindInt(stmt, 11, Int64(dto.textType.rawValue))
        bindInt(stmt, 12, dto.ackCode.map(Int64.init))
        bindInt(stmt, 13, Int64(dto.pathLength))
        bindDouble(stmt, 14, dto.snr)
        bindInt(stmt, 15, dto.rssi.map(Int64.init))
        bindBlob(stmt, 16, dto.pathNodes)
        bindBlob(stmt, 17, dto.senderKeyPrefix)
        bindText(stmt, 18, dto.senderNodeName)
        bindBool(stmt, 19, dto.isRead)
        bindBlob(stmt, 20, dto.replyToID?.ffiBytes)
        bindInt(stmt, 21, dto.roundTripTime.map(Int64.init))
        bindInt(stmt, 22, Int64(dto.heardRepeats))
        bindInt(stmt, 23, Int64(dto.sendCount))
        bindInt(stmt, 24, Int64(dto.retryAttempt))
        bindInt(stmt, 25, Int64(dto.maxRetryAttempts))
        bindText(stmt, 26, dto.deduplicationKey)
        bindText(stmt, 27, dto.linkPreviewURL)
        bindText(stmt, 28, dto.linkPreviewTitle)
        bindBool(stmt, 29, dto.containsSelfMention)
        bindBool(stmt, 30, dto.mentionSeen)
        bindBool(stmt, 31, dto.failureSeen)
        bindBool(stmt, 32, dto.timestampCorrected)
        bindInt(stmt, 33, dto.senderTimestamp.map(Int64.init))
        bindText(stmt, 34, dto.reactionSummary)
        bindBlob(stmt, 35, dto.reactionTargetMessageID?.ffiBytes)
        bindText(stmt, 36, dto.reactionSenderName)
        bindInt(stmt, 37, dto.routeType.map { Int64($0.rawValue) })
        bindText(stmt, 38, dto.regionScope)
        bindText(stmt, 39, matchesJSON)
        bindInt(stmt, 40, Int64(dto.transportRawValue ?? (dto.isDatagramMCOImage ? 1 : dto.isDatagramMeshSeq ? 2 : 0)))
      }
      if let targetID = dto.reactionTargetMessageID {
        try conn.recomputeReactionSummary(targetID: targetID.ffiBytes)
      }
    }
  }

  func updateMessageStatus(id: UUID, status: MessageStatus) async throws {
    try withTestSQLite { conn in
      try conn.run("UPDATE messages SET status_raw_value = ?1 WHERE id = ?2;") { stmt in
        bindInt(stmt, 1, Int64(status.rawValue))
        bindBlob(stmt, 2, id.ffiBytes)
      }
      if let targetID = try conn.queryTargetIDForReaction(messageID: id.ffiBytes) {
        try conn.recomputeReactionSummary(targetID: targetID)
      }
    }
  }

  func deleteRemoteNodeSession(id: UUID) async throws {
    try withTestSQLite { conn in
      try conn.run("DELETE FROM remote_node_sessions WHERE id = ?1;") { stmt in
        bindBlob(stmt, 1, id.ffiBytes)
      }
    }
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
      typeRawValue: frame.type.rawValue,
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

  func saveMessageRepeat(_ dto: MessageRepeatDTO) async throws {
    try withTestSQLite { conn in
      let sql = """
      INSERT OR REPLACE INTO message_repeats (
        id, message_id, received_at, path_nodes, path_length, snr, rssi, rx_log_entry_id
      ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8);
      """
      try conn.run(sql) { stmt in
        bindBlob(stmt, 1, dto.id.ffiBytes)
        bindBlob(stmt, 2, dto.messageID.ffiBytes)
        bindDate(stmt, 3, dto.receivedAt)
        bindBlob(stmt, 4, dto.pathNodes)
        bindInt(stmt, 5, Int64(dto.pathLength))
        bindDouble(stmt, 6, dto.snr)
        bindInt(stmt, 7, dto.rssi.map(Int64.init))
        bindBlob(stmt, 8, dto.rxLogEntryID?.ffiBytes)
      }
    }
  }

  func saveReaction(_ dto: ReactionDTO) async throws {
    try withTestSQLite { conn in
      try conn.ensureRadioExists(radioID: dto.radioID)
      let sql = """
      INSERT OR REPLACE INTO reactions (
        id, message_id, emoji, sender_name, message_hash, raw_text, received_at,
        channel_index, contact_id, radio_id
      ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10);
      """
      try conn.run(sql) { stmt in
        bindBlob(stmt, 1, dto.id.ffiBytes)
        bindBlob(stmt, 2, dto.messageID.ffiBytes)
        bindText(stmt, 3, dto.emoji)
        bindText(stmt, 4, dto.senderName)
        bindText(stmt, 5, dto.messageHash)
        bindText(stmt, 6, dto.rawText)
        bindDate(stmt, 7, dto.receivedAt)
        bindInt(stmt, 8, dto.channelIndex.map(Int64.init))
        bindBlob(stmt, 9, dto.contactID?.ffiBytes)
        bindBlob(stmt, 10, dto.radioID.ffiBytes)
      }
    }
  }

  func saveRemoteNodeSessionDTO(_ dto: RemoteNodeSessionDTO) async throws {
    try withTestSQLite { conn in
      try conn.ensureRadioExists(radioID: dto.radioID)
      let sql = """
      INSERT INTO remote_node_sessions (
        id, radio_id, public_key, name, role_raw_value, latitude, longitude,
        permission_level_raw_value, last_connected_date, last_battery_millivolts,
        last_uptime_seconds, last_noise_floor, unread_count, notification_level,
        is_pinned, last_rx_airtime_seconds, neighbor_count, last_sync_timestamp,
        last_message_date, text_rules_override
      ) VALUES (
        ?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20
      )
      ON CONFLICT(radio_id, public_key) DO UPDATE SET
        name = excluded.name,
        role_raw_value = excluded.role_raw_value,
        latitude = excluded.latitude,
        longitude = excluded.longitude,
        permission_level_raw_value = excluded.permission_level_raw_value,
        last_connected_date = excluded.last_connected_date,
        last_battery_millivolts = excluded.last_battery_millivolts,
        last_uptime_seconds = excluded.last_uptime_seconds,
        last_noise_floor = excluded.last_noise_floor,
        unread_count = excluded.unread_count,
        notification_level = excluded.notification_level,
        is_pinned = excluded.is_pinned,
        last_rx_airtime_seconds = excluded.last_rx_airtime_seconds,
        neighbor_count = excluded.neighbor_count,
        last_sync_timestamp = excluded.last_sync_timestamp,
        last_message_date = excluded.last_message_date,
        text_rules_override = excluded.text_rules_override;
      """
      try conn.run(sql) { stmt in
        bindBlob(stmt, 1, dto.id.ffiBytes)
        bindBlob(stmt, 2, dto.radioID.ffiBytes)
        bindBlob(stmt, 3, dto.publicKey)
        bindText(stmt, 4, dto.name)
        bindInt(stmt, 5, Int64(dto.role.rawValue))
        bindDouble(stmt, 6, dto.latitude)
        bindDouble(stmt, 7, dto.longitude)
        bindInt(stmt, 8, Int64(dto.permissionLevel.rawValue))
        bindDate(stmt, 9, dto.lastConnectedDate)
        bindInt(stmt, 10, dto.lastBatteryMillivolts.map(Int64.init))
        bindInt(stmt, 11, dto.lastUptimeSeconds.map(Int64.init))
        bindInt(stmt, 12, dto.lastNoiseFloor.map(Int64.init))
        bindInt(stmt, 13, Int64(dto.unreadCount))
        bindInt(stmt, 14, Int64(dto.notificationLevel.rawValue))
        bindBool(stmt, 15, dto.isPinned)
        bindInt(stmt, 16, dto.lastRxAirtimeSeconds.map(Int64.init))
        bindInt(stmt, 17, Int64(dto.neighborCount))
        bindInt(stmt, 18, Int64(dto.lastSyncTimestamp))
        bindDate(stmt, 19, dto.lastMessageDate)
        bindText(stmt, 20, dto.textRulesOverride == .inherit ? nil : dto.textRulesOverride.rawValue)
      }
    }
  }

  func saveRoomMessage(_ dto: RoomMessageDTO) async throws {
    try withTestSQLite { conn in
      let sql = """
      INSERT OR REPLACE INTO room_messages (
        id, session_id, author_key_prefix, author_name, text, timestamp, created_at,
        is_from_self, deduplication_key, status_raw_value, ack_code, round_trip_time,
        retry_attempt, max_retry_attempts, failure_seen
      ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15);
      """
      try conn.run(sql) { stmt in
        bindBlob(stmt, 1, dto.id.ffiBytes)
        bindBlob(stmt, 2, dto.sessionID.ffiBytes)
        bindBlob(stmt, 3, dto.authorKeyPrefix)
        bindText(stmt, 4, dto.authorName)
        bindText(stmt, 5, dto.text)
        bindInt(stmt, 6, Int64(dto.timestamp))
        bindDate(stmt, 7, dto.createdAt)
        bindBool(stmt, 8, dto.isFromSelf)
        bindText(stmt, 9, dto.deduplicationKey)
        bindInt(stmt, 10, Int64(dto.statusRawValue))
        bindInt(stmt, 11, dto.ackCode.map(Int64.init))
        bindInt(stmt, 12, dto.roundTripTime.map(Int64.init))
        bindInt(stmt, 13, Int64(dto.retryAttempt))
        bindInt(stmt, 14, Int64(dto.maxRetryAttempts))
        bindBool(stmt, 15, dto.failureSeen)
      }
    }
  }

  func upsertPendingSend(_ dto: PendingSendDTO) async throws {
    try withTestSQLite { conn in
      try conn.ensureRadioExists(radioID: dto.radioID)
      let ackBlob: Data? = dto.ackCodes.map { codes in
        codes.reduce(into: Data()) { $0.append($1) }
      }
      let sql = """
      INSERT OR REPLACE INTO pending_sends (
        id, radio_id, message_id, kind_raw_value, contact_id, channel_index, is_resend,
        is_single_attempt, message_text, message_timestamp, local_node_name, sequence,
        enqueued_at, attempt_count, next_wire_attempt, ack_codes, ack_sent_at, ack_deadline
      ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18);
      """
      try conn.run(sql) { stmt in
        bindBlob(stmt, 1, dto.id.ffiBytes)
        bindBlob(stmt, 2, dto.radioID.ffiBytes)
        bindBlob(stmt, 3, dto.messageID.ffiBytes)
        bindInt(stmt, 4, Int64(dto.kind.rawValue))
        bindBlob(stmt, 5, dto.contactID?.ffiBytes)
        bindInt(stmt, 6, dto.channelIndex.map(Int64.init))
        bindBool(stmt, 7, dto.isResend)
        bindBool(stmt, 8, dto.isSingleAttempt)
        bindText(stmt, 9, dto.messageText)
        bindInt(stmt, 10, Int64(dto.messageTimestamp))
        bindText(stmt, 11, dto.localNodeName)
        bindInt(stmt, 12, Int64(dto.sequence))
        bindDate(stmt, 13, dto.enqueuedAt)
        bindInt(stmt, 14, dto.attemptCount.map(Int64.init))
        bindInt(stmt, 15, Int64(dto.nextWireAttempt))
        bindBlob(stmt, 16, ackBlob)
        bindDate(stmt, 17, dto.ackSentAt)
        bindDate(stmt, 18, dto.ackDeadline)
      }
    }
  }

  func saveDiscoveredNode(_ dto: DiscoveredNodeDTO) async throws {
    try withTestSQLite { conn in
      try conn.ensureRadioExists(radioID: dto.radioID)
      let sql = """
      INSERT OR REPLACE INTO discovered_nodes (
        id, radio_id, public_key, name, type_raw_value, last_heard, last_advert_timestamp,
        latitude, longitude, out_path_length, out_path, inbound_hop_count,
        inbound_hop_advert_timestamp
      ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13);
      """
      try conn.run(sql) { stmt in
        bindBlob(stmt, 1, dto.id.ffiBytes)
        bindBlob(stmt, 2, dto.radioID.ffiBytes)
        bindBlob(stmt, 3, dto.publicKey)
        bindText(stmt, 4, dto.name)
        bindInt(stmt, 5, Int64(dto.typeRawValue))
        bindDate(stmt, 6, dto.lastHeard)
        bindInt(stmt, 7, Int64(dto.lastAdvertTimestamp))
        bindDouble(stmt, 8, dto.latitude)
        bindDouble(stmt, 9, dto.longitude)
        bindInt(stmt, 10, Int64(dto.outPathLength))
        bindBlob(stmt, 11, dto.outPath)
        bindInt(stmt, 12, dto.inboundHopCount.map(Int64.init))
        bindInt(stmt, 13, dto.inboundHopAdvertTimestamp.map(Int64.init))
      }
    }
  }

  func saveNodeStatusSnapshot(_ dto: NodeStatusSnapshotDTO) async throws {
    try withTestSQLite { conn in
      if let selfRadioID = dto.selfRadioID {
        try conn.ensureRadioExists(radioID: selfRadioID)
      }
      let encoder = JSONEncoder()
      let neighborsJSON = try dto.neighborSnapshots.map {
        try String(decoding: encoder.encode($0), as: UTF8.self)
      }
      let telemetryJSON = try dto.telemetryEntries.map {
        try String(decoding: encoder.encode($0), as: UTF8.self)
      }
      let sql = """
      INSERT OR REPLACE INTO node_status_snapshots (
        id, timestamp, node_public_key, self_radio_id, battery_millivolts, last_snr,
        last_rssi, noise_floor, uptime_seconds, rx_airtime_seconds, packets_sent,
        packets_received, receive_errors, sent_direct, sent_flood, received_direct,
        received_flood, direct_duplicates, flood_duplicates, posted_count, post_push_count,
        neighbor_snapshots_json, telemetry_entries_json, latitude, longitude, altitude
      ) VALUES (
        ?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26
      );
      """
      try conn.run(sql) { stmt in
        bindBlob(stmt, 1, dto.id.ffiBytes)
        bindDate(stmt, 2, dto.timestamp)
        bindBlob(stmt, 3, dto.nodePublicKey)
        bindBlob(stmt, 4, dto.selfRadioID?.ffiBytes)
        bindInt(stmt, 5, dto.batteryMillivolts.map(Int64.init))
        bindDouble(stmt, 6, dto.lastSNR)
        bindInt(stmt, 7, dto.lastRSSI.map(Int64.init))
        bindInt(stmt, 8, dto.noiseFloor.map(Int64.init))
        bindInt(stmt, 9, dto.uptimeSeconds.map(Int64.init))
        bindInt(stmt, 10, dto.rxAirtimeSeconds.map(Int64.init))
        bindInt(stmt, 11, dto.packetsSent.map(Int64.init))
        bindInt(stmt, 12, dto.packetsReceived.map(Int64.init))
        bindInt(stmt, 13, dto.receiveErrors.map(Int64.init))
        bindInt(stmt, 14, dto.sentDirect.map(Int64.init))
        bindInt(stmt, 15, dto.sentFlood.map(Int64.init))
        bindInt(stmt, 16, dto.receivedDirect.map(Int64.init))
        bindInt(stmt, 17, dto.receivedFlood.map(Int64.init))
        bindInt(stmt, 18, dto.directDuplicates.map(Int64.init))
        bindInt(stmt, 19, dto.floodDuplicates.map(Int64.init))
        bindInt(stmt, 20, dto.postedCount.map(Int64.init))
        bindInt(stmt, 21, dto.postPushCount.map(Int64.init))
        bindText(stmt, 22, neighborsJSON)
        bindText(stmt, 23, telemetryJSON)
        bindDouble(stmt, 24, dto.latitude)
        bindDouble(stmt, 25, dto.longitude)
        bindDouble(stmt, 26, dto.altitude)
      }
    }
  }

  func saveRxLogEntry(_ dto: RxLogEntryDTO) async throws {
    try withTestSQLite { conn in
      try conn.ensureRadioExists(radioID: dto.radioID)
      let matchesJSON = try String(decoding: JSONEncoder().encode(dto.regionScopeMatches), as: UTF8.self)
      let sql = """
      INSERT OR REPLACE INTO rx_log_entries (
        id, radio_id, received_at, snr, rssi, route_type, payload_type, payload_version,
        transport_code, path_length, path_nodes, packet_payload, raw_payload, packet_hash,
        channel_index, channel_name, decrypt_status, from_contact_name, to_contact_name,
        sender_timestamp, region_scope, region_scope_matches_json, payload_type_bits,
        decoded_text, datagram_data_type, datagram_data
      ) VALUES (
        ?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26
      );
      """
      try conn.run(sql) { stmt in
        bindBlob(stmt, 1, dto.id.ffiBytes)
        bindBlob(stmt, 2, dto.radioID.ffiBytes)
        bindDate(stmt, 3, dto.receivedAt)
        bindDouble(stmt, 4, dto.snr)
        bindInt(stmt, 5, dto.rssi.map(Int64.init))
        bindInt(stmt, 6, Int64(dto.routeType.rawValue))
        bindInt(stmt, 7, Int64(dto.payloadType.rawValue))
        bindInt(stmt, 8, Int64(dto.payloadVersion))
        bindBlob(stmt, 9, dto.transportCode)
        bindInt(stmt, 10, Int64(dto.pathLength))
        bindBlob(stmt, 11, dto.pathNodes)
        bindBlob(stmt, 12, dto.packetPayload)
        bindBlob(stmt, 13, dto.rawPayload)
        bindText(stmt, 14, dto.packetHash)
        bindInt(stmt, 15, dto.channelIndex.map(Int64.init))
        bindText(stmt, 16, dto.channelName)
        bindInt(stmt, 17, Int64(dto.decryptStatus.rawValue))
        bindText(stmt, 18, dto.fromContactName)
        bindText(stmt, 19, dto.toContactName)
        bindInt(stmt, 20, dto.senderTimestamp.map(Int64.init))
        bindText(stmt, 21, dto.regionScope)
        bindText(stmt, 22, matchesJSON)
        bindInt(stmt, 23, Int64(dto.payloadTypeBits))
        bindText(stmt, 24, dto.decodedText)
        bindInt(stmt, 25, dto.datagramDataType.map(Int64.init))
        bindBlob(stmt, 26, dto.datagramData)
      }
    }
  }

  @discardableResult
  func updateWatchlistMembership(
    contactID: UUID,
    radioID: UUID,
    isMember: Bool
  ) async throws -> ContactDTO {
    if !isMember {
      try await removeContactFromWatchlist(radioID: radioID, contactID: contactID)
      guard let updated = try await fetchContact(id: contactID) else {
        throw ContactServiceError.contactNotFound
      }
      return updated
    }
    guard let existing = try await fetchContact(id: contactID), existing.radioID == radioID else {
      throw ContactServiceError.contactNotFound
    }
    let updated = existing.with(isMyNode: true).with(isFavorite: true)
    try await saveContact(updated)
    return updated
  }

  func saveWatchlistFailure(
    radioID: UUID,
    contactID: UUID,
    kind: RustWatchlistFailure.Kind,
    failedAt: Date
  ) async throws {
    try withTestSQLite { conn in
      try conn.ensureRadioExists(radioID: radioID)
      let kindCode: Int64 = switch kind {
      case .noReply: 0
      case .deviceLocked: 1
      case .other: 2
      }
      try conn.run(
        "INSERT OR REPLACE INTO watchlist_failures (radio_id, contact_id, kind, failed_at_secs) VALUES (?1, ?2, ?3, ?4);"
      ) { stmt in
        bindBlob(stmt, 1, radioID.ffiBytes)
        bindBlob(stmt, 2, contactID.ffiBytes)
        bindInt(stmt, 3, kindCode)
        bindInt(stmt, 4, Int64(max(0, failedAt.timeIntervalSince1970)))
      }
    }
  }

  func fetchPendingSends(radioID: UUID) async throws -> [PendingSendDTO] {
    try fetchPendingSends(whereClause: "WHERE radio_id = ?1") { stmt in
      bindBlob(stmt, 1, radioID.ffiBytes)
    }
  }

  func fetchPendingSendsForMessage(messageID: UUID) async throws -> [PendingSendDTO] {
    try fetchPendingSends(whereClause: "WHERE message_id = ?1") { stmt in
      bindBlob(stmt, 1, messageID.ffiBytes)
    }
  }

  private func fetchPendingSends(
    whereClause: String,
    bind: (OpaquePointer) -> Void
  ) throws -> [PendingSendDTO] {
    guard let host = attachedHost else { throw TestSQLiteError.hostDetached }
    let path = host.paths.dbDirectory.appendingPathComponent(RustRuntimeHost.sqliteFilePrefix).path
    let flags = SQLITE_OPEN_READONLY | SQLITE_OPEN_FULLMUTEX
    var db: OpaquePointer?
    let rc = sqlite3_open_v2(path, &db, flags, nil)
    guard rc == SQLITE_OK, let db else {
      if let db { sqlite3_close(db) }
      throw TestSQLiteError.sqlite(code: rc, message: "open readonly failed")
    }
    defer { sqlite3_close(db) }
    sqlite3_busy_timeout(db, 5000)
    TestSQLiteSentinelRegistry.ensureOpen(for: host, path: path)

    let sql = """
    SELECT id, radio_id, message_id, kind_raw_value, contact_id, channel_index, is_resend,
           is_single_attempt, message_text, message_timestamp, local_node_name, sequence,
           enqueued_at, attempt_count, next_wire_attempt
    FROM pending_sends
    \(whereClause)
    ORDER BY sequence ASC;
    """
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK, let stmt else {
      throw TestSQLiteError.sqlite(code: sqlite3_errcode(db), message: String(cString: sqlite3_errmsg(db)))
    }
    defer { sqlite3_finalize(stmt) }
    bind(stmt)

    var results: [PendingSendDTO] = []
    while sqlite3_step(stmt) == SQLITE_ROW {
      func readBlob(_ col: Int32) -> Data? {
        guard sqlite3_column_type(stmt, col) != SQLITE_NULL,
              let ptr = sqlite3_column_blob(stmt, col) else { return nil }
        return Data(bytes: ptr, count: Int(sqlite3_column_bytes(stmt, col)))
      }
      func readText(_ col: Int32) -> String? {
        guard sqlite3_column_type(stmt, col) != SQLITE_NULL,
              let cstr = sqlite3_column_text(stmt, col) else { return nil }
        return String(cString: cstr)
      }
      guard let id = readBlob(0).flatMap(UUID.init(ffiBytes:)),
            let rid = readBlob(1).flatMap(UUID.init(ffiBytes:)),
            let messageID = readBlob(2).flatMap(UUID.init(ffiBytes:)),
            let kind = PendingSendKind(rawValue: Int(sqlite3_column_int64(stmt, 3))),
            let text = readText(8) else { continue }
      let contactID = readBlob(4).flatMap(UUID.init(ffiBytes:))
      let channelIndex: UInt8? = sqlite3_column_type(stmt, 5) == SQLITE_NULL
        ? nil
        : UInt8(clamping: sqlite3_column_int64(stmt, 5))
      let attemptCount: Int? = sqlite3_column_type(stmt, 13) == SQLITE_NULL
        ? nil
        : Int(sqlite3_column_int64(stmt, 13))
      results.append(PendingSendDTO(
        id: id,
        radioID: rid,
        messageID: messageID,
        kind: kind,
        contactID: contactID,
        channelIndex: channelIndex,
        isResend: sqlite3_column_int64(stmt, 6) != 0,
        messageText: text,
        messageTimestamp: UInt32(clamping: sqlite3_column_int64(stmt, 9)),
        localNodeName: readText(10),
        sequence: Int(sqlite3_column_int64(stmt, 11)),
        enqueuedAt: Date(timeIntervalSince1970: sqlite3_column_double(stmt, 12)),
        attemptCount: attemptCount,
        nextWireAttempt: UInt8(clamping: sqlite3_column_int64(stmt, 14)),
        isSingleAttempt: sqlite3_column_int64(stmt, 7) != 0
      ))
    }
    return results
  }
}
