import Foundation

/// Disk-backed store for per-conversation chat input drafts.
///
/// Persists the text a user typed into the chat composer but did not send, so it
/// survives leaving and re-entering a conversation and survives an app restart.
/// Backed by `UserDefaults` under a single dictionary key, keyed by
/// ``ChatConversationID/draftStorageKey``. No view observes this store, so it is
/// deliberately not `@Observable`.
///
/// Drafts are not pruned by design: the residual set is bounded by the
/// conversations a user drafted in and then abandoned, negligible at text sizes.
/// Entries are removed when a draft is sent, when the composer is emptied, and
/// when a channel slot is vacated (channel delete, sync prune, backup-import
/// relocation) so a reused slot can't surface the prior channel's draft.
///
/// Draft content inherits the app container's default data-protection class —
/// neither this store nor the SwiftData message store sets an explicit class, so
/// on iOS both default to until-first-unlock.
///
/// Drafts are device-local and intentionally excluded from the backup envelope.
/// Do not add a `BackupUserDefaults` mapping for ``storageKey``.
@MainActor
public final class DraftStore {
  public static let storageKey = "chat.drafts.v1"
  public static let channelIDMigrationKey = "chat.drafts.channelIDMigrated.v1"

  private let defaults: UserDefaults
  private var cache: [String: String]

  public init(defaults: UserDefaults = .standard) {
    self.defaults = defaults
    cache = (defaults.dictionary(forKey: Self.storageKey) as? [String: String]) ?? [:]
  }

  public func draft(for id: ChatConversationID) -> String? {
    cache[id.draftStorageKey]
  }

  public func setDraft(_ text: String, for id: ChatConversationID) {
    if text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
      clearDraft(for: id)
    } else {
      cache[id.draftStorageKey] = text
      persist()
    }
  }

  public func clearDraft(for id: ChatConversationID) {
    guard cache.removeValue(forKey: id.draftStorageKey) != nil else { return }
    persist()
  }

  public func clearChannelDrafts(radioID: UUID, channelIDs: Set<UUID>) {
    var didChange = false
    for channelID in channelIDs {
      let key = ChatConversationID.channel(radioID: radioID, channelID: channelID).draftStorageKey
      if cache.removeValue(forKey: key) != nil {
        didChange = true
      }
    }
    if didChange {
      persist()
    }
  }

  /// One-time startup upcast of 1.x `(radioID, slot)` channel drafts to `(radioID, channelID)`.
  @discardableResult
  public func migrateLegacyChannelDrafts(using dataStore: RustDataStore) async throws -> Bool {
    guard !defaults.bool(forKey: Self.channelIDMigrationKey) else { return false }

    var legacyByRadio: [UUID: [(key: String, channelIndex: UInt8, text: String)]] = [:]
    for (key, text) in cache {
      if let parsed = ChatConversationID.parseLegacyChannelDraftStorageKey(key) {
        legacyByRadio[parsed.radioID, default: []].append((key, parsed.channelIndex, text))
      }
    }

    guard !legacyByRadio.isEmpty else {
      defaults.set(true, forKey: Self.channelIDMigrationKey)
      return false
    }

    var slotsByRadio: [UUID: [UInt8: UUID]] = [:]
    for radioID in legacyByRadio.keys {
      slotsByRadio[radioID] = try await dataStore.fetchRadioChannelSlots(radioID: radioID)
    }

    var didChange = false
    for (radioID, entries) in legacyByRadio {
      let slots = slotsByRadio[radioID] ?? [:]
      for entry in entries {
        cache.removeValue(forKey: entry.key)
        didChange = true
        if let channelID = slots[entry.channelIndex] {
          let newKey = ChatConversationID.channel(radioID: radioID, channelID: channelID).draftStorageKey
          if cache[newKey] == nil {
            cache[newKey] = entry.text
          }
        }
      }
    }

    if didChange {
      persist()
    }
    defaults.set(true, forKey: Self.channelIDMigrationKey)
    return didChange
  }

  private func persist() {
    defaults.set(cache, forKey: Self.storageKey)
  }
}
