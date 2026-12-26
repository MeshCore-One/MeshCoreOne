import Foundation
import os

public struct SelfInfo: Sendable, Equatable {
  public let advertisementType: UInt8
  public let txPower: Int8
  public let maxTxPower: Int8
  public let publicKey: Data
  public let latitude: Double
  public let longitude: Double
  public let multiAcks: UInt8
  public let advertisementLocationPolicy: UInt8
  public let telemetryModeEnvironment: UInt8
  public let telemetryModeLocation: UInt8
  public let telemetryModeBase: UInt8
  public let manualAddContacts: Bool
  public let radioFrequency: Double
  public let radioBandwidth: Double
  public let radioSpreadingFactor: UInt8
  public let radioCodingRate: UInt8
  public let name: String

  public init(
    advertisementType: UInt8,
    txPower: Int8,
    maxTxPower: Int8,
    publicKey: Data,
    latitude: Double,
    longitude: Double,
    multiAcks: UInt8,
    advertisementLocationPolicy: UInt8,
    telemetryModeEnvironment: UInt8,
    telemetryModeLocation: UInt8,
    telemetryModeBase: UInt8,
    manualAddContacts: Bool,
    radioFrequency: Double,
    radioBandwidth: Double,
    radioSpreadingFactor: UInt8,
    radioCodingRate: UInt8,
    name: String
  ) {
    self.advertisementType = advertisementType
    self.txPower = txPower
    self.maxTxPower = maxTxPower
    self.publicKey = publicKey
    self.latitude = latitude
    self.longitude = longitude
    self.multiAcks = multiAcks
    self.advertisementLocationPolicy = advertisementLocationPolicy
    self.telemetryModeEnvironment = telemetryModeEnvironment
    self.telemetryModeLocation = telemetryModeLocation
    self.telemetryModeBase = telemetryModeBase
    self.manualAddContacts = manualAddContacts
    self.radioFrequency = radioFrequency
    self.radioBandwidth = radioBandwidth
    self.radioSpreadingFactor = radioSpreadingFactor
    self.radioCodingRate = radioCodingRate
    self.name = name
  }
}

public struct DeviceCapabilities: Sendable, Equatable {
  private static let minPathHashModeFirmwareVersion: UInt8 = 10

  public let firmwareVersion: UInt8
  public let maxContacts: Int
  public let maxChannels: Int
  public let blePin: UInt32
  public let firmwareBuild: String
  public let model: String
  public let version: String
  public let clientRepeat: Bool
  public let pathHashMode: UInt8

  public var hashSize: Int {
    Int(pathHashMode) + 1
  }

  public var supportsPathHashMode: Bool {
    firmwareVersion >= Self.minPathHashModeFirmwareVersion
  }

  public init(
    firmwareVersion: UInt8,
    maxContacts: Int,
    maxChannels: Int,
    blePin: UInt32,
    firmwareBuild: String,
    model: String,
    version: String,
    clientRepeat: Bool = false,
    pathHashMode: UInt8 = 0
  ) {
    self.firmwareVersion = firmwareVersion
    self.maxContacts = maxContacts
    self.maxChannels = maxChannels
    self.blePin = blePin
    self.firmwareBuild = firmwareBuild
    self.model = model
    self.version = version
    self.clientRepeat = clientRepeat
    self.pathHashMode = pathHashMode
  }
}

public struct BatteryInfo: Sendable, Equatable {
  public let level: Int
  public let usedStorageKB: Int?
  public let totalStorageKB: Int?

  public init(level: Int, usedStorageKB: Int? = nil, totalStorageKB: Int? = nil) {
    self.level = level
    self.usedStorageKB = usedStorageKB
    self.totalStorageKB = totalStorageKB
  }
}

public struct MeshContact: Sendable, Identifiable, Equatable {
  public let id: String
  public let publicKey: Data
  public let type: ContactType
  public let typeRawValue: UInt8
  public let flags: ContactFlags
  public let outPathLength: UInt8
  public let outPath: Data
  public let advertisedName: String
  public let lastAdvertisement: Date
  public let latitude: Double
  public let longitude: Double
  public let lastModified: Date

