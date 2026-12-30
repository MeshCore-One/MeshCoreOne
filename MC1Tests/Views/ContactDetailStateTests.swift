@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing
import UIKit

@Suite("Retained contact detail state")
@MainActor
struct ContactDetailStateTests {
  @Test
  func `nonadmin sensor cannot handoff to repeater or management`() {
    let contact = ContactDTO.testFixture(
      radioID: UUID(), publicKey: Data(repeating: 0xA4, count: 32),
      name: "Sensor", typeRawValue: ContactType.sensor.rawValue, lastHeardTimestamp: 0
    )
    let state = ContactDetailState(contact: contact)
    state.configure(appState: AppState(), onClose: {})
    let session = AuthenticatedRemoteNode.adminTarget(RemoteAdminTargetDTO(
      radioID: contact.radioID, publicKey: contact.publicKey,
      name: contact.name, role: .sensor, isConnected: true, permissionLevel: .guest
    ))
    state.queueAdminSheet(for: session, context: state.operationContext)
    #expect(state.pendingSheet == nil)
    state.presentPendingSheet()
    #expect(state.activeSheet == nil)
    state.end()
  }

  @Test
  func `payload refresh preserves the nickname draft and rejects a different contact`() {
    let contact = refreshed(makeContact(), nickname: "Stored nickname")
    let state = ContactDetailState(contact: contact)
    defer { state.end() }
    state.nickname = "Unsaved draft"

    state.updateContact(refreshed(contact, nickname: "Externally updated nickname"))
    #expect(state.currentContact.nickname == "Externally updated nickname")
    #expect(state.nickname == "Unsaved draft")

    state.updateContact(makeContact())
    #expect(state.currentContact.id == contact.id)
    #expect(state.currentContact.nickname == "Externally updated nickname")
    #expect(state.nickname == "Unsaved draft")
  }

  @Test
  func `transient renderer disappearance restores a mounted owner and stale disappearance cannot clear a new layout`() {
    let state = ContactDetailState(contact: makeContact())
    let current = UUID()
    let transient = UUID()
    state.beginContainerSwap(epoch: 1)
    state.registerActiveViewInstance(current, epoch: 1)
    state.registerActiveViewInstance(transient, epoch: 1)
    state.unregisterViewInstance(transient, epoch: 1)
    #expect(state.rendererID == current)

    state.beginContainerSwap(epoch: 2)
    let replacement = UUID()
    state.registerActiveViewInstance(replacement, epoch: 2)
    state.registerActiveViewInstance(current, epoch: 1)
    state.unregisterViewInstance(current, epoch: 1)
    #expect(state.rendererID == replacement)
    state.unregisterViewInstance(replacement, epoch: 2)
    #expect(state.rendererID == nil)
    state.end()
  }

  @Test
  func `out-of-order unregisterViewInstance across compactStack to regularSplit container swap preserves incoming selection`() {
    let appState = AppState()
    let contact = makeContact()
    appState.navigation.navigateToContactDetail(contact)

    let routes = NodesNavigationState(containerMode: .compactStack)
    let state = ContactDetailState(contact: contact)
    defer { state.end() }
    state.configure(appState: appState, onClose: {})

    let compactEpoch = routes.containerSwapEpoch
    let compactInstance = UUID()
    state.beginContainerSwap(epoch: compactEpoch)
    state.registerActiveViewInstance(compactInstance, epoch: compactEpoch)
    #expect(state.rendererID == compactInstance)

    var splitEpoch = compactEpoch
    routes.changeContainerMode(to: .regularSplit) { epoch in
      splitEpoch = epoch
      state.beginContainerSwap(epoch: epoch)
    }
    #expect(routes.containerMode == .regularSplit)
    #expect(splitEpoch > compactEpoch)

    let splitInstance = UUID()
    state.registerActiveViewInstance(splitInstance, epoch: splitEpoch)
    #expect(state.rendererID == splitInstance)
    #expect(state.isStillPresentedRoute)

    state.unregisterViewInstance(compactInstance, epoch: compactEpoch)
    #expect(state.rendererID == splitInstance)
    #expect(state.isStillPresentedRoute)
    #expect(appState.navigation.nodesSelection?.rootContact?.id == contact.id)
  }

