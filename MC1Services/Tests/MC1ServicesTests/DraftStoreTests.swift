import Foundation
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
    let radioA = UUID()
    let radioB = UUID()
    let chA0 = UUID()
    let chA2 = UUID()
    let chB1 = UUID()

    let (runtime, dataStore) = try TestRustSeed.open(
      devices: [
        .init(radioID: radioA, publicKey: Data(repeating: 0x11, count: 32)),
        .init(radioID: radioB, publicKey: Data(repeating: 0x22, count: 32), isActive: false)
      ],
      channels: [
        .init(id: chA0, radioID: radioA, index: 0, name: "Public", secret: ChannelService.publicChannelSecret),
        .init(id: chA2, radioID: radioA, index: 2, name: "Ops", secret: Data(repeating: 0x41, count: 16)),
        .init(id: chB1, radioID: radioB, index: 1, name: "Field", secret: Data(repeating: 0x42, count: 16))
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
