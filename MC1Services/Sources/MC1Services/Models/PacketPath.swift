import Foundation
internal import MC1FFIBindings

public enum RoutingHashWidth: UInt8, Sendable, Equatable, Hashable, Codable, CaseIterable {
  case oneByte = 1
  case twoByte = 2
  case threeByte = 3

  public var byteCount: Int {
    Int(rawValue)
  }

  public var pathHashMode: UInt8 {
    rawValue - 1
  }

  public init?(pathHashMode: UInt8) {
    switch pathHashMode {
    case 0: self = .oneByte
    case 1: self = .twoByte
    case 2: self = .threeByte
    default: return nil
    }
  }
}

public enum TraceHashWidth: UInt8, Sendable, Equatable, Hashable, Codable, CaseIterable {
  case oneByte = 1
  case twoByte = 2
  case fourByte = 4
  case eightByte = 8

  public var byteCount: Int {
    Int(rawValue)
  }

  public var flagsBits: UInt8 {
    switch self {
    case .oneByte: 0
    case .twoByte: 1
    case .fourByte: 2
    case .eightByte: 3
    }
  }

  public init?(flags: UInt8) {
    switch flags & 0x03 {
    case 0: self = .oneByte
    case 1: self = .twoByte
    case 2: self = .fourByte
    case 3: self = .eightByte
    default: return nil
    }
  }
}

public enum OutboundRoute: Sendable, Equatable, Hashable {
  case flood
  case direct(hashWidth: RoutingHashWidth, hops: [Data])

  public var isFlood: Bool {
    if case .flood = self { return true }
    return false
  }

  public var isDirect: Bool {
    !isFlood
  }

  public var hashWidth: RoutingHashWidth? {
    switch self {
    case .flood: nil
    case let .direct(hashWidth, _): hashWidth
    }
  }

  public var hops: [Data] {
    switch self {
    case .flood: []
    case let .direct(_, hops): hops
    }
  }

  public var hopCount: Int {
    hops.count
  }

  public var pathHops: [(data: Data, hex: String)] {
    hops.map { ($0, $0.uppercaseHexString()) }
  }

  public var pathNodesHex: [String] {
    hops.map { $0.uppercaseHexString() }
  }

  public static func decode(outPathLength: UInt8, outPath: Data) -> OutboundRoute {
    OutboundRoute(ffi: MC1FFIBindings.decodeOutboundRoute(outPathLength: UInt32(outPathLength), outPath: outPath))
  }
}

public enum PacketPath: Sendable, Equatable, Hashable {
  case traversedFloodHops(hashWidth: RoutingHashWidth, hopCount: UInt8, hops: [Data])
  case remainingDirectHops(hashWidth: RoutingHashWidth, hopCount: UInt8, hops: [Data])
  case outboundRoute(route: OutboundRoute)

  public var hashWidth: RoutingHashWidth? {
    switch self {
    case let .traversedFloodHops(hashWidth, _, _),
         let .remainingDirectHops(hashWidth, _, _):
      hashWidth
    case let .outboundRoute(route):
      route.hashWidth
    }
  }

  public var hopCount: Int? {
    switch self {
    case let .traversedFloodHops(_, hopCount, _),
         let .remainingDirectHops(_, hopCount, _):
      Int(hopCount)
    case let .outboundRoute(route):
      route.isFlood ? nil : route.hopCount
    }
  }

  public var hops: [Data] {
    switch self {
    case let .traversedFloodHops(_, _, hops),
         let .remainingDirectHops(_, _, hops):
      hops
    case let .outboundRoute(route):
      route.hops
    }
  }

  public var pathHops: [(data: Data, hex: String)] {
    hops.map { ($0, $0.uppercaseHexString()) }
  }

  public var pathNodesHex: [String] {
    hops.map { $0.uppercaseHexString() }
  }

  public var isFlood: Bool? {
    switch self {
    case .traversedFloodHops: true
    case .remainingDirectHops: false
    case let .outboundRoute(route): route.isFlood
    }
  }

  public static func decodeMessage(pathLength: UInt8, pathNodes: Data, routeType: UInt8?) -> PacketPath? {
    MC1FFIBindings.decodeMessagePacketPath(
      pathLength: UInt32(pathLength),
      pathNodes: pathNodes,
      routeType: routeType
    ).map(PacketPath.init(ffi:))
  }
}
