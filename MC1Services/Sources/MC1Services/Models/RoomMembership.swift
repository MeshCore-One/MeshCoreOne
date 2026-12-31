import CoreLocation
import Foundation

public struct RoomMembershipDTO: Sendable, Equatable, Identifiable, Hashable {
  public let id: UUID
  public var radioID: UUID
  public let publicKey: Data
  public let name: String
  public let latitude: Double
  public let longitude: Double
  public let isConnected: Bool
  public let permissionLevel: RoomPermissionLevel
  public let lastConnectedDate: Date?
  public let unreadCount: Int
  public let lastReadWatermark: Int64?
  public let lastReadSortDate: Date?
  public let lastReadMessageID: UUID?
  public let hasUnreadReminder: Bool
  public private(set) var notificationLevel: NotificationLevel
  public private(set) var isPinned: Bool
  public let lastSyncTimestamp: UInt32
  public let lastMessageDate: Date?

  public init(
    id: UUID = UUID(),
    radioID: UUID,
    publicKey: Data,
    name: String,
    latitude: Double = 0,
    longitude: Double = 0,
    isConnected: Bool = false,
    permissionLevel: RoomPermissionLevel = .guest,
    lastConnectedDate: Date? = nil,
    unreadCount: Int = 0,
    lastReadWatermark: Int64? = nil,
    lastReadSortDate: Date? = nil,
    lastReadMessageID: UUID? = nil,
    hasUnreadReminder: Bool = false,
    notificationLevel: NotificationLevel = .all,
    isPinned: Bool = false,
    lastSyncTimestamp: UInt32 = 0,
    lastMessageDate: Date? = nil
  ) {
    self.id = id
    self.radioID = radioID
    self.publicKey = publicKey
    self.name = name
    self.latitude = latitude
    self.longitude = longitude
    self.isConnected = isConnected
    self.permissionLevel = permissionLevel
    self.lastConnectedDate = lastConnectedDate
    self.unreadCount = unreadCount
    self.lastReadWatermark = lastReadWatermark
    self.lastReadSortDate = lastReadSortDate
    self.lastReadMessageID = lastReadMessageID
    self.hasUnreadReminder = hasUnreadReminder
    self.notificationLevel = notificationLevel
    self.isPinned = isPinned
    self.lastSyncTimestamp = lastSyncTimestamp
    self.lastMessageDate = lastMessageDate
  }

  public var isMuted: Bool {
    notificationLevel == .muted
  }

  public func with(notificationLevel: NotificationLevel) -> RoomMembershipDTO {
    var copy = self
    copy.notificationLevel = notificationLevel
    return copy
  }

  public func with(isPinned: Bool) -> RoomMembershipDTO {
    var copy = self
    copy.isPinned = isPinned
    return copy
  }

  public var publicKeyPrefix: Data {
    publicKey.prefix(ProtocolLimits.publicKeyPrefixSize)
  }

  public var publicKeyHex: String {
    publicKey.map { String(format: "%02X", $0) }.joined()
  }

  public var canPost: Bool {
    permissionLevel.canPost
  }

  public var isAdmin: Bool {
    permissionLevel.isAdmin
  }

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
