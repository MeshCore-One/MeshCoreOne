import CryptoKit
import Foundation
import OSLog

enum SimulatorConnectionMode {
  private static let logger = PersistentLogger(subsystem: "com.mc1", category: "SimulatorConnectionMode")

  @discardableResult
  static func seedRuntime(_ host: RustRuntimeHost, now: Date = .now) async throws -> ImportResult {
    let dataStore = RustDataStore(host: host)
    let backupService = RustBackupService(host: host)
    let includeSnapshots = try await dataStore.fetchLatestNodeStatusSnapshot(
      nodePublicKey: MockDataProvider.locationHistoryNodePublicKey
    ) == nil

    let envelope = buildSeedEnvelope(exportDate: now, includeSnapshots: includeSnapshots)
    let encoder = JSONEncoder()
    encoder.outputFormatting = .sortedKeys
    let jsonData = try encoder.encode(envelope)
    let compressed = try (jsonData as NSData).compressed(using: .zlib) as Data

    let stagingURL = host.paths.stagingDirectory
      .appendingPathComponent("simulator-seed-\(UUID().uuidString).mc1backup")
    defer { try? FileManager.default.removeItem(at: stagingURL) }
    try compressed.write(to: stagingURL, options: .atomic)

    let staged = try await backupService.stageImport(from: stagingURL)
    let (result, _) = try await backupService.commitImport(staged)

    for seed in MockDataProvider.linkPreviewSeeds {
      try await dataStore.saveLinkPreview(
        LinkPreviewDataDTO(
          url: seed.url,
          title: seed.title,
          imageData: seed.imageData,
          fetchedAt: now
        )
      )
    }

    logger.info(
      "Simulator: seeded Rust runtime via .mc1backup " +
        "(\(result.totalInserted) inserted, \(result.totalSkipped) skipped)"
    )
    return result
  }

  private static func epochMs(_ date: Date) -> Int64 {
    Int64((date.timeIntervalSince1970 * 1000.0).rounded())
  }

  private static func optEpochMs(_ date: Date?) -> Int64? {
    date.map(epochMs)
  }

