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
    encoder.dateEncodingStrategy = .secondsSince1970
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
    for index in messages.indices {
      let id = messages[index].id
      if messages[index].direction == .incoming, messages[index].deduplicationKey == nil {
        messages[index].deduplicationKey = "demo:\(id.uuidString)"
      }
      if let preview = previewByMessageID[id] {
        messages[index].linkPreviewURL = preview.url
        messages[index].linkPreviewTitle = preview.title
        messages[index].linkPreviewImageData = preview.imageData
        messages[index].linkPreviewFetched = true
      }
      if let summary = summaryByMessageID[id] {
        messages[index].reactionSummary = summary
      }
    }

    let messageRepeats = MockDataProvider.messagesWithRepeats.flatMap {
      MockDataProvider.messageRepeats(for: $0)
    }
    let reactions = MockDataProvider.reactedMessages.flatMap {
      MockDataProvider.reactions(for: $0.messageID)
    }
    let snapshots = includeSnapshots ? MockDataProvider.nodeStatusSnapshots : []

    let seedDevices = [SeedDevice(MockDataProvider.simulatorDevice)]
    let seedContacts = contacts.map(SeedContact.init)
    let seedChannels = channels.map(SeedChannel.init)
    let seedMessages = messages.map(SeedMessage.init)
    let seedRepeats = messageRepeats.map(SeedMessageRepeat.init)
    let seedReactions = reactions.map(SeedReaction.init)
    let seedSnapshots = snapshots.map(SeedNodeStatusSnapshot.init)

    return SeedEnvelope(
      version: 3,
      exportDate: exportDate,
      appVersion: Bundle.main.appVersion,
      appBuild: Bundle.main.appBuild,
      manifest: SeedManifest(
        deviceCount: seedDevices.count,
        contactCount: seedContacts.count,
        channelCount: seedChannels.count,
        messageCount: seedMessages.count,
        messageRepeatCount: seedRepeats.count,
        reactionCount: seedReactions.count,
        nodeStatusSnapshotCount: seedSnapshots.count
      ),
      devices: seedDevices,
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
  }

  private struct SeedEnvelope: Encodable {
    let version: Int
    let exportDate: Date
    let appVersion: String
    let appBuild: String
    let manifest: SeedManifest
    let devices: [SeedDevice]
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

  private struct SeedRadioEndpoint: Encodable {
    private struct BluetoothAddressPayload: Encodable {
      let coreBluetoothUuid: String
    }

    private struct BluetoothPayload: Encodable {
      let address: BluetoothAddressPayload
      let displayName: String?
    }

    private struct WifiPayload: Encodable {
      let displayName: String?
      let host: String
      let port: UInt16
    }

    private let bluetooth: BluetoothPayload?
    private let wifi: WifiPayload?

    init(_ method: ConnectionMethod) {
      switch method {
      case let .bluetooth(peripheralUUID, displayName):
        bluetooth = BluetoothPayload(
          address: BluetoothAddressPayload(coreBluetoothUuid: peripheralUUID.uuidString),
          displayName: displayName
        )
        wifi = nil
      case let .wifi(host, port, displayName):
        bluetooth = nil
        wifi = WifiPayload(displayName: displayName, host: host, port: port)
      }
    }
  }

  private struct SeedDevice: Encodable {
    let radioID: UUID
    let publicKey: Data
    let nodeName: String
    let firmwareVersion: UInt8
    let firmwareVersionString: String
    let manufacturerName: String
    let buildDate: String
    let maxContacts: UInt16
    let maxChannels: UInt8
    let frequency: UInt32
    let bandwidth: UInt32
    let spreadingFactor: UInt8
    let codingRate: UInt8
    let txPower: Int8
    let maxTxPower: Int8
    let latitude: Double
    let longitude: Double
    let blePin: UInt32
    let clientRepeat: Bool
    let pathHashMode: UInt8
    let defaultFloodScopeName: String?
    let preRepeatFrequency: UInt32?
    let preRepeatBandwidth: UInt32?
    let preRepeatSpreadingFactor: UInt8?
    let preRepeatCodingRate: UInt8?
    let manualAddContacts: Bool
    let autoAddConfig: UInt8
    let autoAddMaxHops: UInt8
    let multiAcks: UInt8
    let telemetryModeBase: UInt8
    let telemetryModeLoc: UInt8
    let telemetryModeEnv: UInt8
    let advertLocationPolicy: UInt8
    let lastConnected: Date
    let lastContactSync: UInt32
    let pairingState: String
    let ocvPreset: String?
    let appliedRadioPresetID: String?
    let customOCVArrayString: String?
    let endpoints: [SeedRadioEndpoint]
    let knownRegions: [String]

    init(_ dto: DeviceDTO) {
      radioID = dto.radioID
      publicKey = dto.publicKey
      nodeName = dto.nodeName
      firmwareVersion = dto.firmwareVersion
      firmwareVersionString = dto.firmwareVersionString
      manufacturerName = dto.manufacturerName
      buildDate = dto.buildDate
      maxContacts = dto.maxContacts
      maxChannels = dto.maxChannels
      frequency = dto.frequency
      bandwidth = dto.bandwidth
      spreadingFactor = dto.spreadingFactor
      codingRate = dto.codingRate
      txPower = dto.txPower
      maxTxPower = dto.maxTxPower
      latitude = dto.latitude
      longitude = dto.longitude
      blePin = dto.blePin
      clientRepeat = dto.clientRepeat
      pathHashMode = dto.pathHashMode
      defaultFloodScopeName = dto.defaultFloodScopeName
      preRepeatFrequency = dto.preRepeatFrequency
      preRepeatBandwidth = dto.preRepeatBandwidth
      preRepeatSpreadingFactor = dto.preRepeatSpreadingFactor
      preRepeatCodingRate = dto.preRepeatCodingRate
      manualAddContacts = dto.manualAddContacts
      autoAddConfig = dto.autoAddConfig
      autoAddMaxHops = dto.autoAddMaxHops
      multiAcks = dto.multiAcks
      telemetryModeBase = dto.telemetryModeBase
      telemetryModeLoc = dto.telemetryModeLoc
      telemetryModeEnv = dto.telemetryModeEnv
      advertLocationPolicy = dto.advertLocationPolicy
      lastConnected = dto.lastConnected
      lastContactSync = dto.lastContactSync
      pairingState = switch dto.pairingState {
      case .paired: "paired"
      case .ghost: "ghost"
      case .importedUnpaired: "importedUnpaired"
      }
      ocvPreset = dto.ocvPreset
      appliedRadioPresetID = dto.appliedRadioPresetID
      customOCVArrayString = dto.customOCVArrayString
      endpoints = dto.connectionMethods.map(SeedRadioEndpoint.init)
      knownRegions = dto.knownRegions
    }
  }

  private struct SeedContact: Encodable {
    let id: UUID
    let radioID: UUID
    let publicKey: Data
    let name: String
    let typeRawValue: UInt8
    let flags: UInt8
    let outPathLength: UInt8
    let outPath: Data
    let lastAdvertTimestamp: UInt32
    let latitude: Double
    let longitude: Double
    let lastModified: UInt32
    let lastHeardTimestamp: UInt32?
    let nickname: String?
    let isBlocked: Bool
    let isMuted: Bool
    let isFavorite: Bool
    let isPinned: Bool
    let lastMessageDate: Date?
    let unreadCount: Int
    let unreadMentionCount: Int
    let ocvPreset: String?
    let customOCVArrayString: String?
    let avatarImageData: Data?
    let isMyNode: Bool
    let myNodeFirmwareVersion: String?

    init(_ dto: ContactDTO) {
      id = dto.id
      radioID = dto.radioID
      publicKey = dto.publicKey
      name = dto.name
      typeRawValue = dto.nodeType.rawValue
      flags = dto.flags
      outPathLength = dto.outPathLength
      outPath = dto.outPath
      lastAdvertTimestamp = dto.lastAdvertTimestamp
      latitude = dto.latitude
      longitude = dto.longitude
      lastModified = dto.lastModified
      lastHeardTimestamp = dto.lastHeardTimestamp
      nickname = dto.nickname
      isBlocked = dto.isBlocked
      isMuted = dto.isMuted
      isFavorite = dto.isFavorite
      isPinned = dto.isPinned
      lastMessageDate = dto.lastMessageDate
      unreadCount = dto.unreadCount
      unreadMentionCount = dto.unreadMentionCount
      ocvPreset = dto.ocvPreset
      customOCVArrayString = dto.customOCVArrayString
      avatarImageData = dto.avatarImageData
      isMyNode = dto.isMyNode
      myNodeFirmwareVersion = dto.myNodeFirmwareVersion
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
    let id: UUID
    let radioID: UUID
    let kind: String
    let name: String
    let secret: Data
    let isEnabled: Bool
    let lastMessageDate: Date?
    let unreadCount: Int
    let unreadMentionCount: Int
    let notificationLevel: NotificationLevel
    let isPinned: Bool
    let floodScope: SeedFloodScope

    init(_ dto: ChannelDTO) {
      id = dto.id
      radioID = dto.radioID
      kind = dto.kind.rawValue
      name = dto.name
      secret = dto.secret
      isEnabled = dto.isEnabled
      lastMessageDate = dto.lastMessageDate
      unreadCount = dto.unreadCount
      unreadMentionCount = dto.unreadMentionCount
      notificationLevel = dto.notificationLevel
      isPinned = dto.isPinned
      floodScope = SeedFloodScope(dto.floodScope)
    }
  }

  private struct SeedMessage: Encodable {
    let id: UUID
    let radioID: UUID
    let contactID: UUID?
    let channelID: UUID?
    let text: String
    let timestamp: UInt32
    let createdAt: Date
    let sortDate: Date
    let direction: MessageDirection
    let status: MessageStatus
    let textType: TextType
    let ackCode: UInt32?
    let pathLength: UInt8
    let snr: Double?
    let rssi: Int?
    let pathNodes: Data?
    let senderKeyPrefix: Data?
    let senderNodeName: String?
    let replyToID: UUID?
    let roundTripTime: UInt32?
    let heardRepeats: Int
    let sendCount: Int
    let retryAttempt: Int
    let maxRetryAttempts: Int
    let deduplicationKey: String?
    let linkPreviewURL: String?
    let linkPreviewTitle: String?
    let linkPreviewImageData: Data?
    let linkPreviewIconData: Data?
    let linkPreviewFetched: Bool
    let containsSelfMention: Bool
    let mentionSeen: Bool
    let failureSeen: Bool
    let timestampCorrected: Bool
    let senderTimestamp: UInt32?
    let reactionSummary: String?
    let reactionTargetMessageID: UUID?
    let reactionSenderName: String?
    let routeType: RouteType?
    let regionScope: String?
    let regionScopeMatches: [String]
    let transportRawValue: UInt8?

    init(_ dto: MessageDTO) {
      id = dto.id
      radioID = dto.radioID
      contactID = dto.contactID
      channelID = dto.channelID
      text = dto.text
      timestamp = dto.timestamp
      createdAt = dto.createdAt
      sortDate = dto.sortDate
      direction = dto.direction
      status = dto.status
      textType = dto.textType
      ackCode = dto.ackCode
      pathLength = dto.pathLength
      snr = dto.snr
      rssi = dto.rssi
      pathNodes = dto.pathNodes
      senderKeyPrefix = dto.senderKeyPrefix
      senderNodeName = dto.senderNodeName
      replyToID = dto.replyToID
      roundTripTime = dto.roundTripTime
      heardRepeats = dto.heardRepeats
      sendCount = dto.sendCount
      retryAttempt = dto.retryAttempt
      maxRetryAttempts = dto.maxRetryAttempts
      deduplicationKey = dto.deduplicationKey
      linkPreviewURL = dto.linkPreviewURL
      linkPreviewTitle = dto.linkPreviewTitle
      linkPreviewImageData = dto.linkPreviewImageData
      linkPreviewIconData = dto.linkPreviewIconData
      linkPreviewFetched = dto.linkPreviewFetched
      containsSelfMention = dto.containsSelfMention
      mentionSeen = dto.mentionSeen
      failureSeen = dto.failureSeen
      timestampCorrected = dto.timestampCorrected
      senderTimestamp = dto.senderTimestamp
      reactionSummary = dto.reactionSummary
      reactionTargetMessageID = dto.reactionTargetMessageID
      reactionSenderName = dto.reactionSenderName
      routeType = dto.routeType
      regionScope = dto.regionScope
      regionScopeMatches = dto.regionScopeMatches
      transportRawValue = dto.transportRawValue
    }
  }

  private struct SeedMessageRepeat: Encodable {
    let id: UUID
    let messageID: UUID
    let receivedAt: Date
    let pathNodes: Data
    let pathLength: UInt8
    let snr: Double?
    let rssi: Int?
    let rxLogEntryID: UUID?

    init(_ dto: MessageRepeatDTO) {
      id = dto.id
      messageID = dto.messageID
      receivedAt = dto.receivedAt
      pathNodes = dto.pathNodes
      pathLength = dto.pathLength
      snr = dto.snr
      rssi = dto.rssi
      rxLogEntryID = dto.rxLogEntryID
    }
  }

  private struct SeedReaction: Encodable {
    let id: UUID
    let messageID: UUID
    let emoji: String
    let senderName: String
    let messageHash: String
    let rawText: String
    let receivedAt: Date
    let contactID: UUID?
    let radioID: UUID

    init(_ dto: ReactionDTO) {
      id = dto.id
      messageID = dto.messageID
      emoji = dto.emoji
      senderName = dto.senderName
      messageHash = dto.messageHash
      rawText = dto.rawText
      receivedAt = dto.receivedAt
      contactID = dto.contactID
      radioID = dto.radioID
    }
  }

  private struct SeedNodeStatusSnapshot: Encodable {
    let id: UUID
    let timestamp: Date
    let nodePublicKey: Data
    let selfRadioID: UUID?
    let batteryMillivolts: UInt16?
    let lastSNR: Double?
    let lastRSSI: Int16?
    let noiseFloor: Int16?
    let uptimeSeconds: UInt32?
    let rxAirtimeSeconds: UInt32?
    let packetsSent: UInt32?
    let packetsReceived: UInt32?
    let receiveErrors: UInt32?
    let sentDirect: UInt32?
    let sentFlood: UInt32?
    let receivedDirect: UInt32?
    let receivedFlood: UInt32?
    let directDuplicates: UInt32?
    let floodDuplicates: UInt32?
    let postedCount: UInt16?
    let postPushCount: UInt16?
    let neighborSnapshots: [NeighborSnapshotEntry]?
    let sampleKind: String
    let telemetryEntries: [SeedTelemetrySnapshotEntry]?
    let latitude: Double?
    let longitude: Double?
    let altitude: Double?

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
      id = dto.id
      timestamp = dto.timestamp
      nodePublicKey = dto.nodePublicKey
      selfRadioID = dto.selfRadioID
      sampleKind = dto.sampleKind.rawValue
      batteryMillivolts = dto.batteryMillivolts
      lastSNR = dto.lastSNR
      lastRSSI = dto.lastRSSI
      noiseFloor = dto.noiseFloor
      uptimeSeconds = dto.uptimeSeconds
      rxAirtimeSeconds = dto.rxAirtimeSeconds
      packetsSent = dto.packetsSent
      packetsReceived = dto.packetsReceived
      receiveErrors = dto.receiveErrors
      sentDirect = dto.sentDirect
      sentFlood = dto.sentFlood
      receivedDirect = dto.receivedDirect
      receivedFlood = dto.receivedFlood
      directDuplicates = dto.directDuplicates
      floodDuplicates = dto.floodDuplicates
      postedCount = dto.postedCount
      postPushCount = dto.postPushCount
      neighborSnapshots = dto.neighborSnapshots
      telemetryEntries = dto.telemetryEntries?.map(SeedTelemetrySnapshotEntry.init)
      latitude = dto.latitude
      longitude = dto.longitude
      altitude = dto.altitude
    }
  }
}
