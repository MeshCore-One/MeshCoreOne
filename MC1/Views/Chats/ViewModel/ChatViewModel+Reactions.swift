import MC1Services

extension ChatViewModel {
  // MARK: - Reactions

  func sendReaction(emoji: String, to message: MessageDTO) async {
    if let channel = currentChannel, !channel.isSlotted {
      return
    }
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
      if try await messageService.enqueueReaction(to: message, emoji: emoji, senderName: localNodeName) != nil {
        await coordinator?.refreshActiveOutgoingReactions()
      }
    } catch {
      logger.error("Failed to queue reaction: \(error)")
      sendErrorMessage = Self.copyForEnqueueFailure(error)
    }
  }

  func retryReaction(_ reaction: ReactionDTO) async {
    if let channel = currentChannel, !channel.isSlotted {
      return
    }
    guard let messageService else {
      sendErrorMessage = L10n.Chats.Chats.Alert.UnableToSend.message
      return
    }
    do {
      try await messageService.retryReaction(id: reaction.id)
      await coordinator?.refreshActiveOutgoingReactions()
    } catch {
      logger.error("Failed to retry reaction \(reaction.id, privacy: .public): \(error)")
      sendErrorMessage = Self.copyForEnqueueFailure(error)
    }
  }

  func deleteReaction(_ reaction: ReactionDTO) async {
    guard let messageService else {
      errorMessage = MessageServiceError.notConnected.userFacingMessage
      return
    }
    do {
      try await messageService.deleteReaction(id: reaction.id)
      await coordinator?.refreshActiveOutgoingReactions()
    } catch {
      logger.error("Failed to delete reaction \(reaction.id, privacy: .public): \(error)")
      errorMessage = error.userFacingMessage
    }
  }
}