  @Test
  func `same activity key and renderer changes retain discovery while logical exit cancels it`() {
    let appState = AppState()
    let state = ContactDetailState(contact: makeContact())
    state.configure(appState: appState, onClose: {})
    state.setActive(true, appState: appState)
    state.pathViewModel.isDiscovering = true
    state.nickname = "Draft"
    state.registerActiveViewInstance(UUID())
    state.invalidateRenderer()
    state.registerActiveViewInstance(UUID())
    state.setActive(true, appState: appState)
    #expect(state.pathViewModel.isDiscovering)
    #expect(state.nickname == "Draft")
    state.setActive(false, appState: appState)
    #expect(!state.pathViewModel.isDiscovering)
    #expect(state.nickname == "Draft")
    state.end()
  }

  @Test
  func `activity pause preserves mounted renderer ownership for a cached return`() {
    let appState = AppState()
    let state = ContactDetailState(contact: makeContact())
    state.configure(appState: appState, onClose: {})
    state.setActive(true, appState: appState)
    let current = UUID()
    let transient = UUID()
    state.registerActiveViewInstance(current)
    state.registerActiveViewInstance(transient)
    state.pathViewModel.isDiscovering = true

    state.setActive(false, appState: appState)
    #expect(!state.pathViewModel.isDiscovering)
    #expect(state.rendererID == transient)
    state.unregisterViewInstance(transient)
    #expect(state.rendererID == current)
    state.setActive(true, appState: appState)
    #expect(state.rendererID == current)
    state.unregisterViewInstance(current)
    #expect(state.rendererID == nil)
    state.end()
  }

  @Test
  func `ended contact rejects delayed crop authentication close and payload effects`() {
    let appState = AppState()
    let contact = makeContact()
    let state = ContactDetailState(contact: contact)
    var closes = 0
    state.configure(appState: appState, onClose: { closes += 1 })
    let context = state.operationContext
    state.pendingCropImage = UIImage()
    state.activeSheet = .nodeTelemetry(contact)
    state.showRoomJoinSheet = true
    state.pathViewModel.isDiscovering = true
    state.end()
    state.end()
    state.completeAvatarCrop(UIImage())
    state.presentPendingCropIfReady()
    state.presentPendingSheet()
    state.close()
    state.updateContact(refreshed(contact, nickname: "Late refresh"))
    state.setActive(true, appState: appState)
    state.registerActiveViewInstance(UUID())

    #expect(!state.accepts(context))
    #expect(closes == 0)
    #expect(state.cropRequest == nil)
    #expect(state.pendingCropImage == nil)
    #expect(state.activeSheet == nil)
    #expect(!state.showRoomJoinSheet)
    #expect(!state.pathViewModel.isDiscovering)
    #expect(state.currentContact.nickname == contact.nickname)
    #expect(state.rendererID == nil)
  }

  @Test
  func `synchronous root replacement rejects old completion before lifetime teardown`() {
    let appState = AppState()
    let contact = makeContact()
    appState.navigation.navigateToContactDetail(contact)
    let revision = appState.navigation.nodesPresentationRevision
    let state = ContactDetailState(contact: contact)
    var closes = 0
    state.configure(
      appState: appState,
      isCurrentPresentation: { appState.navigation.nodesPresentationRevision == revision },
      onClose: { closes += 1 }
    )
    let context = state.operationContext
    let replacement = makeContact()
    appState.navigation.navigateToContactDetail(replacement)
    #expect(!state.isEnded)
    #expect(!state.isStillPresentedRoute)
    #expect(!state.accepts(context))
    state.completeAvatarCrop(UIImage())
    state.showTelemetry()
    state.close()
    state.updateContact(refreshed(contact, nickname: "Late refresh"))
    #expect(state.cropRequest == nil)
    #expect(state.activeSheet == nil)
    #expect(state.currentContact.nickname == contact.nickname)
    #expect(appState.navigation.nodesSelection?.rootContact?.id == replacement.id)
    #expect(closes == 0)
    state.end()
  }

