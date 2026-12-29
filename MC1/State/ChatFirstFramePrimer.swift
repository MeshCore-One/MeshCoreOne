import Foundation
import MC1Services
import OSLog

@MainActor
final class ChatFirstFramePrimer {
  private static let previewWarmTailLimit = 10

  private let logger = Logger(subsystem: "com.mc1", category: "ChatFirstFramePrimer")

  struct Dependencies {
    var registry: @MainActor () -> ChatCoordinatorRegistry?
    var dataStore: @MainActor () -> DataStore?
    // Nil when disconnected so outgoing channel messages are excluded from reaction indexing.
    var connectedDeviceNodeName: @MainActor () -> String?
    var inlineImageDimensionsStore: @MainActor () -> InlineImageDimensionsStore?
    var prefetchDataStore: @MainActor () -> DataStore?
  }

  private let dependencies: Dependencies
  private let linkPreviewCache: (any LinkPreviewCaching)?
  private let timeline = ChatTimeline(role: .prime)
  private var prefetcher: InlineImagePrefetcher?
  private var senderTables: ChatSenderTables = .empty

  var linkPreviewPreferences = LinkPreviewPreferences()

  init(
    dependencies: Dependencies,
    linkPreviewCache: (any LinkPreviewCaching)?
  ) {
    self.dependencies = dependencies
    self.linkPreviewCache = linkPreviewCache
    timeline.bindInlineImageDimensionsStore(dependencies.inlineImageDimensionsStore)
    configurePrefetcher()
  }

  static func warmIncomingAvatarJPEGCache(
    radioID: UUID,
    dataStore: DataStore
  ) async -> ChatSenderTables {
    do {
      let fetchedContacts = try await dataStore.fetchContacts(radioID: radioID)
      try Task.checkCancellation()
      let contacts = try await dataStore.hydrateAvatars(for: fetchedContacts)
      try Task.checkCancellation()
      let incomingAvatars = await incomingAvatarIdentitiesOffMain(from: contacts)
      IncomingAvatarJPEGStore.replace(
        contacts: contacts,
        identities: Array(incomingAvatars.values)
      )
      if Task.isCancelled { return .empty }
      return ChatSenderTables(
        contacts: contacts,
        nicknamesByLoweredName: MessageBubbleConfiguration.buildNicknameLookup(from: contacts),
        incomingAvatars: incomingAvatars
      )
    } catch is CancellationError {
      return .empty
    } catch {
      Logger(subsystem: "com.mc1", category: "ChatFirstFramePrimer")
        .warning("Failed to warm incoming avatar JPEG cache: \(error.localizedDescription)")
      return .empty
    }
  }

  func prebakeFirstFrame(
    _ conversation: ChatConversationType,
    envInputs: EnvInputs,
    includePreviewWarming: Bool = true,
    preloadedSenderTables: ChatSenderTables? = nil
  ) async {
    timeline.envInputs = envInputs

    guard let registry = dependencies.registry() else { return }
    let resolved = registry.coordinator(for: conversation.coordinatorID)
    let bound = timeline.bind(
      resolved,
      dataStore: { [weak self] in self?.dependencies.dataStore() },
      senderTables: { [weak self] in self?.senderTables ?? .empty },
      postApply: nil
    )
    guard bound else { return }

    switch conversation {
    case .dm:
      senderTables = .empty
    case let .channel(channel):
      senderTables = if let preloadedSenderTables {
        preloadedSenderTables
      } else {
        await fetchSenderLookupTables(radioID: channel.radioID)
      }
    }

    let outcome = await timeline.open(conversation, populateMode: .replace)

    switch outcome {
    case .loaded:
      await resolved.buildItemsTask?.value
      if includePreviewWarming {
        await prewarmRecentPreviews()
      }
    case .messageNotFound, .cancelled, .unavailable:
      break
    case let .failed(error):
      logger.error("Prime failed for \(String(describing: conversation.coordinatorID)): \(error)")
    }
  }

  // MARK: - Private

  private func configurePrefetcher() {
    guard let linkPreviewCache,
          let dimensionsStore = dependencies.inlineImageDimensionsStore(),
          let prefetchDataStore = dependencies.prefetchDataStore() else {
      prefetcher = nil
      return
    }
    prefetcher = InlineImagePrefetcher(
      imageCache: InlineImageCache.shared,
      linkPreviewCache: linkPreviewCache,
      dimensionsStore: dimensionsStore,
      dataStore: prefetchDataStore
    )
  }

  private func fetchSenderLookupTables(radioID: UUID) async -> ChatSenderTables {
    guard let dataStore = dependencies.dataStore() else { return .empty }
    do {
      let fetchedContacts = try await dataStore.fetchContacts(radioID: radioID)
      try Task.checkCancellation()
      let contactsWithCachedAvatars = fetchedContacts.map { contact in
        guard let cached = IncomingAvatarJPEGStore.data(for: contact.id) else { return contact }
        return contact.with(avatarImageData: cached)
      }
      let incomingAvatars = await incomingAvatarIdentitiesOffMain(from: contactsWithCachedAvatars)
      if Task.isCancelled { return .empty }
      return ChatSenderTables(
        contacts: contactsWithCachedAvatars,
        nicknamesByLoweredName: MessageBubbleConfiguration.buildNicknameLookup(from: contactsWithCachedAvatars),
        incomingAvatars: incomingAvatars
      )
    } catch is CancellationError {
      return .empty
    } catch {
      logger.warning("Failed to load contacts for channel prime: \(error.localizedDescription)")
      return .empty
    }
  }

  func prewarmRecentPreviews() async {
    guard !Task.isCancelled,
          let prefetcher,
          timeline.envInputs.previewsEnabled,
          !timeline.envInputs.isOffline else { return }
    let messages = timeline.messages
    guard !messages.isEmpty else { return }
    let isChannel = switch timeline.conversation {
    case .channel: true
    case .dm, nil: false
    }
    let allowImageProbes = linkPreviewPreferences.shouldAutoResolve(isChannelMessage: isChannel)
    for message in messages.suffix(Self.previewWarmTailLimit) {
      guard !Task.isCancelled else { return }
      let urls = LinkPreviewService.extractAllURLs(in: message.content)
      guard !urls.isEmpty else { continue }
      await prefetcher.prefetch(
        urls: urls,
        isChannelMessage: isChannel,
        allowImageProbes: allowImageProbes
      )
    }
  }
}

@concurrent
private func incomingAvatarIdentitiesOffMain(
  from contacts: [ContactDTO]
) async -> [String: IncomingAvatarIdentity] {
  MessageBubbleConfiguration.incomingAvatarIdentities(from: contacts)
}
