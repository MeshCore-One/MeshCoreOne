import Foundation

public enum RouteType: UInt8, Sendable, Codable, CaseIterable {
  case tcFlood = 0
  case flood = 1
  case direct = 2
  case tcDirect = 3

  public var hasTransportCode: Bool {
    self == .tcFlood || self == .tcDirect
  }

  public var isFlood: Bool {
    self == .flood || self == .tcFlood
  }

  public var displayName: String {
    switch self {
    case .tcFlood: "TC_FLOOD"
    case .flood: "FLOOD"
    case .direct: "DIRECT"
    case .tcDirect: "TC_DIRECT"
    }
  }
}

public enum PayloadType: UInt8, Sendable, CaseIterable {
  case request = 0
  case response = 1
  case textMessage = 2
  case ack = 3
  case advert = 4
  case groupText = 5
  case groupData = 6
  case anonRequest = 7
  case path = 8
  case trace = 9
  case multipart = 10
  case control = 11
  case rawCustom = 15
  case unknown = 255

  public init(fromBits bits: UInt8) {
    self = PayloadType(rawValue: bits) ?? .unknown
  }

  public var displayName: String {
    switch self {
    case .request: "REQUEST"
    case .response: "RESPONSE"
    case .textMessage: "TEXT_MSG"
    case .ack: "ACK"
    case .advert: "ADVERT"
    case .groupText: "GROUP_TEXT"
    case .groupData: "GROUP_DATA"
    case .anonRequest: "ANON_REQ"
    case .path: "PATH"
    case .trace: "TRACE"
    case .multipart: "MULTIPART"
    case .control: "CONTROL"
    case .rawCustom: "RAW_CUSTOM"
    case .unknown: "UNKNOWN"
    }
  }
}
