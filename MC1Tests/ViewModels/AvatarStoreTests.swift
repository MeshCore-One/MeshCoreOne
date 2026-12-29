import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("AvatarStore")
@MainActor
struct AvatarStoreTests {
  private let pkA = Data(repeating: 0x11, count: 32)
  private let pkB = Data(repeating: 0x22, count: 32)
  private let pkC = Data(repeating: 0x33, count: 32)

  @Test
  func `same-frame requests coalesce into one batch query and prune stale updatedAt entries`() async {
    var batchCalls: [[Data]] = []
    let t1 = Date(timeIntervalSince1970: 1_700_000_001)
    let t2 = Date(timeIntervalSince1970: 1_700_000_002)
    let imgA = Data([0xAA, 0x01])
    let imgA2 = Data([0xAA, 0x02])
    let imgB = Data([0xBB, 0x01])

    let store = AvatarStore { keys in
      batchCalls.append(keys)
      return [self.pkA: keys.contains(self.pkA) && batchCalls.count == 1 ? imgA : imgA2, self.pkB: imgB]
    }

    let keyA1 = AvatarStore.Key(publicKey: pkA, updatedAt: t1)
    let keyB = AvatarStore.Key(publicKey: pkB, updatedAt: t1)
    let keyC = AvatarStore.Key(publicKey: pkC, updatedAt: t1)

    async let loadA: Void = store.loadIfNeeded(for: keyA1)
    async let loadB: Void = store.loadIfNeeded(for: keyB)
    async let loadC: Void = store.loadIfNeeded(for: keyC)
    _ = await (loadA, loadB, loadC)

    #expect(batchCalls.count == 1)
    #expect(Set(batchCalls[0]) == Set([pkA, pkB, pkC]))
    #expect(store.cachedData(for: keyA1) == imgA)
    #expect(store.cachedData(for: keyB) == imgB)
    #expect(store.cachedData(for: keyC) == nil)

    // Missing keys stay cached so subsequent requests do not re-query.
    await store.loadIfNeeded(for: keyC)
    #expect(batchCalls.count == 1)

    // Newer updatedAt for pkA fetches and prunes the older updatedAt entry.
    let keyA2 = AvatarStore.Key(publicKey: pkA, updatedAt: t2)
    await store.loadIfNeeded(for: keyA2)
    #expect(batchCalls.count == 2)
    #expect(store.cachedData(for: keyA2) == imgA2)
    #expect(store.cachedData(for: keyA1) == nil)
  }

  @Test
  func `cache, invalidate, and removeAll reject stale in-flight batch writes`() async {
    let t1 = Date(timeIntervalSince1970: 1_700_000_001)
    let staleBytes = Data([0x01])
    let freshBytes = Data([0x02])
    var continuation: CheckedContinuation<[Data: Data]?, Never>?
    var fetchStarted = CheckedContinuationBox()

    let store = AvatarStore { _ in
      fetchStarted.signal()
      return await withCheckedContinuation { continuation = $0 }
    }

    let keyA = AvatarStore.Key(publicKey: pkA, updatedAt: t1)
    let cacheLoad = Task { await store.loadIfNeeded(for: keyA) }
    await fetchStarted.wait()
    store.cache(freshBytes, for: pkA, updatedAt: t1)
    continuation?.resume(returning: [pkA: staleBytes])
    await cacheLoad.value
    #expect(store.cachedData(for: keyA) == freshBytes)

    fetchStarted = CheckedContinuationBox()
    continuation = nil
    store.invalidate(publicKey: pkA)
    let invalidateLoad = Task { await store.loadIfNeeded(for: keyA) }
    await fetchStarted.wait()
    store.invalidate(publicKey: pkA)
    continuation?.resume(returning: [pkA: staleBytes])
    await invalidateLoad.value
    #expect(store.cachedData(for: keyA) == nil)

    let keyB = AvatarStore.Key(publicKey: pkB, updatedAt: t1)
    fetchStarted = CheckedContinuationBox()
    continuation = nil
    let removeAllLoad = Task { await store.loadIfNeeded(for: keyB) }
    await fetchStarted.wait()
    store.removeAll()
    continuation?.resume(returning: [pkB: staleBytes])
    await removeAllLoad.value
    #expect(store.cachedData(for: keyB) == nil)
  }

