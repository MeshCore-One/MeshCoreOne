import Foundation
import MC1FFIBindings
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("DraftStore Tests")
@MainActor
struct DraftStoreTests {
  private func makeDefaults() -> UserDefaults {
    let suiteName = "test.\(UUID().uuidString)"
    return UserDefaults(suiteName: suiteName)!
  }

  private let radioID = UUID()
  private let contactID = UUID()
  private let channelID = UUID()

  private func dm(_ radio: UUID, _ contact: UUID) -> ChatConversationID {
    .dm(radioID: radio, contactID: contact)
  }

  private func channel(_ radio: UUID, _ channelID: UUID) -> ChatConversationID {
    .channel(radioID: radio, channelID: channelID)
  }

  // MARK: - Round-trip and persistence

  @Test
  func `setDraft / draft / clearDraft round-trip`() {
    let store = DraftStore(defaults: makeDefaults())
    let id = dm(radioID, contactID)

    #expect(store.draft(for: id) == nil)

    store.setDraft("hello", for: id)
    #expect(store.draft(for: id) == "hello")

    store.clearDraft(for: id)
    #expect(store.draft(for: id) == nil)
  }

  @Test
  func `draft survives a new DraftStore instance on the same suite (restart)`() {
    let defaults = makeDefaults()
    let id = dm(radioID, contactID)

    let first = DraftStore(defaults: defaults)
    first.setDraft("persisted", for: id)

    let second = DraftStore(defaults: defaults)
    #expect(second.draft(for: id) == "persisted")
  }

  // MARK: - Emptiness handling

  @Test
  func `whitespace / newline-only input removes the entry`() {
    let store = DraftStore(defaults: makeDefaults())
    let id = dm(radioID, contactID)

    store.setDraft("real", for: id)
    #expect(store.draft(for: id) == "real")

    store.setDraft("   \n\t ", for: id)
    #expect(store.draft(for: id) == nil)
  }

  @Test
  func `non-empty draft with a trailing newline is stored verbatim`() {
    let store = DraftStore(defaults: makeDefaults())
    let id = dm(radioID, contactID)

    store.setDraft("hi\n", for: id)
    #expect(store.draft(for: id) == "hi\n")
  }

  // MARK: - Key isolation

  @Test
  func `dm and channel drafts at matching identifiers do not collide`() {
    let store = DraftStore(defaults: makeDefaults())
    let sharedID = UUID()
    let dmID = dm(radioID, sharedID)
    let chID = channel(radioID, sharedID)

    store.setDraft("dm-text", for: dmID)
    store.setDraft("channel-text", for: chID)

    #expect(store.draft(for: dmID) == "dm-text")
    #expect(store.draft(for: chID) == "channel-text")
  }

  @Test
  func `same channel id on different radios is isolated`() {
    let store = DraftStore(defaults: makeDefaults())
    let radioA = UUID()
    let radioB = UUID()
    let sharedChannelID = UUID()

    store.setDraft("a", for: channel(radioA, sharedChannelID))
    store.setDraft("b", for: channel(radioB, sharedChannelID))

    #expect(store.draft(for: channel(radioA, sharedChannelID)) == "a")
    #expect(store.draft(for: channel(radioB, sharedChannelID)) == "b")
  }

  // MARK: - Cleared state persistence

  @Test
  func `clearDraft persists the deletion across a fresh instance (restart)`() {
    let defaults = makeDefaults()
    let id = dm(radioID, contactID)

    let first = DraftStore(defaults: defaults)
    first.setDraft("persisted", for: id)
    first.clearDraft(for: id)

    let second = DraftStore(defaults: defaults)
    #expect(second.draft(for: id) == nil)
  }

  @Test
  func `whitespace-clear persists the deletion across a fresh instance (restart)`() {
    let defaults = makeDefaults()
    let id = dm(radioID, contactID)

    let first = DraftStore(defaults: defaults)
    first.setDraft("persisted", for: id)
    first.setDraft("   \n ", for: id)

    let second = DraftStore(defaults: defaults)
    #expect(second.draft(for: id) == nil)
  }

  @Test
  func `clearDraft on a never-set id is a no-op`() {
    let defaults = makeDefaults()
    let id = channel(radioID, channelID)

    let store = DraftStore(defaults: defaults)
    store.clearDraft(for: id)
    #expect(store.draft(for: id) == nil)

    let reloaded = DraftStore(defaults: defaults)
    #expect(reloaded.draft(for: id) == nil)
  }

  // MARK: - Batch channel-draft clearing

