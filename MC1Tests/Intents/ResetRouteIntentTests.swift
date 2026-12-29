import AppIntents
import Foundation
@testable import MC1
@testable import MC1Services
import MeshCore
import Testing

/// `ResetRouteIntent` resets a contact's out path to flood. Its `perform()` is a
/// `ProvidesDialog` flow that isn't unit-assertable, so coverage lands on the pure
/// pieces it delegates to: contact resolution, the spoken dialog, and the error
/// mapping. The live Siri/Shortcuts invocation and the radio write are verified on device.
@MainActor
struct ResetRouteIntentTests {
  private static let radioID = UUID(uuidString: "11111111-1111-1111-1111-111111111111")!
  private static let otherRadioID = UUID(uuidString: "22222222-2222-2222-2222-222222222222")!

  private static func makeContact(
    radioID: UUID = radioID,
    keyByte: UInt8,
    name: String,
    typeRawValue: UInt8 = ContactType.chat.rawValue,
    isBlocked: Bool = false
  ) -> ContactDTO {
    ContactDTO(
      id: UUID(),
      radioID: radioID,
      publicKey: Data(repeating: keyByte, count: 32),
      name: name,
      typeRawValue: typeRawValue,
      flags: 0,
      outPathLength: 1,
      outPath: Data([0xA1]),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: nil,
      nickname: nil,
      isBlocked: isBlocked,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0
    )
  }

  // MARK: - Contact resolution

  @Test func `entity id is the shared radio-scoped contact id`() {
    let contact = Self.makeContact(keyByte: 0x42, name: "Alice")
    let entity = ContactTargetEntity(dto: contact)
    #expect(entity.id == MessageTargetEntity(dto: contact).id)
    #expect(entity.displayName == "Alice")
  }

  @Test func `resolution finds contacts of every type on the current radio`() {
    let chat = Self.makeContact(keyByte: 0x01, name: "Chat")
    let repeater = Self.makeContact(keyByte: 0x02, name: "Repeater", typeRawValue: ContactType.repeater.rawValue)
    let room = Self.makeContact(keyByte: 0x03, name: "Room", typeRawValue: ContactType.room.rawValue)
    let contacts = [chat, repeater, room]
    let ids = contacts.map(ContactTargetEntity.id(for:))
    let resolved = resolveContactTargets(matching: ids, radioID: Self.radioID, in: contacts)
    #expect(resolved.map(\.publicKey) == contacts.map(\.publicKey))
  }

  @Test func `a saved id for another radio resolves to nothing`() {
    let other = Self.makeContact(radioID: Self.otherRadioID, keyByte: 0x42, name: "Alice")
    let current = Self.makeContact(keyByte: 0x42, name: "Alice")
    let resolved = resolveContactTargets(
      matching: [ContactTargetEntity.id(for: other)],
      radioID: Self.radioID,
      in: [current, other]
    )
    #expect(resolved.isEmpty)
  }

  @Test func `channel and malformed ids resolve to nothing`() {
    let contact = Self.makeContact(keyByte: 0x42, name: "Alice")
    let channelID = formatCompositeID(radioID: Self.radioID, kind: .channel, keyHex: contact.publicKey.hexString)
    let resolved = resolveContactTargets(matching: [channelID, "not-an-id", ""], radioID: Self.radioID, in: [contact])
    #expect(resolved.isEmpty)
  }

  @Test func `suggestions leave out blocked contacts and sort by name`() {
    let contacts = [
      Self.makeContact(keyByte: 0x01, name: "zed"),
      Self.makeContact(keyByte: 0x02, name: "Blocked", isBlocked: true),
      Self.makeContact(keyByte: 0x03, name: "Alice"),
    ]
    #expect(suggestedContactTargets(contacts).map(\.name) == ["Alice", "zed"])
  }

  // MARK: - Spoken dialog

  @Test func `success dialog names the contact`() {
    let dialog = ResetRouteIntent.successDialog(contactName: "Alice")
    #expect(dialog == L10n.Tools.Intent.ResetRoute.Dialog.reset("Alice"))
    #expect(dialog.contains("Alice"))
  }

  // MARK: - Error mapping

  @Test func `contact service errors map to localized intent errors`() {
    #expect(Self.tag(ResetRouteIntent.mapToIntentError(ContactServiceError.notConnected)) == "notConnected")
    #expect(Self.tag(ResetRouteIntent.mapToIntentError(ContactServiceError.syncInterrupted)) == "notConnected")
    #expect(Self.tag(ResetRouteIntent.mapToIntentError(ContactServiceError.contactNotFound)) == "invalidRecipient")
    #expect(Self.tag(ResetRouteIntent.mapToIntentError(ContactServiceError.invalidResponse)) == "resetRouteFailed")
    let mapped = ResetRouteIntent.mapToIntentError(ContactServiceError.sessionError(.timeout))
    #expect(Self.tag(mapped) == "sessionError")
    #expect(mapped.errorDescription == L10n.Localizable.Error.MeshCore.timeout)
  }

  @Test func `general error mapping never leaks raw errors`() {
    #expect(Self.tag(ResetRouteIntent.mapToIntentError(ContactServiceError.contactNotFound as Error)) == "invalidRecipient")
    #expect(Self.tag(ResetRouteIntent.mapToIntentError(MeshCoreError.timeout as Error)) == "sessionError")
    #expect(Self.tag(ResetRouteIntent.mapToIntentError(IntentError.notConnected as Error)) == "notConnected")
    #expect(Self.tag(ResetRouteIntent.mapToIntentError(UnmappedError())) == "resetRouteFailed")
  }

  private struct UnmappedError: Error {}

  private static func tag(_ error: IntentError) -> String {
    switch error {
    case .notConnected: "notConnected"
    case .invalidRecipient: "invalidRecipient"
    case .messageTooLong: "messageTooLong"
    case .sendFailed: "sendFailed"
    case .advertFailed: "advertFailed"
    case .resetRouteFailed: "resetRouteFailed"
    case .sessionError: "sessionError"
    }
  }
}
