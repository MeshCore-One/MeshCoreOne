import Foundation
import SwiftData

enum ConnectionMethod: Codable, Sendable, Hashable {
  case bluetooth(peripheralUUID: UUID, displayName: String?)
  case wifi(host: String, port: UInt16, displayName: String?)

  var isBluetooth: Bool {
    if case .bluetooth = self { return true }
    return false
  }
}

struct NeighborSnapshotEntry: Codable, Sendable, Equatable {
  let publicKeyPrefix: Data
  let snr: Double
  let secondsAgo: Int
}

struct TelemetrySnapshotEntry: Codable, Sendable, Equatable {
  let channel: Int
  let type: String
  let value: Double
}

@Model
final class Device {
  @Attribute(.unique) var id: UUID
  var radioID: UUID = UUID()
  var publicKey: Data
  var nodeName: String
  var firmwareVersion: UInt8
  var firmwareVersionString: String
  var manufacturerName: String
  var buildDate: String
  var maxContacts: UInt16
  var maxChannels: UInt8
  var frequency: UInt32
  var bandwidth: UInt32
  var spreadingFactor: UInt8
  var codingRate: UInt8
  // Widened from Int8 so pre-signed unsigned power bytes (e.g. 253 for -3 dBm) fetch without trapping.
  var txPower: Int
  var maxTxPower: Int
  var latitude: Double
  var longitude: Double
  var blePin: UInt32
  var clientRepeat: Bool = false
  var pathHashMode: UInt8 = 0
  var defaultFloodScopeName: String?
  var preRepeatFrequency: UInt32?
  var preRepeatBandwidth: UInt32?
  var preRepeatSpreadingFactor: UInt8?
  var preRepeatCodingRate: UInt8?
  var manualAddContacts: Bool
  var autoAddConfig: UInt8 = 0
  var autoAddMaxHops: UInt8 = 0
  var multiAcks: UInt8
  var telemetryModeBase: UInt8
  var telemetryModeLoc: UInt8
  var telemetryModeEnv: UInt8
  var advertLocationPolicy: UInt8
  var lastConnected: Date
  var lastContactSync: UInt32
  var isActive: Bool
  var ocvPreset: String?
  var appliedRadioPresetID: String?
  var customOCVArrayString: String?
  var connectionMethods: [ConnectionMethod] = []
  var knownRegions: [String] = []

  init(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    publicKey: Data = Data(),
    nodeName: String = "",
    firmwareVersion: UInt8 = 0,
    firmwareVersionString: String = "",
    manufacturerName: String = "",
    buildDate: String = "",
    maxContacts: UInt16 = 100,
    maxChannels: UInt8 = 8,
    frequency: UInt32 = 915_000,
    bandwidth: UInt32 = 250_000,
    spreadingFactor: UInt8 = 10,
    codingRate: UInt8 = 5,
    txPower: Int = 20,
    maxTxPower: Int = 20,
    latitude: Double = 0,
    longitude: Double = 0,
    blePin: UInt32 = 0,
    manualAddContacts: Bool = false,
    multiAcks: UInt8 = 2,
    telemetryModeBase: UInt8 = 2,
    telemetryModeLoc: UInt8 = 0,
    telemetryModeEnv: UInt8 = 0,
    advertLocationPolicy: UInt8 = 0,
    lastConnected: Date = Date(),
    lastContactSync: UInt32 = 0,
    isActive: Bool = false
  ) {
    self.id = id
    self.radioID = radioID
    self.publicKey = publicKey
    self.nodeName = nodeName
    self.firmwareVersion = firmwareVersion
    self.firmwareVersionString = firmwareVersionString
    self.manufacturerName = manufacturerName
    self.buildDate = buildDate
    self.maxContacts = maxContacts
    self.maxChannels = maxChannels
    self.frequency = frequency
    self.bandwidth = bandwidth
    self.spreadingFactor = spreadingFactor
    self.codingRate = codingRate
    self.txPower = txPower
    self.maxTxPower = maxTxPower
    self.latitude = latitude
    self.longitude = longitude
    self.blePin = blePin
    self.manualAddContacts = manualAddContacts
    self.multiAcks = multiAcks
    self.telemetryModeBase = telemetryModeBase
    self.telemetryModeLoc = telemetryModeLoc
    self.telemetryModeEnv = telemetryModeEnv
    self.advertLocationPolicy = advertLocationPolicy
    self.lastConnected = lastConnected
    self.lastContactSync = lastContactSync
    self.isActive = isActive
  }
}

