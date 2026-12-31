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
/// Draft content inherits the app container's default data-protection class
/// (until-first-unlock on iOS), matching the SQLite message store's explicit
/// `NSFileProtectionCompleteUntilFirstUserAuthentication` directory policy.
///
/// Drafts are device-local and intentionally excluded from the backup envelope.
/// Do not add a `BackupUserDefaults` mapping for ``storageKey``.
@MainActor
public final class DraftStore {
  public struct LegacyChannelSlotKey: Hashable, Sendable {
    public let radioID: UUID
    public let slotIndex: UInt8

    public init(radioID: UUID, slotIndex: UInt8) {
      self.radioID = radioID
      self.slotIndex = slotIndex
    }
  }

  public struct LegacyContactKey: Hashable, Sendable {
    public let radioID: UUID
    public let contactID: UUID

    public init(radioID: UUID, contactID: UUID) {
      self.radioID = radioID
      self.contactID = contactID
    }
  }

  public struct RemapResult: Equatable, Sendable {
    public let drafts: [String: String]
    public let didChange: Bool
    public let hasRemainingLegacyChannelSlotDrafts: Bool
  }

  public static let storageKey = "chat.drafts.v1"
  public static let channelIDMigrationKey = "chat.drafts.channelIDMigrated.v1"

  private let defaults: UserDefaults
  private var cache: [String: String]

  public init(defaults: UserDefaults = .standard) {
    self.defaults = defaults
    cache = (defaults.dictionary(forKey: Self.storageKey) as? [String: String]) ?? [:]
  }

