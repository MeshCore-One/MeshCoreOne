import MC1Services
import SwiftUI

extension ContactDetailState {
  private static let shareFeedbackDuration = Duration.seconds(1.5)

  func presentPendingSheet() {
    defer { pendingSheet = nil; pendingSheetContext = nil }
    guard let context = pendingSheetContext, accepts(context), let next = pendingSheet else { return }
    if case let .adminSettings(session) = next, !matchesCurrentContact(session) { return }
    activeSheet = next
  }

  func queueAdminSheet(for session: AuthenticatedRemoteNode, context: OperationContext) {
    guard accepts(context), matchesCurrentContact(session) else { return }
    guard !session.isSensor || (session.isConnected && session.isAdmin) else { return }
    if session.isAdmin {
      pendingSheet = .adminSettings(session)
    } else if case let .room(membership) = session {
      pendingSheet = .roomStatus(membership)
    } else if case let .adminTarget(target) = session {
      pendingSheet = .repeaterStatus(target)
    }
    pendingSheetContext = context
    activeSheet = nil
  }

  private func matchesCurrentContact(_ session: AuthenticatedRemoteNode) -> Bool {
    session.publicKey == currentContact.publicKey && session.radioID == currentContact.radioID
      && session.role == RemoteNodeRole(contactType: currentContact.type)
  }

  func showTelemetry() {
    guard isStillPresentedRoute else { return }
    activeSheet = currentContact.type == .chat ? .nodeTelemetry(currentContact) : .nodeAuth
  }

  func showRemoteCLI() {
    guard isStillPresentedRoute else { return }
    activeSheet = .remoteCLI(currentContact)
  }

  func showAdminAccess() {
    guard isStillPresentedRoute else { return }
    activeSheet = .adminAuth
  }

  func requestFavorite(_ favorite: Bool) {
    reconcileOperationContext()
    guard isStillPresentedRoute, !isSettingFavorite, favorite != isFavorite else { return }
    isSettingFavorite = true
    perform(.favorite(favorite))
  }

  func requestWatchlistMembership(_ isMember: Bool) {
    reconcileOperationContext()
    guard isStillPresentedRoute, !isSettingWatchlistMembership, !isSettingFavorite else { return }
    guard currentContact.supportsWatchlist, currentContact.isMyNode != isMember, !(isMember && isVContact) else { return }
    guard appState?.connectionState == .ready,
          let radioID = connectedDevice?.radioID,
          radioID == currentContact.radioID else { return }
    guard canExecuteWrite() else { return }
    guard operationContext.radioID == radioID else { return }
    isSettingWatchlistMembership = true
    perform(.watchlistMembership(isMember))
  }

  func setWatchlistMembership(_ isMember: Bool) async {
    guard requireWriteBackend() else { return }
    let service = contactService
    let context = operationContext
    errorMessage = nil
    do {
      var updated = currentContact.with(isMyNode: isMember)
      if isMember {
        updated = updated.with(isFavorite: true)
      }
      if let service {
        updated = try await service.setWatchlistMembership(
          contactID: currentContact.id, radioID: currentContact.radioID, isMember: isMember
        )
      }
      guard accepts(context) else { return }
      updateContact(updated)
    } catch {
      guard accepts(context) else { return }
      errorMessage = error.userFacingMessage
      await refreshContact()
    }
  }

  func setFavorite(_ favorite: Bool) async {
    guard requireWriteBackend() else { return }
    let service = contactService
    let context = operationContext
    errorMessage = nil
    do {
      var updated = currentContact.with(isFavorite: favorite)
      if let service {
        updated = try await service.setContactFavorite(currentContact.id, isFavorite: favorite)
      }
      guard accepts(context) else { return }
      updateContact(updated)
    } catch {
      guard accepts(context) else { return }
      errorMessage = error.userFacingMessage
    }
  }

  func toggleBlocked() async {
    guard !isVContact else { return }
    let service = contactService
    let store = dataStore
    guard service != nil || store != nil else {
      errorMessage = L10n.Contacts.Contacts.Detail.Error.servicesUnavailable
      return
    }
    let context = operationContext
    let newBlocked = !currentContact.isBlocked
    do {
      if let service {
        try await service.updateContactPreferences(
          contactID: currentContact.id,
          isBlocked: newBlocked
        )
      } else if let store {
        try await store.updateContactLocalPreferences(
          contactID: currentContact.id,
          nickname: .unchanged,
          isBlocked: newBlocked,
          isFavorite: nil,
          clearRemoteCLI: newBlocked
        )
        appState?.noteContactsChanged()
        appState?.refreshConversations()
      }
      guard accepts(context) else { return }
      await refreshContact()
    } catch {
      guard accepts(context) else { return }
      errorMessage = error.userFacingMessage
    }
  }

