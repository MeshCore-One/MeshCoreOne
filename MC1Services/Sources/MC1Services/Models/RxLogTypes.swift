import CryptoKit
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

public struct ParsedRxLogData: Sendable, Equatable {
  public let snr: Double?
  public let rssi: Int?
  public let rawPayload: Data
  public let routeType: RouteType
  public let payloadType: PayloadType
  public let payloadVersion: UInt8
  public let payloadTypeBits: UInt8
  public let transportCode: Data?
  public let pathLength: UInt8
  public let pathNodes: [UInt8]
  public let packetPayload: Data
  public let senderPubkeyPrefix: Data?
  public let recipientPubkeyPrefix: Data?
  public let packetHash: String

  public init(
    snr: Double?,
    rssi: Int?,
    rawPayload: Data,
    routeType: RouteType,
    payloadType: PayloadType,
    payloadVersion: UInt8,
    payloadTypeBits: UInt8,
    transportCode: Data?,
    pathLength: UInt8,
    pathNodes: [UInt8],
    packetPayload: Data,
    senderPubkeyPrefix: Data? = nil,
    recipientPubkeyPrefix: Data? = nil
  ) {
    self.snr = snr
    self.rssi = rssi
    self.rawPayload = rawPayload
    self.routeType = routeType
    self.payloadType = payloadType
    self.payloadVersion = payloadVersion
    self.payloadTypeBits = payloadTypeBits
    self.transportCode = transportCode
    self.pathLength = pathLength
    self.pathNodes = pathNodes
    self.packetPayload = packetPayload
    self.senderPubkeyPrefix = senderPubkeyPrefix
    self.recipientPubkeyPrefix = recipientPubkeyPrefix
    packetHash = Self.computePacketHash(
      payloadTypeBits: payloadTypeBits,
      pathLength: pathLength,
      from: packetPayload
    )
  }

  public static func computePacketHash(
    payloadTypeBits: UInt8 = 0,
    pathLength: UInt8 = 0,
    from packetPayload: Data
  ) -> String {
    let typeNibble = payloadTypeBits & 0x0F
    var hasher = SHA256()
    hasher.update(data: [typeNibble])
    if typeNibble == PayloadType.trace.rawValue {
      hasher.update(data: [pathLength, 0])
    }
    hasher.update(data: packetPayload)
    let hash = hasher.finalize()
    return hash.prefix(8).map { String(format: "%02x", $0) }.joined()
  }
}