  @Test(arguments: [false, true])
  func `confirmed removal from an ended screen clears only matching contact and never closes its replacement`(sameContact: Bool) {
    let appState = AppState()
    let removed = makeContact()
    let state = ContactDetailState(contact: removed)
    var closes = 0
    state.configure(appState: appState, onClose: { closes += 1 })
    let context = state.operationContext
    state.end()
    let reopened = sameContact ? removed : makeContact()
    appState.navigation.navigateToContactDetail(reopened)
    state.didRemoveContact(removed.id, navigation: appState.navigation, context: context)
    #expect(appState.navigation.nodesSelection?.rootContact?.id == (sameContact ? nil : reopened.id))
    #expect(closes == 0)
  }

  @Test
  func `confirmed removal from a current screen invokes its scoped close`() {
    let appState = AppState()
    let contact = makeContact()
    let state = ContactDetailState(contact: contact)
    var closes = 0
    state.configure(appState: appState, onClose: { closes += 1 })
    appState.navigation.navigateToContactDetail(contact)
    state.didRemoveContact(contact.id, navigation: appState.navigation, context: state.operationContext)
    #expect(appState.navigation.nodesSelection?.rootContact == nil)
    #expect(closes == 1)
    state.end()
  }

  private func refreshed(_ contact: ContactDTO, nickname: String) -> ContactDTO {
    contact.with(nickname: nickname)
  }

  private func makeContact() -> ContactDTO {
    ContactDTO.testFixture(
      radioID: UUID(), publicKey: Data(repeating: 0xA1, count: ProtocolLimits.publicKeySize),
      name: "Alex", typeRawValue: ContactType.chat.rawValue, lastHeardTimestamp: 0
    )
  }

  private func makeOfflineFixture() throws -> (appState: AppState, radioID: UUID, cleanup: () -> Void) {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let suite = "ContactDetailStateTests.offline.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    let radioID = UUID()
    let appState = AppState(modelContainer: container, isPlaceholder: true, defaults: defaults)
    appState.connectionManager.persistConnection(deviceID: UUID(), radioID: radioID, deviceName: "Offline Radio")
    #expect(appState.services == nil)
    #expect(appState.offlineDataStore != nil)
    return (appState, radioID, {
      appState.shutdown()
      container.shutdown()
      defaults.removePersistentDomain(forName: suite)
    })
  }

  @Test
  func `disconnected saveNickname persists trimmed nickname clears blank and notifies observers`() async throws {
    let fixture = try makeOfflineFixture()
    defer { fixture.cleanup() }
    let store = try #require(fixture.appState.offlineDataStore)
    let contact = ContactDTO.testFixture(
      radioID: fixture.radioID,
      publicKey: Data(repeating: 0xB1, count: ProtocolLimits.publicKeySize),
      name: "Alex",
      typeRawValue: ContactType.chat.rawValue
    )
    try await store.saveContact(contact)

    let state = ContactDetailState(contact: contact)
    defer { state.end() }
    state.configure(appState: fixture.appState, onClose: {})

    let contactsBefore = fixture.appState.contactsVersion
    let conversationsBefore = fixture.appState.conversationsVersion
    state.nickname = "  Trail Lead  "
    state.isEditingNickname = true
    await state.saveNickname()

    #expect(state.errorMessage == nil)
    #expect(!state.isEditingNickname)
    #expect(state.currentContact.nickname == "Trail Lead")
    #expect(try await store.fetchContact(id: contact.id)?.nickname == "Trail Lead")
    #expect(fixture.appState.contactsVersion == contactsBefore + 1)
    #expect(fixture.appState.conversationsVersion == conversationsBefore + 1)

    state.nickname = "   "
    await state.saveNickname()

    #expect(state.errorMessage == nil)
    #expect(state.currentContact.nickname == nil)
    #expect(try await store.fetchContact(id: contact.id)?.nickname == nil)
    #expect(fixture.appState.contactsVersion == contactsBefore + 2)
    #expect(fixture.appState.conversationsVersion == conversationsBefore + 2)
  }