  public func reload() {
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

  public nonisolated static func remapDraftDictionary(
    _ drafts: [String: String],
    radioIDRemap: [UUID: UUID],
    contactIDRemap: [UUID: UUID],
    perRadioContactIDRemap: [LegacyContactKey: UUID] = [:],
    channelSlotRemap: [LegacyChannelSlotKey: UUID],
    channelIDRemap: [UUID: UUID] = [:],
    radioIDPriority: [UUID] = []
  ) -> RemapResult {
    guard !drafts.isEmpty else {
      return RemapResult(drafts: [:], didChange: false, hasRemainingLegacyChannelSlotDrafts: false)
    }

    var priorityByRadioID: [UUID: Int] = [:]
    priorityByRadioID.reserveCapacity(radioIDPriority.count)
    for (index, radioID) in radioIDPriority.enumerated() where priorityByRadioID[radioID] == nil {
      priorityByRadioID[radioID] = index
    }

    var knownCanonicalContactIDs = Set(contactIDRemap.values)
    knownCanonicalContactIDs.formUnion(perRadioContactIDRemap.values)

    var result: [String: String] = [:]
    result.reserveCapacity(drafts.count)

    struct PendingRewrite {
      let sourcePriority: Int
      let sourceKey: String
      let destinationKey: String
      let text: String
    }

    var pendingRewrites: [PendingRewrite] = []
    var didChange = false

    for (key, text) in drafts {
      let parts = key.split(separator: "|", omittingEmptySubsequences: false)
      guard parts.count == 3, let rawRadioID = UUID(uuidString: String(parts[0])) else {
        result[key] = text
        continue
      }

      switch parts[1] {
      case "dm":
        guard let rawContactID = UUID(uuidString: String(parts[2])) else {
          result[key] = text
          continue
        }
        guard let canonicalRadioID = radioIDRemap[rawRadioID] else {
          result[key] = text
          continue
        }
        let resolvedContactID = perRadioContactIDRemap[LegacyContactKey(radioID: rawRadioID, contactID: rawContactID)]
          ?? contactIDRemap[rawContactID]
        if let canonicalContactID = resolvedContactID {
          let targetKey = ChatConversationID.dm(
            radioID: canonicalRadioID,
            contactID: canonicalContactID
          ).draftStorageKey
          if targetKey == key {
            result[key] = text
          } else {
            didChange = true
            pendingRewrites.append(
              PendingRewrite(
                sourcePriority: priorityByRadioID[rawRadioID] ?? Int.max,
                sourceKey: key,
                destinationKey: targetKey,
                text: text
              )
            )
          }
        } else if rawRadioID == canonicalRadioID, knownCanonicalContactIDs.contains(rawContactID) {
          result[key] = text
        } else {
          didChange = true
        }

      case "ch":
        if let slotIndex = UInt8(parts[2]) {
          didChange = true
          if let canonicalChannelID = channelSlotRemap[LegacyChannelSlotKey(radioID: rawRadioID, slotIndex: slotIndex)] {
            let targetRadioID = radioIDRemap[rawRadioID] ?? rawRadioID
            let targetKey = ChatConversationID.channel(
              radioID: targetRadioID,
              channelID: canonicalChannelID
            ).draftStorageKey
            pendingRewrites.append(
              PendingRewrite(
                sourcePriority: priorityByRadioID[rawRadioID] ?? Int.max,
                sourceKey: key,
                destinationKey: targetKey,
                text: text
              )
            )
          }
        } else if let rawChannelID = UUID(uuidString: String(parts[2])) {
          let targetRadioID = radioIDRemap[rawRadioID] ?? rawRadioID
          let targetChannelID = channelIDRemap[rawChannelID] ?? rawChannelID
          let targetKey = ChatConversationID.channel(
            radioID: targetRadioID,
            channelID: targetChannelID
          ).draftStorageKey
          if targetKey == key {
            result[key] = text
          } else {
            didChange = true
            pendingRewrites.append(
              PendingRewrite(
                sourcePriority: priorityByRadioID[rawRadioID] ?? Int.max,
                sourceKey: key,
                destinationKey: targetKey,
                text: text
              )
            )
          }
        } else {
          result[key] = text
        }

      default:
        result[key] = text
      }
    }

    pendingRewrites.sort { lhs, rhs in
      if lhs.sourcePriority != rhs.sourcePriority {
        return lhs.sourcePriority < rhs.sourcePriority
      }
      return lhs.sourceKey < rhs.sourceKey
    }

    for rewrite in pendingRewrites where result[rewrite.destinationKey] == nil {
      result[rewrite.destinationKey] = rewrite.text
    }

    let hasRemainingLegacySlots = result.keys.contains {
      ChatConversationID.parseLegacyChannelDraftStorageKey($0) != nil
    }
    return RemapResult(
      drafts: result,
      didChange: didChange || result != drafts,
      hasRemainingLegacyChannelSlotDrafts: hasRemainingLegacySlots
    )
  }

  @discardableResult
  public func remapMigratedDrafts(
    radioIDRemap: [UUID: UUID],
    contactIDRemap: [UUID: UUID],
    perRadioContactIDRemap: [LegacyContactKey: UUID] = [:],
    channelSlotRemap: [LegacyChannelSlotKey: UUID],
    channelIDRemap: [UUID: UUID] = [:],
    radioIDPriority: [UUID] = []
  ) -> Bool {
    reload()
    let outcome = Self.remapDraftDictionary(
      cache,
      radioIDRemap: radioIDRemap,
      contactIDRemap: contactIDRemap,
      perRadioContactIDRemap: perRadioContactIDRemap,
      channelSlotRemap: channelSlotRemap,
      channelIDRemap: channelIDRemap,
      radioIDPriority: radioIDPriority
    )
    if outcome.didChange {
      cache = outcome.drafts
      persist()
    }
    if !outcome.hasRemainingLegacyChannelSlotDrafts {
      defaults.set(true, forKey: Self.channelIDMigrationKey)
    }
    return outcome.didChange
  }

  /// One-time startup upcast of 1.x `(radioID, slot)` channel drafts to `(radioID, channelID)`.
  @discardableResult
  public func migrateLegacyChannelDrafts(using dataStore: RustDataStore) async throws -> Bool {
    reload()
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
