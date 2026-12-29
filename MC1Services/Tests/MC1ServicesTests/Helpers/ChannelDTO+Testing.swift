import Foundation
@testable import MC1Services

extension ChannelDTO {
  /// Creates a ChannelDTO with sensible test defaults.
  ///
  /// Usage:
  /// ```
  /// let channel = ChannelDTO.testChannel(radioID: myRadioID)
  /// let private = ChannelDTO.testChannel(radioID: myRadioID, index: 1, name: "Private")
  /// ```
  static func testChannel(
    id: UUID = UUID(),
    radioID: UUID,
    slotIndex: UInt8? = 0,
    kind: ChannelKind? = nil,
    name: String = "General",
    secret: Data = Data(repeating: 0, count: 16),
    isEnabled: Bool = true,
    lastMessageDate: Date? = nil,
    unreadCount: Int = 0,
    unreadMentionCount: Int = 0,
    notificationLevel: NotificationLevel = .all,
    isPinned: Bool = false,
    floodScope: ChannelFloodScope = .inherit
  ) -> ChannelDTO {
    ChannelDTO(
      id: id,
      radioID: radioID,
      slotIndex: slotIndex,
      kind: kind,
      name: name,
      secret: secret,
      isEnabled: isEnabled,
      lastMessageDate: lastMessageDate,
      unreadCount: unreadCount,
      unreadMentionCount: unreadMentionCount,
      notificationLevel: notificationLevel,
      isPinned: isPinned,
      floodScope: floodScope
    )
  }
}
