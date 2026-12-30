import Foundation

public enum ContactNodeType: Sendable, Equatable, Hashable, Codable {
  case chat
  case repeater
  case room
  case sensor
  case unknown(UInt8)

  public init(rawValue: UInt8) {
    switch rawValue {
    case 0x01: self = .chat
    case 0x02: self = .repeater
    case 0x03: self = .room
    case 0x04: self = .sensor
    default: self = .unknown(rawValue)
    }
  }

  public init(contactType: ContactType) {
    switch contactType {
    case .chat: self = .chat
    case .repeater: self = .repeater
    case .room: self = .room
    case .sensor: self = .sensor
    }
  }

  public var rawValue: UInt8 {
    switch self {
    case .chat: 0x01
    case .repeater: 0x02
    case .room: 0x03
    case .sensor: 0x04
    case let .unknown(raw): raw
    }
  }

  public var knownContactType: ContactType? {
    switch self {
    case .chat: .chat
    case .repeater: .repeater
    case .room: .room
    case .sensor: .sensor
    case .unknown: nil
    }
  }

  public var supportsWatchlist: Bool {
    self == .repeater || self == .chat
  }

  public var displayName: String {
    switch self {
    case .chat: ContactType.chat.displayName
    case .repeater: ContactType.repeater.displayName
    case .room: ContactType.room.displayName
    case .sensor: ContactType.sensor.displayName
    case let .unknown(raw): "Unknown (\(raw))"
    }
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.singleValueContainer()
    try self.init(rawValue: container.decode(UInt8.self))
  }

  public func encode(to encoder: Encoder) throws {
    var container = encoder.singleValueContainer()
    try container.encode(rawValue)
  }
}
