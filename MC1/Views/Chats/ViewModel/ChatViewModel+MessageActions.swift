import MC1Services
import SwiftUI

extension ChatViewModel {
  // MARK: - Message Actions

  func messagePreparedForResend(_ message: MessageDTO) async -> MessageDTO? {
    guard let messageService else { return message }
    do {
      return try await messageService.prepareMCOImageForResend(message)
    } catch {
      errorMessage = error.userFacingMessage
      return nil
    }
  }

  func retryMessage(_ message: MessageDTO) async {
    logger.info("retryMessage called for message: \(message.id)")

    guard !retryInFlight else { return }
    retryInFlight = true
    defer { retryInFlight = false }

    guard let contact = currentContact,
          let dataStore = dataStoreForDMRetry(to: contact) else {
      logger.warning("retryMessage: DM persistence is unavailable")
      return
    }

    errorMessage = nil
    errorBannerMessage = nil

    do {
      try await dataStore.stageDirectMessageRetry(
        messageID: message.id,
        contactID: contact.id,
        existingText: message.text,
        isResend: false,
        isSingleAttempt: message.reactionTargetMessageID != nil
      )
    } catch {
      logger.error("retryMessage: stageDirectMessageRetry failed for messageID=\(message.id, privacy: .public): \(String(describing: error))")
      sendErrorMessage = Self.copyForEnqueueFailure(error)
      return
    }

    timeline.applyStatusUpdate(
      messageID: message.id,
      status: .pending,
      userInitiated: true
    )
  }

  func sendAgain(_ message: MessageDTO) async {
    if let channelIndex = message.channelIndex {
      guard let message = await messagePreparedForResend(message) else { return }
      let envelope = ChannelMessageEnvelope(
        messageID: message.id,
        channelIndex: channelIndex,
        isResend: true,
        messageText: message.text,
        messageTimestamp: message.timestamp,
        localNodeName: connectedDeviceProvider()?.nodeName
      )
      let preserveSentStatus = message.status == .sent
      do {
        if !preserveSentStatus {
          timeline.applyStatusUpdate(messageID: message.id, status: .pending, userInitiated: true)
        }
        try await enqueueChannel(envelope)
      } catch {
        await recordLocalEnqueueFailure(
          messageID: message.id,
          error: error,
          preserveSentStatus: preserveSentStatus
        )
      }
    } else {
      guard let contact = currentContact,
            let dataStore = dataStoreForDMRetry(to: contact) else {
        logger.warning("sendAgain (DM): DM persistence is unavailable")
        return
      }

      do {
        try await dataStore.stageDirectMessageRetry(
          messageID: message.id,
          contactID: contact.id,
          existingText: message.text,
          isResend: true,
          isSingleAttempt: message.reactionTargetMessageID != nil
        )
      } catch {
        logger.error("sendAgain (DM): stageDirectMessageRetry failed for messageID=\(message.id, privacy: .public): \(String(describing: error))")
        sendErrorMessage = Self.copyForEnqueueFailure(error)
        return
      }

      timeline.applyStatusUpdate(
        messageID: message.id,
        status: .pending,
        userInitiated: true
      )
    }
  }

  func deleteMessage(_ message: MessageDTO) async {
    guard connectionStateProvider() == .ready, let dataStore else { return }

    let loaded = timeline.messagesByID[message.id] ?? message
    let hasCascaded = loaded.reactionSummary != nil
      || timeline.messages.contains { $0.reactionTargetMessageID == message.id }

    do {
      try await dataStore.deleteMessage(id: message.id)
      cleanupPreviewState(for: message.id)
      syncCoordinator?.notifyConversationsChanged()

      if hasCascaded, let conversation = timeline.conversation {
        if case let .failed(error) = await timeline.open(conversation, populateMode: .refreshWindow) {
          throw error
        }
      } else {
        timeline.removeMessage(message.id)
      }
    } catch {
      errorMessage = error.userFacingMessage
    }
  }

  func deleteDirectConversation(for contact: ContactDTO) async throws {
    guard connectionStateProvider() == .ready, let dataStore else {
      throw ConversationActionError.notConnected
    }

    try await dataStore.deleteMessagesForContact(contactID: contact.id)
    #if DEBUG
      conversationMutationPostSaveHook?()
    #endif
    if currentRadioIDProvider() == contact.radioID, self.dataStore === dataStore {
      syncCoordinator?.notifyConversationsChanged()
    }
    await notificationService?.updateBadgeCount()
  }

  private func dataStoreForDMRetry(to contact: ContactDTO) -> DataStore? {
    guard currentRadioIDProvider() == contact.radioID,
          let dataStore,
          connectionStateProvider() == .disconnected || chatSendQueueServiceProvider() != nil else {
      return nil
    }
    return dataStore
  }
}
