import Foundation

// MARK: - Sendable DTO

/// A sendable snapshot of Channel for cross-actor transfers
public struct ChannelDTO: Sendable, Equatable, Identifiable, Hashable {
  public private(set) var id: UUID
  public var radioID: UUID
  public private(set) var slotIndex: UInt8?
  public private(set) var kind: ChannelKind
  public let name: String
  public let secret: Data
  public let isEnabled: Bool
  public let lastMessageDate: Date?
  public let unreadCount: Int
  public let unreadMentionCount: Int
  public let lastReadWatermark: Int64?
  public let hasUnreadReminder: Bool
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

  /// Memberwise initializer for creating DTOs directly
  public init(
    id: UUID,
    radioID: UUID,
    slotIndex: UInt8? = nil,
    kind: ChannelKind? = nil,
    name: String,
    secret: Data,
    isEnabled: Bool,
    lastMessageDate: Date?,
    unreadCount: Int,
    unreadMentionCount: Int = 0,
    lastReadWatermark: Int64? = nil,
    hasUnreadReminder: Bool = false,
    notificationLevel: NotificationLevel = .all,
    isPinned: Bool = false,
    floodScope: ChannelFloodScope = .inherit
  ) {
    self.id = id
    self.radioID = radioID
    self.slotIndex = slotIndex
    self.kind = kind ?? ChannelKind.classify(name: name, secret: secret)
    self.name = name
    self.secret = secret
    self.isEnabled = isEnabled
    self.lastMessageDate = lastMessageDate
    self.unreadCount = unreadCount
    self.unreadMentionCount = unreadMentionCount
    self.lastReadWatermark = lastReadWatermark
    self.hasUnreadReminder = hasUnreadReminder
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

  /// Accepts raw flood-scope values, including combinations that require migration.
  init(
    id: UUID,
    radioID: UUID,
    slotIndex: UInt8?,
    kind: ChannelKind,
    name: String,
    secret: Data,
    isEnabled: Bool,
    lastMessageDate: Date?,
    unreadCount: Int,
    unreadMentionCount: Int,
    lastReadWatermark: Int64? = nil,
    hasUnreadReminder: Bool = false,
    notificationLevel: NotificationLevel,
    isPinned: Bool,
    floodScopeModeRawValue: String,
    regionScope: String?
  ) {
    self.id = id
    self.radioID = radioID
    self.slotIndex = slotIndex
    self.kind = kind
    self.name = name
    self.secret = secret
    self.isEnabled = isEnabled
    self.lastMessageDate = lastMessageDate
    self.unreadCount = unreadCount
    self.unreadMentionCount = unreadMentionCount
    self.lastReadWatermark = lastReadWatermark
    self.hasUnreadReminder = hasUnreadReminder
    self.notificationLevel = notificationLevel
    self.isPinned = isPinned
    self.floodScopeModeRawValue = floodScopeModeRawValue
    self.regionScope = regionScope
  }

  public var isPublicChannel: Bool {
    kind == .public
  }

  public var isHashtagChannel: Bool {
    kind == .hashtag
  }

  public var isSlotted: Bool {
    slotIndex != nil
  }

  public var hasSecret: Bool {
    !secret.allSatisfy { $0 == 0 }
  }

  public var isEncryptedChannel: Bool {
    kind == .private
  }
}