  @Test
  func `disconnected toggleBlocked persists block state and notifies observers`() async throws {
    let fixture = try makeOfflineFixture()
    defer { fixture.cleanup() }
    let store = try #require(fixture.appState.offlineDataStore)
    let contact = ContactDTO.testFixture(
      radioID: fixture.radioID,
      publicKey: Data(repeating: 0xB2, count: ProtocolLimits.publicKeySize),
      name: "Blair",
      typeRawValue: ContactType.chat.rawValue
    )
    try await store.saveContact(contact)

    let state = ContactDetailState(contact: contact)
    defer { state.end() }
    state.configure(appState: fixture.appState, onClose: {})

    let contactsBefore = fixture.appState.contactsVersion
    let conversationsBefore = fixture.appState.conversationsVersion
    await state.toggleBlocked()

    #expect(state.errorMessage == nil)
    #expect(state.currentContact.isBlocked)
    #expect(try await store.fetchContact(id: contact.id)?.isBlocked == true)
    #expect(fixture.appState.contactsVersion == contactsBefore + 1)
    #expect(fixture.appState.conversationsVersion == conversationsBefore + 1)

    await state.toggleBlocked()

    #expect(state.errorMessage == nil)
    #expect(!state.currentContact.isBlocked)
    #expect(try await store.fetchContact(id: contact.id)?.isBlocked == false)
    #expect(fixture.appState.contactsVersion == contactsBefore + 2)
    #expect(fixture.appState.conversationsVersion == conversationsBefore + 2)
  }

  @Test
  func `disconnected clearMessages deletes local messages clears unread counters and closes`() async throws {
    let fixture = try makeOfflineFixture()
    defer { fixture.cleanup() }
    let store = try #require(fixture.appState.offlineDataStore)
    let contact = ContactDTO.testFixture(
      radioID: fixture.radioID,
      publicKey: Data(repeating: 0xB3, count: ProtocolLimits.publicKeySize),
      name: "Casey",
      typeRawValue: ContactType.chat.rawValue,
      unreadCount: 3,
      unreadMentionCount: 2
    )
    try await store.saveContact(contact)
    let message = MessageDTO.testFixture(
      radioID: fixture.radioID,
      contactID: contact.id,
      text: "Hello offline",
      direction: .incoming,
      status: .received
    )
    try await store.saveMessage(message)
    #expect(try await store.fetchMessages(radioID: fixture.radioID, contactID: contact.id).count == 1)

    var clearedCallbacks = 0
    var closeCallbacks = 0
    let state = ContactDetailState(
      contact: contact,
      showFromDirectChat: true,
      onClearMessages: { clearedCallbacks += 1 }
    )
    defer { state.end() }
    state.configure(appState: fixture.appState, onClose: { closeCallbacks += 1 })

    let conversationsBefore = fixture.appState.conversationsVersion
    await state.clearMessages()

    #expect(state.errorMessage == nil)
    #expect(clearedCallbacks == 1)
    #expect(closeCallbacks == 1)
    #expect(fixture.appState.conversationsVersion == conversationsBefore + 1)
    #expect(try await store.fetchMessages(radioID: fixture.radioID, contactID: contact.id).isEmpty)
    let refreshed = try #require(try await store.fetchContact(id: contact.id))
    #expect(refreshed.unreadCount == 0)
    #expect(refreshed.unreadMentionCount == 0)
  }
}
