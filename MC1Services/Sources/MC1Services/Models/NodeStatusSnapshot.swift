import CoreLocation
import Foundation

/// Capture-rate policy for node status snapshots.
public enum NodeSnapshotPolicy {
  /// Window for coalescing captures for the same public key and owner.
  public static let minimumInterval: TimeInterval = 15 * 60
}

/// The radio/room status fields captured in a snapshot, clamped to their
/// storage types. Bundling them into one value keeps the save and backfill
/// paths in lockstep and performs the lossy `Int16` conversions exactly once.
public struct NodeStatusMetrics: Sendable, Equatable {
  public let batteryMillivolts: UInt16?
  public let lastSNR: Double?
  public let lastRSSI: Int16?
  public let noiseFloor: Int16?
  public let uptimeSeconds: UInt32?
  public let rxAirtimeSeconds: UInt32?
  public let packetsSent: UInt32?
  public let packetsReceived: UInt32?
  public let receiveErrors: UInt32?

  /// Per-type packet breakdown: direct vs flood packets sent/received and duplicates.
  public let sentDirect: UInt32?
  public let sentFlood: UInt32?
  public let receivedDirect: UInt32?
  public let receivedFlood: UInt32?
  public let directDuplicates: UInt32?
  public let floodDuplicates: UInt32?

  public let postedCount: UInt16?
  public let postPushCount: UInt16?

  public init(
    batteryMillivolts: UInt16?,
    lastSNR: Double?,
    lastRSSI: Int16?,
    noiseFloor: Int16?,
    uptimeSeconds: UInt32?,
    rxAirtimeSeconds: UInt32?,
    packetsSent: UInt32?,
    packetsReceived: UInt32?,
    receiveErrors: UInt32?,
    sentDirect: UInt32?,
    sentFlood: UInt32?,
    receivedDirect: UInt32?,
    receivedFlood: UInt32?,
    directDuplicates: UInt32?,
    floodDuplicates: UInt32?,
    postedCount: UInt16? = nil,
    postPushCount: UInt16? = nil
  ) {
    self.batteryMillivolts = batteryMillivolts
    self.lastSNR = lastSNR
    self.lastRSSI = lastRSSI
    self.noiseFloor = noiseFloor
    self.uptimeSeconds = uptimeSeconds
    self.rxAirtimeSeconds = rxAirtimeSeconds
    self.packetsSent = packetsSent
    self.packetsReceived = packetsReceived
    self.receiveErrors = receiveErrors
    self.sentDirect = sentDirect
    self.sentFlood = sentFlood
    self.receivedDirect = receivedDirect
    self.receivedFlood = receivedFlood
    self.directDuplicates = directDuplicates
    self.floodDuplicates = floodDuplicates
    self.postedCount = postedCount
    self.postPushCount = postPushCount
  }

  /// Build metrics from a status response. `lastRSSI` and `noiseFloor` saturate
  /// into `Int16` so an out-of-range firmware value clamps to the axis bound.
  /// Role-specific fields are supplied by the caller: repeaters pass
  /// `rxAirtimeSeconds`/`receiveErrors`, rooms pass `postedCount`/`postPushCount`.
  public init(
    status: RemoteNodeStatus,
    rxAirtimeSeconds: UInt32? = nil,
    receiveErrors: UInt32? = nil,
    postedCount: UInt16? = nil,
    postPushCount: UInt16? = nil
  ) {
    self.init(
      batteryMillivolts: status.batteryMillivolts,
      lastSNR: status.lastSNR,
      lastRSSI: Int16(clamping: status.lastRSSI),
      noiseFloor: Int16(clamping: status.noiseFloor),
      uptimeSeconds: status.uptimeSeconds,
      rxAirtimeSeconds: rxAirtimeSeconds,
      packetsSent: status.packetsSent,
      packetsReceived: status.packetsReceived,
      receiveErrors: receiveErrors,
      sentDirect: status.sentDirect,
      sentFlood: status.sentFlood,
      receivedDirect: status.receivedDirect,
      receivedFlood: status.receivedFlood,
      directDuplicates: UInt32(clamping: status.directDuplicates),
      floodDuplicates: UInt32(clamping: status.floodDuplicates),
      postedCount: postedCount,
      postPushCount: postPushCount
    )
  }
}