  public var publicKeyPrefix: String {
    publicKey.prefix(ProtocolLimits.publicKeyPrefixSize).hexString
  }

  public var isFloodPath: Bool {
    outPathLength == ProtocolLimits.floodPathSentinel
  }

  public var pathHashSize: Int {
    decodePathLen(outPathLength)?.hashSize ?? 1
  }

  public var pathHopCount: Int {
    decodePathLen(outPathLength)?.hopCount ?? 0
  }

  public var pathByteLength: Int {
    decodePathLen(outPathLength)?.byteLength ?? 0
  }

  public init(
    id: String,
    publicKey: Data,
    type: ContactType,
    typeRawValue: UInt8? = nil,
    flags: ContactFlags,
    outPathLength: UInt8,
    outPath: Data,
    advertisedName: String,
    lastAdvertisement: Date,
    latitude: Double,
    longitude: Double,
    lastModified: Date
  ) {
    self.id = id
    self.publicKey = publicKey
    self.type = type
    self.typeRawValue = typeRawValue ?? type.rawValue
    self.flags = flags
    self.outPathLength = outPathLength
    self.outPath = outPath
    self.advertisedName = advertisedName
    self.lastAdvertisement = lastAdvertisement
    self.latitude = latitude
    self.longitude = longitude
    self.lastModified = lastModified
  }
}

public struct OwnerInfoResponse: Sendable, Equatable {
  public let firmwareVersion: String
  public let nodeName: String
  public let ownerInfo: String

  public init(firmwareVersion: String, nodeName: String, ownerInfo: String) {
    self.firmwareVersion = firmwareVersion
    self.nodeName = nodeName
    self.ownerInfo = ownerInfo
  }
}

public struct StatusResponse: Sendable, Equatable {
  public enum Layout: Sendable, Equatable {
    case repeater
    case roomServer
  }

  public let layout: Layout
  public let publicKeyPrefix: Data
  public let battery: Int
  public let txQueueLength: Int
  public let noiseFloor: Int
  public let lastRSSI: Int
  public let packetsReceived: UInt32
  public let packetsSent: UInt32
  public let airtime: UInt32
  public let uptime: UInt32
  public let sentFlood: UInt32
  public let sentDirect: UInt32
  public let receivedFlood: UInt32
  public let receivedDirect: UInt32
  public let fullEvents: Int
  public let lastSNR: Double
  public let directDuplicates: Int
  public let floodDuplicates: Int
  public let rxAirtime: UInt32
  public let receiveErrors: UInt32
  public let roomServerPostedCount: UInt16?
  public let roomServerPostPushCount: UInt16?

  public init(
    layout: Layout = .repeater,
    publicKeyPrefix: Data,
    battery: Int,
    txQueueLength: Int,
    noiseFloor: Int,
    lastRSSI: Int,
    packetsReceived: UInt32,
    packetsSent: UInt32,
    airtime: UInt32,
    uptime: UInt32,
    sentFlood: UInt32,
    sentDirect: UInt32,
    receivedFlood: UInt32,
    receivedDirect: UInt32,
    fullEvents: Int,
    lastSNR: Double,
    directDuplicates: Int,
    floodDuplicates: Int,
    rxAirtime: UInt32,
    receiveErrors: UInt32 = 0,
    roomServerPostedCount: UInt16? = nil,
    roomServerPostPushCount: UInt16? = nil
  ) {
    self.layout = layout
    self.publicKeyPrefix = publicKeyPrefix
    self.battery = battery
    self.txQueueLength = txQueueLength
    self.noiseFloor = noiseFloor
    self.lastRSSI = lastRSSI
    self.packetsReceived = packetsReceived
    self.packetsSent = packetsSent
    self.airtime = airtime
    self.uptime = uptime
    self.sentFlood = sentFlood
    self.sentDirect = sentDirect
    self.receivedFlood = receivedFlood
    self.receivedDirect = receivedDirect
    self.fullEvents = fullEvents
    self.lastSNR = lastSNR
    self.directDuplicates = directDuplicates
    self.floodDuplicates = floodDuplicates
    self.rxAirtime = rxAirtime
    self.receiveErrors = receiveErrors
    self.roomServerPostedCount = roomServerPostedCount
    self.roomServerPostPushCount = roomServerPostPushCount
  }
}

