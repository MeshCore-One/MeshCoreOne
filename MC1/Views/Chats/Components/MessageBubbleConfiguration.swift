import MC1Services

/// View-layer formatting flags for a message bubble.
struct MessageBubbleConfiguration {
  var showSenderName: Bool
  var showsIncomingAvatars: Bool

  static let directMessage = MessageBubbleConfiguration(
    showSenderName: false,
    showsIncomingAvatars: false
  )

  static func channel(isPublic: Bool) -> MessageBubbleConfiguration {
    MessageBubbleConfiguration(showSenderName: true, showsIncomingAvatars: true)
  }

  /// Builds a `matchKey -> nickname` lookup for channel sender matching.
  /// Only names owned by exactly one contact are included so an ambiguous name
  /// collision never asserts a specific nickname.
  static func buildNicknameLookup(from contacts: [ContactDTO]) -> [String: String] {
    var counts: [String: Int] = [:]
    for contact in contacts {
      guard let key = ChannelSenderDisplayName.normalize(contact.name)?.matchKey else { continue }
      counts[key, default: 0] += 1
    }
    var lookup: [String: String] = [:]
    for contact in contacts {
      guard let key = ChannelSenderDisplayName.normalize(contact.name)?.matchKey,
            counts[key] == 1,
            let nickname = contact.nickname,
            !nickname.isEmpty else { continue }
      lookup[key] = nickname
    }
    return lookup
  }

  /// Unique normalized `contact.name` -> avatar identity. Colliding names are omitted.
  nonisolated static func incomingAvatarIdentities(
    from contacts: [ContactDTO]
  ) -> [String: IncomingAvatarIdentity] {
    var counts: [String: Int] = [:]
    for contact in contacts {
      guard let key = ChannelSenderDisplayName.normalize(contact.name)?.matchKey else { continue }
      counts[key, default: 0] += 1
    }
    var lookup: [String: IncomingAvatarIdentity] = [:]
    for contact in contacts {
      guard let key = ChannelSenderDisplayName.normalize(contact.name)?.matchKey,
            counts[key] == 1 else { continue }
      lookup[key] = IncomingAvatarIdentity(
        name: contact.name,
        matchedContactID: contact.id,
        imageRevision: IncomingAvatarIdentity.revision(of: contact.avatarImageData)
      )
    }
    return lookup
  }

  /// Resolves the display name for a message's sender from the contacts list.
  /// Baked into `MessageItem.envelope.senderResolution` upstream of the bubble.
  static func resolveSenderName(
    for message: MessageDTO,
    contacts: [ContactDTO],
    nicknamesByLoweredName: [String: String] = [:]
  ) -> NodeNameResolution {
    if let senderName = message.senderNodeName,
       let normalized = ChannelSenderDisplayName.normalize(
         senderName,
         isMeshSeqDatagram: message.isDatagramMeshSeq
       ) {
      let nickname = nicknamesByLoweredName[normalized.matchKey]
      return NodeNameResolution(
        displayName: normalized.display,
        matchKind: .exact,
        unverifiedNickname: nickname
      )
    }

    // Fallback: key prefix lookup
    guard let prefix = message.senderKeyPrefix else {
      return NodeNameResolution(
        displayName: L10n.Chats.Chats.Message.Sender.unknown,
        matchKind: .unresolved
      )
    }

    // Try to find matching contact
    if let result = NeighborNameResolver.resolve(
      for: prefix,
      contacts: contacts,
      discoveredNodes: [],
      userLocation: nil
    ) {
      return result
    }

    // Fallback to hex representation
    if prefix.count >= 2 {
      return NodeNameResolution(displayName: prefix.prefix(2).uppercaseHexString(), matchKind: .unresolved)
    }
    return NodeNameResolution(
      displayName: L10n.Chats.Chats.Message.Sender.unknown,
      matchKind: .unresolved
    )
  }
}