/// Codable entry representing a single neighbor's state at snapshot time.
public struct NeighborSnapshotEntry: Codable, Sendable, Equatable {
  public let publicKeyPrefix: Data
  public let snr: Double
  public let secondsAgo: Int

  public init(publicKeyPrefix: Data, snr: Double, secondsAgo: Int) {
    self.publicKeyPrefix = publicKeyPrefix
    self.snr = snr
    self.secondsAgo = secondsAgo
  }
}

public enum SnapshotSampleKind: String, Codable, Sendable, Equatable, Hashable, CaseIterable {
  case status
  case telemetry
  case neighbors
  case locationFix
}

public struct NodeStatusSnapshotHistory: Sendable, Equatable {
  public let snapshots: [NodeStatusSnapshotDTO]
  public let hasAnyHistory: Bool

  public init(snapshots: [NodeStatusSnapshotDTO], hasAnyHistory: Bool) {
    self.snapshots = snapshots
    self.hasAnyHistory = hasAnyHistory
  }
}

/// Codable entry representing a single telemetry reading at snapshot time.
public struct TelemetrySnapshotEntry: Codable, Sendable, Equatable {
  public let channel: Int
  public let sensorType: LPPSensorType
  public let isMcuTemperature: Bool
  public let value: Double

  public var type: String {
    sensorType.name
  }

  public init(
    channel: Int,
    sensorType: LPPSensorType,
    value: Double,
    isMcuTemperature: Bool = false
  ) {
    self.channel = channel
    self.sensorType = sensorType
    self.isMcuTemperature = isMcuTemperature
    self.value = value
  }

  private enum CodingKeys: String, CodingKey {
    case channel
    case sensorType
    case type
    case isMcuTemperature
    case value
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    channel = try container.decode(Int.self, forKey: .channel)
    value = try container.decode(Double.self, forKey: .value)
    isMcuTemperature = try container.decodeIfPresent(Bool.self, forKey: .isMcuTemperature) ?? false
    if let raw = try container.decodeIfPresent(UInt8.self, forKey: .sensorType) {
      guard let decoded = LPPSensorType(rawValue: raw) else {
        throw DecodingError.dataCorruptedError(
          forKey: .sensorType,
          in: container,
          debugDescription: "Unknown LPPSensorType raw value: \(raw)"
        )
      }
      sensorType = decoded
    } else {
      let typeName = try container.decode(String.self, forKey: .type)
      guard let decoded = LPPSensorType(name: typeName) ?? LPPSensorType(wireName: typeName) else {
        throw DecodingError.dataCorruptedError(
          forKey: .type,
          in: container,
          debugDescription: "Unknown LPPSensorType name: \(typeName)"
        )
      }
      sensorType = decoded
    }
  }

  public func encode(to encoder: Encoder) throws {
    var container = encoder.container(keyedBy: CodingKeys.self)
    try container.encode(channel, forKey: .channel)
    try container.encode(sensorType.rawValue, forKey: .sensorType)
    try container.encode(isMcuTemperature, forKey: .isMcuTemperature)
    try container.encode(value, forKey: .value)
  }
}

// MARK: - Sendable DTO

public struct NodeStatusSnapshotDTO: Sendable, Equatable, Identifiable {
  public let id: UUID
  public let timestamp: Date
  public let nodePublicKey: Data
  public let selfRadioID: UUID?
  public let sampleKind: SnapshotSampleKind
  public let batteryMillivolts: UInt16?
  public let lastSNR: Double?
  public let lastRSSI: Int16?
  public let noiseFloor: Int16?
  public let uptimeSeconds: UInt32?
  public let rxAirtimeSeconds: UInt32?
  public let packetsSent: UInt32?
  public let packetsReceived: UInt32?
  public let receiveErrors: UInt32?

  /// Per-type packet breakdown: direct vs flood packets sent/received and duplicates.
  public let sentDirect: UInt32?
  public let sentFlood: UInt32?
  public let receivedDirect: UInt32?
  public let receivedFlood: UInt32?
  public let directDuplicates: UInt32?
  public let floodDuplicates: UInt32?

