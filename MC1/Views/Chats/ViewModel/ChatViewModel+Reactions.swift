import MC1Services

extension ChatViewModel {
  // MARK: - Reactions

  func sendReaction(emoji: String, to message: MessageDTO) async {
    guard let messageService,
          let localNodeName = connectedDeviceProvider()?.nodeName else {
      sendErrorMessage = L10n.Chats.Chats.Alert.UnableToSend.message
      return
    }

    let reactionKey = "\(message.id)-\(emoji)"
    guard !inFlightReactions.contains(reactionKey) else { return }
    inFlightReactions.insert(reactionKey)
    defer { inFlightReactions.remove(reactionKey) }

    do {
      _ = try await messageService.enqueueReaction(to: message, emoji: emoji, senderName: localNodeName)
    } catch {
      logger.error("Failed to queue reaction: \(error)")
      sendErrorMessage = Self.copyForEnqueueFailure(error)
    }
  }
}