@Model
final class Contact {
  @Attribute(.unique) var id: UUID
  @Attribute(originalName: "deviceID") var radioID: UUID
  var textRulesID: UUID?
  var textRulesOverrideRawValue: String = "inherit"
  var publicKey: Data
  var name: String
  var typeRawValue: UInt8
  var flags: UInt8
  var outPathLength: Int
  var outPath: Data
  var lastAdvertTimestamp: UInt32
  var latitude: Double
  var longitude: Double
  var lastModified: UInt32
  var lastHeardTimestamp: UInt32 = 0
  var nickname: String?
  var isBlocked: Bool
  var isMuted: Bool = false
  var isFavorite: Bool
  var isPinned: Bool = false
  var lastMessageDate: Date?
  var unreadCount: Int
  var unreadMentionCount: Int = 0
  var ocvPreset: String?
  var customOCVArrayString: String?
  var avatarImageData: Data?
  var isMyNode: Bool = false
  var myNodeFirmwareVersion: String?

  init(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    publicKey: Data = Data(),
    name: String = "",
    typeRawValue: UInt8 = 0,
    flags: UInt8 = 0,
    outPathLength: Int = 0xFF,
    outPath: Data = Data(),
    lastAdvertTimestamp: UInt32 = 0,
    latitude: Double = 0,
    longitude: Double = 0,
    lastModified: UInt32 = 0,
    isBlocked: Bool = false,
    isFavorite: Bool = false,
    unreadCount: Int = 0
  ) {
    self.id = id
    self.radioID = radioID
    self.publicKey = publicKey
    self.name = name
    self.typeRawValue = typeRawValue
    self.flags = flags
    self.outPathLength = outPathLength
    self.outPath = outPath
    self.lastAdvertTimestamp = lastAdvertTimestamp
    self.latitude = latitude
    self.longitude = longitude
    self.lastModified = lastModified
    self.isBlocked = isBlocked
    self.isFavorite = isFavorite
    self.unreadCount = unreadCount
  }
}

@Model
final class ContactAvatarRecord {
  @Attribute(.unique) var publicKeyHex: String
  @Attribute(.externalStorage) var imageData: Data
  var updatedAt: Date

  init(publicKeyHex: String, imageData: Data, updatedAt: Date = Date()) {
    self.publicKeyHex = publicKeyHex
    self.imageData = imageData
    self.updatedAt = updatedAt
  }
}

@Model
final class Channel {
  @Attribute(.unique) var id: UUID
  @Attribute(originalName: "deviceID") var radioID: UUID
  var textRulesID: UUID?
  var textRulesOverrideRawValue: String = "inherit"
  var index: UInt8
  var name: String
  var secret: Data
  var isEnabled: Bool
  var lastMessageDate: Date?
  var unreadCount: Int
  var unreadMentionCount: Int = 0
  var notificationLevelRawValue: Int = -1
  @Attribute(originalName: "isMuted") var legacyIsMuted: Bool?
  @Attribute(originalName: "isFavorite") var isPinned: Bool = false
  var regionScope: String?
  var floodScopeModeRawValue: String = "inherit"

  init(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    index: UInt8 = 0,
    name: String = "",
    secret: Data = Data(),
    isEnabled: Bool = true,
    unreadCount: Int = 0
  ) {
    self.id = id
    self.radioID = radioID
    self.index = index
    self.name = name
    self.secret = secret
    self.isEnabled = isEnabled
    self.unreadCount = unreadCount
  }
}

