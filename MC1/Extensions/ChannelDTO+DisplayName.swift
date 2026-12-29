import MC1Services

extension ChannelDTO {
  var displayName: String {
    if !name.isEmpty {
      return name
    }
    if let slotIndex {
      return L10n.Chats.Chats.Channel.defaultName(Int(slotIndex))
    }
    return L10n.Chats.Chats.Channel.unnamed
  }
}
