import Foundation
@testable import MC1
import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Contact details confirmed favorite state")
@MainActor
struct ContactDetailFavoriteStateTests {
  @Test
  func `unavailable service leaves favorite unchanged and reports failure`() async {
    let initialFavorite = false
    let contact = makeContact(radioID: UUID(), isFavorite: initialFavorite)
    let state = ContactDetailState(contact: contact)
    defer { state.end() }

    state.isFavorite = !initialFavorite
    await state.actionTasks[.favorite(!initialFavorite)]?.value

    #expect(state.isFavorite == initialFavorite)
    #expect(state.errorMessage != nil)
  }

  @Test(arguments: [false, true], [false, true])
  func `favorite waits for confirmation and ignores repeat requests`(
    initialFavorite: Bool,
    succeeds: Bool
  ) async throws {
    let radioID = UUID()
    let harness = try await ConnectedAppTestHarness(preSeededRadioID: radioID)
    defer { Task { await harness.close() } }
    let contact = makeContact(radioID: radioID, isFavorite: initialFavorite)
    try await harness.manager.persistenceStore.saveContact(contact)
    await harness.radio.setContact(MeshContact(
      id: contact.id.uuidString,
      publicKey: contact.publicKey,
      type: contact.type,
      flags: ContactFlags(rawValue: contact.flags),
      outPathLength: contact.outPathLength,
      outPath: contact.outPath,
      advertisedName: contact.name,
      lastAdvertisement: Date(timeIntervalSince1970: 0),
      latitude: 0,
      longitude: 0,
      lastModified: Date(timeIntervalSince1970: 0)
    ))
    _ = try await harness.connect()

    let state = ContactDetailState(contact: contact)
    state.configure(appState: harness.appState, onClose: {})
    defer { state.end() }

    if !succeeds {
      await harness.radio.setResponsePackets(
        for: .updateContact,
        packets: [Data([ResponseCode.error.rawValue, 0x01])]
      )
    }
    await harness.radio.holdReplies(for: .updateContact)

    state.isFavorite = !initialFavorite
    let task = try #require(state.actionTasks[.favorite(!initialFavorite)])
    #expect(state.isSettingFavorite)
    try await waitUntil("favorite command should reach radio") {
      await harness.radio.heldReplyCount(for: .updateContact) == 1
    }
    #expect(state.isFavorite == initialFavorite)

    state.isFavorite = !initialFavorite
    #expect(await harness.radio.heldReplyCount(for: .updateContact) == 1)

    await harness.radio.releaseReplies(for: .updateContact)
    await task.value

    #expect(state.isFavorite == (succeeds ? !initialFavorite : initialFavorite))
    #expect((state.errorMessage != nil) == !succeeds)
    #expect(!state.isSettingFavorite)
    #expect(state.actionTasks[.favorite(!initialFavorite)] == nil)
  }

  private func makeContact(radioID: UUID, isFavorite: Bool) -> ContactDTO {
    ContactDTO.testFixture(
      radioID: radioID,
      publicKey: Data(repeating: 0x42, count: ProtocolLimits.publicKeySize),
      name: "Test Contact",
      typeRawValue: ContactType.chat.rawValue,
      flags: isFavorite ? ContactFlags.favorite.rawValue : 0,
      lastHeardTimestamp: 0,
      isFavorite: isFavorite
    )
  }
}