@Model
final class Message {
  @Attribute(.unique) var id: UUID
  @Attribute(originalName: "deviceID") var radioID: UUID
  var contactID: UUID?
  var channelIndex: UInt8?
  var text: String
  var timestamp: UInt32
  var createdAt: Date
  var sortDate: Date = Date.distantPast
  var directionRawValue: Int
  var statusRawValue: Int
  var textTypeRawValue: UInt8
  var ackCode: UInt32?
  var pathLength: UInt8
  var snr: Double?
  var rssi: Int?
  var pathNodes: Data?
  var senderKeyPrefix: Data?
  var senderNodeName: String?
  var isRead: Bool
  var replyToID: UUID?
  var roundTripTime: UInt32?
  var heardRepeats: Int = 0
  var sendCount: Int = 1
  var retryAttempt: Int = 0
  var maxRetryAttempts: Int = 0
  var deduplicationKey: String?
  var linkPreviewURL: String?
  var linkPreviewTitle: String?
  @Attribute(.externalStorage) var linkPreviewImageData: Data?
  @Attribute(.externalStorage) var linkPreviewIconData: Data?
  var linkPreviewFetched: Bool = false
  var containsSelfMention: Bool = false
  var mentionSeen: Bool = false
  var failureSeen: Bool = false
  var timestampCorrected: Bool = false
  var senderTimestamp: UInt32?
  var reactionSummary: String?
  var reactionTargetMessageID: UUID?
  var reactionSenderName: String?
  var routeTypeRawValue: Int = -1
  var regionScope: String?
  var regionScopeMatches: [String] = []
  @Relationship(deleteRule: .cascade, inverse: \MessageRepeat.message) var repeats: [MessageRepeat]?

  init(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    text: String = "",
    timestamp: UInt32 = 0,
    createdAt: Date = Date(),
    directionRawValue: Int = 0,
    statusRawValue: Int = 0,
    textTypeRawValue: UInt8 = 0,
    pathLength: UInt8 = 0,
    isRead: Bool = false
  ) {
    self.id = id
    self.radioID = radioID
    self.text = text
    self.timestamp = timestamp
    self.createdAt = createdAt
    self.directionRawValue = directionRawValue
    self.statusRawValue = statusRawValue
    self.textTypeRawValue = textTypeRawValue
    self.pathLength = pathLength
    self.isRead = isRead
  }
}

@Model
final class MessageRepeat {
  @Attribute(.unique) var id: UUID
  var message: Message?
  var messageID: UUID
  var receivedAt: Date
  var pathNodes: Data
  var pathLength: UInt8 = 0
  var snr: Double?
  var rssi: Int?
  var rxLogEntryID: UUID?

  init(
    id: UUID = UUID(),
    messageID: UUID = UUID(),
    receivedAt: Date = Date(),
    pathNodes: Data = Data()
  ) {
    self.id = id
    self.messageID = messageID
    self.receivedAt = receivedAt
    self.pathNodes = pathNodes
  }
}

@Model
final class Reaction {
  @Attribute(.unique) var id: UUID
  var messageID: UUID
  var emoji: String
  var senderName: String
  var messageHash: String
  var rawText: String
  var receivedAt: Date
  var channelIndex: UInt8?
  var contactID: UUID?
  @Attribute(originalName: "deviceID") var radioID: UUID

  init(
    id: UUID = UUID(),
    messageID: UUID = UUID(),
    emoji: String = "",
    senderName: String = "",
    messageHash: String = "",
    rawText: String = "",
    receivedAt: Date = Date(),
    radioID: UUID = UUID()
  ) {
    self.id = id
    self.messageID = messageID
    self.emoji = emoji
    self.senderName = senderName
    self.messageHash = messageHash
    self.rawText = rawText
    self.receivedAt = receivedAt
    self.radioID = radioID
  }
}

@Model
final class RemoteNodeSession {
  @Attribute(.unique) var id: UUID
  @Attribute(originalName: "deviceID") var radioID: UUID
  var textRulesID: UUID?
  var textRulesOverrideRawValue: String = "inherit"
  var publicKey: Data
  var name: String
  var roleRawValue: UInt8
  var latitude: Double
  var longitude: Double
  var isConnected: Bool
  var permissionLevelRawValue: UInt8
  var lastConnectedDate: Date?
  var lastBatteryMillivolts: UInt16?
  var lastUptimeSeconds: UInt32?
  var lastNoiseFloor: Int16?
  var unreadCount: Int
  var notificationLevelRawValue: Int = -1
  @Attribute(originalName: "isMuted") var legacyIsMuted: Bool?
  @Attribute(originalName: "isFavorite") var isPinned: Bool = false
  var lastRxAirtimeSeconds: UInt32?
  var neighborCount: Int
  var lastSyncTimestamp: UInt32
  var lastMessageDate: Date?

