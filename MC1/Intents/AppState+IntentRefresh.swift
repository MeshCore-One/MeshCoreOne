import AppIntents
import MC1Services

func shouldPublishRecipientIDs(
  previous: Set<String>?,
  capturedRadioID: UUID?,
  captured: Set<String>,
  currentRadioID: UUID?
) -> Bool {
  guard let capturedRadioID, capturedRadioID == currentRadioID else { return false }
  return captured != previous
}

extension AppState {
  func publishShortcutRecipientsIfChanged(expectedServices: ServiceContainer?) async {
    guard let capturedRadioID = currentRadioID else { return }
    let store = connectionManager.persistenceStore
    let captured: Set<String>
    do {
      captured = try await loadOfferedRecipientIDs(store: store, radioID: capturedRadioID)
    } catch {
      return
    }

    guard !Task.isCancelled, connectionManager.services === expectedServices, shouldPublishRecipientIDs(
      previous: lastPublishedRecipientIDs,
      capturedRadioID: capturedRadioID,
      captured: captured,
      currentRadioID: currentRadioID
    ) else { return }

    MC1AppShortcutsProvider.updateAppShortcutParameters()
    lastPublishedRecipientIDs = captured
  }

  func handleDeviceSynced(hasCleanRecipientData: Bool) async {
    let services = connectionManager.services
    let generation = connectionManager.currentConnection?.generation
    if hasCleanRecipientData, let generation {
      cleanRecipientGeneration = generation
    }
    let startedCleanup = performStaleNodeCleanup(publishRecipients: hasCleanRecipientData)
    if startedCleanup { return }

    if let generation,
       let task = staleNodeCleanupTask,
       staleNodeCleanupGeneration == generation {
      await task.value
      guard hasCleanRecipientData, connectionManager.currentConnection?.generation == generation else { return }
      await publishShortcutRecipientsIfChanged(expectedServices: services)
      return
    }

    guard hasCleanRecipientData else { return }
    await publishShortcutRecipientsIfChanged(expectedServices: services)
  }

  private func loadOfferedRecipientIDs(store: PersistenceStore, radioID: UUID) async throws -> Set<String> {
    let contacts = try await store.fetchContacts(radioID: radioID)
    let channels = try await store.fetchChannels(radioID: radioID)
    return offeredRecipientIDs(contacts: contacts, channels: channels)
  }
}
