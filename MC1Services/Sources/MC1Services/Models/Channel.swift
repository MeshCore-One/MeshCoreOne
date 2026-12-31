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
  public let lastReadSortDate: Date?
  public let lastReadMessageID: UUID?
  public let hasUnreadReminder: Bool
  public private(set) var notificationLevel: NotificationLevel
  public private(set) var isPinned: Bool
  public private(set) var floodScope: FloodScope

  public var isMuted: Bool {
    notificationLevel == .muted
  }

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
    lastReadSortDate: Date? = nil,
    lastReadMessageID: UUID? = nil,
    hasUnreadReminder: Bool = false,
    notificationLevel: NotificationLevel = .all,
    isPinned: Bool = false,
    floodScope: FloodScope = .inherit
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
    self.lastReadSortDate = lastReadSortDate
    self.lastReadMessageID = lastReadMessageID
    self.hasUnreadReminder = hasUnreadReminder
    self.notificationLevel = notificationLevel
    self.isPinned = isPinned
    self.floodScope = floodScope
  }

  public func with(notificationLevel: NotificationLevel) -> ChannelDTO {
    var copy = self
    copy.notificationLevel = notificationLevel
    return copy
  }

  public func with(isPinned: Bool) -> ChannelDTO {
    var copy = self
    copy.isPinned = isPinned
    return copy
  }

  public func with(floodScope: FloodScope) -> ChannelDTO {
    var copy = self
    copy.floodScope = floodScope
    return copy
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
