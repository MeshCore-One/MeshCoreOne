import Foundation

// MARK: - Sendable DTO

/// A sendable snapshot of Channel for cross-actor transfers
public struct ChannelDTO: Sendable, Equatable, Identifiable, Hashable, Codable {
  public private(set) var id: UUID
  public var radioID: UUID
  public internal(set) var textRulesID: UUID?
  public internal(set) var textRulesOverride: TextRulesPreference.Override = .inherit
  public private(set) var index: UInt8
  public let name: String
  public let secret: Data
  public let isEnabled: Bool
  public let lastMessageDate: Date?
  public let unreadCount: Int
  public let unreadMentionCount: Int
  public private(set) var notificationLevel: NotificationLevel
  public private(set) var isPinned: Bool
  public private(set) var floodScopeModeRawValue: String
  public private(set) var regionScope: String?

  /// Convenience property for checking if muted
  public var isMuted: Bool {
    notificationLevel == .muted
  }

  /// Type-safe accessor for the per-channel flood scope preference.
  public var floodScope: ChannelFloodScope {
    ChannelFloodScopeStorage.recompose(modeRawValue: floodScopeModeRawValue, regionName: regionScope)
  }

  /// Explicit Codable so backups predating ``floodScopeModeRawValue`` decode cleanly.
  /// Legacy envelopes: missing key + non-nil `regionScope` → `.specific`; missing key +
  /// nil `regionScope` → `.inherit` (matches the corrective post-migration semantics).
  private enum CodingKeys: String, CodingKey {
    case id, radioID, index, name, secret, isEnabled, lastMessageDate,
         unreadCount, unreadMentionCount, notificationLevel, isPinned, isFavorite,
         floodScopeModeRawValue, regionScope
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    id = try container.decode(UUID.self, forKey: .id)
    radioID = try container.decode(UUID.self, forKey: .radioID)
    index = try container.decode(UInt8.self, forKey: .index)
    name = try container.decode(String.self, forKey: .name)
    secret = try container.decode(Data.self, forKey: .secret)
    isEnabled = try container.decode(Bool.self, forKey: .isEnabled)
    lastMessageDate = try container.decodeIfPresent(Date.self, forKey: .lastMessageDate)
    unreadCount = try container.decode(Int.self, forKey: .unreadCount)
    unreadMentionCount = try container.decodeIfPresent(Int.self, forKey: .unreadMentionCount) ?? 0
    notificationLevel = try container.decodeIfPresent(NotificationLevel.self, forKey: .notificationLevel) ?? .all
    // A missing `isPinned` key uses the legacy `isFavorite` key, else false.
    if let pinned = try container.decodeIfPresent(Bool.self, forKey: .isPinned) {
      isPinned = pinned
    } else {
      isPinned = try container.decodeIfPresent(Bool.self, forKey: .isFavorite) ?? false
    }
    let region = try container.decodeIfPresent(String.self, forKey: .regionScope)
    regionScope = region
    if let raw = try container.decodeIfPresent(String.self, forKey: .floodScopeModeRawValue) {
      floodScopeModeRawValue = raw
    } else {
      let mode: ChannelFloodScopeStorage.Mode = (region != nil) ? .specific : .inherit
      floodScopeModeRawValue = mode.rawValue
    }
  }

  public func encode(to encoder: Encoder) throws {
    var container = encoder.container(keyedBy: CodingKeys.self)
    try container.encode(id, forKey: .id)
    try container.encode(radioID, forKey: .radioID)
    try container.encode(index, forKey: .index)
    try container.encode(name, forKey: .name)
    try container.encode(secret, forKey: .secret)
    try container.encode(isEnabled, forKey: .isEnabled)
    try container.encodeIfPresent(lastMessageDate, forKey: .lastMessageDate)
    try container.encode(unreadCount, forKey: .unreadCount)
    try container.encode(unreadMentionCount, forKey: .unreadMentionCount)
    try container.encode(notificationLevel, forKey: .notificationLevel)
    try container.encode(isPinned, forKey: .isPinned)
    try container.encode(floodScopeModeRawValue, forKey: .floodScopeModeRawValue)
    try container.encodeIfPresent(regionScope, forKey: .regionScope)
  }