  func deleteContact() async {
    guard !isVContact else { return }
    let context = operationContext
    let contact = currentContact
    guard let appState, let service = contactService else { return }
    do {
      try await service.removeContact(radioID: contact.radioID, publicKey: contact.publicKey)
      didRemoveContact(contact.id, navigation: appState.navigation, context: context)
    } catch {
      guard accepts(context) else { return }
      errorMessage = error.userFacingMessage
    }
  }

  func didRemoveContact(_ id: UUID, navigation: NavigationCoordinator, context: OperationContext) {
    // Clear the matching selection after retirement because the same contact may have been reopened.
    navigation.clearSelectedContact(matching: id)
    guard accepts(context) else { return }
    close()
  }

  func clearMessages() async {
    guard requireWriteBackend(allowOfflineStore: true) else { return }
    let service = contactService
    let store = dataStore
    let context = operationContext
    let contactID = currentContact.id
    let notifications = notificationService
    isClearingMessages = true
    errorMessage = nil
    do {
      if let service {
        try await service.clearContactMessages(contactID: contactID)
      } else if let store {
        try await store.deleteMessagesForContact(contactID: contactID)
        try await store.clearUnreadCount(contactID: contactID)
        try await store.clearUnreadMentionCount(contactID: contactID)
        appState?.refreshConversations()
      }
      await notifications?.removeDeliveredNotifications(forContactID: contactID)
      await notifications?.updateBadgeCount()
      guard accepts(context) else { return }
      didClearMessages()
    } catch {
      guard accepts(context) else { return }
      errorMessage = error.userFacingMessage
      isClearingMessages = false
    }
  }

  func shareContact() async {
    guard !isSharing else { return }
    let context = operationContext
    isSharing = true
    do {
      try await contactService?.shareContact(publicKey: currentContact.publicKey)
      guard accepts(context) else { return }
      isSharing = false
      withAnimation { showShareSuccess = true }
      try await Task.sleep(for: Self.shareFeedbackDuration)
      guard accepts(context) else { return }
      withAnimation { showShareSuccess = false }
    } catch ContactServiceError.shareContactUnavailable {
      guard accepts(context) else { return }
      isSharing = false
      errorMessage = L10n.Contacts.Contacts.Detail.shareContactUnavailable
    } catch {
      guard accepts(context) else { return }
      isSharing = false
      errorMessage = error.userFacingMessage
    }
  }

  func pingRepeater() async {
    guard !isPinging, let appState else { return }
    let context = operationContext
    isPinging = true
    pingResult = nil
    let result = await PingHelper.zeroHopPing(contact: currentContact, appState: appState)
    guard accepts(context) else { return }
    pingResult = result
    isPinging = false
  }

  func refreshContact() async {
    let context = operationContext
    if let updated = try? await dataStore?.fetchContact(id: currentContact.id) {
      guard accepts(context) else { return }
      updateContact(updated)
    }
  }

  func saveNickname() async {
    guard !isSaving else { return }
    guard requireWriteBackend(allowOfflineStore: true) else { return }
    let service = contactService
    let store = dataStore
    let context = operationContext
    let draft = nickname
    isSaving = true
    do {
      if let service {
        try await service.updateContactPreferences(contactID: currentContact.id, nickname: draft)
      } else if let store {
        let cleaned = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        let update: ContactNicknameUpdate = cleaned.isEmpty ? .clear : .set(cleaned)
        try await store.updateContactLocalPreferences(
          contactID: currentContact.id,
          nickname: update,
          isBlocked: nil,
          isFavorite: nil,
          clearRemoteCLI: false
        )
        appState?.noteContactsChanged()
        appState?.refreshConversations()
      }
      guard accepts(context) else { return }
      await refreshContact()
    } catch {
      guard accepts(context) else { return }
      errorMessage = error.userFacingMessage
    }
    guard accepts(context) else { return }
    isEditingNickname = false
    nicknameFocused = false
    isSaving = false
  }
}
