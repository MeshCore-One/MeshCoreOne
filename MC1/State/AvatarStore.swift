import Foundation
import MC1Services

@Observable
@MainActor
final class AvatarStore {
  struct Key: Hashable, Sendable {
    let publicKey: Data
    let updatedAt: Date?
  }

  private enum Entry {
    case loaded(Data)
    case missing
  }

  private var entries: [Key: Entry] = [:]
  @ObservationIgnored private var pendingKeys: Set<Key> = []
  @ObservationIgnored private var flushTask: Task<Void, Never>?
  @ObservationIgnored private var generation: UInt64 = 0
  @ObservationIgnored private var keyGenerations: [Data: UInt64] = [:]
  @ObservationIgnored private let fetchBatch: (@MainActor ([Data]) async throws -> [Data: Data]?)?
  @ObservationIgnored private let dataStoreProvider: @MainActor () -> PersistenceStore?

  init(dataStoreProvider: @escaping @MainActor () -> PersistenceStore?) {
    fetchBatch = nil
    self.dataStoreProvider = dataStoreProvider
  }

  init(fetchBatch: @escaping @MainActor ([Data]) async throws -> [Data: Data]?) {
    self.fetchBatch = fetchBatch
    dataStoreProvider = { nil }
  }

  func cachedData(for key: Key) -> Data? {
    if case let .loaded(data) = entries[key] {
      return data
    }
    return nil
  }

  func loadIfNeeded(for key: Key) async {
    guard !key.publicKey.isEmpty, entries[key] == nil else { return }
    pendingKeys.insert(key)
    if flushTask == nil {
      flushTask = Task { [weak self] in
        await self?.flushPending()
      }
    }
    if let task = flushTask {
      await task.value
    }
  }

  func cache(_ imageData: Data?, for publicKey: Data, updatedAt: Date?) {
    guard !publicKey.isEmpty else { return }
    keyGenerations[publicKey, default: 0] &+= 1
    pruneEntries(for: publicKey)
    let key = Key(publicKey: publicKey, updatedAt: updatedAt)
    if let imageData, !imageData.isEmpty {
      entries[key] = .loaded(imageData)
    } else {
      entries[key] = .missing
    }
  }

  func invalidate(publicKey: Data) {
    guard !publicKey.isEmpty else { return }
    keyGenerations[publicKey, default: 0] &+= 1
    pruneEntries(for: publicKey)
    pendingKeys = pendingKeys.filter { $0.publicKey != publicKey }
  }

  func removeAll() {
    generation &+= 1
    entries.removeAll()
    pendingKeys.removeAll()
    keyGenerations.removeAll()
  }

  private func flushPending() async {
    await Task.yield()
    let batch = pendingKeys
    pendingKeys.removeAll()
    flushTask = nil
    guard !batch.isEmpty else { return }

    let batchGeneration = generation
    let expectedKeyGenerations = Dictionary(
      batch.map { ($0.publicKey, keyGenerations[$0.publicKey, default: 0]) },
      uniquingKeysWith: { first, _ in first }
    )
    let publicKeys = Array(expectedKeyGenerations.keys)

    let fetched: [Data: Data]
    do {
      if let fetchBatch {
        guard let result = try await fetchBatch(publicKeys) else { return }
        fetched = result
      } else if let store = dataStoreProvider() {
        fetched = try await store.fetchContactAvatars(publicKeys: publicKeys)
      } else {
        return
      }
    } catch {
      return
    }

    guard generation == batchGeneration else { return }
    var latestByPublicKey: [Data: Key] = [:]
    for key in batch {
      if let existing = latestByPublicKey[key.publicKey] {
        if Self.isNewer(key.updatedAt, than: existing.updatedAt) {
          latestByPublicKey[key.publicKey] = key
        }
      } else {
        latestByPublicKey[key.publicKey] = key
      }
    }
    for key in latestByPublicKey.values {
      guard keyGenerations[key.publicKey, default: 0] == expectedKeyGenerations[key.publicKey] else {
        continue
      }
      if entries.keys.contains(where: { $0.publicKey == key.publicKey && Self.isNewer($0.updatedAt, than: key.updatedAt) }) {
        continue
      }
      pruneEntries(for: key.publicKey, keeping: key)
      if let data = fetched[key.publicKey], !data.isEmpty {
        entries[key] = .loaded(data)
      } else {
        entries[key] = .missing
      }
    }
  }

  private static func isNewer(_ candidate: Date?, than existing: Date?) -> Bool {
    switch (candidate, existing) {
    case let (lhs?, rhs?): lhs > rhs
    case (.some, .none): true
    case (.none, .some), (.none, .none): false
    }
  }

  private func pruneEntries(for publicKey: Data, keeping keptKey: Key? = nil) {
    entries = entries.filter { existingKey, _ in
      existingKey.publicKey != publicKey || existingKey == keptKey
    }
  }
}
