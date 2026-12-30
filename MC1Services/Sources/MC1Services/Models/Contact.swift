import CoreLocation
import Foundation

// MARK: - Computed Properties

public extension ContactType {
  /// Whether this contact type can be added to the Watchlist (subject to V-contact exclusion for `.chat`).
  var supportsWatchlist: Bool {
    self == .repeater || self == .chat
  }
}

/// A sendable snapshot of Contact for cross-actor transfers
public struct ContactDTO: Sendable, Equatable, Identifiable, Hashable, RepeaterResolvable {
  public let id: UUID
  public var radioID: UUID
  public let publicKey: Data
  public let name: String
  public let nodeType: ContactNodeType
  public let flags: UInt8
  public let outPathLength: UInt8
  public let outPath: Data
  public let lastAdvertTimestamp: UInt32
  public let latitude: Double
  public let longitude: Double
  public let lastModified: UInt32
  /// Liveness epoch seconds, including plausible synced adverts; nil in legacy backups means unavailable.
  public let lastHeardTimestamp: UInt32?
  public let nickname: String?
  public let isBlocked: Bool
  public private(set) var isMuted: Bool
  public private(set) var isFavorite: Bool
  public private(set) var isPinned: Bool
  public let lastMessageDate: Date?
  public let unreadCount: Int
  public let unreadMentionCount: Int
  public let lastReadWatermark: Int64?
  public let hasUnreadReminder: Bool
  public let ocvPreset: String?
  public let customOCVArrayString: String?
  public private(set) var avatarImageData: Data?
  public private(set) var hasAvatar: Bool
  public private(set) var avatarUpdatedAt: Date?
  public private(set) var isMyNode: Bool
  public let isVirtualLocalCli: Bool
  /// Nil means never checked. Empty means checked with no version.
  public let myNodeFirmwareVersion: String?

  /// Memberwise initializer for creating DTOs directly
  public init(
    id: UUID,
    radioID: UUID,
    publicKey: Data,
    name: String,
    nodeType: ContactNodeType,
    flags: UInt8,
    outPathLength: UInt8,
    outPath: Data,
    lastAdvertTimestamp: UInt32,
    latitude: Double,
    longitude: Double,
    lastModified: UInt32,
    lastHeardTimestamp: UInt32?,
    nickname: String?,
    isBlocked: Bool,
    isMuted: Bool,
    isFavorite: Bool,
    isPinned: Bool = false,
    lastMessageDate: Date?,
    unreadCount: Int,
    unreadMentionCount: Int = 0,
    lastReadWatermark: Int64? = nil,
    hasUnreadReminder: Bool = false,
    ocvPreset: String? = nil,
    customOCVArrayString: String? = nil,
    avatarImageData: Data? = nil,
    isMyNode: Bool = false,
    isVirtualLocalCli: Bool = false,
    myNodeFirmwareVersion: String? = nil,
    hasAvatar: Bool? = nil,
    avatarUpdatedAt: Date? = nil
  ) {
    self.id = id
    self.radioID = radioID
    self.publicKey = publicKey
    self.name = name
    self.nodeType = nodeType
    self.flags = flags
    self.outPathLength = outPathLength
    self.outPath = outPath
    self.lastAdvertTimestamp = lastAdvertTimestamp
    self.latitude = latitude
    self.longitude = longitude
    self.lastModified = lastModified
    self.lastHeardTimestamp = lastHeardTimestamp
    self.nickname = nickname
    self.isBlocked = isBlocked
    self.isMuted = isMuted
    self.isFavorite = isFavorite
    self.isPinned = isPinned
    self.lastMessageDate = lastMessageDate
    self.unreadCount = unreadCount
    self.unreadMentionCount = unreadMentionCount
    self.lastReadWatermark = lastReadWatermark
    self.hasUnreadReminder = hasUnreadReminder
    self.ocvPreset = ocvPreset
    self.customOCVArrayString = customOCVArrayString
    self.avatarImageData = avatarImageData
    self.hasAvatar = hasAvatar ?? (avatarImageData != nil)
    self.avatarUpdatedAt = avatarUpdatedAt
    self.isMyNode = isMyNode
    self.isVirtualLocalCli = isVirtualLocalCli
    self.myNodeFirmwareVersion = myNodeFirmwareVersion
  }

