import MC1Services

/// Determines which actions a room message exposes in its actions sheet.
/// Computed once at presentation so the buttons stay stable if the session's
/// permission changes while the sheet is open.
struct RoomMessageActionAvailability {
  let canReply: Bool
  let canSendDM: Bool
  let canSendAgain: Bool

  init(
    message: RoomMessageDTO,
    canPost: Bool
  ) {
    switch message.author {
    case .selfLocal:
      canReply = false
      canSendDM = false
      canSendAgain = true
    case let .remote(prefix):
      canReply = canPost
      canSendDM = prefix.map { !$0.isEmpty } ?? false
      canSendAgain = false
    }
  }
}
