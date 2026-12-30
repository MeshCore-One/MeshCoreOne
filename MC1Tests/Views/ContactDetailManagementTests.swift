import Foundation
@testable import MC1
import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Contact detail Management handoff")
@MainActor
struct ContactDetailManagementTests {
  @Test(arguments: [ContactType.repeater, .room])
  func `Management opens authentication in the item sheet`(type: ContactType) {
    let state = ContactDetailState(contact: makeContact(type: type))
    defer { state.end() }

    state.showAdminAccess()

    #expect(state.activeSheet?.id == "admin-auth")
    #expect(state.pendingSheet == nil)
    #expect(state.pendingSheetContext == nil)
  }

  @Test
  func `pending Management destination is consumed once and Done leaves no follow-up`() {
    let contact = makeContact()
    let state = ContactDetailState(contact: contact)
    defer { state.end() }
    let session = makeSession(contact: contact)
    state.pendingSheet = .adminSettings(session)
    state.pendingSheetContext = state.operationContext

    state.presentPendingSheet()

    #expect(state.activeSheet == .adminSettings(session))
    #expect(state.pendingSheet == nil)
    #expect(state.pendingSheetContext == nil)

    state.activeSheet = nil
    state.presentPendingSheet()

    #expect(state.activeSheet == nil)
  }

  @Test
  func `authentication dismissal without a pending destination does not present another sheet`() {
    let state = ContactDetailState(contact: makeContact())
    defer { state.end() }
    state.showAdminAccess()
    state.activeSheet = nil

    state.presentPendingSheet()

    #expect(state.activeSheet == nil)
    #expect(state.pendingSheet == nil)
    #expect(state.pendingSheetContext == nil)
  }

  @Test
  func `pending Management destination from a replaced context is discarded`() {
    let appState = AppState(isPlaceholder: true)
    defer { appState.shutdown() }
    let contact = makeContact()
    let state = ContactDetailState(contact: contact)
    defer { state.end() }
    state.configure(appState: appState, onClose: {})
    state.pendingSheet = .adminSettings(makeSession(contact: contact))
    state.pendingSheetContext = state.operationContext
    appState.bumpServicesVersion()
    state.reconcileOperationContext()

    state.presentPendingSheet()

    #expect(state.activeSheet == nil)
    #expect(state.pendingSheet == nil)
    #expect(state.pendingSheetContext == nil)
  }

  @Test
  func `ended contact rejects a delayed pending Management destination and reopening authentication`() {
    let contact = makeContact()
    let state = ContactDetailState(contact: contact)
    let context = state.operationContext
    state.end()
    state.pendingSheet = .adminSettings(makeSession(contact: contact))
    state.pendingSheetContext = context

    state.presentPendingSheet()
    state.showAdminAccess()

    #expect(state.activeSheet == nil)
    #expect(state.pendingSheet == nil)
    #expect(state.pendingSheetContext == nil)
  }

  @Test
  func `virtual local CLI contact disables block and delete while keeping DM chat and clear history`() async {
    let normal = ContactDTO.testFixture(
      radioID: UUID(), publicKey: Data(repeating: 0xA2, count: ProtocolLimits.publicKeySize),
      name: "Alice", typeRawValue: ContactType.chat.rawValue, lastHeardTimestamp: 0
    )
    let vContact = ContactDTO.testFixture(
      radioID: normal.radioID, publicKey: Data(repeating: 0xA3, count: ProtocolLimits.publicKeySize),
      name: "Local CLI", typeRawValue: ContactType.chat.rawValue, lastHeardTimestamp: 0,
      isVirtualLocalCli: true
    )

    #expect(ContactRowActions.showsSendMessage(for: normal))
    #expect(ContactRowActions.showsBlock(for: normal, isVContact: false))
    #expect(ContactRowActions.showsDelete(for: normal, isVContact: false))
    #expect(ContactDangerSection.showsBlock(for: normal, isVContact: false))
    #expect(ContactDangerSection.showsClearMessages(for: normal))
    #expect(ContactDangerSection.showsDelete(for: normal, isVContact: false))

    #expect(ContactRowActions.showsSendMessage(for: vContact))
    #expect(!ContactRowActions.showsBlock(for: vContact, isVContact: true))
    #expect(!ContactRowActions.showsBlock(for: vContact, isVContact: false))
    #expect(!ContactRowActions.showsDelete(for: vContact, isVContact: true))
    #expect(!ContactRowActions.showsDelete(for: vContact, isVContact: false))
    #expect(ContactDangerSection.showsClearMessages(for: vContact))
    #expect(!ContactDangerSection.showsBlock(for: vContact, isVContact: true))
    #expect(!ContactDangerSection.showsBlock(for: vContact, isVContact: false))
    #expect(!ContactDangerSection.showsDelete(for: vContact, isVContact: true))
    #expect(!ContactDangerSection.showsDelete(for: vContact, isVContact: false))

    let state = ContactDetailState(contact: vContact)
    defer { state.end() }
    #expect(state.isVContact)
    await state.toggleBlocked()
    await state.deleteContact()
    #expect(state.errorMessage == nil)
  }

  private func makeContact(type: ContactType = .repeater) -> ContactDTO {
    ContactDTO.testFixture(
      radioID: UUID(), publicKey: Data(repeating: 0xA1, count: ProtocolLimits.publicKeySize),
      name: "Relay", typeRawValue: type.rawValue, lastHeardTimestamp: 0
    )
  }

  private func makeSession(contact: ContactDTO) -> AuthenticatedRemoteNode {
    .adminTarget(RemoteAdminTargetDTO(
      radioID: contact.radioID, publicKey: contact.publicKey, name: contact.name,
      role: .repeater, permissionLevel: .admin
    ))
  }
}