  @Test
  func `out-of-order updatedAt keys in one batch keep newest and never evict newer cache`() async {
    let t1 = Date(timeIntervalSince1970: 1_700_000_001)
    let t2 = Date(timeIntervalSince1970: 1_700_000_002)
    let t3 = Date(timeIntervalSince1970: 1_700_000_003)
    let newerBytes = Data([0x02])
    let staleBytes = Data([0x01])
    let newestBytes = Data([0x03])

    let store = AvatarStore { _ in
      [self.pkA: newerBytes, self.pkB: staleBytes]
    }

    let olderA = AvatarStore.Key(publicKey: pkA, updatedAt: t1)
    let newerA = AvatarStore.Key(publicKey: pkA, updatedAt: t2)
    store.cache(newestBytes, for: pkB, updatedAt: t3)
    let olderB = AvatarStore.Key(publicKey: pkB, updatedAt: t1)

    async let loadNewer: Void = store.loadIfNeeded(for: newerA)
    async let loadOlder: Void = store.loadIfNeeded(for: olderA)
    async let loadOlderB: Void = store.loadIfNeeded(for: olderB)
    _ = await (loadNewer, loadOlder, loadOlderB)

    #expect(store.cachedData(for: newerA) == newerBytes)
    #expect(store.cachedData(for: olderA) == nil)
    #expect(store.cachedData(for: AvatarStore.Key(publicKey: pkB, updatedAt: t3)) == newestBytes)
    #expect(store.cachedData(for: olderB) == nil)
  }

  @Test
  func `hydrates contact avatars lazily through RustDataStore`() async throws {
    let fixture = try TestRustContainer()
    defer { fixture.shutdown() }
    let dataStore = RustDataStore(host: fixture.host)
    let radioID = UUID()
    let contactID = UUID()
    let bytes = Data([0xFF, 0xD8, 0xFF, 0xE0, 0x01, 0x02])

    try await dataStore.saveContact(
      ContactDTO(
        id: contactID,
        radioID: radioID,
        publicKey: pkA,
        name: "Alice",
        typeRawValue: ContactType.chat.rawValue,
        flags: 0,
        outPathLength: 0,
        outPath: Data(),
        lastAdvertTimestamp: 0,
        latitude: 0,
        longitude: 0,
        lastModified: 0,
        lastHeardTimestamp: nil,
        nickname: nil,
        isBlocked: false,
        isMuted: false,
        isFavorite: false,
        lastMessageDate: nil,
        unreadCount: 0
      )
    )
    let updated = try await dataStore.updateContactAvatar(contactID: contactID, imageData: bytes)
    let summary = try #require(try await dataStore.fetchContact(id: contactID))
    #expect(summary.hasAvatar)
    #expect(summary.avatarImageData == nil)

    let avatarStore = AvatarStore { dataStore }
    let key = AvatarStore.Key(publicKey: summary.publicKey, updatedAt: summary.avatarUpdatedAt)
    await avatarStore.loadIfNeeded(for: key)
    #expect(avatarStore.cachedData(for: key) == bytes)
    #expect(updated.hasAvatar)
  }
}

@MainActor
private final class CheckedContinuationBox {
  private var signaled = false
  private var waiter: CheckedContinuation<Void, Never>?

  func signal() {
    signaled = true
    waiter?.resume()
    waiter = nil
  }

  func wait() async {
    guard !signaled else { return }
    await withCheckedContinuation { waiter = $0 }
  }
}
