import CoreGraphics
import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("InlineImagePrefetcher Tests")
@MainActor
struct InlineImagePrefetcherTests {
  // MARK: - URL extraction

  @Test
  func `Text with no URLs returns immediately without probes or previews`() async throws {
    let imageCache = StubImageProber()
    let linkCache = StubLinkPreviewFetcher()
    let store = InlineImageDimensionsStore(fileURL: Self.makeTempDimensionsURL())
    let dataStore = try Self.makeDataStore()

    let prefetcher = InlineImagePrefetcher(
      imageCache: imageCache,
      linkPreviewCache: linkCache,
      dimensionsStore: store,
      dataStore: dataStore
    )

    await prefetcher.prefetch(urlsIn: "hello world, no links here", isChannelMessage: false, allowImageProbes: true)

    let probeCalls = await imageCache.probedURLs
    let previewCalls = await linkCache.fetchedURLs
    #expect(probeCalls.isEmpty)
    #expect(previewCalls.isEmpty)
  }

  @Test
  func `Direct image suffix invokes the dimension probe path`() async throws {
    let imageCache = StubImageProber()
    let linkCache = StubLinkPreviewFetcher()
    let store = InlineImageDimensionsStore(fileURL: Self.makeTempDimensionsURL())
    let dataStore = try Self.makeDataStore()

    let prefetcher = InlineImagePrefetcher(
      imageCache: imageCache,
      linkPreviewCache: linkCache,
      dimensionsStore: store,
      dataStore: dataStore
    )

    await prefetcher.prefetch(
      urlsIn: "look at https://example.com/cat.png",
      isChannelMessage: false,
      allowImageProbes: true
    )

    let probeCalls = await imageCache.probedURLs
    let previewCalls = await linkCache.fetchedURLs
    #expect(probeCalls.map(\.absoluteString) == ["https://example.com/cat.png"])
    #expect(previewCalls.isEmpty)
  }

  @Test
  func `Image probes are skipped when disallowed but card URLs still resolve`() async throws {
    let imageCache = StubImageProber()
    let linkCache = StubLinkPreviewFetcher()
    let store = InlineImageDimensionsStore(fileURL: Self.makeTempDimensionsURL())
    let dataStore = try Self.makeDataStore()

    let prefetcher = InlineImagePrefetcher(
      imageCache: imageCache,
      linkPreviewCache: linkCache,
      dimensionsStore: store,
      dataStore: dataStore
    )

    await prefetcher.prefetch(
      urlsIn: "image https://example.com/cat.png and article https://example.com/article",
      isChannelMessage: false,
      allowImageProbes: false
    )

    let probeCalls = await imageCache.probedURLs
    let previewCalls = await linkCache.fetchedURLs
    #expect(probeCalls.isEmpty)
    #expect(previewCalls.map(\.absoluteString) == ["https://example.com/article"])
  }

  // MARK: - Parallel fan-out

  @Test
  func `Multiple URLs fan out across both classifier paths`() async throws {
    let imageCache = StubImageProber()
    let linkCache = StubLinkPreviewFetcher()
    let store = InlineImageDimensionsStore(fileURL: Self.makeTempDimensionsURL())
    let dataStore = try Self.makeDataStore()

    let prefetcher = InlineImagePrefetcher(
      imageCache: imageCache,
      linkPreviewCache: linkCache,
      dimensionsStore: store,
      dataStore: dataStore
    )

    await prefetcher.prefetch(
      urlsIn: "image https://example.com/cat.png and article https://example.com/article",
      isChannelMessage: false,
      allowImageProbes: true
    )

    let probeCalls = await imageCache.probedURLs
    let previewCalls = await linkCache.fetchedURLs
    #expect(probeCalls.map(\.absoluteString) == ["https://example.com/cat.png"])
    #expect(previewCalls.map(\.absoluteString) == ["https://example.com/article"])
  }

  // MARK: - Skip-if-cached

