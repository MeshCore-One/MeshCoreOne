import CoreLocation
import Foundation

// MARK: - Sendable DTO

/// A sendable snapshot of DiscoveredNode for cross-actor transfers
public struct DiscoveredNodeDTO: Sendable, Equatable, Identifiable, RepeaterResolvable {
  public let id: UUID
  /// Mutable so backup import can remap a foreign radio's nodes onto the local radioID.
  public var radioID: UUID
  public let publicKey: Data
  public let name: String
  public let nodeType: ContactNodeType
  public let lastHeard: Date
  public let lastAdvertTimestamp: UInt32
  public let latitude: Double
  public let longitude: Double
  public let outPathLength: UInt8
  public let outPath: Data
  public let inboundHopCount: Int?
  public let inboundHopAdvertTimestamp: UInt32?

  public var hasLocation: Bool {
    CLLocationCoordinate2D(latitude: latitude, longitude: longitude).isValidFix
  }

  public var outboundRoute: OutboundRoute {
    OutboundRoute.decode(outPathLength: outPathLength, outPath: outPath)
  }

  public var packetPath: PacketPath {
    .outboundRoute(route: outboundRoute)
  }

  public var isFloodRouted: Bool {
    outboundRoute.isFlood
  }

  public var pathHashSize: Int {
    outboundRoute.hashWidth?.byteCount ?? 1
  }

  public var pathHopCount: Int {
    outboundRoute.hopCount
  }

  public var displayedHopCount: Int? {
    isFloodRouted ? inboundHopCount : pathHopCount
  }

  public var pathByteLength: Int {
    pathHopCount * pathHashSize
  }

  public var pathNodesHex: [String] {
    outboundRoute.pathNodesHex
  }

  public var recencyDate: Date {
    lastHeard
  }

  public var resolvableName: String {
    name
  }

  public init(
    id: UUID,
    radioID: UUID,
    publicKey: Data,
    name: String,
    nodeType: ContactNodeType,
    lastHeard: Date,
    lastAdvertTimestamp: UInt32,
    latitude: Double,
    longitude: Double,
    outPathLength: UInt8,
    outPath: Data,
    inboundHopCount: Int?,
    inboundHopAdvertTimestamp: UInt32?
  ) {
    self.id = id
    self.radioID = radioID
    self.publicKey = publicKey
    self.name = name
    self.nodeType = nodeType
    self.lastHeard = lastHeard
    self.lastAdvertTimestamp = lastAdvertTimestamp
    self.latitude = latitude
    self.longitude = longitude
    self.outPathLength = outPathLength
    self.outPath = outPath
    self.inboundHopCount = inboundHopCount
    self.inboundHopAdvertTimestamp = inboundHopAdvertTimestamp
  }
}