  /// Memberwise initializer for creating DTOs directly
  public init(
    id: UUID,
    radioID: UUID,
    index: UInt8,
    name: String,
    secret: Data,
    isEnabled: Bool,
    lastMessageDate: Date?,
    unreadCount: Int,
    unreadMentionCount: Int = 0,
    notificationLevel: NotificationLevel = .all,
    isPinned: Bool = false,
    floodScope: ChannelFloodScope = .inherit
  ) {
    self.id = id
    self.radioID = radioID
    self.index = index
    self.name = name
    self.secret = secret
    self.isEnabled = isEnabled
    self.lastMessageDate = lastMessageDate
    self.unreadCount = unreadCount
    self.unreadMentionCount = unreadMentionCount
    self.notificationLevel = notificationLevel
    self.isPinned = isPinned
    let storage = ChannelFloodScopeStorage.decompose(floodScope)
    floodScopeModeRawValue = storage.mode.rawValue
    regionScope = storage.regionName
  }

  /// Returns a copy with only `notificationLevel` changed.
  public func with(notificationLevel: NotificationLevel) -> ChannelDTO {
    var copy = self
    copy.notificationLevel = notificationLevel
    return copy
  }

  /// Returns a copy with only `isPinned` changed.
  public func with(isPinned: Bool) -> ChannelDTO {
    var copy = self
    copy.isPinned = isPinned
    return copy
  }

  /// Returns a copy with only the flood-scope preference changed.
  public func with(floodScope: ChannelFloodScope) -> ChannelDTO {
    var copy = self
    let storage = ChannelFloodScopeStorage.decompose(floodScope)
    copy.floodScopeModeRawValue = storage.mode.rawValue
    copy.regionScope = storage.regionName
    return copy
  }

  /// Relocates the channel to a different slot while preserving raw flood-scope values for migration.
  func with(index newIndex: UInt8) -> ChannelDTO {
    var copy = self
    copy.index = newIndex
    return copy
  }

  /// Replaces the row ID so backup import cannot overwrite a different channel with the same ID.
  func with(id newID: UUID) -> ChannelDTO {
    var copy = self
    copy.id = newID
    return copy
  }

  /// Changes the raw region name without normalizing the stored flood scope.
  func with(regionScope: String?) -> ChannelDTO {
    var copy = self
    copy.regionScope = regionScope
    return copy
  }

  /// Accepts raw flood-scope values, including combinations that require migration.
  init(
    id: UUID,
    radioID: UUID,
    index: UInt8,
    name: String,
    secret: Data,
    isEnabled: Bool,
    lastMessageDate: Date?,
    unreadCount: Int,
    unreadMentionCount: Int,
    notificationLevel: NotificationLevel,
    isPinned: Bool,
    floodScopeModeRawValue: String,
    regionScope: String?
  ) {
    self.id = id
    self.radioID = radioID
    self.index = index
    self.name = name
    self.secret = secret
    self.isEnabled = isEnabled
    self.lastMessageDate = lastMessageDate
    self.unreadCount = unreadCount
    self.unreadMentionCount = unreadMentionCount
    self.notificationLevel = notificationLevel
    self.isPinned = isPinned
    self.floodScopeModeRawValue = floodScopeModeRawValue
    self.regionScope = regionScope
  }

  public var isPublicChannel: Bool {
    index == 0
  }

  public var hasSecret: Bool {
    !secret.allSatisfy { $0 == 0 }
  }

  /// Whether this channel uses meaningful encryption (private channels only).
  /// Public channels (index 0) and hashtag channels use publicly-derivable keys.
  public var isEncryptedChannel: Bool {
    !isPublicChannel && !name.hasPrefix("#")
  }
}
