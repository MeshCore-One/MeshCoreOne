import CoreLocation
import Foundation

// MARK: - Sendable DTO

/// A sendable snapshot of DiscoveredNode for cross-actor transfers
public struct DiscoveredNodeDTO: Sendable, Equatable, Identifiable, Codable, RepeaterResolvable {
  public let id: UUID
  /// Mutable so backup import can remap a foreign radio's nodes onto the local radioID.
  public var radioID: UUID
  public let publicKey: Data
  public let name: String
  public let typeRawValue: UInt8
  public let lastHeard: Date
  public let lastAdvertTimestamp: UInt32
  public let latitude: Double
  public let longitude: Double
  public let outPathLength: UInt8
  public let outPath: Data
  public let inboundHopCount: Int?
  public let inboundHopAdvertTimestamp: UInt32?

  public var nodeType: ContactType {
    ContactType(rawValue: typeRawValue) ?? .chat
  }

  public var hasLocation: Bool {
    CLLocationCoordinate2D(latitude: latitude, longitude: longitude).isValidFix
  }

  public var isFloodRouted: Bool {
    outPathLength == ProtocolLimits.floodPathSentinel
  }

  public var pathHashSize: Int {
    decodePathLen(outPathLength)?.hashSize ?? 1
  }

  public var pathHopCount: Int {
    decodePathLen(outPathLength)?.hopCount ?? 0
  }

  /// The hop count to surface in the UI: the deliberately-set out-path hops when a route exists,
  /// otherwise the passively-heard inbound advert hops stored on this row. nil when flood-routed
  /// and no advert hop count is known.
  public var displayedHopCount: Int? {
    isFloodRouted ? inboundHopCount : pathHopCount
  }

  public var pathByteLength: Int {
    decodePathLen(outPathLength)?.byteLength ?? 0
  }

  public var pathNodesHex: [String] {
    outPath.prefix(pathByteLength).pathHops(hashSize: pathHashSize).map(\.hex)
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
    typeRawValue: UInt8,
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
    self.typeRawValue = typeRawValue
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
