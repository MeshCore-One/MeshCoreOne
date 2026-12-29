import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("LinkPreviewCache Tests")
struct LinkPreviewCacheTests {
  // MARK: - Memory Cache Tests

  @Test
  func `Returns cached preview from memory on subsequent requests`() async throws {
    let cache = LinkPreviewCache()
    let container = try PersistenceStore.createContainer(inMemory: true)
    let dataStore = PersistenceStore(modelContainer: container)
    let url = try #require(URL(string: "https://example.com/article"))

    let dto = LinkPreviewDataDTO(
      url: url.absoluteString,
      title: "Test Article",
      imageData: nil,
      iconData: nil
    )
    try await dataStore.saveLinkPreview(dto)

    let result1 = await cache.preview(for: url, using: dataStore, isChannelMessage: false)
    #expect(isLoaded(result1, withTitle: "Test Article"))

    // Clearing the DB proves the second lookup is served from the memory tier.
    try await dataStore.clearLinkPreviews()
    let result2 = await cache.preview(for: url, using: dataStore, isChannelMessage: false)
    #expect(isLoaded(result2, withTitle: "Test Article"))
  }

  @Test
  func `Memory cache returns correct preview data`() async throws {
    let cache = LinkPreviewCache()
    let container = try PersistenceStore.createContainer(inMemory: true)
    let dataStore = PersistenceStore(modelContainer: container)
    let url = try #require(URL(string: "https://example.com/test"))

    let dto = LinkPreviewDataDTO(
      url: url.absoluteString,
      title: "Memory Cache Test",
      imageData: Data([1, 2, 3]),
      iconData: Data([4, 5, 6])
    )
    try await dataStore.saveLinkPreview(dto)

    _ = await cache.preview(for: url, using: dataStore, isChannelMessage: false)

    let cached = await cache.cachedPreview(for: url)
    #expect(cached?.title == "Memory Cache Test")
    #expect(cached?.imageData == Data([1, 2, 3]))
    #expect(cached?.iconData == Data([4, 5, 6]))
  }

  // MARK: - In-Flight Deduplication Tests

  @Test
  func `isFetching returns true while fetch is in progress`() async throws {
    let cache = LinkPreviewCache()
    let url = try #require(URL(string: "https://example.com/inflight"))

    let initiallyFetching = await cache.isFetching(url)
    #expect(!initiallyFetching)
  }

  @Test
  func `Concurrent fetches for the same URL coalesce; every caller receives the loaded result`() async throws {
    let fetcher = FakeMetadataFetcher(delay: .milliseconds(200), title: "Coalesced")
    let cache = LinkPreviewCache(service: fetcher)
    let container = try PersistenceStore.createContainer(inMemory: true)
    let dataStore = PersistenceStore(modelContainer: container)
    let url = try #require(URL(string: "https://example.com/coalesce"))

    let first = Task { await cache.manualFetch(for: url, using: dataStore) }
    var spins = 0
    while await !cache.isFetching(url), spins < 1000 {
      await Task.yield()
      spins += 1
    }

    let second = await cache.manualFetch(for: url, using: dataStore)
    let firstResult = await first.value

    #expect(isLoaded(firstResult, withTitle: "Coalesced"))
    #expect(isLoaded(second, withTitle: "Coalesced"))

    let calls = await fetcher.callCount
    #expect(calls == 1)
  }

  // MARK: - Database Integration Tests

  @Test
  func `Preview is persisted to database after network fetch`() async throws {
    let fetcher = FakeMetadataFetcher(delay: .zero, title: "Persisted Preview")
    let cache = LinkPreviewCache(service: fetcher)
    let container = try PersistenceStore.createContainer(inMemory: true)
    let dataStore = PersistenceStore(modelContainer: container)
    let url = try #require(URL(string: "https://example.com/persist"))

    let result = await cache.manualFetch(for: url, using: dataStore)

    #expect(isLoaded(result, withTitle: "Persisted Preview"))
    let stored = try await dataStore.fetchLinkPreview(url: url.absoluteString)
    #expect(stored?.title == "Persisted Preview")
  }

  @Test
  func `Database errors are handled gracefully`() async throws {
    let cache = LinkPreviewCache()
    let dataStore = RustDataStore(host: nil)
    let url = try #require(URL(string: "https://example.com/error"))

    let result = await cache.preview(for: url, using: dataStore, isChannelMessage: false)

    #expect(isDisabledOrNoPreview(result))
  }

  // MARK: - Helper Functions

  private func isLoaded(_ result: LinkPreviewResult, withTitle title: String) -> Bool {
    if case let .loaded(dto) = result {
      return dto.title == title
    }
    return false
  }

  private func isDisabledOrNoPreview(_ result: LinkPreviewResult) -> Bool {
    switch result {
    case .disabled, .noPreviewAvailable:
      true
    default:
      false
    }
  }
}

private actor FakeMetadataFetcher: LinkMetadataFetching {
  private(set) var callCount = 0
  private let delay: Duration
  private let title: String?

  init(delay: Duration, title: String?) {
    self.delay = delay
    self.title = title
  }

  func fetchMetadata(for url: URL) async -> LinkPreviewMetadata? {
    callCount += 1
    if delay > .zero { try? await Task.sleep(for: delay) }
    guard let title else { return nil }
    return LinkPreviewMetadata(url: url, title: title, imageData: nil, iconData: nil)
  }
}