  public var type: ContactType {
    nodeType.knownContactType ?? .chat
  }

  public var supportsWatchlist: Bool {
    nodeType.supportsWatchlist
  }

  public func showsRemoteCLI(localRadioSupportsCLI: Bool) -> Bool {
    localRadioSupportsCLI
      && nodeType == .chat
      && !isBlocked
  }

  public var displayName: String {
    nickname ?? name
  }

  public var publicKeyPrefix: Data {
    publicKey.prefix(ProtocolLimits.publicKeyPrefixSize)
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

  /// The hop count to surface in the UI: the deliberately-set out-path hops when a route exists,
  /// otherwise the passively-heard inbound advert hops, which a contact does not store and the
  /// caller looks up live from the discovered-node list. nil when flood-routed and none is known.
  public func displayedHopCount(inboundHopCount: Int?) -> Int? {
    isFloodRouted ? inboundHopCount : pathHopCount
  }

  public var pathByteLength: Int {
    pathHopCount * pathHashSize
  }

  public var pathHops: [(data: Data, hex: String)] {
    outboundRoute.pathHops
  }

  public var pathNodesHex: [String] {
    outboundRoute.pathNodesHex
  }

  /// Human-readable path string with arrow separators, e.g. `"A3 → 7F → 42"`.
  public var pathString: String {
    pathNodesHex.joined(separator: " \u{2192} ")
  }

  public var hasLocation: Bool {
    let hasNonZero = latitude != 0 || longitude != 0
    guard hasNonZero else { return false }
    return CLLocationCoordinate2DIsValid(
      CLLocationCoordinate2D(latitude: latitude, longitude: longitude)
    )
  }

  public var publicKeyHex: String {
    publicKey.uppercaseHexString()
  }

  /// Returns a copy with only `isMuted` changed.
  public func with(isMuted: Bool) -> ContactDTO {
    var copy = self
    copy.isMuted = isMuted
    return copy
  }

  public func with(isMyNode: Bool) -> ContactDTO {
    var copy = self
    copy.isMyNode = isMyNode
    return copy
  }

  /// Returns a copy with only `isFavorite` changed.
  public func with(isFavorite: Bool) -> ContactDTO {
    var copy = self
    copy.isFavorite = isFavorite
    return copy
  }

  /// Returns a copy with only `isPinned` changed.
  public func with(isPinned: Bool) -> ContactDTO {
    var copy = self
    copy.isPinned = isPinned
    return copy
  }

  /// Returns a copy with only `avatarImageData` changed.
  public func with(avatarImageData: Data?) -> ContactDTO {
    var copy = self
    copy.avatarImageData = avatarImageData
    copy.hasAvatar = avatarImageData != nil
    return copy
  }

  /// The active OCV array for this contact (preset or custom)
  public var activeOCVArray: [Int] {
    // If custom preset with valid custom string, parse it
    if ocvPreset == OCVPreset.custom.rawValue, let customString = customOCVArrayString {
      let parsed = customString.split(separator: ",")
        .compactMap { Int($0.trimmingCharacters(in: .whitespaces)) }
      if parsed.count == 11 {
        return parsed
      }
    }

    // Use preset if set
    if let presetName = ocvPreset, let preset = OCVPreset(rawValue: presetName) {
      return preset.ocvArray
    }

    // Default to Li-Ion
    return OCVPreset.liIon.ocvArray
  }

  // MARK: - RepeaterResolvable

  /// Max of radio `lastModified` and latest liveness evidence in `lastHeardTimestamp`.
  /// Legacy rows with a nil/0 heard stamp keep `lastModified` behavior.
  public var recencyTimestamp: UInt32 {
    max(lastModified, lastHeardTimestamp ?? 0)
  }

  /// Match used by `ConnectionManager.removeStaleNodes` for the given cutoff
  /// (epoch seconds). Favorites never match.
  public func matchesStaleNodePrune(cutoff: UInt32) -> Bool {
    !isFavorite && !isVirtualLocalCli && recencyTimestamp < cutoff
  }

  public var recencyDate: Date {
    Date(timeIntervalSince1970: Double(recencyTimestamp))
  }

  public var resolvableName: String {
    displayName
  }
}
