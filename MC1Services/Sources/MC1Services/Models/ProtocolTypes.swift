import Foundation

public enum ContactType: UInt8, Sendable, Codable {
  case chat = 0x01
  case repeater = 0x02
  case room = 0x03
  case sensor = 0x04
}

public struct ContactFlags: OptionSet, Sendable, Equatable, Hashable, Codable {
  public let rawValue: UInt8

  public init(rawValue: UInt8) {
    self.rawValue = rawValue
  }

  public static let favorite = ContactFlags(rawValue: 0x01)
  public static let telemetryBase = ContactFlags(rawValue: 0x02)
  public static let telemetryLocation = ContactFlags(rawValue: 0x04)
  public static let telemetryEnvironment = ContactFlags(rawValue: 0x08)
  public static let telemetryAll: ContactFlags = [.telemetryBase, .telemetryLocation, .telemetryEnvironment]
  public static let remoteCLIAllowed = ContactFlags(rawValue: 0x10)
}

// MARK: - Contact Type UI Extensions

public extension ContactType {
  /// Developer-facing English name for logs; UI uses the app target's localized `ContactType.localizedName`.
  var displayName: String {
    switch self {
    case .chat: "Contact"
    case .repeater: "Repeater"
    case .room: "Room"
    case .sensor: "Sensor"
    }
  }
}

// MARK: - Text Types

/// Message text type encoding
public enum TextType: UInt8, Sendable, Codable {
  case plain = 0x00
  case cliData = 0x01
  case signedPlain = 0x02
  case cliCommand = 0x03
}

// MARK: - Remote Node Types

/// Discriminates between remote node types for role-specific handling
public enum RemoteNodeRole: UInt8, Sendable, Codable {
  case repeater = 0x02
  case roomServer = 0x03
  case sensor = 0x04

  /// Initialize from ContactType
  public init?(contactType: ContactType) {
    switch contactType {
    case .repeater: self = .repeater
    case .room: self = .roomServer
    case .sensor: self = .sensor
    case .chat: return nil
    }
  }
}

/// Permission levels for room server access
public enum RoomPermissionLevel: UInt8, Sendable, Comparable, Codable {
  case guest = 0x00
  case readWrite = 0x01
  case admin = 0x02

  public var canPost: Bool {
    self >= .readWrite
  }

  public var isAdmin: Bool {
    self == .admin
  }

  /// Developer-facing English name for logs; UI uses the app target's localized `RoomPermissionLevel.localizedName`.
  public var displayName: String {
    switch self {
    case .guest: "Guest"
    case .readWrite: "Member"
    case .admin: "Admin"
    }
  }

  public static func < (lhs: RoomPermissionLevel, rhs: RoomPermissionLevel) -> Bool {
    lhs.rawValue < rhs.rawValue
  }
}
