import MC1Services

/// Localized status text lives in the app target because `L10n` is generated
/// here, not in `MC1Services` where `RoomMessageDTO` is declared.
extension RoomMessageDTO {
  var localizedStatusText: String {
    switch status {
    case .received:
      L10n.Chats.Chats.Message.Detail.Label.received
    case .outgoing(.pending):
      retryAttempt > 0
        ? L10n.Chats.Chats.Message.Status.retrying
        : L10n.Chats.Chats.Message.Status.sending
    case .outgoing(.sent):
      L10n.Chats.Chats.Message.Status.sent
    case .outgoing(.failed):
      L10n.Chats.Chats.Message.Status.failed
    }
  }

  var accessibilityStatusLabel: String {
    switch status {
    case .received:
      L10n.Chats.Chats.Message.Detail.Label.received
    case .outgoing(.failed):
      L10n.RemoteNodes.RemoteNodes.Room.Message.Status.failedLabel
    case .outgoing(.pending):
      L10n.RemoteNodes.RemoteNodes.Room.Message.Status.sendingLabel
    case .outgoing(.sent):
      L10n.Chats.Chats.Message.Status.sent
    }
  }
}
