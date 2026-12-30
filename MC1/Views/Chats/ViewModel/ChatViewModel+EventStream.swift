import Foundation
import MC1Services
import SwiftUI

extension ChatViewModel {
  /// Fold a `MessageEvent` from `MessageEventStream` into view-model state.
  /// Called on the main actor from a SwiftUI `.task` consumer in
  /// `ChatConversationView`. The exhaustive switch is deliberate — a new
  /// `MessageEvent` case becomes a compile error rather than a silent skip.
  ///
  /// Incoming messages are inserted in event order before their previews load.
  func handle(_ event: MessageEvent) async {
    switch event {
    case let .directMessageReceived(message, contact, scope):
      guard let current = currentContact, current.id == contact.id else { return }
      guard let dataStore,
            await (try? dataStore.currentDirectMessageContact(contact, scope: scope)) != nil,
            scope.isCurrent, currentContact?.id == contact.id else { return }
      admitIncomingMessage(message, isChannelMessage: false)
      recordIncomingMentionIfNeeded(message)

    case let .channelMessageReceived(message, channelID, scope):
      guard let channel = currentChannel,
            channel.id == channelID,
            message.radioID == channel.radioID,
            scope.isCurrent else { return }
      admitIncomingMessage(message, isChannelMessage: true)
      recordIncomingMentionIfNeeded(message)

    case let .messageStatusResolved(messageID, status, roundTripTime, timestampUpdated):
      withAnimation {
        timeline.applyStatusUpdate(
          messageID: messageID,
          status: status,
          roundTripTime: roundTripTime
        )
      }
      if timestampUpdated {
        timeline.enqueueReload(messageID: messageID)
      }

    case let .messageRetrying(messageID, _, _):
      // Payload-bearing variant routed straight to the reload chokepoint;
      // not coalescer-eligible because attempt/maxAttempts are per-event.
      timeline.enqueueReload(messageID: messageID)

    case let .messageResent(messageID):
      timeline.enqueueReload(messageID: messageID)

    case let .messageFailed(messageID):
      timeline.enqueueReload(messageID: messageID)
      await handleMessageFailure(messageID: messageID)

    case let .heardRepeatRecorded(messageID, _),
         let .reactionReceived(messageID, _):
      timeline.enqueueReload(messageID: messageID)

    case let .reactionStatusResolved(reactionID, messageID, status, summary, contactID, channelID):
      if let coordinator, timeline.isOwner {
        coordinator.applyReactionStatusResolved(
          reactionID: reactionID,
          messageID: messageID,
          status: status,
          summary: summary,
          contactID: contactID,
          channelID: channelID,
          owner: timeline
        )
      }
      if status == .outgoingFailed {
        await handleReactionFailure(
          reactionID: reactionID,
          messageID: messageID,
          contactID: contactID,
          channelID: channelID
        )
      }

    case let .reactionDeleted(reactionID, messageID, summary, contactID, channelID):
      if let coordinator, timeline.isOwner {
        coordinator.applyReactionDeleted(
          reactionID: reactionID,
          messageID: messageID,
          summary: summary,
          contactID: contactID,
          channelID: channelID,
          owner: timeline
        )
      }

    case let .messagesRegionUpdated(messageIDs):
      // Region reprocess rewrote dual fields; re-fetch to re-bake region chips.
      timeline.enqueueReload(updatedMessageIDs: Set(messageIDs))

    case let .routingChanged(contactID, _):
      guard let current = currentContact, current.id == contactID else { return }
      requestContactRefresh()

    case .roomMessageReceived, .roomMessageStatusUpdated, .roomMessageFailed:
      // Room events go to RemoteNodes via MessageEventStream subscription
      // in RoomConversationView. Enumerated explicitly so adding a new
      // MessageEvent case surfaces as a non-exhaustive switch compile
      // error rather than a silent skip.
      break
    }
  }

  private func requestContactRefresh() {
    contactRefreshSignal &+= 1
  }

