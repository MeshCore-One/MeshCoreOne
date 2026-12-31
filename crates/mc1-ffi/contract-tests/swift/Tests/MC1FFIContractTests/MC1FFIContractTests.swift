import Foundation
import MC1FFIBindings
import Testing

private final class NoopSecretStore: FfiSecretStore, @unchecked Sendable {
  func loadSecret(scope _: SecretScope, publicKey _: PublicKey) -> FfiSecretLoadResult { .notFound }
  func saveSecret(scope _: SecretScope, publicKey _: PublicKey, secretUtf8 _: Data) -> FfiSecretWriteResult { .ok }
  func deleteSecret(scope _: SecretScope, publicKey _: PublicKey) -> FfiSecretWriteResult { .ok }
}

private final class ScopedSecretStore: FfiSecretStore, @unchecked Sendable {
  private let lock = NSLock()
  private var entries: [String: Data] = [:]

  private func key(_ scope: SecretScope, _ publicKey: PublicKey) -> String {
    "\(scope)-\(publicKey.hexString)"
  }

  func loadSecret(scope: SecretScope, publicKey: PublicKey) -> FfiSecretLoadResult {
    lock.lock()
    defer { lock.unlock() }
    if let data = entries[key(scope, publicKey)] {
      return .found(secretUtf8: data)
    }
    return .notFound
  }

  func saveSecret(scope: SecretScope, publicKey: PublicKey, secretUtf8: Data) -> FfiSecretWriteResult {
    lock.lock()
    defer { lock.unlock() }
    entries[key(scope, publicKey)] = secretUtf8
    return .ok
  }

  func deleteSecret(scope: SecretScope, publicKey: PublicKey) -> FfiSecretWriteResult {
    lock.lock()
    defer { lock.unlock() }
    entries.removeValue(forKey: key(scope, publicKey))
    return .ok
  }

  func string(scope: SecretScope, publicKey: PublicKey) -> String? {
    lock.lock()
    defer { lock.unlock() }
    return entries[key(scope, publicKey)].flatMap { String(data: $0, encoding: .utf8) }
  }
}

private final class RecordingObserver: Mc1EventObserver, @unchecked Sendable {
  private let condition = NSCondition()
  private var transport: [TransportDirective] = []
  private var events: [PushEvent] = []
  private var rxPulses: [FfiRxPacketPulse] = []
  private var rxLogEntries: [RxLogEntryDto] = []
  private var dirtyScopes: [UInt8] = []
  private var batches: [FfiEventBatch] = []

  func onEvents(batch: FfiEventBatch) {
    condition.lock()
    transport.append(contentsOf: batch.transportControl)
    events.append(contentsOf: batch.events)
    rxPulses.append(contentsOf: batch.rxPulses)
    rxLogEntries.append(contentsOf: batch.rxLogEntries)
    let unionDirty = batch.scopedInvalidations.reduce(batch.droppedDirtyScopesBits) {
      $0 | $1.dirtyScopesBits
    }
    if unionDirty != 0 { dirtyScopes.append(unionDirty) }
    batches.append(batch)
    condition.broadcast()
    condition.unlock()
  }

  func waitBatch(timeout: TimeInterval = 5.0, matching predicate: (FfiEventBatch) -> Bool) -> FfiEventBatch? {
    let deadline = Date().addingTimeInterval(timeout)
    condition.lock()
    defer { condition.unlock() }
    while true {
      if let idx = batches.firstIndex(where: predicate) { return batches.remove(at: idx) }
      if !condition.wait(until: deadline) { return batches.firstIndex(where: predicate).map { batches.remove(at: $0) } }
    }
  }

  func waitRxPulse(timeout: TimeInterval = 5.0) -> FfiRxPacketPulse? {
    let deadline = Date().addingTimeInterval(timeout)
    condition.lock()
    defer { condition.unlock() }
    while true {
      if !rxPulses.isEmpty { return rxPulses.removeFirst() }
      if !condition.wait(until: deadline) { return rxPulses.isEmpty ? nil : rxPulses.removeFirst() }
    }
  }

  func waitRxLogEntry(timeout: TimeInterval = 5.0) -> RxLogEntryDto? {
    let deadline = Date().addingTimeInterval(timeout)
    condition.lock()
    defer { condition.unlock() }
    while true {
      if !rxLogEntries.isEmpty { return rxLogEntries.removeFirst() }
      if !condition.wait(until: deadline) { return rxLogEntries.isEmpty ? nil : rxLogEntries.removeFirst() }
    }
  }

  func snapshotRxLogEntriesCount() -> Int {
    condition.lock()
    defer { condition.unlock() }
    return rxLogEntries.count
  }

  func snapshotDirtyScopes() -> [UInt8] {
    condition.lock()
    defer { condition.unlock() }
    return dirtyScopes
  }

  func waitTransport(timeout: TimeInterval = 5.0, matching predicate: (TransportDirective) -> Bool) -> TransportDirective? {
    let deadline = Date().addingTimeInterval(timeout)
    condition.lock()
    defer { condition.unlock() }
    while true {
      if let idx = transport.firstIndex(where: predicate) { return transport.remove(at: idx) }
      if !condition.wait(until: deadline) { return transport.firstIndex(where: predicate).map { transport.remove(at: $0) } }
    }
  }

  func waitFor(timeout: TimeInterval = 5.0, matching predicate: (PushEvent) -> Bool) -> PushEvent? {
    let deadline = Date().addingTimeInterval(timeout)
    condition.lock()
    defer { condition.unlock() }
    while true {
      if let idx = events.firstIndex(where: predicate) { return events.remove(at: idx) }
      if !condition.wait(until: deadline) { return events.firstIndex(where: predicate).map { events.remove(at: $0) } }
    }
  }

  func waitDirtyScopes(timeout: TimeInterval = 5.0, matching predicate: (UInt8) -> Bool) -> UInt8? {
    let deadline = Date().addingTimeInterval(timeout)
    condition.lock()
    defer { condition.unlock() }
    while true {
      if let idx = dirtyScopes.firstIndex(where: predicate) { return dirtyScopes.remove(at: idx) }
      if !condition.wait(until: deadline) { return dirtyScopes.firstIndex(where: predicate).map { dirtyScopes.remove(at: $0) } }
    }
  }

  func drainAll() {
    condition.lock()
    transport.removeAll()
    events.removeAll()
    rxPulses.removeAll()
    rxLogEntries.removeAll()
    dirtyScopes.removeAll()
    batches.removeAll()
    condition.unlock()
  }
}

private func withTempDirs(_ body: (URL, String, String) async throws -> Void) async throws {
  let url = FileManager.default.temporaryDirectory.appendingPathComponent("mc1-ffi-swift-\(UUID().uuidString)", isDirectory: true)
  try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
  defer { try? FileManager.default.removeItem(at: url) }
  try await body(url, url.appendingPathComponent("db").path, url.appendingPathComponent("staging").path)
}

private func leBytes(_ v: some FixedWidthInteger) -> Data {
  var x = v.littleEndian
  return withUnsafeBytes(of: &x) { Data($0) }
}

private func padded(_ s: String, _ len: Int) -> Data {
  let raw = Data(s.utf8).prefix(len)
  return raw + Data(repeating: 0, count: len - raw.count)
}

private func jsonBytes(_ data: Data) -> String {
  "[" + data.map { String($0) }.joined(separator: ",") + "]"
}

private func hexLower(_ data: Data) -> String {
  data.map { String(format: "%02x", $0) }.joined()
}

private let pubSecret = Data([0x8B, 0x33, 0x87, 0xE9, 0xC5, 0xCD, 0xEA, 0x6A, 0xC9, 0xE5, 0xED, 0xBA, 0xA1, 0x15, 0xCD, 0x72])

private func selfInfoFrame(publicKey: Data, name: String) -> Data {
  Data([0x05, 0x01, 20, 22]) + publicKey + Data(repeating: 0, count: 12) +
    leBytes(UInt32(915_000)) + leBytes(UInt32(250_000)) + Data([10, 5]) + Data(name.utf8)
}

private func deviceInfoFrame(maxChannels: UInt8, firmwareVersion: UInt8 = 10) -> Data {
  Data([0x0D, firmwareVersion, 50, maxChannels]) + leBytes(UInt32(123_456)) +
    padded("2026-01-01", 12) + padded("SwiftTestRadio", 40) + padded("1.11.0", 20)
}

private func channelInfoFrame(index: UInt8, name: String, secret: Data) -> Data {
  Data([0x12, index]) + padded(name, 32) + secret
}