  private static func buildSeedEnvelope(exportDate: Date, includeSnapshots: Bool) -> SeedEnvelope {
    let contacts = MockDataProvider.contacts
    let channels = MockDataProvider.channels
    var messages: [MessageDTO] = []
    for contact in contacts {
      messages.append(contentsOf: MockDataProvider.messages(for: contact.id))
    }
    for channel in channels {
      messages.append(contentsOf: MockDataProvider.channelMessages(for: channel.id))
    }

    let previewByMessageID = Dictionary(
      uniqueKeysWithValues: MockDataProvider.linkPreviewSeeds.map { ($0.messageID, $0) }
    )
    let summaryByMessageID = Dictionary(
      uniqueKeysWithValues: MockDataProvider.reactedMessages.map { ($0.messageID, $0.summary) }
    )
    var mediaBlobsBySHA: [Data: SeedMediaBlob] = [:]
    var mediaSHAByMessageID: [UUID: Data] = [:]
    for index in messages.indices {
      let id = messages[index].id
      if messages[index].deduplicationKey == nil || messages[index].deduplicationKey?.isEmpty == true {
        messages[index].deduplicationKey = "demo:\(id.uuidString)"
      }
      if let preview = previewByMessageID[id] {
        messages[index].linkPreviewURL = preview.url
        messages[index].linkPreviewTitle = preview.title
        messages[index].linkPreviewFetched = true
      }
      if let summary = summaryByMessageID[id] {
        messages[index].reactionSummary = summary
      }
      if let blob = messages[index].mediaBlob {
        let sha = Data(SHA256.hash(data: blob))
        mediaSHAByMessageID[id] = sha
        if mediaBlobsBySHA[sha] == nil {
          let kind = messages[index].payloadKind == .meshSeq ? "mesh_seq" : "mco_image"
          mediaBlobsBySHA[sha] = SeedMediaBlob(
            byteLen: UInt64(blob.count),
            createdAtMs: epochMs(messages[index].createdAt),
            data: blob,
            mediaKind: kind,
            sha256: sha
          )
        }
      }
    }

    let messageRepeats = MockDataProvider.messagesWithRepeats.flatMap {
      MockDataProvider.messageRepeats(for: $0)
    }
    let reactions = MockDataProvider.reactedMessages.flatMap {
      MockDataProvider.reactions(for: $0.messageID)
    }
    let snapshots = includeSnapshots ? MockDataProvider.nodeStatusSnapshots : []

    let device = MockDataProvider.simulatorDevice
    let seedDevices = [SeedDevice(device)]
    let seedWifiEndpoints: [SeedRadioWifiEndpoint] = device.connectionMethods.compactMap { method in
      guard case let .wifi(host, port, displayName) = method else { return nil }
      return SeedRadioWifiEndpoint(
        displayName: displayName,
        host: host,
        hostNorm: host.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
        port: port,
        radioID: device.radioID,
        sortOrder: 0,
        updatedAtMs: epochMs(device.lastConnected)
      )
    }
    let seedChannelSlots: [SeedRadioChannelSlot] = channels.compactMap { ch in
      guard let slotIndex = ch.slotIndex else { return nil }
      return SeedRadioChannelSlot(
        channelID: ch.id,
        radioID: ch.radioID,
        slotIndex: slotIndex,
        updatedAtMs: epochMs(ch.lastMessageDate ?? exportDate)
      )
    }
    let seedContacts = contacts.map { contact -> SeedContact in
      let incomingDates = messages
        .filter { $0.contactID == contact.id && $0.direction == .incoming }
        .map { epochMs($0.sortDate) }
        .sorted()
      let lastReadSortDateMs: Int64? = if contact.unreadCount > 0, incomingDates.count > contact.unreadCount {
        incomingDates[incomingDates.count - contact.unreadCount - 1]
      } else if contact.unreadCount == 0 {
        incomingDates.last
      } else {
        nil
      }
      return SeedContact(contact, lastReadSortDateMs: lastReadSortDateMs)
    }
    let seedChannels = channels.map { channel -> SeedChannel in
      let incomingDates = messages
        .filter { $0.channelID == channel.id && $0.direction == .incoming }
        .map { epochMs($0.sortDate) }
        .sorted()
      let lastReadSortDateMs: Int64? = if channel.unreadCount > 0, incomingDates.count > channel.unreadCount {
        incomingDates[incomingDates.count - channel.unreadCount - 1]
      } else if channel.unreadCount == 0 {
        incomingDates.last
      } else {
        nil
      }
      return SeedChannel(channel, lastReadSortDateMs: lastReadSortDateMs)
    }
    let seedMessages = messages.map { SeedMessage($0, mediaSha256: mediaSHAByMessageID[$0.id]) }
    let seedRepeats = messageRepeats.map(SeedMessageRepeat.init)
    let seedReactions = reactions.map(SeedReaction.init)
    let seedSnapshots = snapshots.map(SeedNodeStatusSnapshot.init)
    let seedMediaBlobs = Array(mediaBlobsBySHA.values)

    return SeedEnvelope(
      version: 3,
      exportDateMs: epochMs(exportDate),
      appVersion: Bundle.main.appVersion,
      appBuild: Bundle.main.appBuild,
      manifest: SeedManifest(
        deviceCount: seedDevices.count,
        contactCount: seedContacts.count,
        channelCount: seedChannels.count,
        messageCount: seedMessages.count,
        messageRepeatCount: seedRepeats.count,
        reactionCount: seedReactions.count,
        nodeStatusSnapshotCount: seedSnapshots.count,
        mediaBlobCount: seedMediaBlobs.count,
        radioChannelSlotCount: seedChannelSlots.count,
        radioWifiEndpointCount: seedWifiEndpoints.count
      ),
      devices: seedDevices,
      radioChannelSlots: seedChannelSlots,
      radioWifiEndpoints: seedWifiEndpoints,
      mediaBlobs: seedMediaBlobs,
      contacts: seedContacts,
      channels: seedChannels,
      messages: seedMessages,
      messageRepeats: seedRepeats,
      reactions: seedReactions,
      nodeStatusSnapshots: seedSnapshots
    )
  }

