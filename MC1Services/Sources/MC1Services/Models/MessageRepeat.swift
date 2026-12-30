import Foundation

// MARK: - DTO

/// Sendable DTO for cross-actor transfer of MessageRepeat data.
public struct MessageRepeatDTO: Sendable, Identifiable, Equatable, Hashable {
  public let id: UUID
  public var messageID: UUID
  public let receivedAt: Date
  public let pathNodes: Data
  public let pathLength: UInt8
  public let snr: Double?
  public let rssi: Int?
  public let rxLogEntryID: UUID?

  public init(
    id: UUID = UUID(),
    messageID: UUID,
    receivedAt: Date,
    pathNodes: Data,
    pathLength: UInt8 = 0,
    snr: Double?,
    rssi: Int?,
    rxLogEntryID: UUID?
  ) {
    self.id = id
    self.messageID = messageID
    self.receivedAt = receivedAt
    self.pathNodes = pathNodes
    self.pathLength = pathLength
    self.snr = snr
    self.rssi = rssi
    self.rxLogEntryID = rxLogEntryID
  }

  // MARK: - Computed Properties

  public var packetPath: PacketPath? {
    PacketPath.decodeMessage(
      pathLength: pathLength,
      pathNodes: pathNodes,
      routeType: nil
    )
  }

  public var hashSize: Int {
    pathHashSizeIfKnown ?? 1
  }

  public var repeaterHash: Data? {
    if let lastHop = packetPath?.hops.last {
      return lastHop
    }
    guard !pathNodes.isEmpty else { return nil }
    let size = hashSize
    guard pathNodes.count >= size else { return pathNodes }
    return pathNodes.suffix(size)
  }

  public var hopCount: Int {
    packetPath?.hopCount ?? 0
  }

  public var repeaterHashFormatted: String {
    guard let hash = repeaterHash else { return "00" }
    return hash.uppercaseHexString()
  }

  public var pathNodesHex: [String] {
    pathHops.map(\.hex)
  }

  public var snrQuality: SNRQuality {
    SNRQuality(snr: snr)
  }

  public var snrLevel: Double {
    snrQuality.barLevel
  }

  public var rssiFormatted: String {
    guard let rssi else { return "—" }
    return "\(rssi) dBm"
  }

  public var snrFormatted: String {
    guard let snr else { return "—" }
    return snr.formatted(.number.precision(.fractionLength(1))) + " dB"
  }

  public var pathHashSizeIfKnown: Int? {
    packetPath?.hashWidth?.byteCount
  }

  public var pathHops: [(data: Data, hex: String)] {
    packetPath?.pathHops ?? []
  }

  /// Path as arrow-separated string (e.g., "A3 → 7F → 42")
  public var pathString: String {
    pathNodesHex.joined(separator: " → ")
  }

  /// Path as comma-separated string for clipboard (e.g., "A3,7F,42")
  public var pathStringForClipboard: String {
    pathNodesHex.joined(separator: ",")
  }
}