  public let postedCount: UInt16?
  public let postPushCount: UInt16?
  public let neighborSnapshots: [NeighborSnapshotEntry]?
  public let telemetryEntries: [TelemetrySnapshotEntry]?
  public let latitude: Double?
  public let longitude: Double?
  public let altitude: Double?

  public init(
    id: UUID = UUID(),
    timestamp: Date = .now,
    nodePublicKey: Data,
    selfRadioID: UUID? = nil,
    sampleKind: SnapshotSampleKind = .status,
    batteryMillivolts: UInt16? = nil,
    lastSNR: Double? = nil,
    lastRSSI: Int16? = nil,
    noiseFloor: Int16? = nil,
    uptimeSeconds: UInt32? = nil,
    rxAirtimeSeconds: UInt32? = nil,
    packetsSent: UInt32? = nil,
    packetsReceived: UInt32? = nil,
    receiveErrors: UInt32? = nil,
    sentDirect: UInt32? = nil,
    sentFlood: UInt32? = nil,
    receivedDirect: UInt32? = nil,
    receivedFlood: UInt32? = nil,
    directDuplicates: UInt32? = nil,
    floodDuplicates: UInt32? = nil,
    postedCount: UInt16? = nil,
    postPushCount: UInt16? = nil,
    neighborSnapshots: [NeighborSnapshotEntry]? = nil,
    telemetryEntries: [TelemetrySnapshotEntry]? = nil,
    latitude: Double? = nil,
    longitude: Double? = nil,
    altitude: Double? = nil
  ) {
    self.id = id
    self.timestamp = timestamp
    self.nodePublicKey = nodePublicKey
    self.selfRadioID = selfRadioID
    self.sampleKind = sampleKind
    self.batteryMillivolts = batteryMillivolts
    self.lastSNR = lastSNR
    self.lastRSSI = lastRSSI
    self.noiseFloor = noiseFloor
    self.uptimeSeconds = uptimeSeconds
    self.rxAirtimeSeconds = rxAirtimeSeconds
    self.packetsSent = packetsSent
    self.packetsReceived = packetsReceived
    self.receiveErrors = receiveErrors
    self.sentDirect = sentDirect
    self.sentFlood = sentFlood
    self.receivedDirect = receivedDirect
    self.receivedFlood = receivedFlood
    self.directDuplicates = directDuplicates
    self.floodDuplicates = floodDuplicates
    self.postedCount = postedCount
    self.postPushCount = postPushCount
    self.neighborSnapshots = neighborSnapshots
    self.telemetryEntries = telemetryEntries
    self.latitude = latitude
    self.longitude = longitude
    self.altitude = altitude
  }

  /// The snapshot's GPS fix as a plottable coordinate, or nil when either
  /// component is missing or the pair is not a valid fix.
  public var validCoordinate: CLLocationCoordinate2D? {
    guard let latitude, let longitude else { return nil }
    let coordinate = CLLocationCoordinate2D(latitude: latitude, longitude: longitude)
    return coordinate.isValidFix ? coordinate : nil
  }

  /// Channel index for self-device telemetry (`TELEM_CHANNEL_SELF` in firmware).
  public static let selfTelemetryChannel = 1

  private static let millivoltsPerVolt = 1000.0

  /// Self-channel LPP voltage converted to millivolts, if present in `entries`.
  public static func telemetryBatteryMillivolts(in entries: [TelemetrySnapshotEntry]?) -> UInt16? {
    guard let entry = entries?.first(where: {
      $0.channel == selfTelemetryChannel && $0.type == LPPSensorType.voltage.name
    }) else { return nil }
    let millivolts = (entry.value * millivoltsPerVolt).rounded()
    guard millivolts.isFinite, millivolts >= 0 else { return nil }
    return millivolts >= Double(UInt16.max) ? UInt16.max : UInt16(millivolts)
  }

  /// Self-channel LPP voltage converted to millivolts, if present in `telemetryEntries`.
  public var telemetryBatteryMillivolts: UInt16? {
    Self.telemetryBatteryMillivolts(in: telemetryEntries)
  }
}