  init(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    publicKey: Data = Data(),
    name: String = "",
    roleRawValue: UInt8 = 0,
    latitude: Double = 0,
    longitude: Double = 0,
    isConnected: Bool = false,
    permissionLevelRawValue: UInt8 = 0,
    unreadCount: Int = 0,
    neighborCount: Int = 0,
    lastSyncTimestamp: UInt32 = 0
  ) {
    self.id = id
    self.radioID = radioID
    self.publicKey = publicKey
    self.name = name
    self.roleRawValue = roleRawValue
    self.latitude = latitude
    self.longitude = longitude
    self.isConnected = isConnected
    self.permissionLevelRawValue = permissionLevelRawValue
    self.unreadCount = unreadCount
    self.neighborCount = neighborCount
    self.lastSyncTimestamp = lastSyncTimestamp
  }
}

@Model
final class RoomMessage {
  @Attribute(.unique) var id: UUID
  var sessionID: UUID
  var authorKeyPrefix: Data
  var authorName: String?
  var text: String
  var timestamp: UInt32
  var createdAt: Date
  var isFromSelf: Bool
  var deduplicationKey: String
  var statusRawValue: Int = 3
  var ackCode: UInt32?
  var roundTripTime: UInt32?
  var retryAttempt: Int = 0
  var maxRetryAttempts: Int = 0
  var failureSeen: Bool = false

  init(
    id: UUID = UUID(),
    sessionID: UUID = UUID(),
    authorKeyPrefix: Data = Data(),
    text: String = "",
    timestamp: UInt32 = 0,
    createdAt: Date = Date(),
    isFromSelf: Bool = false,
    deduplicationKey: String = ""
  ) {
    self.id = id
    self.sessionID = sessionID
    self.authorKeyPrefix = authorKeyPrefix
    self.text = text
    self.timestamp = timestamp
    self.createdAt = createdAt
    self.isFromSelf = isFromSelf
    self.deduplicationKey = deduplicationKey
  }
}

@Model
final class SavedTracePath {
  @Attribute(.unique) var id: UUID
  @Attribute(originalName: "deviceID") var radioID: UUID
  var name: String
  var pathBytes: Data
  var hashSize: Int = 1
  var createdDate: Date
  @Relationship(deleteRule: .cascade, inverse: \TracePathRun.savedPath) var runs: [TracePathRun] = []

  init(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    name: String = "",
    pathBytes: Data = Data(),
    createdDate: Date = Date()
  ) {
    self.id = id
    self.radioID = radioID
    self.name = name
    self.pathBytes = pathBytes
    self.createdDate = createdDate
  }
}

@Model
final class TracePathRun {
  @Attribute(.unique) var id: UUID
  var date: Date
  var success: Bool
  var roundTripMs: Int
  var hopsData: Data
  var savedPath: SavedTracePath?

  init(
    id: UUID = UUID(),
    date: Date = Date(),
    success: Bool = false,
    roundTripMs: Int = 0,
    hopsData: Data = Data()
  ) {
    self.id = id
    self.date = date
    self.success = success
    self.roundTripMs = roundTripMs
    self.hopsData = hopsData
  }
}

@Model
final class RxLogEntry {
  @Attribute(.unique) var id: UUID
  @Attribute(originalName: "deviceID") var radioID: UUID
  var receivedAt: Date
  var snr: Double?
  var rssi: Int?
  var routeType: Int
  var payloadType: Int
  var payloadVersion: Int
  var transportCode: Data?
  var pathLength: Int
  var pathNodes: Data
  var packetPayload: Data
  var rawPayload: Data
  var packetHash: String
  @Attribute(originalName: "channelHash") var channelIndex: Int?
  var channelName: String?
  var decryptStatus: Int
  var fromContactName: String?
  var toContactName: String?
  var senderTimestamp: Int?
  var regionScope: String?
  var regionScopeMatches: [String] = []
  var payloadTypeBits: Int = 0

  init(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    receivedAt: Date = Date(),
    routeType: Int = 0,
    payloadType: Int = 0,
    payloadVersion: Int = 0,
    pathLength: Int = 0,
    pathNodes: Data = Data(),
    packetPayload: Data = Data(),
    rawPayload: Data = Data(),
    packetHash: String = "",
    decryptStatus: Int = 0
  ) {
    self.id = id
    self.radioID = radioID
    self.receivedAt = receivedAt
    self.routeType = routeType
    self.payloadType = payloadType
    self.payloadVersion = payloadVersion
    self.pathLength = pathLength
    self.pathNodes = pathNodes
    self.packetPayload = packetPayload
    self.rawPayload = rawPayload
    self.packetHash = packetHash
    self.decryptStatus = decryptStatus
  }
}