  @Test
  func `clearChannelDrafts(radioID:channelIDs:) clears the given channels and persists`() {
    let defaults = makeDefaults()
    let store = DraftStore(defaults: defaults)
    let ch1 = UUID()
    let ch2 = UUID()
    let ch3 = UUID()

    store.setDraft("one", for: channel(radioID, ch1))
    store.setDraft("two", for: channel(radioID, ch2))
    store.setDraft("keep", for: channel(radioID, ch3))
    store.setDraft("dm", for: dm(radioID, contactID))

    store.clearChannelDrafts(radioID: radioID, channelIDs: [ch1, ch2])

    #expect(store.draft(for: channel(radioID, ch1)) == nil)
    #expect(store.draft(for: channel(radioID, ch2)) == nil)
    #expect(store.draft(for: channel(radioID, ch3)) == "keep")
    #expect(store.draft(for: dm(radioID, contactID)) == "dm")

    let reloaded = DraftStore(defaults: defaults)
    #expect(reloaded.draft(for: channel(radioID, ch1)) == nil)
    #expect(reloaded.draft(for: channel(radioID, ch3)) == "keep")
  }

  // MARK: - 1.x Slot-to-ChannelID Startup Migration

  @Test
  func `migrateLegacyChannelDrafts upcasts bound 1.x slot drafts, preserves DMs and existing 2.0 drafts, and runs once`() async throws {
    let defaults = makeDefaults()
    let radioAPK = Data(repeating: 0x11, count: 32)
    let radioBPK = Data(repeating: 0x22, count: 32)
    let rawRadioA = UUID()
    let rawRadioB = UUID()
    let opsSecret = Data(repeating: 0x41, count: 16)
    let fieldSecret = Data(repeating: 0x42, count: 16)

    let radioA = try #require(try UUID(ffiBytes: migrationDeriveRadioId(publicKey: radioAPK, legacyRadioId: rawRadioA.ffiBytes)))
    let radioB = try #require(try UUID(ffiBytes: migrationDeriveRadioId(publicKey: radioBPK, legacyRadioId: rawRadioB.ffiBytes)))
    let chA0Bytes = try #require(try migrationDeriveChannelId(
      canonicalRadioId: radioA.ffiBytes,
      slotIndex: 0,
      name: "Public",
      rawSecret: ChannelService.publicChannelSecret
    ))
    let chA0 = try #require(UUID(ffiBytes: chA0Bytes))
    let chA2Bytes = try #require(try migrationDeriveChannelId(
      canonicalRadioId: radioA.ffiBytes,
      slotIndex: 2,
      name: "Ops",
      rawSecret: opsSecret
    ))
    let chA2 = try #require(UUID(ffiBytes: chA2Bytes))
    let chB1Bytes = try #require(try migrationDeriveChannelId(
      canonicalRadioId: radioB.ffiBytes,
      slotIndex: 1,
      name: "Field",
      rawSecret: fieldSecret
    ))
    let chB1 = try #require(UUID(ffiBytes: chB1Bytes))

    let (runtime, dataStore) = try TestRustSeed.open(
      devices: [
        .init(radioID: rawRadioA, publicKey: radioAPK),
        .init(radioID: rawRadioB, publicKey: radioBPK, isActive: false)
      ],
      channels: [
        .init(id: UUID(), radioID: rawRadioA, index: 0, name: "Public", secret: ChannelService.publicChannelSecret),
        .init(id: UUID(), radioID: rawRadioA, index: 2, name: "Ops", secret: opsSecret),
        .init(id: UUID(), radioID: rawRadioB, index: 1, name: "Field", secret: fieldSecret)
      ]
    )
    defer { runtime.shutdown() }

    let dmKey = dm(radioA, contactID).draftStorageKey
    let legacyA0Key = ChatConversationID.legacyChannelDraftStorageKey(radioID: radioA, channelIndex: 0)
    let legacyA2Key = ChatConversationID.legacyChannelDraftStorageKey(radioID: radioA, channelIndex: 2)
    let legacyOrphanKey = ChatConversationID.legacyChannelDraftStorageKey(radioID: radioA, channelIndex: 7)
    let legacyB1Key = ChatConversationID.legacyChannelDraftStorageKey(radioID: radioB, channelIndex: 1)
    let modernA2Key = channel(radioA, chA2).draftStorageKey

    defaults.set(
      [
        dmKey: "keep-dm",
        legacyA0Key: "migrated-a0",
        legacyA2Key: "stale-legacy-a2",
        legacyOrphanKey: "orphan-slot",
        legacyB1Key: "migrated-b1",
        modernA2Key: "newer-v2-a2"
      ],
      forKey: DraftStore.storageKey
    )

    let store = DraftStore(defaults: defaults)
    let migrated = try await store.migrateLegacyChannelDrafts(using: dataStore)
    #expect(migrated)
    #expect(defaults.bool(forKey: DraftStore.channelIDMigrationKey))

    #expect(store.draft(for: dm(radioA, contactID)) == "keep-dm")
    #expect(store.draft(for: channel(radioA, chA0)) == "migrated-a0")
    #expect(store.draft(for: channel(radioA, chA2)) == "newer-v2-a2")
    #expect(store.draft(for: channel(radioB, chB1)) == "migrated-b1")

    let persisted = try #require(defaults.dictionary(forKey: DraftStore.storageKey) as? [String: String])
    #expect(persisted[legacyA0Key] == nil)
    #expect(persisted[legacyA2Key] == nil)
    #expect(persisted[legacyOrphanKey] == nil)
    #expect(persisted[legacyB1Key] == nil)

    let reloaded = DraftStore(defaults: defaults)
    #expect(reloaded.draft(for: channel(radioA, chA0)) == "migrated-a0")
    #expect(try await !reloaded.migrateLegacyChannelDrafts(using: dataStore))
  }

  @Test
  func `remapDraftDictionary remaps DMs, legacy slots, UUID channels, collapsed duplicates, vacated targets, and preserves unrelated keys`() {
    let oldRadioA = UUID()
    let oldRadioB = UUID()
    let canonicalRadio = UUID()
    let unknownRadio = UUID()
    let unknownContact = UUID()

    let oldContactA = UUID()
    let oldContactB = UUID()
    let canonicalContact = UUID()
    let deletedContact = UUID()

    let oldChannelA = UUID()
    let canonicalChannelA = UUID()
    let canonicalUUIDChannelA = UUID()
    let canonicalOpsChannel = UUID()
    let canonicalAlreadyID = UUID()

    let drafts: [String: String] = [
      dm(oldRadioA, oldContactA).draftStorageKey: "active-dm-draft",
      dm(oldRadioB, oldContactB).draftStorageKey: "duplicate-dm-draft",
      dm(oldRadioA, deletedContact).draftStorageKey: "deleted-contact-draft",
      dm(unknownRadio, unknownContact).draftStorageKey: "unknown-radio-dm",
      dm(canonicalRadio, canonicalContact).draftStorageKey: "already-canonical-dm",
      ChatConversationID.legacyChannelDraftStorageKey(radioID: oldRadioA, channelIndex: 1): "slot-1-general",
      ChatConversationID.legacyChannelDraftStorageKey(radioID: oldRadioB, channelIndex: 1): "slot-1-ops",
      ChatConversationID.legacyChannelDraftStorageKey(radioID: oldRadioA, channelIndex: 7): "vacated-slot",
      channel(oldRadioA, oldChannelA).draftStorageKey: "uuid-channel-remapped",
      channel(canonicalRadio, canonicalAlreadyID).draftStorageKey: "already-canonical-ch",
      "custom|other": "keep-unrelated",
      "malformed": "keep-malformed"
    ]

    let outcome = DraftStore.remapDraftDictionary(
      drafts,
      radioIDRemap: [oldRadioA: canonicalRadio, oldRadioB: canonicalRadio, canonicalRadio: canonicalRadio],
      contactIDRemap: [oldContactA: canonicalContact, oldContactB: canonicalContact],
      perRadioContactIDRemap: [
        .init(radioID: oldRadioA, contactID: oldContactA): canonicalContact,
        .init(radioID: oldRadioB, contactID: oldContactB): canonicalContact
      ],
      channelSlotRemap: [
        .init(radioID: oldRadioA, slotIndex: 1): canonicalChannelA,
        .init(radioID: oldRadioB, slotIndex: 1): canonicalOpsChannel
      ],
      channelIDRemap: [oldChannelA: canonicalUUIDChannelA],
      radioIDPriority: [oldRadioA, oldRadioB]
    )

    #expect(outcome.didChange)
    #expect(!outcome.hasRemainingLegacyChannelSlotDrafts)
    // Existing canonical destination takes precedence over colliding rewrites.
    #expect(outcome.drafts[dm(canonicalRadio, canonicalContact).draftStorageKey] == "already-canonical-dm")
    #expect(outcome.drafts[dm(oldRadioA, deletedContact).draftStorageKey] == nil)
    #expect(outcome.drafts[dm(unknownRadio, unknownContact).draftStorageKey] == "unknown-radio-dm")
    #expect(outcome.drafts[channel(canonicalRadio, canonicalChannelA).draftStorageKey] == "slot-1-general")
    #expect(outcome.drafts[channel(canonicalRadio, canonicalOpsChannel).draftStorageKey] == "slot-1-ops")
    #expect(outcome.drafts[ChatConversationID.legacyChannelDraftStorageKey(radioID: oldRadioA, channelIndex: 7)] == nil)
    #expect(outcome.drafts[channel(oldRadioA, oldChannelA).draftStorageKey] == nil)
    #expect(outcome.drafts[channel(canonicalRadio, canonicalUUIDChannelA).draftStorageKey] == "uuid-channel-remapped")
    #expect(outcome.drafts[channel(canonicalRadio, canonicalAlreadyID).draftStorageKey] == "already-canonical-ch")
    #expect(outcome.drafts["custom|other"] == "keep-unrelated")
    #expect(outcome.drafts["malformed"] == "keep-malformed")

    let priorityOutcome = DraftStore.remapDraftDictionary(
      [
        dm(oldRadioA, oldContactA).draftStorageKey: "from-priority-a",
        dm(oldRadioB, oldContactB).draftStorageKey: "from-duplicate-b"
      ],
      radioIDRemap: [oldRadioA: canonicalRadio, oldRadioB: canonicalRadio],
      contactIDRemap: [oldContactA: canonicalContact, oldContactB: canonicalContact],
      channelSlotRemap: [:],
      radioIDPriority: [oldRadioA, oldRadioB]
    )
    #expect(priorityOutcome.drafts == [dm(canonicalRadio, canonicalContact).draftStorageKey: "from-priority-a"])
  }

  @Test
  func `remapMigratedDrafts persists updates, sets migration flag, and reload refreshes cached drafts`() {
    let defaults = makeDefaults()
    let oldRadio = UUID()
    let canonicalRadio = UUID()
    let oldContact = UUID()
    let canonicalContact = UUID()
    let canonicalChannel = UUID()
    let oldChannel = UUID()
    let canonicalUUIDChannel = UUID()

    let store = DraftStore(defaults: defaults)
    store.setDraft("pre-existing", for: dm(oldRadio, oldContact))

    defaults.set(
      [
        dm(oldRadio, oldContact).draftStorageKey: "migrated-dm",
        ChatConversationID.legacyChannelDraftStorageKey(radioID: oldRadio, channelIndex: 2): "migrated-slot",
        channel(oldRadio, oldChannel).draftStorageKey: "migrated-uuid-ch"
      ],
      forKey: DraftStore.storageKey
    )

    store.reload()
    #expect(store.draft(for: dm(oldRadio, oldContact)) == "migrated-dm")

    let changed = store.remapMigratedDrafts(
      radioIDRemap: [oldRadio: canonicalRadio],
      contactIDRemap: [oldContact: canonicalContact],
      channelSlotRemap: [.init(radioID: oldRadio, slotIndex: 2): canonicalChannel],
      channelIDRemap: [oldChannel: canonicalUUIDChannel],
      radioIDPriority: [oldRadio]
    )
    #expect(changed)
    #expect(defaults.bool(forKey: DraftStore.channelIDMigrationKey))
    #expect(store.draft(for: dm(canonicalRadio, canonicalContact)) == "migrated-dm")
    #expect(store.draft(for: channel(canonicalRadio, canonicalChannel)) == "migrated-slot")
    #expect(store.draft(for: channel(canonicalRadio, canonicalUUIDChannel)) == "migrated-uuid-ch")
    #expect(store.draft(for: dm(oldRadio, oldContact)) == nil)

    let fresh = DraftStore(defaults: defaults)
    #expect(fresh.draft(for: dm(canonicalRadio, canonicalContact)) == "migrated-dm")
    #expect(fresh.draft(for: channel(canonicalRadio, canonicalChannel)) == "migrated-slot")
    #expect(fresh.draft(for: channel(canonicalRadio, canonicalUUIDChannel)) == "migrated-uuid-ch")
  }

  // MARK: - Pinned key encoding

  @Test
  func `draftStorageKey encodes dm and channel keys in the pinned format`() throws {
    let radio = try #require(UUID(uuidString: "11111111-1111-1111-1111-111111111111"))
    let contact = try #require(UUID(uuidString: "22222222-2222-2222-2222-222222222222"))
    let ch = try #require(UUID(uuidString: "33333333-3333-3333-3333-333333333333"))

    #expect(
      dm(radio, contact).draftStorageKey
        == "11111111-1111-1111-1111-111111111111|dm|22222222-2222-2222-2222-222222222222"
    )
    #expect(
      channel(radio, ch).draftStorageKey
        == "11111111-1111-1111-1111-111111111111|ch|33333333-3333-3333-3333-333333333333"
    )
  }
}