public struct AutoAddConfig: Sendable, Equatable {
  public static let overwriteOldestBit: UInt8 = 0x01
  public static let contactsBit: UInt8 = 0x02
  public static let repeatersBit: UInt8 = 0x04
  public static let roomServersBit: UInt8 = 0x08
  public static let sensorsBit: UInt8 = 0x10

  public let bitmask: UInt8
  public let maxHops: UInt8

  public init(bitmask: UInt8, maxHops: UInt8 = 0) {
    self.bitmask = bitmask
    self.maxHops = maxHops
  }
}

public struct FrequencyRange: Sendable, Equatable {
  public let lowerKHz: UInt32
  public let upperKHz: UInt32

  public init(lowerKHz: UInt32, upperKHz: UInt32) {
    self.lowerKHz = lowerKHz
    self.upperKHz = upperKHz
  }
}

public struct DiscoverResponse: Sendable, Equatable {
  public let nodeType: UInt8
  public let snrIn: Double
  public let snr: Double
  public let rssi: Int
  public let pathLength: UInt8
  public let tag: Data
  public let publicKey: Data

  public init(
    nodeType: UInt8,
    snrIn: Double,
    snr: Double,
    rssi: Int,
    pathLength: UInt8,
    tag: Data,
    publicKey: Data
  ) {
    self.nodeType = nodeType
    self.snrIn = snrIn
    self.snr = snr
    self.rssi = rssi
    self.pathLength = pathLength
    self.tag = tag
    self.publicKey = publicKey
  }
}

public struct TraceInfo: Sendable, Equatable {
  public let tag: UInt32
  public let authCode: UInt32
  public let flags: UInt8
  public let pathLength: UInt8
  public let path: [TraceNode]

  public init(tag: UInt32, authCode: UInt32, flags: UInt8, pathLength: UInt8, path: [TraceNode]) {
    self.tag = tag
    self.authCode = authCode
    self.flags = flags
    self.pathLength = pathLength
    self.path = path
  }
}

public struct TraceNode: Sendable, Equatable {
  public let hashBytes: Data?
  public let snr: Double

  public var hash: UInt8? {
    guard let bytes = hashBytes, !bytes.isEmpty else { return nil }
    return bytes[0]
  }

  public init(hashBytes: Data?, snr: Double) {
    self.hashBytes = hashBytes
    self.snr = snr
  }

  public init(hash: UInt8?, snr: Double) {
    if let h = hash {
      hashBytes = Data([h])
    } else {
      hashBytes = nil
    }
    self.snr = snr
  }
}

public struct PathInfo: Sendable, Equatable {
  public let publicKeyPrefix: Data
  public let outPathLength: UInt8
  public let outPath: Data
  public let inPathLength: UInt8
  public let inPath: Data

  public var outHopCount: Int? {
    decodePathLen(outPathLength)?.hopCount
  }

  public var inHopCount: Int? {
    decodePathLen(inPathLength)?.hopCount
  }

  public func matches(publicKey: Data) -> Bool {
    !publicKeyPrefix.isEmpty && publicKey.starts(with: publicKeyPrefix)
  }

