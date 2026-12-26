import CoreLocation
import Foundation

// MARK: - Sendable DTO

/// A sendable snapshot of RemoteNodeSession for cross-actor transfers
public struct RemoteNodeSessionDTO: Sendable, Equatable, Identifiable, Hashable, Codable {
  public let id: UUID
  public var radioID: UUID
  public internal(set) var textRulesID: UUID?
  public internal(set) var textRulesOverride: TextRulesPreference.Override = .inherit
  public let publicKey: Data
  public let name: String
  public let role: RemoteNodeRole
  public let latitude: Double
  public let longitude: Double
  public let isConnected: Bool
  public let permissionLevel: RoomPermissionLevel
  public let lastConnectedDate: Date?
  public let lastBatteryMillivolts: UInt16?
  public let lastUptimeSeconds: UInt32?
  public let lastNoiseFloor: Int16?
  public let unreadCount: Int
  public private(set) var notificationLevel: NotificationLevel
  public private(set) var isPinned: Bool

  /// Convenience property for checking if muted
  public var isMuted: Bool {
    notificationLevel == .muted
  }

  public let lastRxAirtimeSeconds: UInt32?
  public let neighborCount: Int
  public let lastSyncTimestamp: UInt32
  public let lastMessageDate: Date?

  /// A missing `isPinned` key uses the legacy `isFavorite` key, else false.
  /// An explicit false stays unpinned.
  private enum CodingKeys: String, CodingKey {
    case id, radioID, publicKey, name, role, latitude, longitude, isConnected
    case permissionLevel, lastConnectedDate, lastBatteryMillivolts, lastUptimeSeconds
    case lastNoiseFloor, unreadCount, notificationLevel, isPinned, isFavorite
    case lastRxAirtimeSeconds, neighborCount, lastSyncTimestamp, lastMessageDate
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    id = try container.decode(UUID.self, forKey: .id)
    radioID = try container.decode(UUID.self, forKey: .radioID)
    publicKey = try container.decode(Data.self, forKey: .publicKey)
    name = try container.decode(String.self, forKey: .name)
    role = try container.decode(RemoteNodeRole.self, forKey: .role)
    latitude = try container.decode(Double.self, forKey: .latitude)
    longitude = try container.decode(Double.self, forKey: .longitude)
    isConnected = try container.decode(Bool.self, forKey: .isConnected)
    permissionLevel = try container.decode(RoomPermissionLevel.self, forKey: .permissionLevel)
    lastConnectedDate = try container.decodeIfPresent(Date.self, forKey: .lastConnectedDate)
    lastBatteryMillivolts = try container.decodeIfPresent(UInt16.self, forKey: .lastBatteryMillivolts)
    lastUptimeSeconds = try container.decodeIfPresent(UInt32.self, forKey: .lastUptimeSeconds)
    lastNoiseFloor = try container.decodeIfPresent(Int16.self, forKey: .lastNoiseFloor)
    unreadCount = try container.decode(Int.self, forKey: .unreadCount)
    notificationLevel = try container.decodeIfPresent(NotificationLevel.self, forKey: .notificationLevel) ?? .all
    if let pinned = try container.decodeIfPresent(Bool.self, forKey: .isPinned) {
      isPinned = pinned
    } else {
      isPinned = try container.decodeIfPresent(Bool.self, forKey: .isFavorite) ?? false
    }
    lastRxAirtimeSeconds = try container.decodeIfPresent(UInt32.self, forKey: .lastRxAirtimeSeconds)
    neighborCount = try container.decode(Int.self, forKey: .neighborCount)
    lastSyncTimestamp = try container.decode(UInt32.self, forKey: .lastSyncTimestamp)
    lastMessageDate = try container.decodeIfPresent(Date.self, forKey: .lastMessageDate)
  }

