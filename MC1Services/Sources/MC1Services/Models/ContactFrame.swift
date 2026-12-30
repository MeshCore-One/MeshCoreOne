import Foundation

/// Contact information frame from device
public struct ContactFrame: Sendable, Equatable {
  public let publicKey: Data
  public let nodeType: ContactNodeType
  public let flags: UInt8
  public let outPathLength: UInt8
  public let outPath: Data
  public let name: String
  public let lastAdvertTimestamp: UInt32
  public let latitude: Double
  public let longitude: Double
  public let lastModified: UInt32

  public var type: ContactType {
    nodeType.knownContactType ?? .chat
  }

  public init(
    publicKey: Data,
    nodeType: ContactNodeType,
    flags: UInt8,
    outPathLength: UInt8,
    outPath: Data,
    name: String,
    lastAdvertTimestamp: UInt32,
    latitude: Double,
    longitude: Double,
    lastModified: UInt32
  ) {
    self.publicKey = publicKey
    self.nodeType = nodeType
    self.flags = flags
    self.outPathLength = outPathLength
    self.outPath = outPath
    self.name = name
    self.lastAdvertTimestamp = lastAdvertTimestamp
    self.latitude = latitude
    self.longitude = longitude
    self.lastModified = lastModified
  }
}