  private struct SeedManifest: Encodable {
    let deviceCount: Int
    let contactCount: Int
    let channelCount: Int
    let messageCount: Int
    let messageRepeatCount: Int
    let reactionCount: Int
    let roomMessageCount = 0
    let roomMembershipCount = 0
    let remoteAdminTargetCount = 0
    let savedTracePathCount = 0
    let blockedChannelSenderCount = 0
    let nodeStatusSnapshotCount: Int
    let discoveredNodeCount = 0
    let mediaBlobCount: Int
    let radioChannelSlotCount: Int
    let radioKeyAliasCount = 0
    let radioWifiEndpointCount: Int
    let textRuleCount = 0
    let userPreferenceCount = 0
  }

  private struct SeedEnvelope: Encodable {
    let version: Int
    let exportDateMs: Int64
    let appVersion: String
    let appBuild: String
    let manifest: SeedManifest
    let devices: [SeedDevice]
    let radioChannelSlots: [SeedRadioChannelSlot]
    let radioWifiEndpoints: [SeedRadioWifiEndpoint]
    let radioKeyAliases: [String] = []
    let mediaBlobs: [SeedMediaBlob]
    let textRules: [String] = []
    let userPreferences: [String] = []
    let contacts: [SeedContact]
    let channels: [SeedChannel]
    let messages: [SeedMessage]
    let messageRepeats: [SeedMessageRepeat]
    let reactions: [SeedReaction]
    let roomMessages: [String] = []
    let roomMemberships: [String] = []
    let remoteAdminTargets: [String] = []
    let savedTracePaths: [String] = []
    let blockedChannelSenders: [String] = []
    let nodeStatusSnapshots: [SeedNodeStatusSnapshot]
    let discoveredNodes: [String] = []
  }

  private struct SeedRadioChannelSlot: Encodable {
    let channelID: UUID
    let radioID: UUID
    let slotIndex: UInt8
    let updatedAtMs: Int64
  }

  private struct SeedRadioWifiEndpoint: Encodable {
    let displayName: String?
    let host: String
    let hostNorm: String
    let port: UInt16
    let radioID: UUID
    let sortOrder: Int64
    let updatedAtMs: Int64
  }

  private struct SeedMediaBlob: Encodable {
    let byteLen: UInt64
    let createdAtMs: Int64
    let data: Data
    let mediaKind: String
    let sha256: Data
  }

  private struct SeedDevice: Encodable {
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
    let radioID: UUID
    let userUpdatedAtMs: Int64

    init(_ dto: DeviceDTO) {
      buildDate = dto.buildDate
      configUpdatedAtMs = 0
      customOCVArrayString = dto.customOCVArrayString
      defaultFloodScopeName = dto.defaultFloodScopeName
      firmwareVersion = dto.firmwareVersion
      firmwareVersionString = dto.firmwareVersionString
      knownRegions = dto.knownRegions
      lastConnectedMs = SimulatorConnectionMode.epochMs(dto.lastConnected)
      lastContactSyncSecs = dto.lastContactSync
      manufacturerName = dto.manufacturerName
      maxChannels = dto.maxChannels
      maxContacts = dto.maxContacts
      nodeName = dto.nodeName
      ocvPreset = dto.ocvPreset
      publicKey = dto.publicKey
      radioID = dto.radioID
      userUpdatedAtMs = 0
    }
  }

  private struct SeedContact: Encodable {
    let avatarImageData: Data?
    let customOCVArrayString: String?
    let flags: UInt8
    let hasUnreadReminder: Bool
    let id: UUID
    let isBlocked: Bool
    let isMuted: Bool
    let isMyNode: Bool
    let isPinned: Bool
    let lastAdvertTimestamp: UInt32
    let lastHeardTimestamp: UInt32?
    let lastMessageDateMs: Int64?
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
    let radioID: UUID
    let rfLastModifiedSecs: UInt32
    let typeRawValue: UInt8
    let unreadCount: Int
    let unreadMentionCount: Int
    let userUpdatedAtMs: Int64

