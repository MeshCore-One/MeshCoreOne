import CoreLocation
import Foundation

public struct MeshNodeCoordinate: Sendable, Equatable, Hashable {
  public let latitude: Double
  public let longitude: Double

  public init(latitude: Double, longitude: Double) {
    self.latitude = latitude
    self.longitude = longitude
  }

  public var clCoordinate: CLLocationCoordinate2D {
    CLLocationCoordinate2D(latitude: latitude, longitude: longitude)
  }
}

public enum MeshNodeSource: Sendable, Equatable, Hashable {
  case savedContact
  case discoveredOnly
  case merged
}

public struct MeshNodeEntry: Sendable, Equatable, Hashable, Identifiable {
  public var id: Data {
    publicKey
  }

  public let radioID: UUID
  public let publicKey: Data
  public let source: MeshNodeSource
  public let contactID: UUID?
  public let discoveredNodeID: UUID?
  public let name: String
  public let nickname: String?
  public let displayName: String
  public let nodeType: ContactNodeType
  public let coordinate: MeshNodeCoordinate?
  public let lastAdvertTimestamp: UInt32
  public let lastHeard: Date?
  public let outPathLength: UInt8
  public let outPath: Data
  public let inboundHopCount: Int?
  public let inboundHopAdvertTimestamp: UInt32?
  public let isFavorite: Bool
  public let isBlocked: Bool
  public let isMyNode: Bool

  public init(
    radioID: UUID,
    publicKey: Data,
    source: MeshNodeSource,
    contactID: UUID?,
    discoveredNodeID: UUID?,
    name: String,
    nickname: String?,
    displayName: String,
    nodeType: ContactNodeType,
    coordinate: MeshNodeCoordinate?,
    lastAdvertTimestamp: UInt32,
    lastHeard: Date?,
    outPathLength: UInt8,
    outPath: Data,
    inboundHopCount: Int?,
    inboundHopAdvertTimestamp: UInt32?,
    isFavorite: Bool,
    isBlocked: Bool,
    isMyNode: Bool
  ) {
    self.radioID = radioID
    self.publicKey = publicKey
    self.source = source
    self.contactID = contactID
    self.discoveredNodeID = discoveredNodeID
    self.name = name
    self.nickname = nickname
    self.displayName = displayName
    self.nodeType = nodeType
    self.coordinate = coordinate
    self.lastAdvertTimestamp = lastAdvertTimestamp
    self.lastHeard = lastHeard
    self.outPathLength = outPathLength
    self.outPath = outPath
    self.inboundHopCount = inboundHopCount
    self.inboundHopAdvertTimestamp = inboundHopAdvertTimestamp
    self.isFavorite = isFavorite
    self.isBlocked = isBlocked
    self.isMyNode = isMyNode
  }

  public var outboundRoute: OutboundRoute {
    OutboundRoute.decode(outPathLength: outPathLength, outPath: outPath)
  }

  public var hasLocation: Bool {
    guard let coordinate else { return false }
    return coordinate.clCoordinate.isValidFix
  }

  public var publicKeyHex: String {
    publicKey.uppercaseHexString()
  }

  public var publicKeyPrefix: Data {
    publicKey.prefix(ProtocolLimits.publicKeyPrefixSize)
  }
}

public enum MeshNodePrefixMatch: Sendable, Equatable {
  case none
  case unique(MeshNodeEntry)
  case ambiguous([MeshNodeEntry])
}

public struct MeshNodeDirectory: Sendable, Equatable {
  public let radioID: UUID
  public let entries: [MeshNodeEntry]

  public init(radioID: UUID, entries: [MeshNodeEntry]) {
    self.radioID = radioID
    self.entries = entries
  }
}