  @Test
  func `Direct image probe is skipped when dimensions are already cached`() async throws {
    let imageCache = StubImageProber()
    let linkCache = StubLinkPreviewFetcher()
    let store = InlineImageDimensionsStore(fileURL: Self.makeTempDimensionsURL())
    let dataStore = try Self.makeDataStore()

    let cachedURL = try #require(URL(string: "https://example.com/cat.png"))
    await store.save(url: cachedURL, size: CGSize(width: 200, height: 100))

    let prefetcher = InlineImagePrefetcher(
      imageCache: imageCache,
      linkPreviewCache: linkCache,
      dimensionsStore: store,
      dataStore: dataStore
    )

    await prefetcher.prefetch(
      urlsIn: "look at https://example.com/cat.png",
      isChannelMessage: false,
      allowImageProbes: true
    )

    let probeCalls = await imageCache.probedURLs
    #expect(probeCalls.isEmpty)
  }

  // MARK: - Mixed direct image + link preview

  @Test
  func `Mixed direct image and link preview URLs both invoke their paths`() async throws {
    let imageCache = StubImageProber()
    let linkCache = StubLinkPreviewFetcher()
    let store = InlineImageDimensionsStore(fileURL: Self.makeTempDimensionsURL())
    let dataStore = try Self.makeDataStore()

    let prefetcher = InlineImagePrefetcher(
      imageCache: imageCache,
      linkPreviewCache: linkCache,
      dimensionsStore: store,
      dataStore: dataStore
    )

    await prefetcher.prefetch(
      urlsIn: "see https://example.com/cat.jpg then read https://news.example.com/post",
      isChannelMessage: true,
      allowImageProbes: true
    )

    let probeCalls = await imageCache.probedURLs
    let previewCalls = await linkCache.fetchedURLs
    #expect(probeCalls.count == 1)
    #expect(probeCalls.first?.absoluteString == "https://example.com/cat.jpg")
    #expect(previewCalls.count == 1)
    #expect(previewCalls.first?.absoluteString == "https://news.example.com/post")

    let channelFlags = await linkCache.fetchedChannelFlags
    #expect(channelFlags == [true])
  }

  // MARK: - Giphy hosting page routes to probe

  @Test
  func `Giphy hosting URL routes to probe path with resolved direct image URL`() async throws {
    let imageCache = StubImageProber()
    let linkCache = StubLinkPreviewFetcher()
    let store = InlineImageDimensionsStore(fileURL: Self.makeTempDimensionsURL())
    let dataStore = try Self.makeDataStore()

    let prefetcher = InlineImagePrefetcher(
      imageCache: imageCache,
      linkPreviewCache: linkCache,
      dimensionsStore: store,
      dataStore: dataStore
    )

    let hostingURL = try #require(URL(string: "https://giphy.com/gifs/abc123"))
    let expectedProbeURL = ImageURLClassifier.directImageURL(for: hostingURL)

    await prefetcher.prefetch(
      urlsIn: "look at \(hostingURL.absoluteString)",
      isChannelMessage: false,
      allowImageProbes: true
    )

    let probeCalls = await imageCache.probedURLs
    let previewCalls = await linkCache.fetchedURLs
    #expect(probeCalls.map(\.absoluteString) == [expectedProbeURL.absoluteString])
    #expect(previewCalls.isEmpty)
  }

  // MARK: - Helpers

  private static func makeDataStore() throws -> DataStore {
    let container = try PersistenceStore.createContainer(inMemory: true)
    return PersistenceStore(modelContainer: container)
  }

  private static func makeTempDimensionsURL() -> URL {
    let directory = FileManager.default.temporaryDirectory
      .appending(path: "InlineImagePrefetcherTests-\(UUID().uuidString)")
    try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    return directory.appending(path: "dimensions.json")
  }
}

// MARK: - Stubs

private actor StubImageProber: InlineImageDimensionProbing {
  private(set) var probedURLs: [URL] = []

  func probeImageDimensions(url: URL) async -> CGSize? {
    probedURLs.append(url)
    return nil
  }
}

private actor StubLinkPreviewFetcher: LinkPreviewCaching {
  private(set) var fetchedURLs: [URL] = []
  private(set) var fetchedChannelFlags: [Bool] = []

  func preview(
    for url: URL,
    using _: DataStore,
    isChannelMessage: Bool
  ) async -> LinkPreviewResult {
    fetchedURLs.append(url)
    fetchedChannelFlags.append(isChannelMessage)
    return .noPreviewAvailable
  }

  func manualFetch(
    for _: URL,
    using _: DataStore
  ) async -> LinkPreviewResult {
    .noPreviewAvailable
  }

  func isFetching(_: URL) async -> Bool {
    false
  }

  func cachedPreview(for _: URL) async -> LinkPreviewDataDTO? {
    nil
  }
}
