import CoreLocation
import Foundation

// MARK: - Sendable DTO

/// A sendable snapshot of RemoteNodeSession for cross-actor transfers
public struct RemoteNodeSessionDTO: Sendable, Equatable, Identifiable, Hashable {
  public let id: UUID
  public var radioID: UUID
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
  public let lastReadWatermark: Int64?
  public let hasUnreadReminder: Bool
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
    lastReadWatermark: Int64? = nil,
    hasUnreadReminder: Bool = false,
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
    self.lastReadWatermark = lastReadWatermark
    self.hasUnreadReminder = hasUnreadReminder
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