    init(_ dto: ContactDTO, lastReadSortDateMs: Int64? = nil) {
      avatarImageData = dto.avatarImageData
      customOCVArrayString = dto.customOCVArrayString
      flags = dto.isFavorite ? (dto.flags | 0x01) : (dto.flags & ~0x01)
      hasUnreadReminder = false
      id = dto.id
      isBlocked = dto.isBlocked
      isMuted = dto.isMuted
      isMyNode = dto.isMyNode
      isPinned = dto.isPinned
      lastAdvertTimestamp = dto.lastAdvertTimestamp
      lastHeardTimestamp = dto.lastHeardTimestamp
      lastMessageDateMs = SimulatorConnectionMode.optEpochMs(dto.lastMessageDate)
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
      radioID = dto.radioID
      rfLastModifiedSecs = dto.lastModified
      typeRawValue = dto.nodeType.rawValue
      unreadCount = dto.unreadCount
      unreadMentionCount = dto.unreadMentionCount
      userUpdatedAtMs = 0
    }
  }

  private struct SeedFloodScope: Encodable {
    let mode: String
    let name: String?

    init(_ scope: FloodScope) {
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

  private struct SeedChannel: Encodable {
    let floodScope: SeedFloodScope
    let hasUnreadReminder: Bool
    let id: UUID
    let isPinned: Bool
    let kind: String
    let lastMessageDateMs: Int64?
    let lastReadSortDateMs: Int64?
    let name: String
    let notificationLevel: NotificationLevel
    let radioID: UUID
    let secret: Data
    let unreadCount: Int
    let unreadMentionCount: Int
    let userUpdatedAtMs: Int64

    init(_ dto: ChannelDTO, lastReadSortDateMs: Int64? = nil) {
      floodScope = SeedFloodScope(dto.floodScope)
      hasUnreadReminder = false
      id = dto.id
      isPinned = dto.isPinned
      kind = dto.kind.rawValue
      lastMessageDateMs = SimulatorConnectionMode.optEpochMs(dto.lastMessageDate)
      self.lastReadSortDateMs = lastReadSortDateMs
      name = dto.name
      notificationLevel = dto.notificationLevel
      radioID = dto.radioID
      secret = dto.secret
      unreadCount = dto.unreadCount
      unreadMentionCount = dto.unreadMentionCount
      userUpdatedAtMs = 0
    }
  }

  private struct SeedMessage: Encodable {
    let ackCode: UInt32?
    let channelID: UUID?
    let contactID: UUID?
    let containsSelfMention: Bool
    let createdAtMs: Int64
    let deduplicationKey: String
    let direction: MessageDirection
    let failureSeen: Bool
    let hasWireSendTime: Bool
    let heardRepeats: Int
    let id: UUID
    let linkPreviewTitle: String?
    let linkPreviewURL: String?
    let maxRetryAttempts: Int
    let mediaSha256: Data?
    let mentionSeen: Bool
    let pathLength: UInt8
    let pathNodes: Data?
    let payloadKind: String
    let radioID: UUID
    let reactionSummary: String?
    let regionScope: String?
    let regionScopeMatches: [String]
    let replyToID: UUID?
    let retryAttempt: Int
    let roundTripTime: UInt32?
    let routeType: RouteType?
    let rssi: Int?
    let sendCount: Int
    let senderKeyPrefix: Data?
    let senderNodeName: String?
    let senderTimestamp: UInt32?
    let snr: Double?
    let sortDateMs: Int64
    let status: MessageStatus
    let text: String
    let textType: TextType
    let timestamp: UInt32
    let timestampCorrected: Bool
    let transportRawValue: UInt8?
    let updatedAtMs: Int64

    init(_ dto: MessageDTO, mediaSha256: Data?) {
      ackCode = dto.ackCode
      channelID = dto.channelID
      contactID = dto.contactID
      containsSelfMention = dto.containsSelfMention
      createdAtMs = SimulatorConnectionMode.epochMs(dto.createdAt)
      deduplicationKey = dto.deduplicationKey.flatMap { $0.isEmpty ? nil : $0 } ?? "demo:\(dto.id.uuidString)"
      direction = dto.direction
      failureSeen = dto.failureSeen
      hasWireSendTime = dto.hasWireSendTime
      heardRepeats = dto.heardRepeats
      id = dto.id
      linkPreviewTitle = dto.linkPreviewTitle
      linkPreviewURL = dto.linkPreviewURL
      maxRetryAttempts = dto.maxRetryAttempts
      self.mediaSha256 = mediaSha256
      mentionSeen = dto.mentionSeen
      pathLength = dto.pathLength
      pathNodes = dto.pathNodes
      payloadKind = switch dto.payloadKind {
      case .text: "text"
      case .mcoImage: "mcoImage"
      case .meshSeq: "meshSeq"
      }
      radioID = dto.radioID
      reactionSummary = dto.reactionSummary
      regionScope = dto.regionScope
      regionScopeMatches = dto.regionScopeMatches
      replyToID = dto.replyToID
      retryAttempt = dto.retryAttempt
      roundTripTime = dto.roundTripTime
      routeType = dto.routeType
      rssi = dto.rssi
      sendCount = dto.sendCount
      senderKeyPrefix = dto.senderKeyPrefix
      senderNodeName = dto.senderNodeName
      senderTimestamp = dto.senderTimestamp
      snr = dto.snr
      sortDateMs = SimulatorConnectionMode.epochMs(dto.sortDate)
      status = dto.status
      text = dto.text
      textType = dto.textType
      timestamp = dto.timestamp
      timestampCorrected = dto.timestampCorrected
      transportRawValue = dto.transportRawValue
      updatedAtMs = 0
    }
  }

  private struct SeedMessageRepeat: Encodable {
    let id: UUID
    let messageID: UUID
    let pathLength: UInt8
    let pathNodes: Data
    let receivedAtMs: Int64
    let rssi: Int?
    let rxLogEntryID: UUID?
    let snr: Double?

    init(_ dto: MessageRepeatDTO) {
      id = dto.id
      messageID = dto.messageID
      pathLength = dto.pathLength
      pathNodes = dto.pathNodes
      receivedAtMs = SimulatorConnectionMode.epochMs(dto.receivedAt)
      rssi = dto.rssi
      rxLogEntryID = dto.rxLogEntryID
      snr = dto.snr
    }
  }

  private struct SeedReaction: Encodable {
    let contactID: UUID?
    let emoji: String
    let failureSeen: Bool
    let id: UUID
    let messageHash: String
    let messageID: UUID
    let radioID: UUID
    let rawText: String
    let receivedAtMs: Int64
    let senderName: String
    let status: String
    let updatedAtMs: Int64

    init(_ dto: ReactionDTO) {
      contactID = dto.contactID
      emoji = dto.emoji
      failureSeen = dto.failureSeen
      id = dto.id
      messageHash = dto.messageHash
      messageID = dto.messageID
      radioID = dto.radioID
      rawText = dto.rawText
      receivedAtMs = SimulatorConnectionMode.epochMs(dto.receivedAt)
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

  private struct SeedNodeStatusSnapshot: Encodable {
    let altitude: Double?
    let batteryMillivolts: UInt16?
    let directDuplicates: UInt32?
    let floodDuplicates: UInt32?
    let id: UUID
    let lastRSSI: Int16?
    let lastSNR: Double?
    let latitude: Double?
    let longitude: Double?
    let neighborSnapshots: [NeighborSnapshotEntry]?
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
    let selfRadioID: UUID?
    let sentDirect: UInt32?
    let sentFlood: UInt32?
    let telemetryEntries: [SeedTelemetrySnapshotEntry]?
    let timestampMs: Int64
    let uptimeSeconds: UInt32?

    struct SeedTelemetrySnapshotEntry: Encodable {
      let channel: Int
      let isMcuTemperature: Bool
      let sensorType: String
      let value: Double

      init(_ entry: TelemetrySnapshotEntry) {
        channel = entry.channel
        isMcuTemperature = entry.isMcuTemperature
        sensorType = entry.sensorType.wireName
        value = entry.value
      }
    }

    init(_ dto: NodeStatusSnapshotDTO) {
      altitude = dto.altitude
      batteryMillivolts = dto.batteryMillivolts
      directDuplicates = dto.directDuplicates
      floodDuplicates = dto.floodDuplicates
      id = dto.id
      lastRSSI = dto.lastRSSI
      lastSNR = dto.lastSNR
      latitude = dto.latitude
      longitude = dto.longitude
      neighborSnapshots = dto.neighborSnapshots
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
      selfRadioID = dto.selfRadioID
      sentDirect = dto.sentDirect
      sentFlood = dto.sentFlood
      telemetryEntries = dto.telemetryEntries?.map(SeedTelemetrySnapshotEntry.init)
      timestampMs = SimulatorConnectionMode.epochMs(dto.timestamp)
      uptimeSeconds = dto.uptimeSeconds
    }
  }
}