private func connectHandshake(
  runtime: Mc1Runtime, observer: RecordingObserver, transportId: Data, publicKey: Data, nodeName: String, firmwareVersion: UInt8 = 10
) throws -> (generation: UInt64, radioId: RadioId) {
  var mono: UInt64 = 1000
  let unix: UInt32 = 1_700_000_000
  _ = try runtime.transportConnected(
    endpoint: .bluetooth(address: .coreBluetoothUuid(transportId), displayName: nodeName),
    utcOffsetSecs: nil, monotonicMs: mono, unixSecs: unix
  )
  var readyGen: UInt64?, readyRadio: RadioId?, syncDone = false, clockDone = false
  while !(readyGen != nil && syncDone && clockDone) {
    if case let .sendFrame(generation: gen, writeId: writeId, bytes: bytes) = observer.waitTransport(timeout: 0.05, matching: {
      if case .sendFrame = $0 { true } else { false }
    }) {
      mono += 10
      try runtime.writeCompleted(generation: gen, writeId: writeId, outcome: .acked, clock: EngineClock(monotonic: mono, unix: unix))
      guard let cmd = bytes.first else { continue }
      let replies: [Data]
      switch cmd {
      case 0x01: replies = [selfInfoFrame(publicKey: publicKey, name: nodeName)]
      case 0x16: replies = [deviceInfoFrame(maxChannels: 4, firmwareVersion: firmwareVersion)]
      case 0x05: clockDone = true; replies = [Data([0x09]) + leBytes(unix)]
      case 0x3B: replies = [Data([0x19, 0x00, 0x00])]
      case 0x17: replies = [Data([0x0F])]
      case 0x04: replies = [Data([0x02, 0, 0, 0, 0]), Data([0x04]) + leBytes(unix)]
      case 0x1F:
        let idx = bytes.count > 1 ? bytes[1] : 0
        replies = [idx == 0 ? channelInfoFrame(index: 0, name: "Public", secret: pubSecret) : channelInfoFrame(index: idx, name: "", secret: Data(repeating: 0, count: 16))]
      case 0x0A: replies = [Data([0x0A])]
      default: replies = [Data([0x00])]
      }
      for reply in replies {
        mono += 10
        try runtime.inboundFrame(generation: gen, bytes: reply, clock: EngineClock(monotonic: mono, unix: unix))
      }
      continue
    }
    guard let ev = observer.waitFor(timeout: 0.05, matching: { event in
      switch event {
      case .syncCompleted: true
      case .connectionStateChanged(.ready): true
      default: false
      }
    }) else { continue }
    switch ev {
    case let .connectionStateChanged(.ready(generation: gen, radioId: rid, publicKey: _, endpoint: _, capabilities: caps)):
      #expect(caps.firmwareVersion == firmwareVersion)
      #expect(caps.manufacturerName == "SwiftTestRadio")
      readyGen = gen; readyRadio = rid
    case .syncCompleted: syncDone = true
    default: break
    }
  }
  return try (#require(readyGen), #require(readyRadio))
}

private func deviceMigrationJson(radioId: Data) -> String {
  """
  [{
    "id":\(jsonBytes(Data(repeating: 0x01, count: 16))),
    "radio_id":\(jsonBytes(radioId)),
    "public_key":\(jsonBytes(Data(repeating: 0xAA, count: 32))),
    "node_name":"SwiftNode",
    "firmware_version":10,
    "firmware_version_string":"1.11.0",
    "manufacturer_name":"MC",
    "build_date":"2026-01-01",
    "max_contacts":100,
    "max_channels":8,
    "frequency":915000,
    "bandwidth":250000,
    "spreading_factor":10,
    "coding_rate":5,
    "tx_power":20,
    "max_tx_power":22,
    "latitude":0.0,
    "longitude":0.0,
    "ble_pin":123456,
    "client_repeat":false,
    "path_hash_mode":0,
    "default_flood_scope_name":null,
    "pre_repeat_frequency":null,
    "pre_repeat_bandwidth":null,
    "pre_repeat_spreading_factor":null,
    "pre_repeat_coding_rate":null,
    "manual_add_contacts":false,
    "auto_add_config":0,
    "auto_add_max_hops":0,
    "multi_acks":0,
    "telemetry_mode_base":0,
    "telemetry_mode_loc":0,
    "telemetry_mode_env":0,
    "advert_location_policy":0,
    "last_connected":1700000000.0,
    "last_contact_sync":0,
    "is_active":true,
    "ocv_preset":null,
    "applied_radio_preset_id":null,
    "custom_ocv_array_string":null,
    "connection_methods":[],
    "known_regions":["#west"]
  }]
  """
}

private func sessionMigrationJson(id: Data, radioId: Data, pk: Data, name: String, lastMsg: Double) -> String {
  """
  [{
    "id":\(jsonBytes(id)),
    "radio_id":\(jsonBytes(radioId)),
    "public_key":\(jsonBytes(pk)),
    "name":"\(name)",
    "role_raw_value":3,
    "latitude":0.0,
    "longitude":0.0,
    "is_connected":false,
    "permission_level_raw_value":1,
    "last_connected_date":null,
    "last_battery_millivolts":null,
    "last_uptime_seconds":null,
    "last_noise_floor":null,
    "unread_count":0,
    "notification_level":0,
    "legacy_is_muted":null,
    "is_pinned":false,
    "last_rx_airtime_seconds":null,
    "neighbor_count":0,
    "last_sync_timestamp":0,
    "last_message_date":\(lastMsg)
  }]
  """
}

private func roomMsgJson(
  id: Data, sessionId: Data, prefix: Data, text: String, ts: UInt32, createdAt: Double, dedup: String
) -> String {
  """
  {
    "id":\(jsonBytes(id)),
    "session_id":\(jsonBytes(sessionId)),
    "author_key_prefix":\(jsonBytes(prefix)),
    "author_name":"Ranger",
    "text":"\(text)",
    "timestamp":\(ts),
    "created_at":\(createdAt),
    "is_from_self":false,
    "deduplication_key":"\(dedup)",
    "status_raw_value":2,
    "ack_code":null,
    "round_trip_time":null,
    "retry_attempt":0,
    "max_retry_attempts":0,
    "failure_seen":false
  }
  """
}

private func expectFfiError(_ label: String, _ match: (FfiError) -> Bool, _ body: () throws -> Void) {
  do {
    try body()
    Issue.record("expected \(label)")
  } catch let err as FfiError {
    if !match(err) { Issue.record("expected \(label), got \(err)") }
  } catch {
    Issue.record("expected FfiError(\(label)), got \(error)")
  }
}

private func seedMigratedStore(dbDir: String, stagingDir: String, cancel: FfiCancelToken) throws -> (RadioId, Data, Data, Data) {
  let radioIdBytes = Data(repeating: 0x11, count: 16)
  let radioId = try RadioId(data: radioIdBytes)
  let (contactId, roomId, msgId) = (Data(repeating: 0x22, count: 16), Data(repeating: 0x33, count: 16), Data(repeating: 0x44, count: 16))
  let writer = try FfiLocalMigrationWriter.create(dbDir: dbDir, stagingDir: stagingDir, nowSecs: 1_700_000_000)
  #expect(try writer.ingestJsonBatch(table: .devices, rowsJson: deviceMigrationJson(radioId: radioIdBytes), cancel: cancel) == 1)
  let avatarJson = "[{\"public_key_hex\":\"\(hexLower(Data(repeating: 0x22, count: 32)))\",\"image_data\":\(jsonBytes(Data(repeating: 0xAB, count: 128))),\"updated_at\":1700000050.0}]"
  _ = try writer.ingestJsonBatch(table: .contactAvatars, rowsJson: avatarJson, cancel: cancel)
  let contactJson = """
  [{
    "id":\(jsonBytes(contactId)),"radio_id":\(jsonBytes(radioIdBytes)),
    "public_key":\(jsonBytes(Data(repeating: 0x22, count: 32))),"name":"Alice","type_raw_value":1,"flags":0,"out_path_length":255,
    "out_path":[],"last_advert_timestamp":0,"latitude":0.0,"longitude":0.0,"last_modified":0,"last_heard_timestamp":0,
    "nickname":null,"is_blocked":false,"is_muted":false,"is_favorite":false,"is_pinned":false,"last_message_date":1700000100.0,
    "unread_count":1,"unread_mention_count":0,"ocv_preset":null,"custom_ocv_array_string":null,"is_my_node":false,
    "my_node_firmware_version":null,"avatar_image_data":null
  }]
  """
  _ = try writer.ingestJsonBatch(table: .contacts, rowsJson: contactJson, cancel: cancel)
  let messageJson = """
  [{
    "id":\(jsonBytes(msgId)),"radio_id":\(jsonBytes(radioIdBytes)),"contact_id":\(jsonBytes(contactId)),"channel_index":null,
    "text":"Swift contract beacon","timestamp":1700000100,"created_at":1700000100.0,"sort_date":1700000100.0,
    "direction_raw_value":0,"status_raw_value":2,"text_type_raw_value":0,"ack_code":null,"path_length":0,"snr":null,"rssi":null,
    "path_nodes":null,"sender_key_prefix":null,"sender_node_name":"Alice","is_read":false,"reply_to_id":null,"round_trip_time":null,
    "heard_repeats":0,"send_count":1,"retry_attempt":0,"max_retry_attempts":0,"deduplication_key":null,"link_preview_url":null,
    "link_preview_title":null,"link_preview_image_data":null,"link_preview_icon_data":null,"link_preview_fetched":false,
    "contains_self_mention":false,"mention_seen":false,"failure_seen":false,"timestamp_corrected":false,"sender_timestamp":null,
    "reaction_summary":null,"reaction_target_message_id":null,"reaction_sender_name":null,"route_type_raw_value":0,
    "region_scope":null,"region_scope_matches":[]
  }]
  """
  _ = try writer.ingestJsonBatch(table: .messages, rowsJson: messageJson, cancel: cancel)
  _ = try writer.ingestJsonBatch(table: .remoteNodeSessions, rowsJson: sessionMigrationJson(id: roomId, radioId: radioIdBytes, pk: Data(repeating: 0x33, count: 32), name: "OpsRoom", lastMsg: 1_700_000_200), cancel: cancel)
  let rm = roomMsgJson(
    id: Data(repeating: 0x55, count: 16), sessionId: roomId, prefix: Data([0xDE, 0xAD, 0xBE, 0xEF]),
    text: "Room beacon copy", ts: 1_700_000_200, createdAt: 1_700_000_200, dedup: "swift-rm-1"
  )
  _ = try writer.ingestJsonBatch(table: .roomMessages, rowsJson: "[\(rm)]", cancel: cancel)
  try writer.finalize(fingerprint: "swift-fp-1", cancel: cancel)
  #expect(throws: FfiError.self) { _ = try writer.ingestJsonBatch(table: .devices, rowsJson: "[]", cancel: cancel) }
  return (radioId, contactId, roomId, msgId)
}

@Suite("MC1FFI Swift 6 Binding Contract")
struct MC1FFIContractTests {
  @Test
  func `Migration, queries, search, mutations, and radio smoke`() async throws {
    initLogging()
    try await withTempDirs { tmp, dbDir, stagingDir in
      let cancel = FfiCancelToken()
      _ = try seedMigratedStore(dbDir: dbDir, stagingDir: stagingDir, cancel: cancel)

      let observer = RecordingObserver()
      let runtime = try Mc1Runtime.open(dbDir: dbDir, stagingDir: stagingDir, observer: observer, secretStore: NoopSecretStore())
      defer { runtime.shutdown() }

      let radioId = try RadioId(data: #require(try runtime.fetchDevices().first?.radioId))
      let contacts = try runtime.fetchContacts(radioId: radioId, filter: .all)
      #expect(contacts.count == 1 && contacts[0].hasAvatar && !contacts[0].isVirtualLocalCli)
      let contactId = try #require(contacts.first?.id)
      let memberships = try runtime.fetchRoomMemberships(query: .byRadio(radioId: radioId, connectedOnly: false))
      let roomId = try #require(memberships.first?.membership.id)
      #expect(memberships.count == 1 && !memberships[0].isConnected)
      #expect(try runtime.fetchContactAvatars(publicKeys: [contacts[0].publicKey]).first?.imageData.count == 128)
      let dmKey = FfiConversationKey.direct(radioId: radioId, contactId: contactId)
      let dmWindow = try runtime.fetchMessageWindow(target: dmKey, anchorSortDate: nil, limit: 50)
      #expect(dmWindow.messages.count == 1)
      #expect(dmWindow.messages[0].message.status == .received)
      #expect(dmWindow.messages[0].message.admittedSeq > 0)
      let dmId = dmWindow.messages[0].message.id
      let roomMsgs = try runtime.fetchRoomMessages(radioId: radioId, roomMembershipId: roomId, limit: nil, offset: nil)
      #expect(roomMsgs.count == 1)
      #expect(roomMsgs[0].roomMembershipId == roomId)
      #expect(roomMsgs[0].author == .remote(prefix: Data([0xDE, 0xAD, 0xBE, 0xEF])))
      #expect(roomMsgs[0].status == .received)
      #expect(roomMsgs[0].admittedSeq > 0)
      #expect(try runtime.searchGlobalMessagesPage(
        radioId: radioId,
        query: FfiMessageSearchFilter(
          rawQuery: "beacon",
          scope: FfiGlobalSearchScope(includeDirect: true, includeChannels: true, includeRooms: true)
        ),
        limit: 50,
        cancel: cancel
      ).hits.count == 2)

      try runtime.applyPureStoreMutation(
        mutation: .setConversationReadState(kind: .direct, id: contactId, isRead: false)
      )
      let remindedContact = try #require(try runtime.fetchContact(query: .byId(radioId: radioId, contactId: contactId)))
      #expect(remindedContact.hasUnreadReminder)
      try runtime.applyPureStoreMutation(
        mutation: .setConversationReadState(kind: .direct, id: contactId, isRead: true)
      )
      #expect(observer.waitDirtyScopes { ($0 & 0x02) != 0 } != nil)
      let readContact = try #require(try runtime.fetchContact(query: .byId(radioId: radioId, contactId: contactId)))
      #expect(!readContact.hasUnreadReminder)
      #expect(readContact.lastReadMessageId == dmId)

      // clearConversation clears room messages and resets room watermark/reminder state.
      try runtime.applyPureStoreMutation(
        mutation: .setConversationReadState(kind: .room, id: roomId, isRead: false)
      )
      #expect(try runtime.fetchRoomMemberships(query: .byId(roomMembershipId: roomId)).first?.membership.hasUnreadReminder == true)
      try runtime.clearConversation(
        radioId: radioId,
        target: .room(roomMembershipId: roomId),
        clock: EngineClock(monotonic: 550, unix: 1_700_000_350)
      )
      #expect(try runtime.fetchRoomMessages(radioId: radioId, roomMembershipId: roomId, limit: nil, offset: nil).isEmpty)
      let clearedRoom = try #require(try runtime.fetchRoomMemberships(query: .byId(roomMembershipId: roomId)).first)
      #expect(clearedRoom.membership.unreadCount == 0 && clearedRoom.membership.lastReadMessageId == nil && !clearedRoom.membership.hasUnreadReminder)

      // Single-rule ChannelSenderDisplayName normalization & matching.
      let normSender = try #require(normalizeChannelSenderDisplayName(raw: "  Älice \n"))
      #expect(normSender == ChannelSenderDisplayName(display: "Älice", matchKey: "älice"))
      #expect(channelSenderDisplayNamesMatch(lhs: " Alice ", rhs: "ALICE"))
      #expect(!channelSenderDisplayNamesMatch(lhs: "Alice", rhs: "Bob"))
      #expect(normalizeChannelSenderDisplayName(raw: "   ") == nil)
      let cleanedMeshSeq = try #require(normalizeChannelSenderDisplayName(raw: "\u{202E}Ada\u{00A0}", isMeshSeqDatagram: true))
      #expect(cleanedMeshSeq == ChannelSenderDisplayName(display: "Ada", matchKey: "ada"))
      #expect(normalizeChannelSenderDisplayName(raw: "\u{FEFF}\u{202E}\u{00A0}", isMeshSeqDatagram: true) == nil)
      #expect(try runtime.countRecentlyBlockedMessages() == 0)
      #expect(displayOwnerInfo(wire: "a|b") == "a\nb")
      #expect(wireOwnerInfo(display: "a\nb") == "a|b")
      #expect(remoteNodeSettingsLimits().ownerInfoMaxLength == 119)
      #expect(validateRemoteBehaviorFields(advertIntervalMinutes: 59, floodIntervalHours: nil, floodMaxHops: nil).advertIntervalInvalid)
      #expect(validateRemoteIdentityFields(name: String(repeating: "a", count: 32), latitude: nil, longitude: nil).nameTooLong)
      #expect(validateWifiCredentials(ssid: "", password: "") == .emptySsid)

      let backupURL = tmp.appendingPathComponent("swift.mc1backup")
      #expect(try runtime.exportBackupToPath(outputPath: backupURL.path, exportDate: 1_700_000_400, appVersion: "1.9.0", appBuild: "190", userDefaults: nil, cancel: cancel).manifest.deviceCount == 1)
      let staged = try runtime.stageBackupFromPath(path: backupURL.path, cancel: cancel)
      #expect(staged.manifest().manifest.deviceCount == 1)
      staged.cancel()
      let commitStaged = try runtime.stageBackupFromPath(path: backupURL.path, cancel: cancel)
      let commitResult = try runtime.commitStagedBackup(staged: commitStaged, nowUnix: 1_700_000_450, localUserDefaults: nil, cancel: cancel)
      #expect(commitResult.restoredDevices == [ImportedDeviceSummary(radioId: radioId.data, nodeName: "SwiftNode")])

      #expect(try runtime.prepareForBackground(timeoutMs: 500, monotonicMs: 600, unixSecs: 1_700_000_500).busy == 0)
      try runtime.handleDeviceLocked(monotonicMs: 700, unixSecs: 1_700_000_600)
      do {
        _ = try await runtime.readRadioWifiCredentials(clock: EngineClock(monotonic: 710, unix: 1_700_000_601))
        Issue.record("expected DeviceLocked")
      } catch FfiError.DeviceLocked {
      } catch {
        Issue.record("expected DeviceLocked, got \(error)")
      }
      runtime.notifyProtectedDataAvailable()

      let keyCancel = FfiCancelToken()
      keyCancel.cancel()
      expectFfiError("Cancelled", { $0 == .Cancelled }) {
        _ = try generateVanityKeypair(seed32: Seed32(data: Data(repeating: 0x42, count: 32)), prefixHex: "CAFE", cancel: keyCancel)
      }

      let liveBleId = Data(repeating: 0x09, count: 16)
      let (gen, liveRadioId) = try connectHandshake(
        runtime: runtime, observer: observer, transportId: liveBleId,
        publicKey: Data(repeating: 0xCC, count: 32), nodeName: "LiveRadio"
      )
      observer.drainAll()
      let liveByRadio = try #require(try runtime.fetchDevice(query: .byRadioId(radioId: liveRadioId)))
      let liveByBle = try #require(try runtime.fetchDevice(query: .byBluetoothAddress(address: .coreBluetoothUuid(liveBleId))))
      #expect(liveByRadio.radioId == liveRadioId.data && liveByBle.radioId == liveRadioId.data)
      #expect(liveByRadio.pairingState == .paired)

      let battTask = Task {
        try await runtime.getBattery(clock: EngineClock(monotonic: 5000, unix: 1_700_001_000))
      }
      guard case let .sendFrame(_, writeId, _) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("expected SendFrame"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: writeId, outcome: .acked, clock: EngineClock(monotonic: 5011, unix: 1_700_001_000))
      try runtime.inboundFrame(generation: gen, bytes: Data([0x0C]) + leBytes(UInt16(4050)), clock: EngineClock(monotonic: 5015, unix: 1_700_001_000))
      let info = try await battTask.value
      #expect(info.levelMv == 4050)

      let badBackupURL = tmp.appendingPathComponent("invalid.mc1backup")
      try Data("not-zlib".utf8).write(to: badBackupURL)
      expectFfiError("BackupInvalidFile", { if case .BackupInvalidFile = $0 { true } else { false } }) {
        _ = try runtime.stageBackupFromPath(path: badBackupURL.path, cancel: cancel)
      }
      let connectedStaged = try runtime.stageBackupFromPath(path: backupURL.path, cancel: cancel)
      defer { connectedStaged.cancel() }
      expectFfiError("RadioConnected", { $0 == .RadioConnected }) {
        _ = try runtime.commitStagedBackup(staged: connectedStaged, nowUnix: 1_700_001_100, localUserDefaults: nil, cancel: cancel)
      }

      #expect(try runtime.removeBluetoothMethod(address: .coreBluetoothUuid(Data(repeating: 0xAA, count: 16))) == nil)
      #expect(try runtime.fetchWatchlistFailures(radioId: liveRadioId).isEmpty)
      let prepared = try runtime.prepareChannelMessage(radioId: liveRadioId, text: "hello channel", forceGroupText: false)
      #expect(prepared.canonicalText == "hello channel" && prepared.forceGroupText)
      expectFfiError("ChannelDataUnsupported", { $0 == .ChannelDataUnsupported }) {
        _ = try runtime.prepareChannelMessage(radioId: liveRadioId, text: "im4:AB", forceGroupText: false)
      }

      let pref = TextRulesPreference(
        selections: [.directMessage: .all],
        rules: [TextRule(id: Data(repeating: 0x51, count: 16), phrase: "spam", lookIn: .message, matchKind: .contains)]
      )
      try runtime.saveTextRulesPreference(preference: pref)
      try runtime.saveTextRulesPreference(preference: TextRulesPreference(selections: [:], rules: []))
      try runtime.inboundFrame(
        generation: gen, bytes: Data([0x88, 20, UInt8(bitPattern: Int8(-70)), 0x11, 0x00]) + Data(repeating: 0x15, count: 32),
        clock: EngineClock(monotonic: 5030, unix: 1_700_001_011)
      )
      _ = try runtime.prepareForBackground(timeoutMs: 500, monotonicMs: 5035, unixSecs: 1_700_001_011)
      let rxRows = try runtime.fetchRxLogEntries(radioId: liveRadioId, limit: 5, offset: 0)
      #expect(rxRows.count == 1)
      #expect(rxRows.allSatisfy { $0.decodedText == nil && $0.datagramDataType == nil && $0.datagramData == nil })
      #expect(rxRows[0].summary.pathHashSize == 1 && rxRows[0].summary.hopCount == 0)

      try runtime.dispatchSessionAction(
        action: .setDmSendBudget(directAttempts: 3, floodAttempts: 2),
        clock: EngineClock(monotonic: 5038, unix: 1_700_001_012)
      )
      #expect(try encodeOutboundFrame(payload: Data([0x01])).count == 4)
      expectFfiError("InvalidArgument", { if case .InvalidArgument = $0 { true } else { false } }) {
        _ = try encodeOutboundFrame(payload: Data())
      }
      expectFfiError("FrameTooLarge", {
        if case let .FrameTooLarge(max, actual) = $0 { max == 176 && actual == 177 } else { false }
      }) {
        _ = try encodeOutboundFrame(payload: Data(repeating: 0x01, count: 177))
      }
      #expect(throws: FfiError.self) {
        try runtime.dispatchSessionAction(
          action: .stageDirectMessageRetry(
            messageId: Data(repeating: 0xD1, count: 16), contactId: Data(repeating: 0xD2, count: 16),
            isResend: true, isSingleAttempt: false, refreshedText: nil
          ),
          clock: EngineClock(monotonic: 5040, unix: 1_700_001_012)
        )
      }
      runtime.clearDiagnosticsLogRing()
      runtime.shutdown()
      expectFfiError("Closed", { $0 == .Closed }) {
        _ = try runtime.fetchDevices()
      }
    }
  }

  @Test
  func `Room history FFI queries preserve ASC vs DESC ordering across timestamp ties`() async throws {
    initLogging()
    try await withTempDirs { _, dbDir, stagingDir in
      let cancel = FfiCancelToken()
      let radioIdBytes = Data(repeating: 0x12, count: 16)
      let radioId = try RadioId(data: radioIdBytes)
      let roomId = Data(repeating: 0x34, count: 16)
      let writer = try FfiLocalMigrationWriter.create(dbDir: dbDir, stagingDir: stagingDir, nowSecs: 1_700_000_000)
      _ = try writer.ingestJsonBatch(table: .devices, rowsJson: deviceMigrationJson(radioId: radioIdBytes), cancel: cancel)
      _ = try writer.ingestJsonBatch(table: .remoteNodeSessions, rowsJson: sessionMigrationJson(id: roomId, radioId: radioIdBytes, pk: Data(repeating: 0x44, count: 32), name: "OrderRoom", lastMsg: 1_700_000_300), cancel: cancel)
      let specs: [(UInt8, UInt32, Double, String)] = [(0x51, 1_700_000_100, 10, "m1"), (0x52, 1_700_000_200, 20, "m2"), (0x53, 1_700_000_200, 30, "m3"), (0x54, 1_700_000_300, 40, "m4")]
      let rowsJson = "[" + specs.map { roomMsgJson(id: Data(repeating: $0.0, count: 16), sessionId: roomId, prefix: Data([1, 2, 3, 4]), text: $0.3, ts: $0.1, createdAt: $0.2, dedup: "ord-\($0.3)") }.joined(separator: ",") + "]"
      _ = try writer.ingestJsonBatch(table: .roomMessages, rowsJson: rowsJson, cancel: cancel)
      try writer.finalize(fingerprint: "swift-room-order", cancel: cancel)

      let runtime = try Mc1Runtime.open(dbDir: dbDir, stagingDir: stagingDir, observer: RecordingObserver(), secretStore: NoopSecretStore())
      defer { runtime.shutdown() }
      let canonicalRadioBytes = try #require(try runtime.fetchDevices().first?.radioId)
      let canonicalRadioId = try RadioId(data: canonicalRadioBytes)
      let canonicalRoomId = try #require(try runtime.fetchRoomMemberships(query: .byRadio(radioId: canonicalRadioId, connectedOnly: false)).first?.membership.id)
      let allRoomMessages = try runtime.fetchRoomMessages(radioId: canonicalRadioId, roomMembershipId: canonicalRoomId, limit: nil, offset: nil)
      #expect(allRoomMessages.map(\.text) == ["m1", "m2", "m3", "m4"])
      let newestRoomPage = try runtime.fetchRoomMessageWindowPage(
        radioId: canonicalRadioId,
        roomMembershipId: canonicalRoomId,
        direction: .before,
        limit: 3
      )
      #expect(newestRoomPage.messages.map(\.text) == ["m2", "m3", "m4"])
      #expect(newestRoomPage.hasMore)
      let m4Cursor = try #require(newestRoomPage.newestCursor)
      let beforeM4Page = try runtime.fetchRoomMessageWindowPage(
        radioId: canonicalRadioId,
        roomMembershipId: canonicalRoomId,
        direction: .before,
        cursor: m4Cursor,
        limit: 2
      )
      #expect(beforeM4Page.messages.map(\.text) == ["m2", "m3"])
    }
  }

  @Test
  func `Radio preset catalog exports canonical presets`() {
    let catalog = radioPresetCatalog()
    #expect(catalog.presets.count == 30)
    #expect(catalog.repeatPresets.count == 3)
    #expect(catalog.countries.count == 36)
    #expect(catalog.countries.first { $0.id == "US" }?.subdivisions.count == 51)
    #expect(matchSubdivision(countryCode: "US", normalized: "california") == "US-CA")
    #expect(matchSubdivision(countryCode: "CA", normalized: "pei") == "CA-PE")
    #expect(matchSubdivision(countryCode: "US", normalized: "zz") == nil)
    #expect(matchCounty(countryCode: "US", stateCode: "US-CA", normalized: "los angeles") == "los angeles")
    #expect(matchCounty(countryCode: "US", stateCode: "US-CA", normalized: "sacramento") == nil)
    #expect(catalog.presets.contains { $0.id == "us-ca" && $0.frequencyKhz == 910_525 })
    #expect(catalog.repeatPresets.contains { $0.id == "repeat-918" && $0.frequencyKhz == 918_000 })
    #expect(catalog.limits.frequencyMinKhz < catalog.limits.frequencyMaxKhz)
    #expect(throws: Never.self) { try validateRadioParams(frequencyKhz: 910_525, bandwidthHz: 62500, spreadingFactor: 7, codingRate: 5, txPower: 20, maxTxPower: 22) }
    expectFfiError("Op", { if case .Op = $0 { true } else { false } }) {
      try validateRadioParams(frequencyKhz: 100, bandwidthHz: 62500, spreadingFactor: 7, codingRate: 5, txPower: 20, maxTxPower: 22)
    }
  }

  @Test
  func `Async op cancellation via FfiCancelToken wakes Swift Task under 100ms and frees gate for retry`() async throws {
    initLogging()
    try await withTempDirs { _, dbDir, stagingDir in
      let observer = RecordingObserver()
      let runtime = try Mc1Runtime.open(dbDir: dbDir, stagingDir: stagingDir, observer: observer, secretStore: NoopSecretStore())
      defer { runtime.shutdown() }
      let (gen, _) = try connectHandshake(
        runtime: runtime, observer: observer, transportId: Data(repeating: 0x19, count: 16),
        publicKey: Data(repeating: 0xDD, count: 32), nodeName: "CancelRadio"
      )
      observer.drainAll()

      let preCancelled = FfiCancelToken()
      preCancelled.cancel()
      do {
        _ = try await runtime.discoverRegions(knownRegions: ["#west"], tag: 11, clock: EngineClock(monotonic: 6000, unix: 1_700_001_100), cancel: preCancelled)
        Issue.record("expected Cancelled for pre-cancelled token")
      } catch FfiError.Cancelled {}

      let peerKey = try PublicKey(data: Data(repeating: 0x77, count: 32))
      let loginTarget = FfiRemoteLoginTarget.node(
        publicKey: peerKey, role: 2, name: "StalledRepeater",
        password: .explicit(Data("admin".utf8)),
        passwordPersistence: .preserveStored, requireAdmin: true, isBackground: false, useFloodOverride: false
      )
      let loginToken = FfiCancelToken()
      let loginTask = Task {
        try await withTaskCancellationHandler {
          try await runtime.loginRemote(target: loginTarget, onFloodRetry: nil, clock: EngineClock(monotonic: 6010, unix: 1_700_001_101), cancel: loginToken)
        } onCancel: {
          loginToken.cancel()
        }
      }
      guard case let .sendFrame(_, w1, b1) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("expected SendLogin frame"); return
      }
      #expect(b1.first == 0x1A)
      try runtime.writeCompleted(generation: gen, writeId: w1, outcome: .acked, clock: EngineClock(monotonic: 6015, unix: 1_700_001_101))
      try runtime.inboundFrame(generation: gen, bytes: Data([0x06, 0x00, 1, 2, 3, 4]) + leBytes(UInt32(5000)), clock: EngineClock(monotonic: 6020, unix: 1_700_001_101))

      let cancelStart = ContinuousClock.now
      loginTask.cancel()
      do {
        _ = try await loginTask.value
        Issue.record("expected Cancelled")
      } catch FfiError.Cancelled {}
      #expect(ContinuousClock.now - cancelStart < .milliseconds(100))

      // Under Wave 4 (`e0d1ead6a`), cancelling an in-flight SendLogin holds its 4-byte prefix
      // until the wire hold expires; a login to a distinct peer proves the gate itself is freed immediately.
      let retryTarget = try FfiRemoteLoginTarget.node(
        publicKey: PublicKey(data: Data(repeating: 0x78, count: 32)), role: 2, name: "StalledRepeaterRetry",
        password: .explicit(Data("admin".utf8)),
        passwordPersistence: .preserveStored, requireAdmin: true, isBackground: false, useFloodOverride: false
      )
      let retryToken = FfiCancelToken()
      let retryTask = Task {
        try await runtime.loginRemote(target: retryTarget, onFloodRetry: nil, clock: EngineClock(monotonic: 6030, unix: 1_700_001_102), cancel: retryToken)
      }
      guard case let .sendFrame(_, w2, b2) = try #require(observer.waitTransport(timeout: 1.0) { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("retry blocked by stale gate"); return
      }
      #expect(b2.first == 0x1A)
      retryToken.cancel()
      do {
        _ = try await retryTask.value
        Issue.record("expected Cancelled on retry")
      } catch FfiError.Cancelled {}
      #expect(observer.waitTransport(timeout: 1.0) {
        if case let .cancelWrite(_, cw) = $0 { cw == w2 } else { false }
      } != nil)
      try runtime.writeCompleted(generation: gen, writeId: w2, outcome: .cancelledBeforeSubmit, clock: EngineClock(monotonic: 6035, unix: 1_700_001_102))

      let regionToken = FfiCancelToken()
      let regionTask = Task {
        try await withTaskCancellationHandler {
          try await runtime.discoverRegions(knownRegions: ["#west"], tag: 42, clock: EngineClock(monotonic: 6050, unix: 1_700_001_105), cancel: regionToken)
        } onCancel: {
          regionToken.cancel()
        }
      }
      guard case let .sendFrame(_, w3, b3) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("expected SendNodeDiscoverRequest"); return
      }
      #expect(b3.first == 0x37)
      try runtime.writeCompleted(generation: gen, writeId: w3, outcome: .acked, clock: EngineClock(monotonic: 6055, unix: 1_700_001_105))
      try runtime.inboundFrame(generation: gen, bytes: Data([0x00]), clock: EngineClock(monotonic: 6060, unix: 1_700_001_105))
      let regionCancelStart = ContinuousClock.now
      regionTask.cancel()
      do {
        _ = try await regionTask.value
        Issue.record("expected Cancelled on discoverRegions")
      } catch FfiError.Cancelled {}
      #expect(ContinuousClock.now - regionCancelStart < .milliseconds(100))

      let regionRetryToken = FfiCancelToken()
      let regionRetry = Task {
        try await runtime.discoverRegions(knownRegions: ["#west"], tag: 43, clock: EngineClock(monotonic: 6070, unix: 1_700_001_106), cancel: regionRetryToken)
      }
      guard case let .sendFrame(_, w4, b4) = try #require(observer.waitTransport(timeout: 1.0) { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("discoverRegions retry blocked"); return
      }
      #expect(b4.first == 0x37)
      try runtime.writeCompleted(generation: gen, writeId: w4, outcome: .acked, clock: EngineClock(monotonic: 6075, unix: 1_700_001_106))
      regionRetryToken.cancel()
      _ = try? await regionRetry.value
    }
  }

  @Test
  func `Shutdown drains store readers and releases SQLite lock before Swift ARC deinit`() async throws {
    initLogging()
    try await withTempDirs { _, dbDir, stagingDir in
      let cancel = FfiCancelToken()
      _ = try seedMigratedStore(dbDir: dbDir, stagingDir: stagingDir, cancel: cancel)
      let old = try Mc1Runtime.open(
        dbDir: dbDir, stagingDir: stagingDir, observer: RecordingObserver(),
        secretStore: NoopSecretStore(), initialDeviceLocked: true
      )
      do {
        _ = try await old.readRadioWifiCredentials(clock: EngineClock(monotonic: 100, unix: 1_700_000_010))
        Issue.record("expected DeviceLocked from initialDeviceLocked=true")
      } catch FfiError.DeviceLocked {}
      expectFfiError("InvalidState", { if case .InvalidState = $0 { true } else { false } }) {
        _ = try Mc1Runtime.open(dbDir: dbDir, stagingDir: stagingDir, observer: RecordingObserver(), secretStore: NoopSecretStore())
      }
      #expect(try old.fetchDevices().count == 1)

      let readerDone = Task.detached {
        _ = try? old.fetchDevices()
      }
      old.shutdown()
      await readerDone.value

      let writer = try FfiLocalMigrationWriter.create(dbDir: dbDir, stagingDir: stagingDir, nowSecs: 1_700_000_900)
      writer.abort()

      let reopened = try Mc1Runtime.open(dbDir: dbDir, stagingDir: stagingDir, observer: RecordingObserver(), secretStore: NoopSecretStore())
      #expect(try reopened.fetchDevices().count == 1)
      reopened.shutdown()
      withExtendedLifetime(old) {}
    }
  }

  @Test
  func `MeshSeq synth plan and stream render packed PCM and honor cancel`() throws {
    let ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
    let cancelled = FfiCancelToken()
    cancelled.cancel()
    #expect(prepareMeshSeqPlan(canonicalText: ringtone, cancel: cancelled) == nil)
    #expect(prepareMeshSeqPlan(canonicalText: "not a sequence", cancel: nil) == nil)

    let plan = try #require(prepareMeshSeqPlan(canonicalText: ringtone, cancel: nil))
    #expect(plan.isPlayable())
    #expect(plan.passDurationSeconds() > 0)

    let stream = plan.createStream(sampleRate: 44100, looping: false, startTimeSeconds: 0, maxOutputSeconds: nil)
    #expect(!stream.isFinished())
    let firstChunk = try #require(stream.renderChunkF32Le(frameCount: 1024))
    #expect(firstChunk.count == 1024 * 4)

    var peak: Float = 0
    firstChunk.withUnsafeBytes { raw in
      for idx in 0..<1024 {
        let bits = UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: idx * 4, as: UInt32.self))
        let sample = Float(bitPattern: bits)
        #expect(sample.isFinite)
        peak = max(peak, abs(sample))
      }
    }
    #expect(peak > 1e-4)
    #expect(peak <= 0.9201)

    var guardCount = 0
    while !stream.isFinished(), guardCount < 200 {
      _ = stream.renderChunkF32Le(frameCount: 44100)
      guardCount += 1
    }
    #expect(stream.isFinished())
    #expect(stream.renderChunkF32Le(frameCount: 1024) == nil)

    let loopingStream = plan.createStream(sampleRate: 44100, looping: true, startTimeSeconds: 0, maxOutputSeconds: nil)
    let passFrames = Int((plan.passDurationSeconds() * 44100).rounded())
    var rendered = 0
    while rendered < passFrames + 1024 {
      let chunk = try #require(loopingStream.renderChunkF32Le(frameCount: 4096))
      rendered += chunk.count / 4
    }
    #expect(!loopingStream.isFinished())
    loopingStream.setLooping(looping: false)
    var loopGuard = 0
    while !loopingStream.isFinished(), loopGuard < 200 {
      _ = loopingStream.renderChunkF32Le(frameCount: 44100)
      loopGuard += 1
    }
    #expect(loopingStream.isFinished())
    #expect(loopingStream.renderChunkF32Le(frameCount: 1024) == nil)
  }

  @Test
  func `MeshSeq prose, pasted inspect, display summary, and channel draft exports`() throws {
    let ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
    #expect(proseExcludingMeshSeq(text: "plain text") == "plain text")
    #expect(proseExcludingMeshSeq(text: ringtone) == "")
    #expect(proseExcludingMeshSeq(text: "listen \(ringtone) now") == "listen now")
    #expect(fastMeshSeqDisplaySummary(text: "listen \(ringtone)", fallbackTitle: "Music sequence") == "listen ♪ Music sequence")
    #expect(fastMeshSeqDisplaySummary(text: "plain text", fallbackTitle: "Music sequence") == nil)

    let inspected = try #require(inspectMeshSeqPasted(text: "\u{FEFF}\(ringtone)\u{200B}", maxBodyBytes: 240))
    if case let .valid(canonicalText, rawPayload) = inspected {
      #expect(canonicalText == ringtone)
      #expect(!rawPayload.isEmpty)
    } else {
      Issue.record("expected valid MeshSeqPastedBody")
    }
    #expect(inspectMeshSeqPasted(text: "sq1:AAAA", maxBodyBytes: 240) == nil)
    let giant = "sq1:" + encodeBase91(data: Data(repeating: 0x11, count: 300))
    if case let .oversized(cleanedBodyBytes) = inspectMeshSeqPasted(text: giant, maxBodyBytes: 240) {
      #expect(cleanedBodyBytes > 240)
    } else {
      Issue.record("expected oversized MeshSeqPastedBody")
    }

    let datagram = try #require(meshSeqEvaluateChannelDraft(
      text: ringtone,
      senderNameByteCount: 5,
      supportsChannelData: true,
      senderName: nil
    ))
    if case let .datagram(summary, byteCount, maxBytes) = datagram {
      #expect(summary.isPlayable)
      #expect(maxBytes == 165)
      #expect(byteCount <= maxBytes)
    } else {
      Issue.record("expected datagram draft")
    }

    let groupText = try #require(meshSeqEvaluateChannelDraft(
      text: ringtone,
      senderNameByteCount: 5,
      supportsChannelData: false,
      senderName: nil
    ))
    if case let .groupText(_, byteCount, maxBytes) = groupText {
      #expect(maxBytes == 132)
      #expect(byteCount == UInt32(ringtone.utf8.count))
    } else {
      Issue.record("expected groupText draft")
    }

    let oversizedDraft = try #require(meshSeqEvaluateChannelDraft(
      text: giant,
      senderNameByteCount: 5,
      supportsChannelData: true,
      senderName: nil
    ))
    if case let .oversized(byteCount, maxBytes) = oversizedDraft {
      #expect(maxBytes == 165)
      #expect(byteCount > maxBytes)
    } else {
      Issue.record("expected oversized draft")
    }

    #expect(meshSeqEvaluateChannelDraft(
      text: "plain text",
      senderNameByteCount: 5,
      supportsChannelData: true,
      senderName: nil
    ) == nil)
  }

  @Test
  func `MCOimg palettes, single-call raster encode, and channel draft exports`() throws {
    let palettes = mcoImagePalettes()
    #expect(palettes.fixedRgb24.map(\.count) == [6, 12, 24, 48, 96, 192, 48, 96, 24])
    #expect(palettes.global512Rgb24.count == 1536)
    let profile2 = palettes.fixedRgb24[2]
    #expect(profile2[0] == 0xFF && profile2[1] == 0xFF && profile2[2] == 0xFF)
    #expect(profile2[9] == 0xFE && profile2[10] == 0x24 && profile2[11] == 0x00)
    #expect(palettes.global512Rgb24[91 * 3] == 0xFE)
    #expect(palettes.global512Rgb24[91 * 3 + 1] == 0x24)
    #expect(palettes.global512Rgb24[91 * 3 + 2] == 0x00)

    var pixelsLe = Data(repeating: 0, count: 16 * 16 * 2)
    pixelsLe[0] = 2
    pixelsLe[34] = 3
    let raster = McoImageRaster(
      width: 16,
      height: 16,
      profile: 2,
      pixelsLe: pixelsLe,
      transparentColor: nil
    )

    let direct = try mcoImageEncodeRaster(
      image: raster,
      transport: .direct,
      senderNameByteCount: 5,
      nonce: 42
    )
    #expect(direct.text.hasPrefix("im3:"))
    #expect(isMcoImageText(text: direct.text))
    #expect(direct.wireByteCount == UInt32(direct.text.utf8.count))
    #expect(mcoImageDecodeText(text: direct.text) == .raster(image: raster))

    let channelText = try mcoImageEncodeRaster(
      image: raster,
      transport: .channelText,
      senderNameByteCount: 5,
      nonce: 42
    )
    #expect(channelText.text == direct.text)
    #expect(channelText.wireByteCount == UInt32(5 + 2 + channelText.text.utf8.count))

    let channelData = try mcoImageEncodeRaster(
      image: raster,
      transport: .channelData,
      senderNameByteCount: 5,
      nonce: 42
    )
    #expect(channelData.text.hasPrefix("im4:"))
    let dataField = try #require(mcoImageDataField(text: channelData.text, senderName: "Alice"))
    #expect(channelData.wireByteCount == UInt32(dataField.count))
    if case let .document(document) = try #require(mcoImageDecodeText(text: channelData.text)) {
      #expect(document.width == 16)
      #expect(document.height == 16)
      #expect(document.profile == 2)
      #expect(document.ops.count == 1)
    } else {
      Issue.record("expected V4 document from encoded channelData raster")
    }

    let refreshed = try mcoImageRefreshNonce(text: channelData.text, candidateNonce: 42)
    #expect(refreshed != channelData.text)
    #expect(mcoImageDecodeText(text: refreshed) == mcoImageDecodeText(text: channelData.text))

    let invalidRaster = McoImageRaster(
      width: 0,
      height: 1,
      profile: 0,
      pixelsLe: Data(),
      transparentColor: nil
    )
    #expect(throws: McoImageError.Damaged) {
      _ = try mcoImageEncodeRaster(
        image: invalidRaster,
        transport: .direct,
        senderNameByteCount: 5,
        nonce: 0
      )
    }

    let datagramDraft = try #require(mcoImageEvaluateChannelDraft(
      text: channelData.text,
      senderNameByteCount: 5,
      supportsChannelData: true
    ))
    if case let .datagram(_, byteCount, maxBytes) = datagramDraft {
      #expect(maxBytes == 165)
      #expect(byteCount == channelData.wireByteCount)
    } else {
      Issue.record("expected datagram draft")
    }

    let groupTextDraft = try #require(mcoImageEvaluateChannelDraft(
      text: direct.text,
      senderNameByteCount: 5,
      supportsChannelData: false
    ))
    if case let .groupText(_, byteCount, maxBytes) = groupTextDraft {
      #expect(maxBytes == 132)
      #expect(byteCount == UInt32(direct.text.utf8.count))
    } else {
      Issue.record("expected groupText draft")
    }

    let requiresFw = try #require(mcoImageEvaluateChannelDraft(
      text: channelData.text,
      senderNameByteCount: 5,
      supportsChannelData: false
    ))
    if case let .requiresChannelDataFirmware(content) = requiresFw {
      #expect(content != nil)
    } else {
      Issue.record("expected requiresChannelDataFirmware draft")
    }

    #expect(mcoImageEvaluateChannelDraft(
      text: "plain text",
      senderNameByteCount: 5,
      supportsChannelData: true
    ) == nil)
  }

  @Test
  func `Unified MeshCore URL parser and CLI radio passthrough and set filter`() throws {
    let secretHex = "00112233445566778899AABBCCDDEEFF"
    let keyHex = "A1432C142E1615EAB6414856F58C90CD61E7C5901650142E5EFE4D2F1332654D"

    let mismatched = try #require(parseMeshcoreUrl(
      input: "meshcore://channel/add?name=%23test&secret=\(secretHex)&region_scope=west"
    ))
    if case let .channel(name, secret, regionScope, hasHashtagSecretMismatch) = mismatched {
      #expect(name == "#test")
      #expect(secret.count == 16)
      #expect(regionScope == "west")
      #expect(hasHashtagSecretMismatch)
    } else {
      Issue.record("expected .channel variant")
    }

    let derived = try #require(parseMeshcoreUrl(input: "meshcore://channel/add?name=%23Test"))
    if case let .channel(name, secret, regionScope, hasHashtagSecretMismatch) = derived {
      #expect(name == "#test")
      #expect(secret.count == 16)
      #expect(regionScope == nil)
      #expect(!hasHashtagSecretMismatch)
    } else {
      Issue.record("expected .channel variant for hashtag")
    }

    let contact = try #require(parseMeshcoreUrl(
      input: "meshcore://contact/add?name=Relay&public_key=\(keyHex)&type=2"
    ))
    if case let .contact(name, publicKey, contactType) = contact {
      #expect(name == "Relay")
      #expect(publicKey.count == 32)
      #expect(contactType == 2)
    } else {
      Issue.record("expected .contact variant")
    }

    let map = try #require(parseMeshcoreUrl(input: "meshcore://map?lat=37.334900&lon=-122.009020"))
    if case let .map(latitude, longitude) = map {
      #expect(abs(latitude - 37.3349) < 1e-6)
      #expect(abs(longitude - -122.00902) < 1e-6)
    } else {
      Issue.record("expected .map variant")
    }

    let send = try #require(parseMeshcoreUrl(
      input: "meshcore://send?kind=contact&id=a0000000-0000-0000-0000-000000000001&text=hi+there"
    ))
    if case let .sendMessage(kind, targetId, text, targetLabel) = send {
      #expect(kind == .contact)
      #expect(targetId == "A0000000-0000-0000-0000-000000000001")
      #expect(text == "hi+there")
      #expect(targetLabel == nil)
    } else {
      Issue.record("expected .sendMessage variant")
    }

    let advert = try #require(parseMeshcoreUrl(input: "meshcore://advert?reach=flood"))
    #expect(advert == .sendAdvert(flood: true))
    #expect(parseMeshcoreUrl(input: "meshcore://unknown?foo=bar") == nil)

    #expect(cliShouldSendRadioCli(line: "gps", allowUnmappedVerbs: false))
    #expect(cliShouldSendRadioCli(line: "gps fix", allowUnmappedVerbs: false))
    #expect(!cliShouldSendRadioCli(line: "blarg", allowUnmappedVerbs: false))
    #expect(cliShouldSendRadioCli(line: "blarg", allowUnmappedVerbs: true))

    let remoteSet = cliCompletions(
      input: "set ",
      target: .remoteRepeater,
      includeSessionCommands: true,
      radioCliEnabled: false,
      nodeNames: [],
      customVarKeys: []
    )
    #expect(remoteSet.contains("name"))
    #expect(!remoteSet.contains("public.key"))
    #expect(!remoteSet.contains("bootloader.ver"))
    #expect(!remoteSet.contains("pwrmgt.bootmv"))
  }

  @Test
  func `Typed RF profile analysis, profile samples, and great circle batch sampling`() throws {
    let flat = (0...20).map { idx in
      RfElevationPoint(distanceFromAMeters: Double(idx) * 300.0, elevationMeters: 0.0)
    }
    let clear = rfAnalyzeProfile(
      samples: flat,
      startHeightM: 50.0,
      endHeightM: 50.0,
      frequencyMhz: 910.0,
      refractionK: 1.0,
      useFirstSampleAsOrigin: false
    )
    #expect(clear.clearanceStatus == .clear)
    #expect(clear.distanceMeters == 6000.0)
    #expect(clear.obstructionPoints.isEmpty)
    #expect(clear.peakObstructionPerRegion.isEmpty)

    let multiRidge = (0...40).map { idx -> RfElevationPoint in
      let elev = switch idx {
      case 7: 60.0
      case 8: 95.0
      case 9: 65.0
      case 20: 70.0
      case 21: 120.0
      case 22: 65.0
      case 32: 60.0
      case 33: 85.0
      default: 0.0
      }
      return RfElevationPoint(distanceFromAMeters: Double(idx) * 250.0, elevationMeters: elev)
    }
    let blocked = rfAnalyzeProfile(
      samples: multiRidge,
      startHeightM: 40.0,
      endHeightM: 40.0,
      frequencyMhz: 906.0,
      refractionK: 1.33,
      useFirstSampleAsOrigin: false
    )
    #expect(blocked.clearanceStatus == .blocked)
    #expect(!blocked.obstructionPoints.isEmpty)
    #expect(blocked.peakObstructionPerRegion.map(\.distanceFromAMeters) == [2000.0, 5250.0, 8250.0])

    let segment = [
      RfElevationPoint(distanceFromAMeters: 5000.0, elevationMeters: 100.0),
      RfElevationPoint(distanceFromAMeters: 7500.0, elevationMeters: 120.0),
      RfElevationPoint(distanceFromAMeters: 10000.0, elevationMeters: 140.0)
    ]
    let quads = rfBuildProfileSamples(
      samples: segment,
      startHeightM: 10.0,
      endHeightM: 20.0,
      frequencyMhz: 906.0,
      refractionK: 1.33
    )
    #expect(quads.count == 3)
    #expect(quads[0].x == 5000.0 && quads[0].yLos == 110.0 && quads[0].fresnelRadius == 0.0)
    #expect(quads[1].x == 7500.0 && quads[1].yLos == 135.0 && quads[1].fresnelRadius > 0.0)
    #expect(quads[2].x == 10000.0 && quads[2].yLos == 160.0 && quads[2].fresnelRadius == 0.0)
    #expect(rfBuildProfileSamples(
      samples: [],
      startHeightM: 10.0,
      endHeightM: 10.0,
      frequencyMhz: 906.0,
      refractionK: 1.33
    ).isEmpty)

    let totalDistance = rfDistanceMeters(lat1: 37.7749, lon1: -122.4194, lat2: 37.8049, lon2: -122.3894)
    #expect(rfSampleGreatCircle(lat1: 37.7749, lon1: -122.4194, lat2: 37.8049, lon2: -122.3894, count: 0).isEmpty)
    #expect(rfSampleGreatCircle(lat1: 0.0, lon1: 0.0, lat2: 0.0, lon2: 180.0, count: 10).isEmpty)

    let one = rfSampleGreatCircle(lat1: 37.7749, lon1: -122.4194, lat2: 37.8049, lon2: -122.3894, count: 1)
    #expect(one.count == 1 && one[0].latitude == 37.7749 && one[0].distanceMeters == 0.0)

    let batch = rfSampleGreatCircle(lat1: 37.7749, lon1: -122.4194, lat2: 37.8049, lon2: -122.3894, count: 25)
    #expect(batch.count == 25)
    #expect(batch.first?.latitude == 37.7749 && batch.first?.distanceMeters == 0.0)
    #expect(batch.last?.latitude == 37.8049 && batch.last?.distanceMeters == totalDistance)
    let mid = try #require(rfInterpolateCoordinate(
      lat1: 37.7749,
      lon1: -122.4194,
      lat2: 37.8049,
      lon2: -122.3894,
      fraction: 0.5
    ))
    #expect(batch[12].latitude == mid.latitude && batch[12].longitude == mid.longitude)
  }

  @Test
  func `Value-equatable FFI custom types, redaction, and typed roundtrips`() throws {
    let raw16a = Data([0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10])
    let raw16b = Data(raw16a)
    let raw16c = Data(repeating: 0x99, count: 16)

    let r1 = try RadioId(data: raw16a)
    let r2 = try RadioId(data: raw16b)
    let r3 = try RadioId(data: raw16c)
    #expect(r1 == r2 && r1 != r3)
    #expect(r1.data == raw16a && RadioId(r1.uuid) == r1)
    #expect(Set([r1, r2, r3]).count == 2)
    #expect([r1: "primary"][r2] == "primary")

    let d1 = try DeviceId(data: raw16a)
    let d2 = try DeviceId(data: raw16b)
    let c1 = try ChannelId(data: raw16a)
    let c2 = try ChannelId(data: raw16b)
    let k1 = try ContactId(data: raw16a)
    let k2 = try ContactId(data: raw16b)
    #expect(d1 == d2 && c1 == c2 && k1 == k2)
    #expect(Set([d1, d2]).count == 1 && Set([c1, c2]).count == 1 && Set([k1, k2]).count == 1)

    let pkBytes = Data(repeating: 0x5A, count: 32)
    let pk1 = try PublicKey(data: pkBytes)
    let pk2 = try PublicKey(data: Data(pkBytes))
    #expect(pk1 == pk2 && Set([pk1, pk2]).count == 1)
    #expect([pk1: 42][pk2] == 42)
    #expect(pk1.prefix6 == Data(repeating: 0x5A, count: 6))

    let sec1 = try ChannelSecret16(data: raw16a)
    let sec2 = try ChannelSecret16(data: raw16b)
    #expect(sec1 == sec2 && Set([sec1, sec2]).count == 1)
    #expect(sec1.description == "ChannelSecret16([REDACTED])")
    #expect(sec1.debugDescription == "ChannelSecret16([REDACTED])")

    let seedBytes = Data(repeating: 0x3C, count: 32)
    let seed1 = try Seed32(data: seedBytes)
    let seed2 = try Seed32(data: Data(seedBytes))
    #expect(seed1 == seed2 && Set([seed1, seed2]).count == 1)
    #expect(seed1.description == "Seed32([REDACTED])")
    #expect(seed1.debugDescription == "Seed32([REDACTED])")

    let mac1 = try BleMacBytes(bytes: [0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF])
    let mac2 = try BleMacBytes(data: Data([0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF]))
    #expect(mac1 == mac2 && mac1.formatted == "AA:BB:CC:DD:EE:FF")
    #expect(BluetoothAddress.bleMac(mac1) == BluetoothAddress.bleMac(mac2))

    #expect(throws: FfiCustomTypeError.self) { _ = try RadioId(data: Data([1, 2, 3])) }
    #expect(throws: FfiCustomTypeError.self) { _ = try PublicKey(data: Data([1, 2, 3])) }
    #expect(throws: FfiCustomTypeError.self) { _ = try Seed32(data: Data([1, 2, 3])) }
    #expect(throws: FfiCustomTypeError.self) { _ = try ChannelSecret16(data: Data([1, 2, 3])) }
    #expect(throws: FfiCustomTypeError.self) { _ = try BleMacBytes(data: Data([1, 2, 3])) }

    let generated = try generateVanityKeypair(seed32: seed1, prefixHex: nil, cancel: FfiCancelToken())
    let reparsed = try PublicKey(data: generated.publicKey.data)
    #expect(generated.publicKey == reparsed)
    let vcontact = try #require(zcVcontactPublicKey(selfPublicKey: generated.publicKey.data))
    #expect(try vcontact == PublicKey(data: vcontact.data))
  }

  @Test
  func `ChannelId conversations, ChannelKind, slot occupancy, ChannelNotSlotted, and DeleteChannel`() async throws {
    initLogging()
    try await withTempDirs { _, dbDir, stagingDir in
      let observer = RecordingObserver()
      let runtime = try Mc1Runtime.open(
        dbDir: dbDir,
        stagingDir: stagingDir,
        observer: observer,
        secretStore: NoopSecretStore()
      )
      defer { runtime.shutdown() }

      let (gen, radioId) = try connectHandshake(
        runtime: runtime,
        observer: observer,
        transportId: Data(repeating: 0x61, count: 16),
        publicKey: Data(repeating: 0x62, count: 32),
        nodeName: "SwiftChanRadio"
      )
      observer.drainAll()

      let pub = try #require(try runtime.fetchChannel(query: .byIndex(radioId: radioId, index: 0)))
      #expect(pub.kind == .public && pub.slotIndex == 0)
      let pubBySecret = try #require(try runtime.fetchChannel(
        query: .bySecret(radioId: radioId, secret: ChannelSecret16(data: pubSecret))
      ))
      #expect(pubBySecret.id == pub.id)

      func ackRadioWrite(mono: UInt64, unix: UInt32, _ op: @escaping @Sendable () async throws -> Void) async throws {
        let task = Task { try await op() }
        guard case let .sendFrame(_, writeId, _) = try #require(
          observer.waitTransport { if case .sendFrame = $0 { true } else { false } }
        ) else {
          Issue.record("expected SendFrame"); return
        }
        try runtime.writeCompleted(generation: gen, writeId: writeId, outcome: .acked, clock: EngineClock(monotonic: mono + 1, unix: unix))
        try runtime.inboundFrame(generation: gen, bytes: Data([0x00]), clock: EngineClock(monotonic: mono + 2, unix: unix))
        try await task.value
      }

      let privSecretA = Data(repeating: 0x24, count: 16)
      try await ackRadioWrite(mono: 6000, unix: 1_700_002_000) {
        try await runtime.applyRadioWrite(
          write: .setChannel(channelIndex: 1, name: "AlphaTeam", secret16: ChannelSecret16(data: privSecretA)),
          clock: EngineClock(monotonic: 6000, unix: 1_700_002_000)
        )
      }
      let alpha = try #require(try runtime.fetchChannel(
        query: .bySecret(radioId: radioId, secret: ChannelSecret16(data: privSecretA))
      ))
      let alphaId = try ChannelId(data: alpha.id)
      #expect(alpha.kind == .private && alpha.slotIndex == 1)
      #expect(try runtime.fetchChannel(query: .byId(channelId: alphaId))?.id == alpha.id)
      #expect(try runtime.fetchRadioChannelSlots(radioId: radioId).count == 2)

      let alphaMsgId = Data(repeating: 0x6A, count: 16)
      try runtime.dispatchSessionAction(
        action: .setActiveConversation(contactId: nil, channelId: alphaId),
        clock: EngineClock(monotonic: 6100, unix: 1_700_002_010)
      )
      _ = try runtime.sendChannelMessageReturning(
        messageId: alphaMsgId,
        channelId: alphaId,
        text: "alpha msg",
        textType: 0,
        isResend: false,
        forceGroupText: false,
        clock: EngineClock(monotonic: 6110, unix: 1_700_002_010)
      )
      guard case let .sendFrame(_, sendWriteId, _) = try #require(
        observer.waitTransport { if case .sendFrame = $0 { true } else { false } }
      ) else {
        Issue.record("expected SendChannelMessage frame"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: sendWriteId, outcome: .acked, clock: EngineClock(monotonic: 6115, unix: 1_700_002_010))
      try runtime.inboundFrame(generation: gen, bytes: Data([0x00]), clock: EngineClock(monotonic: 6120, unix: 1_700_002_010))
      observer.drainAll()

      let privSecretB = Data(repeating: 0x48, count: 16)
      try await ackRadioWrite(mono: 6200, unix: 1_700_002_020) {
        try await runtime.applyRadioWrite(
          write: .setChannel(channelIndex: 1, name: "BetaTeam", secret16: ChannelSecret16(data: privSecretB)),
          clock: EngineClock(monotonic: 6200, unix: 1_700_002_020)
        )
      }
      let beta = try #require(try runtime.fetchChannel(query: .byIndex(radioId: radioId, index: 1)))
      let betaId = try ChannelId(data: beta.id)
      #expect(beta.kind == .private && beta.slotIndex == 1)

      let displacedAlpha = try #require(try runtime.fetchChannel(query: .byId(channelId: alphaId)))
      #expect(displacedAlpha.slotIndex == nil)

      let alphaKey = FfiConversationKey.channel(radioId: radioId, channelId: alphaId)
      let alphaWindow = try runtime.fetchMessageWindow(target: alphaKey, anchorSortDate: nil, limit: 20)
      #expect(alphaWindow.messages.count == 1)
      #expect(alphaWindow.messages[0].content == .text(text: "alpha msg", hasInlineMedia: false))
      #expect(try runtime.fetchLastMessages(radioId: radioId, contactIds: [], channelIds: [alphaId], limit: 5).count == 1)

      expectFfiError("ChannelNotSlotted", { $0 == .Op(error: .channelNotSlotted) }) {
        _ = try runtime.sendChannelMessageReturning(
          messageId: Data(repeating: 0x6B, count: 16),
          channelId: alphaId,
          text: "unslotted fail",
          textType: 0,
          isResend: false,
          forceGroupText: false,
          clock: EngineClock(monotonic: 6300, unix: 1_700_002_030)
        )
      }

      observer.drainAll()
      try await ackRadioWrite(mono: 6400, unix: 1_700_002_040) {
        try await runtime.applyRadioWrite(
          write: .deleteChannel(radioId: radioId, channelId: betaId),
          clock: EngineClock(monotonic: 6400, unix: 1_700_002_040)
        )
      }
      #expect(try runtime.fetchChannel(query: .byId(channelId: betaId)) == nil)
      #expect(try runtime.fetchRadioChannelSlots(radioId: radioId).count == 1)

      try runtime.transportDisconnected(
        generation: gen,
        reason: .localDisconnect,
        clock: EngineClock(monotonic: 6500, unix: 1_700_002_050)
      )
      try await runtime.applyRadioWrite(
        write: .deleteChannel(radioId: radioId, channelId: alphaId),
        clock: EngineClock(monotonic: 6510, unix: 1_700_002_050)
      )
      #expect(try runtime.fetchChannel(query: .byId(channelId: alphaId)) == nil)
      #expect(try runtime.fetchMessageWindow(target: alphaKey, anchorSortDate: nil, limit: 20).messages.isEmpty)
    }
  }

  @Test
  func `Wave 3A raw-byte media, structured reactions, SQLite text rules, migration, and MECP search`() async throws {
    initLogging()
    try await withTempDirs { _, dbDir, stagingDir in
      let cancel = FfiCancelToken()
      let migRadioBytes = Data(repeating: 0x71, count: 16)
      let migRadioId = try RadioId(data: migRadioBytes)
      let roomId = Data(repeating: 0x72, count: 16)
      let ruleId = Data(repeating: 0x73, count: 16)

      let writer = try FfiLocalMigrationWriter.create(dbDir: dbDir, stagingDir: stagingDir, nowSecs: 1_700_000_000)
      _ = try writer.ingestJsonBatch(table: .devices, rowsJson: deviceMigrationJson(radioId: migRadioBytes), cancel: cancel)
      _ = try writer.ingestJsonBatch(
        table: .remoteNodeSessions,
        rowsJson: sessionMigrationJson(id: roomId, radioId: migRadioBytes, pk: Data(repeating: 0x74, count: 32), name: "MediaRoom", lastMsg: 1_700_000_200),
        cancel: cancel
      )
      let roomMediaMsg = roomMsgJson(
        id: Data(repeating: 0x75, count: 16), sessionId: roomId, prefix: Data([0xAA, 0xBB, 0xCC, 0xDD]),
        text: "im3:ABCD", ts: 1_700_000_200, createdAt: 1_700_000_200, dedup: "swift-rm-media"
      )
      let roomMecpMsg = roomMsgJson(
        id: Data(repeating: 0x76, count: 16), sessionId: roomId, prefix: Data([0xAA, 0xBB, 0xCC, 0xDD]),
        text: "MECP/0/M01 T01 ridge", ts: 1_700_000_201, createdAt: 1_700_000_201, dedup: "swift-rm-mecp"
      )
      _ = try writer.ingestJsonBatch(table: .roomMessages, rowsJson: "[\(roomMediaMsg),\(roomMecpMsg)]", cancel: cancel)
      let textRulesJson = """
      [{"rules":[{"id":\(jsonBytes(ruleId)),"phrase":"spammer","lookIn":"message","match":"contains"}],"selections":[{"kind":"directMessage","mode":"all","fixedKeys":[]}]}]
      """
      #expect(try writer.ingestJsonBatch(table: .textRules, rowsJson: textRulesJson, cancel: cancel) == 1)
      try writer.finalize(fingerprint: "swift-wave3a-fp", cancel: cancel)

      let observer = RecordingObserver()
      let runtime = try Mc1Runtime.open(dbDir: dbDir, stagingDir: stagingDir, observer: observer, secretStore: NoopSecretStore())
      defer { runtime.shutdown() }

      let canonicalRadioBytes = try #require(try runtime.fetchDevices().first?.radioId)
      let canonicalRadioId = try RadioId(data: canonicalRadioBytes)
      let canonicalRoomId = try #require(try runtime.fetchRoomMemberships(query: .byRadio(radioId: canonicalRadioId, connectedOnly: false)).first?.membership.id)
      let roomRows = try runtime.fetchRoomMessages(radioId: canonicalRadioId, roomMembershipId: canonicalRoomId, limit: nil, offset: nil)
      #expect(roomRows.count == 2)
      #expect(roomRows[0].hasInlineMedia)
      #expect(!roomRows[1].hasInlineMedia)

      let mecpHits = try runtime.searchConversationPage(
        radioId: canonicalRadioId,
        target: .room(roomMembershipId: canonicalRoomId),
        query: FfiMessageSearchFilter(rawQuery: "injury"),
        limit: 20,
        cancel: cancel
      ).hits
      #expect(mecpHits.count == 1 && mecpHits[0].text == "MECP/0/M01 T01 ridge")

      // SQLite TextRules CRUD
      let migratedRules = try runtime.fetchTextRules()
      #expect(migratedRules.count == 1 && migratedRules[0].phrase == "spammer")
      let rule2 = TextRule(id: Data(repeating: 0x77, count: 16), phrase: "noise", lookIn: .sender, matchKind: .wholeField)
      #expect(try runtime.upsertTextRule(rule: rule2))
      #expect(try runtime.fetchTextRules().count == 2)
      #expect(try runtime.deleteTextRule(id: ruleId))
      try runtime.replaceTextRules(rules: [rule2])
      let key = TextRulesKey(radioId: canonicalRadioId.data, conversationId: canonicalRoomId)
      try runtime.setTextRulesSelection(kind: .room, selection: .fixed([key]))
      #expect(try runtime.setConversationTextRulesOverride(kind: .room, key: key, enabled: nil))
      let pref = try runtime.fetchTextRulesPreference()
      #expect(pref.rules.count == 1)
      try runtime.saveTextRulesPreference(preference: pref)

      // Live fw=11 radio for EnqueueChannelDatagram + *_bytes decoders + structured reactions
      let (gen, liveRadioId) = try connectHandshake(
        runtime: runtime, observer: observer, transportId: Data(repeating: 0x78, count: 16),
        publicKey: Data(repeating: 0x79, count: 32), nodeName: "Wave3Swift", firmwareVersion: 11
      )
      observer.drainAll()
      let pubCh = try #require(try runtime.fetchChannel(query: .byIndex(radioId: liveRadioId, index: 0)))
      let pubChId = try ChannelId(data: pubCh.id)

      var pixelsLe = Data(repeating: 0, count: 16 * 16 * 2)
      pixelsLe[0] = 2
      let raster = McoImageRaster(width: 16, height: 16, profile: 2, pixelsLe: pixelsLe, transparentColor: nil)
      let encodedImg = try mcoImageEncodeRaster(image: raster, transport: .channelData, senderNameByteCount: 10, nonce: 42)
      let imgBlob = try #require(mcoImageDataField(text: encodedImg.text, senderName: "Wave3Swift"))
      let imgMsgId = Data(repeating: 0x7A, count: 16)
      _ = try runtime.sendChannelDatagramReturning(
        messageId: imgMsgId,
        channelId: pubChId,
        payloadKind: .mcoImage,
        mediaBlob: imgBlob,
        isResend: false,
        clock: EngineClock(monotonic: 5000, unix: 1_700_002_000)
      )
      guard case let .sendFrame(_, w1, _) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("expected SendChannelData"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: w1, outcome: .acked, clock: EngineClock(monotonic: 5005, unix: 1_700_002_000))
      try runtime.inboundFrame(generation: gen, bytes: Data([0x00]), clock: EngineClock(monotonic: 5010, unix: 1_700_002_000))
      #expect(observer.waitFor {
        if case let .messageStatusResolved(messageId, status, _, _) = $0 {
          return messageId == imgMsgId && status == .channelOutgoing(.sent)
        }
        return false
      } != nil)

      let imgView = try #require(try runtime.fetchMessageById(id: imgMsgId))
      #expect(imgView.message.status == .channelOutgoing(.sent))
      #expect(imgView.message.admittedSeq > 0)
      guard case let .mcoImageBytes(imgBytes) = imgView.content else {
        Issue.record("expected .mcoImageBytes"); return
      }
      if case let .document(doc) = mcoImageDecodeBytes(bytes: imgBytes) {
        #expect(doc.width == 16 && doc.height == 16)
      } else {
        Issue.record("expected .document from mcoImageDecodeBytes")
      }

      let ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
      let seqBlob = try #require(meshSeqDataField(text: ringtone, senderName: "Wave3Swift", sendTime: 1_700_002_001))
      let seqMsgId = Data(repeating: 0x7B, count: 16)
      _ = try runtime.sendChannelDatagramReturning(
        messageId: seqMsgId,
        channelId: pubChId,
        payloadKind: .meshSeq,
        mediaBlob: seqBlob,
        isResend: false,
        clock: EngineClock(monotonic: 5020, unix: 1_700_002_001)
      )
      guard case let .sendFrame(_, w2, _) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("expected SendChannelData for MeshSeq"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: w2, outcome: .acked, clock: EngineClock(monotonic: 5025, unix: 1_700_002_001))
      try runtime.inboundFrame(generation: gen, bytes: Data([0x00]), clock: EngineClock(monotonic: 5030, unix: 1_700_002_001))

      let seqView = try #require(try runtime.fetchMessageById(id: seqMsgId))
      guard case let .meshSeqBytes(seqBytes) = seqView.content else {
        Issue.record("expected .meshSeqBytes"); return
      }
      let seqSummary = try #require(parseMeshSeqBytes(bytes: seqBytes))
      #expect(seqSummary.isPlayable && seqSummary.canonicalText == ringtone)
      #expect(fastMeshSeqSummaryBytes(bytes: seqBytes, fallbackTitle: "Music sequence") == "Music sequence")
      let seqPlan = try #require(prepareMeshSeqPlanBytes(bytes: seqBytes, cancel: nil))
      #expect(seqPlan.isPlayable())

      // Structured reactions + RetryReaction / DeleteReaction + PushEvents
      #expect(parseReactionSummary(summary: "🔥:2,👍:1") == [
        FfiReactionSummary(emoji: "🔥", count: 2),
        FfiReactionSummary(emoji: "👍", count: 1)
      ])
      observer.drainAll()
      let rxnId = Data(repeating: 0x7C, count: 16)
      try runtime.dispatchSessionAction(
        action: .enqueueReaction(
          reactionId: rxnId, targetMessageId: imgMsgId, emoji: "🔥",
          contactId: nil, channelId: pubChId, senderName: "Wave3Swift"
        ),
        clock: EngineClock(monotonic: 5040, unix: 1_700_002_002)
      )
      #expect(try runtime.fetchActiveOutgoingReactions(radioId: liveRadioId).count == 1)
      guard case let .sendFrame(_, w3, _) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("expected reaction frame"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: w3, outcome: .acked, clock: EngineClock(monotonic: 5045, unix: 1_700_002_002))
      try runtime.inboundFrame(generation: gen, bytes: Data([0x01, 0x04]), clock: EngineClock(monotonic: 5050, unix: 1_700_002_002))
      #expect(observer.waitFor {
        if case let .reactionStatusResolved(_, rid, _, status, _, _, _) = $0 {
          return rid == rxnId && status == .outgoingFailed
        }
        return false
      } != nil)
      #expect(try runtime.fetchActiveOutgoingReactions(radioId: liveRadioId).first?.status == .outgoingFailed)

      try runtime.dispatchSessionAction(
        action: .retryReaction(reactionId: rxnId),
        clock: EngineClock(monotonic: 5052, unix: 1_700_002_002)
      )
      guard case let .sendFrame(_, w4, _) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("expected retried reaction frame"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: w4, outcome: .acked, clock: EngineClock(monotonic: 5055, unix: 1_700_002_002))
      try runtime.inboundFrame(generation: gen, bytes: Data([0x00]), clock: EngineClock(monotonic: 5058, unix: 1_700_002_002))
      #expect(observer.waitFor {
        if case let .reactionStatusResolved(_, rid, _, status, _, _, _) = $0 {
          return rid == rxnId && status == .outgoingSent
        }
        return false
      } != nil)
      #expect(try runtime.fetchReactionSummary(messageId: imgMsgId) == [FfiReactionSummary(emoji: "🔥", count: 1)])
      #expect(try runtime.fetchMessageById(id: imgMsgId)?.reactionSummary == [FfiReactionSummary(emoji: "🔥", count: 1)])

      try runtime.dispatchSessionAction(
        action: .deleteReaction(reactionId: rxnId),
        clock: EngineClock(monotonic: 5060, unix: 1_700_002_003)
      )
      #expect(observer.waitFor {
        if case let .reactionDeleted(_, rid, _, _, _, _) = $0 { return rid == rxnId }
        return false
      } != nil)
      #expect(try runtime.fetchReactionSummary(messageId: imgMsgId).isEmpty)
    }
  }

  @Test
  func `Scoped secrets, split memberships and admin targets, PrefixMatch, snapshots, and FieldPatch`() async throws {
    initLogging()
    try await withTempDirs { tmp, dbDir, stagingDir in
      let observer = RecordingObserver()
      let secrets = ScopedSecretStore()
      let runtime = try Mc1Runtime.open(
        dbDir: dbDir,
        stagingDir: stagingDir,
        observer: observer,
        secretStore: secrets
      )
      defer { runtime.shutdown() }

      let radioPk = Data(repeating: 0xB2, count: 32)
      let (gen, radioId) = try connectHandshake(
        runtime: runtime,
        observer: observer,
        transportId: Data(repeating: 0xB1, count: 16),
        publicKey: radioPk,
        nodeName: "SplitRadio"
      )
      observer.drainAll()

      func addContact(pk: Data, type: ContactType, name: String, mono: UInt64, unix: UInt32) async throws {
        let contact = MeshContact(
          publicKey: pk,
          contactType: type,
          flags: 0,
          outPath: MeshPath(hashSize: 0, bytes: Data()),
          advertisedName: name,
          lastAdvertisementSecs: unix,
          latitudeE6: 0,
          longitudeE6: 0,
          lastModifiedSecs: unix
        )
        let task = Task {
          try await runtime.applyRadioWrite(
            write: .addContact(contact: contact),
            clock: EngineClock(monotonic: mono, unix: unix)
          )
        }
        guard case let .sendFrame(_, wId, _) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
          Issue.record("expected AddContact frame"); return
        }
        try runtime.writeCompleted(generation: gen, writeId: wId, outcome: .acked, clock: EngineClock(monotonic: mono + 5, unix: unix))
        try runtime.inboundFrame(generation: gen, bytes: Data([0x00]), clock: EngineClock(monotonic: mono + 8, unix: unix))
        try await task.value
      }

      var pkA = Data(repeating: 0x42, count: 32)
      pkA[31] = 0x01
      var pkB = Data(repeating: 0x42, count: 32)
      pkB[31] = 0x02
      var pkRoom = Data(repeating: 0x77, count: 32)
      pkRoom[31] = 0x03

      try await addContact(pk: pkA, type: .chat, name: "Alpha", mono: 2100, unix: 1_700_000_010)
      try await addContact(pk: pkB, type: .chat, name: "Beta", mono: 2200, unix: 1_700_000_011)
      try await addContact(pk: pkRoom, type: .room, name: "SharedRoom", mono: 2300, unix: 1_700_000_012)

      // PrefixMatch: none, unique, ambiguous
      #expect(try runtime.fetchContactByPrefix(radioId: radioId, publicKeyPrefix: Data([0x99, 0x88])) == .none)
      let uniqueMatch = try runtime.fetchContactByPrefix(radioId: radioId, publicKeyPrefix: Data([0x77, 0x77]))
      guard case let .unique(matchedRoom) = uniqueMatch else {
        Issue.record("expected .unique prefix match"); return
      }
      #expect(matchedRoom.publicKey == pkRoom)
      #expect(try runtime.fetchContactByPrefix(radioId: radioId, publicKeyPrefix: Data([0x42, 0x42])) == .ambiguous)

      // FieldPatch: Set -> Unchanged -> Clear
      let alpha = try #require(try runtime.fetchContact(query: .byPublicKey(radioId: radioId, publicKey: pkA)))
      let alphaCid = try ContactId(data: alpha.id)
      let afterSet = try #require(try runtime.updateContactLocalFieldsReturning(
        contactId: alphaCid,
        nickname: .set(value: "AlphaNick"),
        isBlocked: nil,
        isFavorite: nil,
        clearRemoteCli: false,
        isPinned: true,
        isMuted: nil,
        ocv: .set(preset: "liIon", customArray: "[4200,3700]"),
        clock: EngineClock(monotonic: 2400, unix: 1_700_000_015)
      ))
      #expect(afterSet.nickname == "AlphaNick" && afterSet.ocvPreset == "liIon" && afterSet.customOcvArrayString == "[4200,3700]")

      let afterUnchanged = try #require(try runtime.updateContactLocalFieldsReturning(
        contactId: alphaCid,
        nickname: .unchanged,
        isBlocked: nil,
        isFavorite: nil,
        clearRemoteCli: false,
        isPinned: nil,
        isMuted: true,
        ocv: .unchanged,
        clock: EngineClock(monotonic: 2410, unix: 1_700_000_016)
      ))
      #expect(afterUnchanged.nickname == "AlphaNick" && afterUnchanged.ocvPreset == "liIon" && afterUnchanged.isMuted)

      let afterClear = try #require(try runtime.updateContactLocalFieldsReturning(
        contactId: alphaCid,
        nickname: .clear,
        isBlocked: nil,
        isFavorite: nil,
        clearRemoteCli: false,
        isPinned: nil,
        isMuted: nil,
        ocv: .clear,
        clock: EngineClock(monotonic: 2420, unix: 1_700_000_017)
      ))
      #expect(afterClear.nickname == nil && afterClear.ocvPreset == nil && afterClear.customOcvArrayString == nil)

      // Modality-isolated snapshots + LppSensorType + hasAnyHistory
      #expect(try !runtime.fetchNodeStatusSnapshotHistory(nodePublicKey: pkRoom, sinceSecs: nil).hasAnyHistory)
      try runtime.applyPureStoreMutation(
        mutation: .recordSelfTelemetrySnapshot(
          radioId: radioId,
          nodePublicKey: PublicKey(data: radioPk),
          telemetry: [
            TelemetrySnapshotEntryDto(channel: 1, isMcuTemperature: false, sensorType: .voltage, value: 4.12),
            TelemetrySnapshotEntryDto(channel: 2, isMcuTemperature: true, sensorType: .temperature, value: 28.5)
          ],
          latitude: 37.7749,
          longitude: -122.4194,
          altitude: 15.0,
          capturedAt: 1_700_000_020
        )
      )
      let selfSnaps = try runtime.fetchNodeStatusSnapshots(query: .selfTelemetry(radioId: radioId, publicKey: radioPk))
      #expect(selfSnaps.count == 2)
      let telSnap = try #require(selfSnaps.first { $0.sampleKind == .telemetry })
      #expect(telSnap.batteryMillivolts == 4120)
      #expect(telSnap.telemetryEntries?.first?.sensorType == .voltage)
      #expect(telSnap.telemetryEntries?.last?.isMcuTemperature == true)

      // Scoped FfiSecretStore + RoomMembershipView vs RemoteAdminTargetView
      let roomPublicKey = try PublicKey(data: pkRoom)
      let joinTask = Task {
        try await runtime.loginRemote(
          target: .joinRoom(
            contactId: matchedRoom.id,
            password: .explicit(Data("member-pw".utf8)),
            passwordPersistence: .storeOrDelete(remember: true),
            useFloodOverride: false
          ),
          onFloodRetry: nil,
          clock: EngineClock(monotonic: 3000, unix: 1_700_000_025),
          cancel: nil
        )
      }
      guard case let .sendFrame(_, wJoin, _) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("expected JoinRoom SendLogin"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: wJoin, outcome: .acked, clock: EngineClock(monotonic: 3005, unix: 1_700_000_025))
      var sentFrame = Data([0x06, 0x00, 0x21, 0x21, 0x21, 0x21])
      sentFrame.append(leBytes(UInt32(5000)))
      try runtime.inboundFrame(generation: gen, bytes: sentFrame, clock: EngineClock(monotonic: 3008, unix: 1_700_000_025))
      var loginOk = Data([0x85, 0x00])
      loginOk.append(pkRoom.prefix(6))
      loginOk.append(Data([0x01, 0x02]))
      try runtime.inboundFrame(generation: gen, bytes: loginOk, clock: EngineClock(monotonic: 3010, unix: 1_700_000_025))
      let joinOutcome = try await joinTask.value
      #expect(joinOutcome.scope == .roomMember)

      let adminTask = Task {
        try await runtime.loginRemote(
          target: .node(
            publicKey: roomPublicKey,
            role: 3,
            name: "SharedRoom",
            password: .explicit(Data("admin-pw".utf8)),
            passwordPersistence: .storeOrDelete(remember: true),
            requireAdmin: true,
            isBackground: false,
            useFloodOverride: false
          ),
          onFloodRetry: nil,
          clock: EngineClock(monotonic: 3100, unix: 1_700_000_026),
          cancel: nil
        )
      }
      guard case let .sendFrame(_, wAdmin, _) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("expected Admin SendLogin"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: wAdmin, outcome: .acked, clock: EngineClock(monotonic: 3105, unix: 1_700_000_026))
      try runtime.inboundFrame(generation: gen, bytes: sentFrame, clock: EngineClock(monotonic: 3108, unix: 1_700_000_026))
      var adminOk = Data([0x85, 0x01])
      adminOk.append(pkRoom.prefix(6))
      adminOk.append(Data([0x01, 0x02]))
      try runtime.inboundFrame(generation: gen, bytes: adminOk, clock: EngineClock(monotonic: 3110, unix: 1_700_000_026))
      let adminOutcome = try await adminTask.value
      #expect(adminOutcome.scope == .remoteAdmin)
      #expect(adminOutcome.id != joinOutcome.id)
      #expect(secrets.string(scope: .roomMember, publicKey: roomPublicKey) == "member-pw")
      #expect(secrets.string(scope: .remoteAdmin, publicKey: roomPublicKey) == "admin-pw")

      let connectedRooms = try runtime.fetchRoomMemberships(query: .byRadio(radioId: radioId, connectedOnly: true))
      let connectedAdmins = try runtime.fetchRemoteAdminTargets(query: .byRadio(radioId: radioId, connectedOnly: true))
      #expect(connectedRooms.count == 1 && connectedRooms[0].membership.id == joinOutcome.id && connectedRooms[0].isConnected)
      #expect(connectedAdmins.count == 1 && connectedAdmins[0].target.id == adminOutcome.id && connectedAdmins[0].isConnected)

      // Backup manifest reports split roomMembershipCount and remoteAdminTargetCount
      let backupURL = tmp.appendingPathComponent("split.mc1backup")
      let cancel = FfiCancelToken()
      let exported = try runtime.exportBackupToPath(
        outputPath: backupURL.path,
        exportDate: 1_700_000_030,
        appVersion: "2.0.0",
        appBuild: "200",
        userDefaults: nil,
        cancel: cancel
      )
      #expect(exported.manifest.roomMembershipCount == 1)
      #expect(exported.manifest.remoteAdminTargetCount == 1)

      // StatusTail + fetchNodeStatusSnapshotHistory + fetchLatestNodeStatusSnapshotByKind
      let statusTask = Task {
        try await runtime.requestRemoteStatus(
          target: FfiRemoteTarget(publicKey: roomPublicKey, isBackground: false, allowFloodFallback: false),
          contactTypeRaw: 3,
          clock: EngineClock(monotonic: 3200, unix: 1_700_000_035),
          cancel: nil
        )
      }
      guard case let .sendFrame(_, wStatus, _) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("expected StatusRequest"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: wStatus, outcome: .acked, clock: EngineClock(monotonic: 3205, unix: 1_700_000_035))
      try runtime.inboundFrame(generation: gen, bytes: sentFrame, clock: EngineClock(monotonic: 3208, unix: 1_700_000_035))
      var statusPayload = Data(repeating: 0, count: 52)
      statusPayload.replaceSubrange(0..<2, with: leBytes(UInt16(3950)))
      statusPayload.replaceSubrange(20..<24, with: leBytes(UInt32(3600)))
      statusPayload.replaceSubrange(48..<50, with: leBytes(UInt16(7)))
      statusPayload.replaceSubrange(50..<52, with: leBytes(UInt16(5)))
      var statusResp = Data([0x87, 0x00])
      statusResp.append(pkRoom.prefix(6))
      statusResp.append(statusPayload)
      try runtime.inboundFrame(generation: gen, bytes: statusResp, clock: EngineClock(monotonic: 3210, unix: 1_700_000_035))
      let status = try await statusTask.value
      #expect(status.tail == .room52(postedCount: 7, postPushCount: 5))

      let fullHist = try runtime.fetchNodeStatusSnapshotHistory(nodePublicKey: pkRoom, sinceSecs: nil)
      #expect(fullHist.hasAnyHistory && fullHist.snapshots.count == 1)
      let emptyHist = try runtime.fetchNodeStatusSnapshotHistory(nodePublicKey: pkRoom, sinceSecs: 1_700_099_000)
      #expect(emptyHist.snapshots.isEmpty && emptyHist.hasAnyHistory)
      let latestStatus = try #require(try runtime.fetchLatestNodeStatusSnapshotByKind(nodePublicKey: pkRoom, sampleKind: .status))
      #expect(latestStatus.batteryMillivolts == 3950)
      #expect(try runtime.fetchLatestNodeStatusSnapshotByKind(nodePublicKey: pkRoom, sampleKind: .telemetry) == nil)

      // Disconnect and DeleteDevice: orphaned secrets in both scopes must be deleted.
      try runtime.transportDisconnected(
        generation: gen,
        reason: .bondLost,
        clock: EngineClock(monotonic: 4000, unix: 1_700_000_040)
      )
      #expect(
        observer.waitFor {
          if case .connectionStateChanged(.disconnected(generation: gen, reason: .bondLost)) = $0 {
            true
          } else {
            false
          }
        } != nil
      )
      try runtime.applyEngineMutation(
        mutation: .deleteDevice(radioId: radioId),
        monotonicMs: 4100,
        unixSecs: 1_700_000_041
      )
      #expect(secrets.string(scope: .roomMember, publicKey: roomPublicKey) == nil)
      #expect(secrets.string(scope: .remoteAdmin, publicKey: roomPublicKey) == nil)
    }
  }

  @Test
  func `Node directory, typed packet paths, trace hash width, flood scope, preferences, and room admin CLI`() async throws {
    initLogging()
    try await withTempDirs { tmp, dbDir, stagingDir in
      let observer = RecordingObserver()
      let secrets = ScopedSecretStore()
      let runtime = try Mc1Runtime.open(dbDir: dbDir, stagingDir: stagingDir, observer: observer, secretStore: secrets)
      defer { runtime.shutdown() }

      // Outbound 0xFF means flood; inbound 0xFF means direct arrival.
      #expect(decodeOutboundRoute(outPathLength: 0xFF, outPath: Data()) == .flood)
      #expect(
        decodeOutboundRoute(outPathLength: 0x42, outPath: Data([0xAA, 0xBB, 0xCC, 0xDD])) ==
          .direct(hashWidth: .twoByte, hops: [Data([0xAA, 0xBB]), Data([0xCC, 0xDD])])
      )
      #expect(
        decodeMessagePacketPath(pathLength: 0xFF, pathNodes: Data(), routeType: nil) ==
          .remainingDirectHops(hashWidth: .oneByte, hopCount: 0, hops: [])
      )
      #expect(
        decodeMessagePacketPath(pathLength: 0x02, pathNodes: Data([0x11, 0x22]), routeType: 1) ==
          .traversedFloodHops(hashWidth: .oneByte, hopCount: 2, hops: [Data([0x11]), Data([0x22])])
      )

      let (gen, radioId) = try connectHandshake(
        runtime: runtime, observer: observer, transportId: Data(repeating: 0x61, count: 16),
        publicKey: Data(repeating: 0x62, count: 32), nodeName: "TypedRadio"
      )
      observer.drainAll()

      let pkSaved = Data(repeating: 0x71, count: 32)
      let pkMerged = Data(repeating: 0x72, count: 32)
      var pkUnknown = Data(repeating: 0x72, count: 32)
      pkUnknown[1] = 0x99

      for (pk, ctype, name, mono) in [
        (pkSaved, ContactType.repeater, "SavedRep", UInt64(2000)),
        (pkMerged, ContactType.room, "AdminRoom", UInt64(2050)),
      ] {
        let task = Task {
          try await runtime.applyRadioWrite(
            write: .addContact(contact: MeshContact(
              publicKey: pk, contactType: ctype, flags: ContactFlags(0),
              outPath: MeshPath(hashSize: 0, bytes: Data()), advertisedName: name,
              lastAdvertisementSecs: 1_700_000_010, latitudeE6: 37_770_000, longitudeE6: -122_410_000,
              lastModifiedSecs: 1_700_000_010
            )),
            clock: EngineClock(monotonic: mono, unix: 1_700_000_010)
          )
        }
        guard case let .sendFrame(_, w, _) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
          Issue.record("expected AddContact"); return
        }
        try runtime.writeCompleted(generation: gen, writeId: w, outcome: .acked, clock: EngineClock(monotonic: mono + 5, unix: 1_700_000_010))
        try runtime.inboundFrame(generation: gen, bytes: Data([0x00]), clock: EngineClock(monotonic: mono + 10, unix: 1_700_000_010))
        try await task.value
      }

      func newAdvertFrame(pk: Data, typeByte: UInt8, name: String, advertSecs: UInt32) -> Data {
        var frame = Data([0x8A])
        frame.append(pk)
        frame.append(Data([typeByte, 0x00, 0xFF]))
        frame.append(Data(repeating: 0, count: 64))
        frame.append(padded(name, 32))
        frame.append(leBytes(advertSecs))
        frame.append(leBytes(Int32(37_780_000)))
        frame.append(leBytes(Int32(-122_420_000)))
        frame.append(leBytes(advertSecs))
        return frame
      }
      try runtime.inboundFrame(
        generation: gen, bytes: newAdvertFrame(pk: pkMerged, typeByte: 3, name: "AdminRoom", advertSecs: 1_700_000_012),
        clock: EngineClock(monotonic: 2100, unix: 1_700_000_012)
      )
      try runtime.inboundFrame(
        generation: gen, bytes: newAdvertFrame(pk: pkUnknown, typeByte: 0x7F, name: "MysteryNode", advertSecs: 1_700_000_013),
        clock: EngineClock(monotonic: 2110, unix: 1_700_000_013)
      )
      _ = try runtime.prepareForBackground(timeoutMs: 500, monotonicMs: 2120, unixSecs: 1_700_000_013)

      let dir = try runtime.fetchMeshNodeDirectory(radioId: radioId)
      #expect(dir.entries.count == 3)
      let merged = try #require(try runtime.fetchMeshNodeByPublicKey(radioId: radioId, publicKey: pkMerged))
      #expect(merged.source == .merged && merged.nodeType == .room)
      let mergedContactId = try #require(merged.contactId)
      let unknownNode = try #require(try runtime.fetchMeshNodeByPublicKey(radioId: radioId, publicKey: pkUnknown))
      #expect(unknownNode.source == .discoveredOnly && unknownNode.nodeType == .unknown(0x7F))
      if case let .ambiguous(entries) = try runtime.fetchMeshNodeByPrefix(radioId: radioId, publicKeyPrefix: Data([0x72])) {
        #expect(entries.count == 2)
      } else {
        Issue.record("expected Ambiguous MeshNodePrefixMatch")
      }
      if case let .unique(entry) = try runtime.fetchMeshNodeByPrefix(radioId: radioId, publicKeyPrefix: Data([0x71])) {
        #expect(entry.source == .savedContact && entry.nodeType == .repeater)
      } else {
        Issue.record("expected Unique MeshNodePrefixMatch")
      }

      // RoutingHashWidth on setPathHashMode & TraceHashWidth + isAutoReturn on SavedTracePathDto + executeTrace
      let hashTask = Task {
        try await runtime.setPathHashMode(width: .threeByte, clock: EngineClock(monotonic: 2200, unix: 1_700_000_020))
      }
      guard case let .sendFrame(_, wHash, _) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("expected SetPathHashMode"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: wHash, outcome: .acked, clock: EngineClock(monotonic: 2205, unix: 1_700_000_020))
      try runtime.inboundFrame(generation: gen, bytes: Data([0x00]), clock: EngineClock(monotonic: 2210, unix: 1_700_000_020))
      #expect(try await hashTask.value == .threeByte)

      let tracePathId = Data(repeating: 0x78, count: 16)
      try runtime.applyPureStoreMutation(mutation: .createSavedTracePath(
        id: tracePathId, radioId: radioId, name: "FourByteLoop",
        pathBytes: Data([0x11, 0x22, 0x33, 0x44]), hashWidth: .fourByte, isAutoReturn: true,
        createdDate: 1_700_000_021, initialRun: nil
      ))
      let savedTraces = try runtime.fetchSavedTracePaths(query: .byId(id: tracePathId))
      #expect(savedTraces.count == 1 && savedTraces[0].hashWidth == .fourByte && savedTraces[0].isAutoReturn)

      let eightByteTraceId = Data(repeating: 0x79, count: 16)
      try runtime.applyPureStoreMutation(mutation: .createSavedTracePath(
        id: eightByteTraceId, radioId: radioId, name: "EightByteLoop",
        pathBytes: Data([0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88]), hashWidth: .eightByte, isAutoReturn: false,
        createdDate: 1_700_000_022, initialRun: nil
      ))
      let savedEightTraces = try runtime.fetchSavedTracePaths(query: .byId(id: eightByteTraceId))
      #expect(savedEightTraces.count == 1 && savedEightTraces[0].hashWidth == .eightByte && !savedEightTraces[0].isAutoReturn)

      let traceTask = Task {
        try await runtime.executeTrace(
          radioId: radioId, tag: 0x5566_7788, hashWidth: .fourByte,
          path: Data([0x11, 0x22, 0x33, 0x44]), mode: .pathTrace,
          clock: EngineClock(monotonic: 2300, unix: 1_700_000_025)
        )
      }
      guard case let .sendFrame(_, wTrace, traceCmd) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("expected SendTrace"); return
      }
      #expect(traceCmd[9] == 2)
      try runtime.writeCompleted(generation: gen, writeId: wTrace, outcome: .acked, clock: EngineClock(monotonic: 2305, unix: 1_700_000_025))
      var sentFrame = Data([0x06, 0x00, 0x00, 0x00, 0x00, 0x00])
      sentFrame.append(leBytes(UInt32(1500)))
      try runtime.inboundFrame(generation: gen, bytes: sentFrame, clock: EngineClock(monotonic: 2308, unix: 1_700_000_025))
      var traceReply = Data([0x89, 0x00, 0x04, 0x02])
      traceReply.append(leBytes(UInt32(0x5566_7788)))
      traceReply.append(leBytes(UInt32(0)))
      traceReply.append(Data([0x11, 0x22, 0x33, 0x44, 24, 12]))
      try runtime.inboundFrame(generation: gen, bytes: traceReply, clock: EngineClock(monotonic: 2350, unix: 1_700_000_025))
      if case let .traceData(trace, _) = try await traceTask.value {
        #expect(trace.path == [
          .intermediate(hopHash: Data([0x11, 0x22, 0x33, 0x44]), snrQuarterDb: 24),
          .localReceiverSnr(snrQuarterDb: 12),
        ])
      } else {
        Issue.record("expected TraceExecutionOutput.traceData")
      }

      // FloodScope on ChannelDto + SetChannelFloodScope
      let publicCh = try #require(try runtime.fetchChannel(query: .byIndex(radioId: radioId, index: 0)))
      #expect(publicCh.floodScope == .inherit)
      let scopedCh = try #require(try runtime.updateChannelPreferencesReturning(
        channelId: ChannelId(data: publicCh.id),
        isPinned: nil,
        notificationLevel: nil,
        floodScope: .named("bay-area")
      ))
      #expect(scopedCh.floodScope == .named("bay-area"))
      try runtime.applyEngineMutation(
        mutation: .addKnownRegion(radioId: radioId, region: "bay-area"),
        monotonicMs: 2360, unixSecs: 1_700_000_026
      )
      observer.drainAll()
      try runtime.applyEngineMutation(
        mutation: .removeKnownRegion(radioId: radioId, region: "bay-area"),
        monotonicMs: 2370, unixSecs: 1_700_000_027
      )
      #expect(observer.waitDirtyScopes { ($0 & 0x04) != 0 } != nil)
      let resetCh = try #require(try runtime.fetchChannel(query: .byId(channelId: ChannelId(data: publicCh.id))))
      #expect(resetCh.floodScope == .inherit)

      // Admin RoomMembership supports remote CLI and non-deleting disconnect
      let joinTask = Task {
        try await runtime.loginRemote(
          target: .joinRoom(
            contactId: mergedContactId,
            password: .explicit(Data("room-adm".utf8)),
            passwordPersistence: .storeOrDelete(remember: true),
            useFloodOverride: false
          ),
          onFloodRetry: nil,
          clock: EngineClock(monotonic: 2400, unix: 1_700_000_030),
          cancel: nil
        )
      }
      guard case let .sendFrame(_, wJoin, _) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("expected JoinRoom SendLogin"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: wJoin, outcome: .acked, clock: EngineClock(monotonic: 2405, unix: 1_700_000_030))
      try runtime.inboundFrame(generation: gen, bytes: sentFrame, clock: EngineClock(monotonic: 2408, unix: 1_700_000_030))
      try runtime.inboundFrame(
        generation: gen, bytes: Data([0x85, 0x01]) + pkMerged.prefix(6) + Data([0x02, 0x01]),
        clock: EngineClock(monotonic: 2410, unix: 1_700_000_030)
      )
      let roomLogin = try await joinTask.value
      #expect(roomLogin.isAdmin)

      let cliTask = Task {
        try await runtime.sendRemoteCli(
          target: .remoteAdminTarget(targetId: roomLogin.id, acceptsAnyResponse: false),
          command: "get name", timeoutMs: 1000,
          clock: EngineClock(monotonic: 2500, unix: 1_700_000_035), cancel: nil
        )
      }
      guard case let .sendFrame(_, wCli, cliBytes) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("expected SendMessage CLI"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: wCli, outcome: .acked, clock: EngineClock(monotonic: 2505, unix: 1_700_000_035))
      try runtime.inboundFrame(generation: gen, bytes: sentFrame, clock: EngineClock(monotonic: 2508, unix: 1_700_000_035))
      let sentText = String(data: cliBytes.dropFirst(13), encoding: .utf8) ?? ""
      let prefix = sentText.count >= 3 && sentText.dropFirst(2).first == " " ? String(sentText.prefix(3)) : ""
      let cliReply = Data([0x10, 12, 0, 0]) + pkMerged.prefix(6) + Data([0x01, 0x01]) +
        leBytes(UInt32(1_700_000_036)) + Data("\(prefix)> AdminRoom".utf8)
      try runtime.inboundFrame(generation: gen, bytes: cliReply, clock: EngineClock(monotonic: 2510, unix: 1_700_000_035))
      #expect(try await cliTask.value == "> AdminRoom")

      try runtime.dispatchSessionAction(
        action: .logoutRemoteNode(targetId: roomLogin.id),
        clock: EngineClock(monotonic: 2600, unix: 1_700_000_040)
      )
      #expect(observer.waitTransport { if case let .sendFrame(_, _, b) = $0 { b.first == 0x1D } else { false } } != nil)
      #expect(observer.waitFor {
        if case let .roomMembershipUpdated(roomMembershipId, isConnected, _) = $0 {
          return roomMembershipId == roomLogin.id && !isConnected
        }
        return false
      } != nil)
      let roomsAfterDisc = try runtime.fetchRoomMemberships(query: .byId(roomMembershipId: roomLogin.id))
      #expect(roomsAfterDisc.count == 1 && !roomsAfterDisc[0].isConnected)

      // PresetLocation & TranslationTargetPreference round-trip on BackupUserDefaultsDto
      let prefs = BackupUserDefaultsDto(
        appColorSchemePreference: "dark",
        autoDeleteStaleNodesDays: nil, autoPlayGifs: nil, discoverySortOrder: nil,
        dmDirectAttempts: nil, dmFloodAttempts: nil, frequentEmojis: nil,
        hasCompletedOnboarding: nil, hasSeenRepeaterDragHint: nil,
        linkPreviewsAutoResolveChannels: nil, linkPreviewsAutoResolveDm: nil,
        linkPreviewsEnabled: nil, liveActivityEnabled: nil, lowBatteryThreshold: nil,
        mapClusteringEnabled: nil, mapColorSchemePreference: nil, mapFilterMainMap: nil,
        mapFilterNeighborSnr: nil, mapFilterTracePath: nil, mapNorthLocked: nil,
        mapShowGrid: nil, mapShowLabels: nil, mapStyleSelection: nil, nodesSortOrder: nil,
        notificationBadgeEnabled: nil, notificationSoundEnabled: nil,
        notifyChannelMessages: nil, notifyContactMessages: nil, notifyLowBattery: nil,
        notifyNewContacts: nil, notifyNewContactsContact: nil, notifyNewContactsRepeater: nil,
        notifyNewContactsRoom: nil, notifyReactions: nil, notifyRoomMessages: nil,
        presetLocation: PresetLocation(
          administrativeAreaCode: "CA", countryCode: "US", countyKey: "us-ca-sf", source: .manual
        ),
        quickRepliesPreferences: nil, recentEmojis: nil, remoteFloodFallback: nil,
        replyWithQuote: nil, rxLogFilter: nil, selectedThemeId: nil,
        showDiscoveredNodesOnMap: nil, showIncomingHeardCount: nil, showIncomingHopCount: nil,
        showIncomingPath: nil, showIncomingRegion: nil, showIncomingSendTime: nil,
        showInlineImages: nil, showMapPreviewThumbnails: nil, tracePathViewMode: nil,
        translationOffersEnabled: true,
        translationTargetPreference: .language("es")
      )
      let backupURL = tmp.appendingPathComponent("prefs4b.mc1backup")
      let cancel = FfiCancelToken()
      let exported = try runtime.exportBackupToPath(
        outputPath: backupURL.path, exportDate: 1_700_000_050,
        appVersion: "2.0.0", appBuild: "200", userDefaults: prefs, cancel: cancel
      )
      #expect(exported.userDefaults?.presetLocation == prefs.presetLocation)
      #expect(exported.userDefaults?.translationTargetPreference == .language("es"))
      let staged = try runtime.stageBackupFromPath(path: backupURL.path, cancel: cancel)
      defer { staged.cancel() }
      #expect(staged.manifest().userDefaults?.presetLocation == prefs.presetLocation)
      #expect(staged.manifest().userDefaults?.translationTargetPreference == .language("es"))
    }
  }

  @Test
  func `Typed remote CLI ops, RX pulse streaming gate, and lock-gated secret rotation`() async throws {
    initLogging()
    try await withTempDirs { _, dbDir, stagingDir in
      let observer = RecordingObserver()
      let secrets = ScopedSecretStore()
      let runtime = try Mc1Runtime.open(
        dbDir: dbDir, stagingDir: stagingDir, observer: observer, secretStore: secrets
      )
      defer { runtime.shutdown() }

      let (gen, radioId) = try connectHandshake(
        runtime: runtime, observer: observer,
        transportId: Data(repeating: 0xE1, count: 16),
        publicKey: Data(repeating: 0xE2, count: 32),
        nodeName: "TypedSwiftRadio"
      )
      observer.drainAll()

      // RX pulse streaming gate: default disabled emits pulse only with 0 entries and 0 spurious RX_LOG dirty bit.
      try runtime.inboundFrame(
        generation: gen,
        bytes: Data([0x88, 20, UInt8(bitPattern: Int8(-70)), 0x11, 0x00]) + Data(repeating: 0x25, count: 32),
        clock: EngineClock(monotonic: 2000, unix: 1_700_000_050)
      )
      let pulse1 = try #require(observer.waitRxPulse())
      #expect(pulse1.radioId == radioId)
      #expect(pulse1.receivedAtMs == Int64(1_700_000_050) * 1000)
      #expect(observer.snapshotRxLogEntriesCount() == 0)
      #expect(observer.snapshotDirtyScopes().allSatisfy { ($0 & 0x40) == 0 })

      observer.drainAll()
      runtime.setRxLogStreamingEnabled(enabled: true)
      try runtime.inboundFrame(
        generation: gen,
        bytes: Data([0x88, 24, UInt8(bitPattern: Int8(-65)), 0x11, 0x00]) + Data(repeating: 0x26, count: 32),
        clock: EngineClock(monotonic: 2010, unix: 1_700_000_051)
      )
      let pulse2 = try #require(observer.waitRxPulse())
      let entry2 = try #require(observer.waitRxLogEntry())
      #expect(pulse2.entryId == entry2.id)
      #expect(observer.snapshotDirtyScopes().allSatisfy { ($0 & 0x40) == 0 })
      runtime.setRxLogStreamingEnabled(enabled: false)

      observer.drainAll()
      try runtime.applyPureStoreMutation(mutation: .clearRxLogEntries(radioId: radioId))
      #expect(observer.waitDirtyScopes { ($0 & 0x40) != 0 } != nil)

      // GetDeviceGpsState & RepairTelemetryBaseGrants.
      let gpsTask = Task {
        try await runtime.getDeviceGpsState(clock: EngineClock(monotonic: 2100, unix: 1_700_000_060))
      }
      let gpsSend = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } })
      guard case let .sendFrame(generation: _, writeId: wGps, bytes: _) = gpsSend else {
        Issue.record("expected GetCustomVars"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: wGps, outcome: .acked, clock: EngineClock(monotonic: 2105, unix: 1_700_000_060))
      try runtime.inboundFrame(generation: gen, bytes: Data([0x15]) + Data("gps:1".utf8), clock: EngineClock(monotonic: 2108, unix: 1_700_000_060))
      let gps = try await gpsTask.value
      #expect(gps.isSupported && gps.isEnabled)
      #expect(try await runtime.repairTelemetryBaseGrants(clock: EngineClock(monotonic: 2110, unix: 1_700_000_061)).isEmpty)

      // Add a Room contact, login as admin, and test typed CLI ops + secret rotation.
      let roomPkBytes = Data(repeating: 0xE5, count: 32)
      let roomPk = try PublicKey(data: roomPkBytes)
      let addTask = Task {
        try await runtime.applyRadioWrite(
          write: .addContact(contact: MeshContact(
            publicKey: roomPkBytes, contactType: .room, flags: ContactFlags(0),
            outPath: MeshPath(hashSize: 0, bytes: Data()), advertisedName: "TypedRoom",
            lastAdvertisementSecs: 0, latitudeE6: 0, longitudeE6: 0, lastModifiedSecs: 0
          )),
          clock: EngineClock(monotonic: 2200, unix: 1_700_000_070)
        )
      }
      let addSend = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } })
      guard case let .sendFrame(generation: _, writeId: wAdd, bytes: _) = addSend else {
        Issue.record("expected AddContact"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: wAdd, outcome: .acked, clock: EngineClock(monotonic: 2205, unix: 1_700_000_070))
      try runtime.inboundFrame(generation: gen, bytes: Data([0x00]), clock: EngineClock(monotonic: 2208, unix: 1_700_000_070))
      try await addTask.value

      let roomContact = try #require(try runtime.fetchContact(query: .byPublicKey(radioId: radioId, publicKey: roomPkBytes)))
      let sentFrame = Data([0x06, 0x00, 1, 2, 3, 4]) + leBytes(UInt32(1000))
      let joinTask = Task {
        try await runtime.loginRemote(
          target: .joinRoom(
            contactId: roomContact.id,
            password: .explicit(Data("old-adm".utf8)),
            passwordPersistence: .storeOrDelete(remember: true),
            useFloodOverride: false
          ),
          onFloodRetry: nil,
          clock: EngineClock(monotonic: 2250, unix: 1_700_000_075),
          cancel: nil
        )
      }
      let joinSend = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } })
      guard case let .sendFrame(generation: _, writeId: wJoin, bytes: _) = joinSend else {
        Issue.record("expected SendLogin"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: wJoin, outcome: .acked, clock: EngineClock(monotonic: 2255, unix: 1_700_000_075))
      try runtime.inboundFrame(generation: gen, bytes: sentFrame, clock: EngineClock(monotonic: 2258, unix: 1_700_000_075))
      try runtime.inboundFrame(
        generation: gen,
        bytes: Data([0x85, 0x01]) + roomPkBytes.prefix(6) + Data([0x02, 0x01]),
        clock: EngineClock(monotonic: 2260, unix: 1_700_000_075)
      )
      let login = try await joinTask.value
      #expect(login.isAdmin)
      _ = secrets.saveSecret(scope: .remoteAdmin, publicKey: roomPk, secretUtf8: Data("old-adm".utf8))
      _ = secrets.saveSecret(scope: .roomMember, publicKey: roomPk, secretUtf8: Data("old-room-pw".utf8))

      func answerCli(_ reply: String, mono: UInt64, unix: UInt32) throws {
        let cliSend = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } })
        guard case let .sendFrame(generation: _, writeId: wCli, bytes: cliBytes) = cliSend else {
          Issue.record("expected SendMessage CLI"); return
        }
        try runtime.writeCompleted(generation: gen, writeId: wCli, outcome: .acked, clock: EngineClock(monotonic: mono + 5, unix: unix))
        try runtime.inboundFrame(generation: gen, bytes: sentFrame, clock: EngineClock(monotonic: mono + 8, unix: unix))
        let sentText = String(data: cliBytes.dropFirst(13), encoding: .utf8) ?? ""
        let prefix = sentText.count >= 3 && sentText.dropFirst(2).first == "|" ? String(sentText.prefix(3)) : ""
        let cliReply = Data([0x10, 12, 0, 0]) + roomPkBytes.prefix(6) + Data([0x01, 0x01]) +
          leBytes(unix + 1) + Data("\(prefix)\(reply)".utf8)
        try runtime.inboundFrame(generation: gen, bytes: cliReply, clock: EngineClock(monotonic: mono + 10, unix: unix))
      }

      let guestTask = Task {
        try await runtime.getRoomGuestPassword(targetId: login.id, clock: EngineClock(monotonic: 2300, unix: 1_700_000_080))
      }
      try answerCli("> guest-pw", mono: 2300, unix: 1_700_000_080)
      let guestPw = try await guestTask.value
      #expect(String(data: guestPw, encoding: .utf8) == "guest-pw")

      let rotateTask = Task {
        try await runtime.changeRemoteAdminPassword(
          targetId: login.id,
          newPassword: Data("new-adm".utf8),
          clock: EngineClock(monotonic: 2350, unix: 1_700_000_085)
        )
      }
      try answerCli("password now: new-adm", mono: 2350, unix: 1_700_000_085)
      try await rotateTask.value
      #expect(secrets.string(scope: .roomMember, publicKey: roomPk) == nil)
      #expect(secrets.string(scope: .remoteAdmin, publicKey: roomPk) == "old-adm")

      try runtime.handleDeviceLocked(monotonicMs: 2400, unixSecs: 1_700_000_090)
      do {
        _ = try await runtime.getRoomGuestPassword(targetId: login.id, clock: EngineClock(monotonic: 2410, unix: 1_700_000_091))
        Issue.record("expected DeviceLocked")
      } catch FfiError.DeviceLocked {}
    }
  }

  @Test
  func `Wave 5 codecs, keygen errors, decoupled secret store, and V2 surface`() async throws {
    initLogging()
    // 1. Codecs
    #expect(measurementSystemForLocale(localeTag: "en-GB") == .metric)
    #expect(measurementSystemForLocale(localeTag: "en-US") == .imperial)
    let fmt = QuickReplyPathFormat(separator: .comma, uppercaseHex: true, zeroHopStyle: .direct)
    let snrTemplate = QuickReplyTemplate(id: "snr", kind: .messageReply, segments: [.token(value: .snr)])
    var nanCtx = sampleQuickReplyContext(kind: .messageReply, utcOffsetSeconds: 0, measurementSystem: .metric)
    nanCtx.snr = .nan
    #expect(resolveQuickReplyDetailed(template: snrTemplate, context: nanCtx, format: fmt) == .unavailable(missingToken: .snr))
    var roundCtx = nanCtx
    roundCtx.snr = 0.05
    #expect(resolveQuickReplyDetailed(template: snrTemplate, context: roundCtx, format: fmt) == .resolved(text: "+0.1 dB"))

    #expect(encodePathLen(hashSize: 3, hopCount: 30) == 0x95)
    #expect(decodePathLen(encoded: 0x80) == PathLenDecoded(hashSize: 3, hopCount: 0, byteLength: 0))
    #expect(decodePathLen(encoded: 0x82) == PathLenDecoded(hashSize: 3, hopCount: 2, byteLength: 6))
    #expect(decodePathLen(encoded: 0xC0) == nil)
    #expect(decodePathLen(encoded: 0xFF) == nil)
    #expect(pathHashMode(encoded: 0x80) == 2)
    #expect(pathHashMode(encoded: 0x82) == 2)
    #expect(pathHashMode(encoded: 0xC0) == 3)
    #expect(pathHashMode(encoded: 0xFF) == 3)
    #expect(
      decodeOutboundRoute(outPathLength: 0x82, outPath: Data([0x01, 0x02, 0x03, 0x04, 0x05, 0x06])) ==
        .direct(hashWidth: .threeByte, hops: [Data([0x01, 0x02, 0x03]), Data([0x04, 0x05, 0x06])])
    )
    let parsedMsg = try #require(parseChannelMessage(text: "Alice:  \nhello\n  \t"))
    #expect(parsedMsg.senderName == "Alice" && parsedMsg.messageText == "\nhello\n")

    let presets = allOcvPresetInfos()
    #expect(presets.count == 21)
    let liIon = ocvPresetInfo(preset: .liIon)
    let pct = estimateBatteryPercent(millivolts: 3900, ocvMillivolts: liIon.ocvMillivolts)
    #expect(pct >= 50 && pct <= 90)
    #expect(encodeMaidenhead(latitude: 37.7749, longitude: -122.4194, precision: .subsquare) == "CM87ss")

    let locales = mecpSupportedLocales()
    #expect(locales.count == 12)
    #expect(locales.contains { $0.stem == "ko" })
    #expect(mecpDisplayText(input: "MECP/1/R03 15", locale: "ko").contains("15"))

    // 2. Keygen distinct errors
    let keyCancel = FfiCancelToken()
    let seed = try Seed32(data: Data(repeating: 0x42, count: 32))
    expectFfiError("KeygenInvalidPrefix", { if case .KeygenInvalidPrefix = $0 { true } else { false } }) {
      _ = try generateVanityKeypair(seed32: seed, prefixHex: "ZZZZ", cancel: keyCancel)
    }
    expectFfiError("KeygenReservedPrefix", { if case .KeygenReservedPrefix = $0 { true } else { false } }) {
      _ = try generateVanityKeypair(seed32: seed, prefixHex: "00", cancel: keyCancel)
    }
    expectFfiError("KeygenReservedPrefix", { if case .KeygenReservedPrefix = $0 { true } else { false } }) {
      _ = try generateVanityKeypair(seed32: seed, prefixHex: "FF", cancel: keyCancel)
    }

    // 3. Decoupled FfiSecretStore + V2 surface
    final class LatchSecretStore: FfiSecretStore, @unchecked Sendable {
      let entered = DispatchSemaphore(value: 0)
      let release = DispatchSemaphore(value: 0)
      private let lock = NSLock()
      private var saves = 0
      func saveCount() -> Int { lock.lock(); defer { lock.unlock() }; return saves }
      func waitEntered(seconds: TimeInterval = 5) -> Bool { entered.wait(timeout: .now() + seconds) == .success }
      func loadSecret(scope _: SecretScope, publicKey _: PublicKey) -> FfiSecretLoadResult { .notFound }
      func saveSecret(scope _: SecretScope, publicKey _: PublicKey, secretUtf8 _: Data) -> FfiSecretWriteResult {
        entered.signal()
        release.wait()
        lock.lock(); saves += 1; lock.unlock()
        return .ok
      }

      func deleteSecret(scope _: SecretScope, publicKey _: PublicKey) -> FfiSecretWriteResult { .ok }
    }

    try await withTempDirs { _, dbDir, stagingDir in
      let observer = RecordingObserver()
      let secrets = LatchSecretStore()
      let runtime = try Mc1Runtime.open(dbDir: dbDir, stagingDir: stagingDir, observer: observer, secretStore: secrets)
      defer {
        secrets.release.signal()
        runtime.shutdown()
      }
      let (gen, radioId) = try connectHandshake(
        runtime: runtime, observer: observer, transportId: Data(repeating: 0x51, count: 16),
        publicKey: Data(repeating: 0x52, count: 32), nodeName: "Wave5Swift"
      )
      observer.drainAll()

      let alicePk = Data(repeating: 0x61, count: 32)
      let roomPk = Data(repeating: 0x62, count: 32)
      func addContact(_ pk: Data, _ type: ContactType, _ name: String, _ mono: UInt64) async throws {
        let task = Task {
          try await runtime.applyRadioWrite(
            write: .addContact(contact: MeshContact(
              publicKey: pk, contactType: type, flags: ContactFlags(0),
              outPath: MeshPath(hashSize: 0, bytes: Data()), advertisedName: name,
              lastAdvertisementSecs: 0, latitudeE6: 0, longitudeE6: 0, lastModifiedSecs: 0
            )),
            clock: EngineClock(monotonic: mono, unix: 1_700_000_100)
          )
        }
        guard case let .sendFrame(_, w, _) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
          Issue.record("expected addContact send"); return
        }
        try runtime.writeCompleted(generation: gen, writeId: w, outcome: .acked, clock: EngineClock(monotonic: mono + 5, unix: 1_700_000_100))
        try runtime.inboundFrame(generation: gen, bytes: Data([0x00]), clock: EngineClock(monotonic: mono + 8, unix: 1_700_000_100))
        try await task.value
      }

      try await addContact(alicePk, .chat, "Alice", 2000)
      try await addContact(roomPk, .room, "W5Room", 2020)
      let alice = try #require(try runtime.fetchContact(query: .byPublicKey(radioId: radioId, publicKey: alicePk)))
      let roomContact = try #require(try runtime.fetchContact(query: .byPublicKey(radioId: radioId, publicKey: roomPk)))
      let pubCh = try #require(try runtime.fetchChannel(query: .byIndex(radioId: radioId, index: 0)))

      // Join room triggers saveSecret on dedicated worker while engine tick/queries remain non-blocking.
      let joinTask = Task {
        try await runtime.loginRemote(
          target: .joinRoom(
            contactId: roomContact.id,
            password: .explicit(Data("pw".utf8)),
            passwordPersistence: .storeOrDelete(remember: true),
            useFloodOverride: false
          ),
          onFloodRetry: nil,
          clock: EngineClock(monotonic: 2100, unix: 1_700_000_105),
          cancel: nil
        )
      }
      guard case let .sendFrame(_, wJoin, _) = try #require(observer.waitTransport { if case .sendFrame = $0 { true } else { false } }) else {
        Issue.record("expected login send"); return
      }
      try runtime.writeCompleted(generation: gen, writeId: wJoin, outcome: .acked, clock: EngineClock(monotonic: 2105, unix: 1_700_000_105))
      try runtime.inboundFrame(generation: gen, bytes: Data([0x06, 0x00, 1, 2, 3, 4]) + leBytes(UInt32(1000)), clock: EngineClock(monotonic: 2108, unix: 1_700_000_105))
      try runtime.inboundFrame(generation: gen, bytes: Data([0x85, 0x00]) + roomPk.prefix(6) + Data([0x02, 0x01]), clock: EngineClock(monotonic: 2110, unix: 1_700_000_105))
      #expect(secrets.waitEntered())

      try runtime.tick(clock: EngineClock(monotonic: 2150, unix: 1_700_000_106))
      let stalledSnap = try runtime.fetchConversationListSnapshot(radioId: radioId)
      #expect(stalledSnap.rooms.count == 1)
      secrets.release.signal()
      let login = try await joinTask.value
      #expect(login.scope == .roomMember)

      // Inbound DM + returning send & conversation snapshot
      try runtime.inboundFrame(
        generation: gen,
        bytes: Data([0x07]) + alicePk.prefix(6) + Data([0x00, 0x00]) + leBytes(UInt32(1_700_000_109)) + Data("hi".utf8),
        clock: EngineClock(monotonic: 2190, unix: 1_700_000_109)
      )
      let aliceContactId = try ContactId(data: alice.id)
      let pubChId = try ChannelId(data: pubCh.id)
      let dmOut = try runtime.sendDirectMessageReturning(
        messageId: Data(repeating: 0xE1, count: 16), contactId: aliceContactId,
        text: "swift v2 dm", textType: 0, replyToId: nil, isResend: false, isSingleAttempt: false,
        clock: EngineClock(monotonic: 2200, unix: 1_700_000_110)
      )
      #expect(dmOut.createdAtMs == 1_700_000_110_000)

      for i in 0..<4 {
        let ts = UInt32(1_700_000_120 + i)
        try runtime.inboundFrame(
          generation: gen,
          bytes: Data([0x08, 0x00, 0x00, 0x00]) + leBytes(ts) + Data("Alice: swift beacon \(i)".utf8),
          clock: EngineClock(monotonic: UInt64(2300 + i * 10), unix: ts)
        )
      }
      let snap = try runtime.fetchConversationListSnapshot(radioId: radioId)
      #expect(snap.contacts.contains { $0.id == aliceContactId })
      #expect(snap.channels.contains { $0.id == pubChId && $0.slotIndices == Data([0]) })
      #expect(snap.rooms.contains { $0.id == login.id })

      // Structured search + cursor pagination + window paging
      let sPage1 = try runtime.searchConversationPage(
        radioId: radioId, target: .channel(channelId: pubChId),
        query: FfiMessageSearchFilter(rawQuery: "beacon", senderFilter: "Alice"),
        limit: 2
      )
      #expect(sPage1.hits.count == 2 && sPage1.hasMore)
      let sPage2 = try runtime.searchConversationPage(
        radioId: radioId, target: .channel(channelId: pubChId),
        query: FfiMessageSearchFilter(rawQuery: "beacon", senderFilter: "Alice"),
        cursor: sPage1.nextCursor, limit: 2
      )
      #expect(sPage2.hits.count == 2 && !sPage2.hasMore)
      let gPage = try runtime.searchGlobalMessagesPage(
        radioId: radioId, query: FfiMessageSearchFilter(rawQuery: "beacon"), limit: 10
      )
      #expect(gPage.hits.count == 4)

      let wPage = try runtime.fetchMessageWindowPage(
        target: .channel(radioId: radioId, channelId: pubChId), direction: .before, limit: 2
      )
      #expect(wPage.messages.count == 2 && wPage.hasMore)

      // Clear conversation emits scopedInvalidations + changedConversations
      observer.drainAll()
      try runtime.clearConversation(radioId: radioId, target: .direct(contactId: aliceContactId), clock: EngineClock(monotonic: 2400, unix: 1_700_000_130))
      let clearBatch = try #require(observer.waitBatch { batch in
        batch.changedConversations.contains(.direct(radioId: radioId, contactId: alice.id)) &&
          batch.scopedInvalidations.contains { $0.radioId == radioId && ($0.dirtyScopesBits & 0x03) == 0x03 }
      })
      #expect(!clearBatch.scopedInvalidations.isEmpty)

      // Batch removeContacts
      let unknownId = try ContactId(data: Data(repeating: 0xFE, count: 16))
      let removed = try runtime.removeContacts(radioId: radioId, contactIds: [aliceContactId, unknownId])
      #expect(removed.removedIds == [aliceContactId])
      #expect(removed.skippedIds == [unknownId])
    }
  }
}
