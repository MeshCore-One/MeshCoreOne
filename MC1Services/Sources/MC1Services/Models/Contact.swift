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
  public let typeRawValue: UInt8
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
    typeRawValue: UInt8,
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
    self.typeRawValue = typeRawValue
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
    ContactType(rawValue: typeRawValue) ?? .chat
  }

  /// Whether this raw contact type supports Watchlist membership without coercing unknown types.
  public var supportsWatchlist: Bool {
    ContactType(rawValue: typeRawValue)?.supportsWatchlist == true
  }

  /// True when this contact can be offered Remote CLI. A sensor stored as raw
  /// type 4 is coerced to chat by `type` and must stay hidden.
  public func showsRemoteCLI(localRadioSupportsCLI: Bool) -> Bool {
    localRadioSupportsCLI
      && typeRawValue == ContactType.chat.rawValue
      && !isBlocked
  }

  public var displayName: String {
    nickname ?? name
  }

  public var publicKeyPrefix: Data {
    publicKey.prefix(ProtocolLimits.publicKeyPrefixSize)
  }

  public var isFloodRouted: Bool {
    outPathLength == ProtocolLimits.floodPathSentinel
  }

  /// The hash size per hop in bytes (1, 2, or 3), derived from the upper 2 bits of ``outPathLength``.
  public var pathHashSize: Int {
    decodePathLen(outPathLength)?.hashSize ?? 1
  }

  /// The number of hops in the path, derived from the lower 6 bits of ``outPathLength``.
  public var pathHopCount: Int {
    decodePathLen(outPathLength)?.hopCount ?? 0
  }

  /// The hop count to surface in the UI: the deliberately-set out-path hops when a route exists,
  /// otherwise the passively-heard inbound advert hops, which a contact does not store and the
  /// caller looks up live from the discovered-node list. nil when flood-routed and none is known.
  public func displayedHopCount(inboundHopCount: Int?) -> Int? {
    isFloodRouted ? inboundHopCount : pathHopCount
  }

  /// The total byte length of the path data (`pathHopCount * pathHashSize`).
  public var pathByteLength: Int {
    decodePathLen(outPathLength)?.byteLength ?? 0
  }

  /// Each hop as its raw hash bytes plus uppercase hex, e.g. `[(0xA3, "A3"), (0x7F, "7F")]`.
  /// The raw bytes are needed to match a hop against a repeater's public-key prefix.
  public var pathHops: [(data: Data, hex: String)] {
    outPath.prefix(pathByteLength).pathHops(hashSize: pathHashSize)
  }

  /// Each hop's hash as a hex string, e.g. `["A3", "7F", "42"]`.
  public var pathNodesHex: [String] {
    pathHops.map(\.hex)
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