  public init(
    publicKeyPrefix: Data,
    outPathLength: UInt8,
    outPath: Data,
    inPathLength: UInt8,
    inPath: Data
  ) {
    let outByteLength = decodePathLen(outPathLength)?.byteLength ?? 0
    let inByteLength = decodePathLen(inPathLength)?.byteLength ?? 0
    precondition(
      outPath.count == outByteLength,
      "PathInfo.outPath size \(outPath.count) does not match outPathLength byte length \(outByteLength)"
    )
    precondition(
      inPath.count == inByteLength,
      "PathInfo.inPath size \(inPath.count) does not match inPathLength byte length \(inByteLength)"
    )
    self.publicKeyPrefix = publicKeyPrefix
    self.outPathLength = outPathLength
    self.outPath = outPath
    self.inPathLength = inPathLength
    self.inPath = inPath
  }
}

public struct MessageSentInfo: Sendable, Equatable {
  public static let floodRoute: UInt8 = 1

  public let route: UInt8
  public let expectedAck: Data
  public let suggestedTimeoutMs: UInt32

  public var isFloodRoute: Bool {
    route == Self.floodRoute
  }

  public init(route: UInt8, expectedAck: Data, suggestedTimeoutMs: UInt32) {
    self.route = route
    self.expectedAck = expectedAck
    self.suggestedTimeoutMs = suggestedTimeoutMs
  }
}

public struct ContactMessage: Sendable, Equatable {
  public let senderPublicKeyPrefix: Data
  public let pathLength: UInt8
  public let textType: UInt8
  public let senderTimestamp: Date
  public let signature: Data?
  public let text: String
  public let snr: Double?

  public init(
    senderPublicKeyPrefix: Data,
    pathLength: UInt8,
    textType: UInt8,
    senderTimestamp: Date,
    signature: Data?,
    text: String,
    snr: Double?
  ) {
    self.senderPublicKeyPrefix = senderPublicKeyPrefix
    self.pathLength = pathLength
    self.textType = textType
    self.senderTimestamp = senderTimestamp
    self.signature = signature
    self.text = text
    self.snr = snr
  }
}

public struct ChannelDatagram: Sendable, Equatable {
  public let channelIndex: UInt8
  public let pathLength: UInt8
  public let dataType: UInt16
  public let data: Data
  public let snr: Double

  public init(
    channelIndex: UInt8,
    pathLength: UInt8,
    dataType: UInt16,
    data: Data,
    snr: Double
  ) {
    self.channelIndex = channelIndex
    self.pathLength = pathLength
    self.dataType = dataType
    self.data = data
    self.snr = snr
  }
}

public struct TelemetryResponse: Sendable, Equatable {
  public let publicKeyPrefix: Data
  public let tag: Data?
  public let rawData: Data

  public init(publicKeyPrefix: Data, tag: Data?, rawData: Data) {
    self.publicKeyPrefix = publicKeyPrefix
    self.tag = tag
    self.rawData = rawData
  }
}

public struct NeighboursResponse: Sendable, Equatable {
  public let publicKeyPrefix: Data
  public let tag: Data
  public let totalCount: Int
  public let neighbours: [Neighbour]

  public init(publicKeyPrefix: Data, tag: Data, totalCount: Int, neighbours: [Neighbour]) {
    self.publicKeyPrefix = publicKeyPrefix
    self.tag = tag
    self.totalCount = totalCount
    self.neighbours = neighbours
  }
}

public struct Neighbour: Sendable, Equatable {
  public let publicKeyPrefix: Data
  public let secondsAgo: Int
  public let snr: Double

  public init(publicKeyPrefix: Data, secondsAgo: Int, snr: Double) {
    self.publicKeyPrefix = publicKeyPrefix
    self.secondsAgo = secondsAgo
    self.snr = snr
  }
}

public struct RadioStats: Sendable, Equatable {
  public let noiseFloor: Int16
  public let lastRSSI: Int8
  public let lastSNR: Double
  public let txAirtimeSeconds: UInt32
  public let rxAirtimeSeconds: UInt32