@Model
final class DebugLogEntry {
  @Attribute(.unique) var id: UUID
  var timestamp: Date
  var level: Int
  var subsystem: String
  var category: String
  var message: String

  init(
    id: UUID = UUID(),
    timestamp: Date = Date(),
    level: Int = 0,
    subsystem: String = "",
    category: String = "",
    message: String = ""
  ) {
    self.id = id
    self.timestamp = timestamp
    self.level = level
    self.subsystem = subsystem
    self.category = category
    self.message = message
  }
}

@Model
final class LinkPreviewData {
  @Attribute(.unique) var url: String
  var title: String?
  @Attribute(.externalStorage) var imageData: Data?
  @Attribute(.externalStorage) var iconData: Data?
  var imageWidth: Int?
  var imageHeight: Int?
  var fetchedAt: Date

  init(url: String = "", fetchedAt: Date = Date()) {
    self.url = url
    self.fetchedAt = fetchedAt
  }
}

@Model
final class DiscoveredNode {
  @Attribute(.unique) var id: UUID
  @Attribute(originalName: "deviceID") var radioID: UUID
  var publicKey: Data
  var name: String
  var typeRawValue: UInt8
  var lastHeard: Date
  var lastAdvertTimestamp: UInt32
  var latitude: Double
  var longitude: Double
  var outPathLength: Int
  var outPath: Data
  var inboundHopCount: Int?
  var inboundHopAdvertTimestamp: UInt32?

  init(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    publicKey: Data = Data(),
    name: String = "",
    typeRawValue: UInt8 = 0,
    lastHeard: Date = Date(),
    lastAdvertTimestamp: UInt32 = 0,
    latitude: Double = 0,
    longitude: Double = 0,
    outPathLength: Int = 0xFF,
    outPath: Data = Data()
  ) {
    self.id = id
    self.radioID = radioID
    self.publicKey = publicKey
    self.name = name
    self.typeRawValue = typeRawValue
    self.lastHeard = lastHeard
    self.lastAdvertTimestamp = lastAdvertTimestamp
    self.latitude = latitude
    self.longitude = longitude
    self.outPathLength = outPathLength
    self.outPath = outPath
  }
}

@Model
final class NodeStatusSnapshot {
  @Attribute(.unique) var id: UUID
  var timestamp: Date
  var nodePublicKey: Data
  var selfRadioID: UUID?
  var batteryMillivolts: UInt16?
  var lastSNR: Double?
  var lastRSSI: Int16?
  var noiseFloor: Int16?
  var uptimeSeconds: UInt32?
  var rxAirtimeSeconds: UInt32?
  var packetsSent: UInt32?
  var packetsReceived: UInt32?
  var receiveErrors: UInt32?
  var sentDirect: UInt32?
  var sentFlood: UInt32?
  var receivedDirect: UInt32?
  var receivedFlood: UInt32?
  var directDuplicates: UInt32?
  var floodDuplicates: UInt32?
  var postedCount: UInt16?
  var postPushCount: UInt16?
  var neighborSnapshots: [NeighborSnapshotEntry]?
  var telemetryEntries: [TelemetrySnapshotEntry]?
  var latitude: Double?
  var longitude: Double?
  var altitude: Double?

  init(
    id: UUID = UUID(),
    timestamp: Date = Date(),
    nodePublicKey: Data = Data()
  ) {
    self.id = id
    self.timestamp = timestamp
    self.nodePublicKey = nodePublicKey
  }
}

@Model
final class BlockedChannelSender {
  @Attribute(.unique) var id: UUID
  var name: String
  @Attribute(originalName: "deviceID") var radioID: UUID
  var dateBlocked: Date

  init(
    id: UUID = UUID(),
    name: String = "",
    radioID: UUID = UUID(),
    dateBlocked: Date = Date()
  ) {
    self.id = id
    self.name = name
    self.radioID = radioID
    self.dateBlocked = dateBlocked
  }
}

