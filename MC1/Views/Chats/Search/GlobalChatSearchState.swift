import Foundation
import MC1Services
import OSLog

private let logger = Logger(subsystem: "com.mc1", category: "GlobalChatSearchState")

@Observable
@MainActor
final class GlobalChatSearchState {
  private static let defaultDebounceDuration: Duration = .milliseconds(150)
  private static let singleCharacterDebounceDuration: Duration = .milliseconds(200)
  private static let defaultResultLimit = 50

  private(set) var hits: [GlobalMessageSearchHit] = []
  private(set) var nextCursor: MessageSearchCursor?
  private(set) var hasMoreHits = false
  private(set) var isLoadingMore = false
  private(set) var queryTokens: [String] = []
  private(set) var isSearching = false
  private(set) var errorMessage: String?

  @ObservationIgnored private var dataStoreProvider: @MainActor () -> DataStore? = { nil }
  @ObservationIgnored private var currentRadioIDProvider: @MainActor () -> UUID? = { nil }

  @ObservationIgnored private let debounceDuration: Duration
  @ObservationIgnored private let singleCharacterDebounceDuration: Duration
  @ObservationIgnored private let clock: any Clock<Duration>
  @ObservationIgnored private var searchGeneration: UInt64 = 0
  @ObservationIgnored private var searchTask: Task<Void, Never>?
  @ObservationIgnored private var lastQueryText = ""
  @ObservationIgnored private var lastFilter: ChatFilter = .all

  init(
    debounceDuration: Duration = GlobalChatSearchState.defaultDebounceDuration,
    singleCharacterDebounceDuration: Duration = GlobalChatSearchState.singleCharacterDebounceDuration,
    clock: (any Clock<Duration>)? = nil
  ) {
    self.debounceDuration = debounceDuration
    self.singleCharacterDebounceDuration = singleCharacterDebounceDuration
    self.clock = clock ?? ContinuousClock()
  }

  func configure(
    dataStore: @escaping @MainActor () -> DataStore?,
    currentRadioID: @escaping @MainActor () -> UUID?
  ) {
    dataStoreProvider = dataStore
    currentRadioIDProvider = currentRadioID
  }

  func updateSearch(queryText: String, filter: ChatFilter) {
    lastQueryText = queryText
    lastFilter = filter
    runSearch(queryText: queryText, filter: filter, immediate: false)
  }

  func retry() {
    runSearch(queryText: lastQueryText, filter: lastFilter, immediate: true)
  }

  func handleRadioChanged() {
    searchTask?.cancel()
    searchTask = nil
    searchGeneration &+= 1
    hits = []
    nextCursor = nil
    hasMoreHits = false
    isLoadingMore = false
    errorMessage = nil

    let parsed = ChatSearchQuery(rawQuery: lastQueryText)
    guard !parsed.isEmpty else {
      queryTokens = []
      isSearching = false
      return
    }

    queryTokens = parsed.tokens
    guard currentRadioIDProvider() != nil else {
      isSearching = false
      return
    }

    runSearch(queryText: lastQueryText, filter: lastFilter, immediate: true)
  }

  func cancel() {
    searchTask?.cancel()
    searchTask = nil
    searchGeneration &+= 1
    isSearching = false
  }

  private func runSearch(queryText: String, filter: ChatFilter, immediate: Bool) {
    searchTask?.cancel()
    searchTask = nil
    searchGeneration &+= 1
    let generation = searchGeneration

    let parsed = ChatSearchQuery(rawQuery: queryText)
    guard !parsed.isEmpty else {
      hits = []
      nextCursor = nil
      hasMoreHits = false
      isLoadingMore = false
      queryTokens = []
      isSearching = false
      errorMessage = nil
      return
    }

    queryTokens = parsed.tokens
    nextCursor = nil
    hasMoreHits = false
    isLoadingMore = false
    errorMessage = nil
    isSearching = true

    let trimmedCount = queryText.trimmingCharacters(in: .whitespacesAndNewlines).count
    let delay: Duration = if immediate {
      .zero
    } else if trimmedCount == 1 {
      singleCharacterDebounceDuration
    } else {
      debounceDuration
    }

    searchTask = Task { @MainActor [weak self, clock] in
      defer {
        if let self, generation == searchGeneration {
          isSearching = false
        }
      }

      if delay > .zero {
        try? await clock.sleep(for: delay)
      }
      guard let self, !Task.isCancelled, generation == searchGeneration else { return }

      guard let dataStore = dataStoreProvider(),
            let radioID = currentRadioIDProvider() else {
        hits = []
        nextCursor = nil
        hasMoreHits = false
        return
      }

      do {
        let page = try await dataStore.searchGlobalMessagesPage(
          radioID: radioID,
          query: parsed,
          includeDirect: filter.includesDirectMessages,
          includeChannels: filter.includesChannels,
          includeRooms: filter.includesRooms,
          cursor: nil,
          limit: Self.defaultResultLimit
        )
        guard !Task.isCancelled,
              generation == searchGeneration,
              currentRadioIDProvider() == radioID else {
          return
        }
        hits = page.hits
        nextCursor = page.nextCursor
        hasMoreHits = page.hasMore
      } catch is CancellationError {
        return
      } catch {
        guard !Task.isCancelled, generation == searchGeneration else { return }
        hits = []
        nextCursor = nil
        hasMoreHits = false
        errorMessage = L10n.Chats.Chats.Search.error
        logger.error("Global chat search failed for \(parsed.tokens.count) token(s): \(String(describing: type(of: error)), privacy: .public)")
      }
    }
  }

  func loadMoreHits() async {
    guard hasMoreHits, !isLoadingMore, !isSearching,
          let cursor = nextCursor,
          let dataStore = dataStoreProvider(),
          let radioID = currentRadioIDProvider() else {
      return
    }
    let parsed = ChatSearchQuery(rawQuery: lastQueryText)
    guard !parsed.isEmpty else { return }
    let generation = searchGeneration
    let filter = lastFilter
    isLoadingMore = true
    defer {
      if generation == searchGeneration {
        isLoadingMore = false
      }
    }

    do {
      let page = try await dataStore.searchGlobalMessagesPage(
        radioID: radioID,
        query: parsed,
        includeDirect: filter.includesDirectMessages,
        includeChannels: filter.includesChannels,
        includeRooms: filter.includesRooms,
        cursor: cursor,
        limit: Self.defaultResultLimit
      )
      guard !Task.isCancelled,
            generation == searchGeneration,
            currentRadioIDProvider() == radioID else {
        return
      }
      let existingIDs = Set(hits.map(\.id))
      hits.append(contentsOf: page.hits.filter { !existingIDs.contains($0.id) })
      nextCursor = page.nextCursor
      hasMoreHits = page.hasMore
    } catch is CancellationError {
      return
    } catch {
      logger.error("Global chat search page fetch failed: \(String(describing: type(of: error)), privacy: .public)")
    }
  }
}