  public func encode(to encoder: Encoder) throws {
    var container = encoder.container(keyedBy: CodingKeys.self)
    try container.encode(id, forKey: .id)
    try container.encode(radioID, forKey: .radioID)
    try container.encode(publicKey, forKey: .publicKey)
    try container.encode(name, forKey: .name)
    try container.encode(role, forKey: .role)
    try container.encode(latitude, forKey: .latitude)
    try container.encode(longitude, forKey: .longitude)
    try container.encode(isConnected, forKey: .isConnected)
    try container.encode(permissionLevel, forKey: .permissionLevel)
    try container.encodeIfPresent(lastConnectedDate, forKey: .lastConnectedDate)
    try container.encodeIfPresent(lastBatteryMillivolts, forKey: .lastBatteryMillivolts)
    try container.encodeIfPresent(lastUptimeSeconds, forKey: .lastUptimeSeconds)
    try container.encodeIfPresent(lastNoiseFloor, forKey: .lastNoiseFloor)
    try container.encode(unreadCount, forKey: .unreadCount)
    try container.encode(notificationLevel, forKey: .notificationLevel)
    try container.encode(isPinned, forKey: .isPinned)
    try container.encodeIfPresent(lastRxAirtimeSeconds, forKey: .lastRxAirtimeSeconds)
    try container.encode(neighborCount, forKey: .neighborCount)
    try container.encode(lastSyncTimestamp, forKey: .lastSyncTimestamp)
    try container.encodeIfPresent(lastMessageDate, forKey: .lastMessageDate)
  }

  /// Memberwise initializer for creating DTOs directly
  public init(
    id: UUID = UUID(),
    radioID: UUID,
    publicKey: Data,
    name: String,
    role: RemoteNodeRole,
    latitude: Double = 0,
    longitude: Double = 0,
    isConnected: Bool = false,
    permissionLevel: RoomPermissionLevel = .guest,
    lastConnectedDate: Date? = nil,
    lastBatteryMillivolts: UInt16? = nil,
    lastUptimeSeconds: UInt32? = nil,
    lastNoiseFloor: Int16? = nil,
    unreadCount: Int = 0,
    notificationLevel: NotificationLevel = .all,
    isPinned: Bool = false,
    lastRxAirtimeSeconds: UInt32? = nil,
    neighborCount: Int = 0,
    lastSyncTimestamp: UInt32 = 0,
    lastMessageDate: Date? = nil
  ) {
    self.id = id
    self.radioID = radioID
    self.publicKey = publicKey
    self.name = name
    self.role = role
    self.latitude = latitude
    self.longitude = longitude
    self.isConnected = isConnected
    self.permissionLevel = permissionLevel
    self.lastConnectedDate = lastConnectedDate
    self.lastBatteryMillivolts = lastBatteryMillivolts
    self.lastUptimeSeconds = lastUptimeSeconds
    self.lastNoiseFloor = lastNoiseFloor
    self.unreadCount = unreadCount
    self.notificationLevel = notificationLevel
    self.isPinned = isPinned
    self.lastRxAirtimeSeconds = lastRxAirtimeSeconds
    self.neighborCount = neighborCount
    self.lastSyncTimestamp = lastSyncTimestamp
    self.lastMessageDate = lastMessageDate
  }

  /// Returns a copy with only `notificationLevel` changed.
  public func with(notificationLevel: NotificationLevel) -> RemoteNodeSessionDTO {
    var copy = self
    copy.notificationLevel = notificationLevel
    return copy
  }

  /// Returns a copy with only `isPinned` changed.
  public func with(isPinned: Bool) -> RemoteNodeSessionDTO {
    var copy = self
    copy.isPinned = isPinned
    return copy
  }

  public var publicKeyPrefix: Data {
    publicKey.prefix(6)
  }

  public var publicKeyHex: String {
    publicKey.map { String(format: "%02X", $0) }.joined()
  }

  public var isRoom: Bool {
    role == .roomServer
  }

  public var isRepeater: Bool {
    role == .repeater
  }

  public var isSensor: Bool {
    role == .sensor
  }

  public var canPost: Bool {
    isRoom && permissionLevel.canPost
  }

  public var isAdmin: Bool {
    permissionLevel.isAdmin
  }

  /// Whether the node reported a usable location. Latitude/longitude default to (0,0) when GPS was
  /// never shared, so the sentinel and validity check are guarded here, mirroring `ContactDTO`.
  public var hasLocation: Bool {
    let hasNonZero = latitude != 0 || longitude != 0
    guard hasNonZero else { return false }
    return CLLocationCoordinate2DIsValid(
      CLLocationCoordinate2D(latitude: latitude, longitude: longitude)
    )
  }

  public var coordinate: CLLocationCoordinate2D? {
    guard hasLocation else { return nil }
    return CLLocationCoordinate2D(latitude: latitude, longitude: longitude)
  }
}