  public init(
    noiseFloor: Int16,
    lastRSSI: Int8,
    lastSNR: Double,
    txAirtimeSeconds: UInt32,
    rxAirtimeSeconds: UInt32
  ) {
    self.noiseFloor = noiseFloor
    self.lastRSSI = lastRSSI
    self.lastSNR = lastSNR
    self.txAirtimeSeconds = txAirtimeSeconds
    self.rxAirtimeSeconds = rxAirtimeSeconds
  }
}

public struct OtherParamsIntent: Sendable, Equatable {
  public var manualAddContacts: Bool?
  public var telemetryModeBase: UInt8?
  public var telemetryModeLocation: UInt8?
  public var telemetryModeEnvironment: UInt8?
  public var advertisementLocationPolicy: UInt8?
  public var multiAcks: UInt8?

  public init(
    manualAddContacts: Bool? = nil,
    telemetryModeBase: UInt8? = nil,
    telemetryModeLocation: UInt8? = nil,
    telemetryModeEnvironment: UInt8? = nil,
    advertisementLocationPolicy: UInt8? = nil,
    multiAcks: UInt8? = nil
  ) {
    self.manualAddContacts = manualAddContacts
    self.telemetryModeBase = telemetryModeBase
    self.telemetryModeLocation = telemetryModeLocation
    self.telemetryModeEnvironment = telemetryModeEnvironment
    self.advertisementLocationPolicy = advertisementLocationPolicy
    self.multiAcks = multiAcks
  }

  public static let telemetryModeMask: UInt8 = 0b11

  public var isEmpty: Bool {
    manualAddContacts == nil
      && telemetryModeBase == nil
      && telemetryModeLocation == nil
      && telemetryModeEnvironment == nil
      && advertisementLocationPolicy == nil
      && multiAcks == nil
  }

  public func normalized() -> OtherParamsIntent {
    var intent = self
    intent.telemetryModeBase = telemetryModeBase.map { $0 & Self.telemetryModeMask }
    intent.telemetryModeLocation = telemetryModeLocation.map { $0 & Self.telemetryModeMask }
    intent.telemetryModeEnvironment = telemetryModeEnvironment.map { $0 & Self.telemetryModeMask }
    return intent
  }
}

public enum MeshRequestPriority: Sendable {
  case interactive
  case background
}

public actor RequestResponseSerializer {
  private var isRequestInFlight = false
  private var waiters: [CheckedContinuation<Void, Never>] = []

  public init() {}

  public func acquire() async {
    if !isRequestInFlight {
      isRequestInFlight = true
      return
    }
    await withCheckedContinuation { continuation in
      waiters.append(continuation)
    }
  }

  public func release() {
    if let next = waiters.first {
      waiters.removeFirst()
      next.resume()
    } else {
      isRequestInFlight = false
    }
  }

  /// Holds the slot until `operation` resolves even if the awaiting caller is cancelled early.
  public func withSerialization<T: Sendable>(
    resumeCallerOnCancel: Bool = true,
    _ operation: @escaping @Sendable () async throws -> T
  ) async throws -> T {
    await acquire()

    let pending = OSAllocatedUnfairLock<CheckedContinuation<T, Error>?>(initialState: nil)

    return try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<T, Error>) in
        let cancelledBeforeStart = pending.withLock { stored -> Bool in
          if Task.isCancelled {
            return true
          }
          stored = continuation
          return false
        }

        if cancelledBeforeStart {
          release()
          continuation.resume(throwing: CancellationError())
          return
        }

        Task {
          let outcome: Result<T, Error>
          do {
            outcome = try await .success(operation())
          } catch {
            outcome = .failure(error)
          }
          release()
          let waiting = pending.withLock { stored -> CheckedContinuation<T, Error>? in
            let continuation = stored
            stored = nil
            return continuation
          }
          waiting?.resume(with: outcome)
        }
      }
    } onCancel: {
      guard resumeCallerOnCancel else { return }
      let waiting = pending.withLock { stored -> CheckedContinuation<T, Error>? in
        let continuation = stored
        stored = nil
        return continuation
      }
      waiting?.resume(throwing: CancellationError())
    }
  }
}
