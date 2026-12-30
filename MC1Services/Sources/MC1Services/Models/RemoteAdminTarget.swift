import CoreLocation
import Foundation

public struct RemoteAdminTargetDTO: Sendable, Equatable, Identifiable, Hashable {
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
    lastConnectedDate: Date? = nil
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
  }

  public var publicKeyPrefix: Data {
    publicKey.prefix(ProtocolLimits.publicKeyPrefixSize)
  }

  public var publicKeyHex: String {
    publicKey.map { String(format: "%02X", $0) }.joined()
  }

  public var isRepeater: Bool {
    role == .repeater
  }

  public var isSensor: Bool {
    role == .sensor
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