  private func handleMessageFailure(messageID: UUID) async {
    guard let dataStore, let message = try? await dataStore.fetchMessage(id: messageID) else {
      return
    }
    await markFailedSendSeenIfCurrent(message: message)
  }

  private func handleReactionFailure(
    reactionID: UUID,
    messageID: UUID,
    contactID: UUID?,
    channelID: UUID?
  ) async {
    guard !Task.isCancelled, let coordinator, timeline.isOwner else { return }
    let matchesCurrent: Bool = if let contact = currentContact {
      contactID == contact.id
    } else if let channel = currentChannel {
      channelID == channel.id
    } else {
      false
    }
    guard matchesCurrent else { return }

    if !coordinator.activeOutgoingReactions.contains(where: { $0.id == reactionID }) {
      await coordinator.refreshActiveOutgoingReactions()
      guard !Task.isCancelled, self.coordinator === coordinator, timeline.isOwner else { return }
    }
    guard coordinator.activeOutgoingReactions.contains(where: { $0.id == reactionID && $0.status == .outgoingFailed })
      || messagesByID[messageID] != nil else {
      return
    }

    sendErrorMessage = L10n.Chats.Chats.Alert.UnableToSend.message
    await markFailedSendsSeenForCurrentConversation()
  }

  private func markFailedSendsSeenForCurrentConversation() async {
    guard let dataStore else { return }
    do {
      if let contact = currentContact {
        try await dataStore.markFailedSendsSeen(contactID: contact.id)
        syncCoordinator?.notifyConversationsChanged()
      } else if let channel = currentChannel {
        try await dataStore.markFailedSendsSeen(
          radioID: channel.radioID,
          channelID: channel.id
        )
        syncCoordinator?.notifyConversationsChanged()
      }
    } catch {
      logger.warning("Failed to mark in-thread failed send seen: \(error.localizedDescription)")
    }
  }

  func recordLocalEnqueueFailure(
    messageID: UUID,
    error: Error,
    preserveSentStatus: Bool = false
  ) async {
    if preserveSentStatus {
      logger.error("enqueue failed for messageID=\(messageID, privacy: .public): \(String(describing: error))")
      sendErrorMessage = Self.copyForEnqueueFailure(error)
      return
    }
    await presentLocalEnqueueFailure(messageID: messageID, error: error)
  }

  func presentLocalEnqueueFailure(messageID: UUID, error: Error) async {
    logger.error("enqueue failed for messageID=\(messageID, privacy: .public): \(String(describing: error))")
    let failedStatus: MessageStatus = currentChannel != nil ? .channelOutgoing(.failed) : .dmOutgoing(.failed)
    timeline.applyStatusUpdate(messageID: messageID, status: failedStatus)
    await handleMessageFailure(messageID: messageID)
    sendErrorMessage = Self.copyForEnqueueFailure(error)
  }

  /// Marks Failed-send seen in the open Conversation so its list badge stays cleared.
  private func markFailedSendSeenIfCurrent(message: MessageDTO) async {
    guard let dataStore else { return }
    do {
      if let contact = currentContact,
         message.radioID == contact.radioID, message.contactID == contact.id {
        try await dataStore.markFailedSendsSeen(contactID: contact.id)
        syncCoordinator?.notifyConversationsChanged()
      } else if let channel = currentChannel,
                message.channelID == channel.id,
                message.radioID == channel.radioID {
        try await dataStore.markFailedSendsSeen(
          radioID: channel.radioID,
          channelID: channel.id
        )
        syncCoordinator?.notifyConversationsChanged()
      }
    } catch {
      logger.warning("Failed to mark in-thread failed send seen: \(error.localizedDescription)")
    }
  }

  private func recordIncomingMentionIfNeeded(_ message: MessageDTO) {
    guard message.containsSelfMention else { return }
    mentionSequence &+= 1
    lastIncomingMention = MentionEvent(messageID: message.id, sequence: mentionSequence)
  }
}