@Model
final class PendingRadioErase {
  @Attribute(.unique) var radioID: UUID
  var deviceID: UUID
  var pairingID: UUID
  var radioName: String
  var isFactoryReset: Bool?

  init(
    radioID: UUID = UUID(),
    deviceID: UUID = UUID(),
    pairingID: UUID = UUID(),
    radioName: String = "",
    isFactoryReset: Bool? = nil
  ) {
    self.radioID = radioID
    self.deviceID = deviceID
    self.pairingID = pairingID
    self.radioName = radioName
    self.isFactoryReset = isFactoryReset
  }
}

@Model
final class PendingSend {
  @Attribute(.unique) var id: UUID
  var radioID: UUID
  var messageID: UUID
  var kindRawValue: Int
  var contactID: UUID?
  var channelIndex: UInt8?
  var isResend: Bool
  var isSingleAttempt: Bool = false
  var messageText: String
  var messageTimestamp: UInt32
  var localNodeName: String?
  var sequence: Int
  var enqueuedAt: Date
  var attemptCount: Int?
  var nextWireAttempt: UInt8 = 0
  var ackCodes: [Data]?
  var ackSentAt: Date?
  var ackDeadline: Date?

  init(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    messageID: UUID = UUID(),
    kindRawValue: Int = 0,
    isResend: Bool = false,
    messageText: String = "",
    messageTimestamp: UInt32 = 0,
    sequence: Int = 0,
    enqueuedAt: Date = Date()
  ) {
    self.id = id
    self.radioID = radioID
    self.messageID = messageID
    self.kindRawValue = kindRawValue
    self.isResend = isResend
    self.messageText = messageText
    self.messageTimestamp = messageTimestamp
    self.sequence = sequence
    self.enqueuedAt = enqueuedAt
  }
}

@Model
final class RecentlyBlockedMessage {
  @Attribute(.unique) var id: UUID
  var radioID: UUID
  var conversationID: UUID?
  var senderPrefix: Data?
  var senderTimestamp: UInt32
  var textTypeRawValue: UInt8?
  var wireText: Data
  var arrivedAt: Date
  var body: String
  var sender: String?
  var conversationName: String?
  var radioName: String?
  var matchData: Data
  var contactID: UUID?

  init(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    senderTimestamp: UInt32 = 0,
    wireText: Data = Data(),
    arrivedAt: Date = Date(),
    body: String = "",
    matchData: Data = Data()
  ) {
    self.id = id
    self.radioID = radioID
    self.senderTimestamp = senderTimestamp
    self.wireText = wireText
    self.arrivedAt = arrivedAt
    self.body = body
    self.matchData = matchData
  }
}

enum LegacySchema {
  static let modelTypes: [any PersistentModel.Type] = [
    Device.self,
    Contact.self,
    Message.self,
    MessageRepeat.self,
    Reaction.self,
    Channel.self,
    RemoteNodeSession.self,
    RoomMessage.self,
    SavedTracePath.self,
    TracePathRun.self,
    RxLogEntry.self,
    DebugLogEntry.self,
    LinkPreviewData.self,
    DiscoveredNode.self,
    NodeStatusSnapshot.self,
    BlockedChannelSender.self,
    PendingRadioErase.self,
    PendingSend.self,
    RecentlyBlockedMessage.self,
    ContactAvatarRecord.self
  ]

  static let schema = Schema(modelTypes)

  static let coreDataTableNames: [String] = [
    "ZBLOCKEDCHANNELSENDER",
    "ZCHANNEL",
    "ZCONTACT",
    "ZCONTACTAVATARRECORD",
    "ZDEBUGLOGENTRY",
    "ZDEVICE",
    "ZDISCOVEREDNODE",
    "ZLINKPREVIEWDATA",
    "ZMESSAGE",
    "ZMESSAGEREPEAT",
    "ZNODESTATUSSNAPSHOT",
    "ZPENDINGRADIOERASE",
    "ZPENDINGSEND",
    "ZREACTION",
    "ZRECENTLYBLOCKEDMESSAGE",
    "ZREMOTENODESESSION",
    "ZROOMMESSAGE",
    "ZRXLOGENTRY",
    "ZSAVEDTRACEPATH",
    "ZTRACEPATHRUN"
  ]
}
