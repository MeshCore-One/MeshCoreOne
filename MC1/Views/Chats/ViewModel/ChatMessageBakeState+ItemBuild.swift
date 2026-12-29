import CoreLocation
import Foundation
import MC1Services
import SwiftUI

extension ChatMessageBakeState {
  // MARK: - Display Flags

  /// Time gap (in seconds) that breaks message grouping for timestamps and sender names.
  nonisolated static let messageGroupingGapSeconds = 300

  /// Unread count above which the "New Messages" divider is shown (strictly greater).
  /// Zero shows the divider for any unread backlog; when the unreads fit on one
  /// screen the open position clamps to the bottom with the divider line visible.
  private static let newMessagesDividerThreshold = 0

  /// Pre-computed display flags for a single message.
  struct DisplayFlags: Sendable {
    let showTimestamp: Bool
    let showDirectionGap: Bool
    let showSenderName: Bool
    let showDayDivider: Bool
    let isClusterEnd: Bool
  }

  /// Channel-incoming only. Nil names break; empty string vs empty string continues.
  nonisolated static func incomingClusterContinues(from earlier: MessageDTO, to later: MessageDTO) -> Bool {
    guard earlier.isChannelMessage, later.isChannelMessage,
          !earlier.isOutgoing, !later.isOutgoing else { return false }
    let timeGap = abs(Int(later.senderDate.timeIntervalSince(earlier.senderDate)))
    guard timeGap <= messageGroupingGapSeconds else { return false }
    guard let currentName = later.senderNodeName,
          let previousName = earlier.senderNodeName else { return false }
    return currentName == previousName
  }

  /// Computes all display flags in a single pass to avoid redundant message lookups.
  nonisolated static func computeDisplayFlags(
    for message: MessageDTO,
    previous: MessageDTO?,
    next: MessageDTO?
  ) -> DisplayFlags {
    let continuesToNext = next.map { incomingClusterContinues(from: message, to: $0) } ?? false
    let isClusterEnd =
      message.isChannelMessage && !message.isOutgoing && !continuesToNext

    guard let previous else {
      return DisplayFlags(
        showTimestamp: true,
        showDirectionGap: false,
        showSenderName: true,
        showDayDivider: true,
        isClusterEnd: isClusterEnd
      )
    }

    // Keys on send time (senderDate), not the sortDate sort key. Under block-at-reconnect
    // a drained batch shares one sortDate, so grouping on it would collapse every in-block
    // divider; send time keeps honest separators inside the block. The fetch's timestamp
    // secondary key orders the block by send time, so headers stay monotonic within it.
    let timeGap = abs(Int(message.senderDate.timeIntervalSince(previous.senderDate)))

    // Keys on senderDate (the value the divider and time marker display) so the boundary
    // matches the times beneath it; a backlog synced in one session shares one receive
    // day but still divides on real send days.
    let dayChanged = !Calendar.current.isDate(message.senderDate, inSameDayAs: previous.senderDate)

    let showTimestamp = timeGap > messageGroupingGapSeconds
    let showDirectionGap = message.direction != previous.direction

    let showSenderName: Bool = if message.contactID != nil {
      // Direct messages never show a sender name; keep true so each row still
      // gets the cluster gap used for new-sender spacing.
      true
    } else if message.isOutgoing {
      // Outgoing channel rows never show a name. Side-switch spacing comes from
      // showDirectionGap instead.
      false
    } else if previous.isOutgoing || timeGap > messageGroupingGapSeconds {
      true
    } else if let currentName = message.senderNodeName, let previousName = previous.senderNodeName {
      currentName != previousName
    } else {
      // No senderNodeName available on either side; show the name to be safe.
      true
    }

    return DisplayFlags(
      showTimestamp: showTimestamp,
      showDirectionGap: showDirectionGap,
      showSenderName: showSenderName,
      showDayDivider: dayChanged,
      isClusterEnd: isClusterEnd
    )
  }

  // MARK: - Item Build

  struct FormattedTextEntry: Sendable {
    let text: AttributedString
    let latitude: Double?
    let longitude: Double?
    let firstURL: URL?

    init(text: AttributedString, mapCoordinate: CLLocationCoordinate2D?, firstURL: URL?) {
      self.text = text
      latitude = mapCoordinate?.latitude
      longitude = mapCoordinate?.longitude
      self.firstURL = firstURL
    }

    var mapCoordinate: CLLocationCoordinate2D? {
      guard let latitude, let longitude else { return nil }
      return CLLocationCoordinate2D(latitude: latitude, longitude: longitude)
    }

    var tuple: (text: AttributedString, mapCoordinate: CLLocationCoordinate2D?, firstURL: URL?) {
      (text: text, mapCoordinate: mapCoordinate, firstURL: firstURL)
    }
  }

  struct MCOImageEntry: Sendable {
    let content: MessageContent
    let image: MCOImageContent?
  }

  struct MeshSeqEntry: Sendable {
    let content: MessageContent
    let parsed: ParsedMeshSeqMessage?
  }

  struct BakeSnapshot: Sendable {
    let messages: [MessageDTO]
    let envInputs: EnvInputs
    let formattingStyle: MessageFormattingStyle
    let senderTables: ChatSenderTables
    let dividerMessageID: UUID?
    let resolvedMapRequests: Set<MapSnapshotRequest>
    let dimensionsStore: InlineImageDimensionsStore?
    let imageURLsServingPages: Set<String>
    let formattedTextCache: [UUID: FormattedTextEntry]
    let mcoImageCache: [UUID: MCOImageEntry]
    let meshSeqParseCache: [UUID: MeshSeqEntry]
    let cachedURLs: [UUID: URL?]
    let detectedLanguages: [UUID: DetectedLanguage]
    let translationPhases: [UUID: MessageTranslationChrome.Phase]
    let previewStates: [UUID: PreviewLoadState]
    let loadedPreviews: [UUID: LinkPreviewDataDTO]
    let hasInlineImageRef: Set<UUID>
    let hasPreviewImageRef: Set<UUID>
    let hasPreviewIconRef: Set<UUID>
    let imageIsGIF: [UUID: Bool]
    let mediaDecoders: MessageMediaDecoders
  }

  struct BakeOutput: Sendable {
    let items: [MessageItem]
    let itemIndexByID: [UUID: Int]
    let dividerMessageID: UUID?
    let newFormattedTexts: [(UUID, FormattedTextEntry)]
    let newMCOImages: [(UUID, MCOImageEntry)]
    let newMeshSeqParses: [(UUID, MeshSeqEntry)]
    let newCachedURLs: [(UUID, URL?)]
    let newDetectedLanguages: [(UUID, DetectedLanguage)]
    let rehydratedImages: [(UUID, CachedDecodedImage)]
    let rehydratedPreviews: [(UUID, CachedDecodedPreview)]
    let mapPreviewRequestIndex: [MapSnapshotRequest: Set<UUID>]
  }

  private struct RowCacheInputs {
    let mcoImage: MCOImageEntry?
    let meshSeq: MeshSeqEntry?
    let formattedText: FormattedTextEntry?
    let cachedURL: URL??
    let detectedLanguage: DetectedLanguage?
    let previewState: PreviewLoadState?
    let loadedPreview: LinkPreviewDataDTO?
    let hasInlineImageRef: Bool
    let hasPreviewImageRef: Bool
    let hasPreviewIconRef: Bool
    let imageIsGIF: Bool
  }

  private struct PreparedRow {
    let mcoImage: MCOImageContent?
    let newMCOImage: MCOImageEntry?
    let seqParse: ParsedMeshSeqMessage?
    let newMeshSeqParse: MeshSeqEntry?
    let effectiveProse: String
    let formatted: FormattedTextEntry
    let newFormattedText: FormattedTextEntry?
    let cachedURL: URL?
    let didComputeCachedURL: Bool
    let rehydratedImage: CachedDecodedImage?
    let rehydratedPreview: CachedDecodedPreview?
    let previewState: PreviewLoadState
    let loadedPreview: LinkPreviewDataDTO?
    let hasInlineImageRef: Bool
    let hasPreviewImageRef: Bool
    let hasPreviewIconRef: Bool
    let imageIsGIF: Bool
    let detectedLanguage: DetectedLanguage?
    let newDetectedLanguage: DetectedLanguage?
  }

  private struct RowBakeContext {
    let message: MessageDTO
    let previous: MessageDTO?
    let next: MessageDTO?
    let envInputs: EnvInputs
    let senderTables: ChatSenderTables
    let dividerMessageID: UUID?
    let dimensionsStore: InlineImageDimensionsStore?
    let imageURLsServingPages: Set<String>
    let prepared: PreparedRow
    let translationPhase: MessageTranslationChrome.Phase?
    let isMapRequestResolved: (MapSnapshotRequest) -> Bool
  }

  private nonisolated static func prepareRow(
    for message: MessageDTO,
    envInputs: EnvInputs,
    formattingStyle: @autoclosure () -> MessageFormattingStyle,
    cached: RowCacheInputs,
    decoders: MessageMediaDecoders
  ) -> PreparedRow {
    let mcoImage: MCOImageContent?
    let newMCOImage: MCOImageEntry?
    let seqParse: ParsedMeshSeqMessage?
    let newMeshSeqParse: MeshSeqEntry?
    let rawTextForProse: String

    switch message.content {
    case let .mcoImageBytes(bytes):
      if let existing = cached.mcoImage, existing.content == message.content {
        mcoImage = existing.image
        newMCOImage = nil
      } else {
        let decoded = decoders.decodeMCOImageBytes(bytes)
        mcoImage = decoded
        newMCOImage = MCOImageEntry(content: message.content, image: decoded)
      }
      seqParse = nil
      newMeshSeqParse = nil
      rawTextForProse = ""

    case let .meshSeqBytes(bytes):
      mcoImage = nil
      newMCOImage = nil
      if let existing = cached.meshSeq, existing.content == message.content {
        seqParse = existing.parsed
        newMeshSeqParse = nil
      } else {
        let parsed = decoders.parseMeshSeqBytes(bytes)
        seqParse = parsed
        newMeshSeqParse = MeshSeqEntry(content: message.content, parsed: parsed)
      }
      rawTextForProse = message.text

    case let .text(text, hasInlineMedia):
      rawTextForProse = text
      if hasInlineMedia {
        if let existing = cached.mcoImage, existing.content == message.content {
          mcoImage = existing.image
          newMCOImage = nil
        } else {
          let decoded = decoders.decodeMCOImageText(text)
          mcoImage = decoded
          newMCOImage = MCOImageEntry(content: message.content, image: decoded)
        }
        if mcoImage != nil {
          seqParse = nil
          newMeshSeqParse = nil
        } else if let existing = cached.meshSeq, existing.content == message.content {
          seqParse = existing.parsed
          newMeshSeqParse = nil
        } else {
          let parsed = decoders.parseMeshSeqText(text)
          seqParse = parsed
          newMeshSeqParse = MeshSeqEntry(content: message.content, parsed: parsed)
        }
      } else {
        mcoImage = nil
        newMCOImage = nil
        seqParse = nil
        newMeshSeqParse = nil
      }
    }

    let isMCOImage = mcoImage != nil
    let isPureMeshSeq = seqParse?.isPureSequenceMessage ?? false
    let isRichStructuredPayload = isMCOImage || isPureMeshSeq
    let effectiveProse = isMCOImage ? "" : (seqParse?.proseText ?? rawTextForProse)

    let formatted: FormattedTextEntry
    let newFormattedText: FormattedTextEntry?
    if isRichStructuredPayload {
      let empty = FormattedTextEntry(text: AttributedString(), mapCoordinate: nil, firstURL: nil)
      formatted = empty
      newFormattedText = cached.formattedText == nil ? empty : nil
    } else if let existingFormattedText = cached.formattedText {
      formatted = existingFormattedText
      newFormattedText = nil
    } else {
      let built = MessageText.buildFormattedText(
        text: effectiveProse,
        isOutgoing: message.isOutgoing,
        style: formattingStyle(),
        stripMeshSeqTokens: false
      )
      let entry = FormattedTextEntry(
        text: built.text,
        mapCoordinate: built.mapCoordinate,
        firstURL: built.firstURL
      )
      formatted = entry
      newFormattedText = entry
    }

    let cachedURL: URL?
    let didComputeCachedURL: Bool
    if let existingCachedURL = cached.cachedURL {
      cachedURL = existingCachedURL
      didComputeCachedURL = false
    } else if !isRichStructuredPayload {
      cachedURL = LinkPreviewService.extractGiphyGIFURL(from: effectiveProse) ?? formatted.firstURL
      didComputeCachedURL = true
    } else {
      cachedURL = nil
      didComputeCachedURL = false
    }

    var previewState = cached.previewState
    var loadedPreview = cached.loadedPreview
    var hasInlineImageRef = cached.hasInlineImageRef
    var hasPreviewImageRef = cached.hasPreviewImageRef
    var hasPreviewIconRef = cached.hasPreviewIconRef
    var isGIF = cached.imageIsGIF
    var rehydratedImage: CachedDecodedImage?
    var rehydratedPreview: CachedDecodedPreview?

    if !isRichStructuredPayload, let detectedURL = cachedURL {
      if envInputs.previewsEnabled,
         ImageURLClassifier.isImageURL(detectedURL),
         previewState == nil || previewState == .idle || previewState == .disabled {
        let directURL = ImageURLClassifier.directImageURL(for: detectedURL)
        if let cachedImage = InlineImageCache.shared.decoded(for: directURL) {
          rehydratedImage = cachedImage
          previewState = .loaded
          hasInlineImageRef = true
          isGIF = cachedImage.isGIF
        }
      }
      if previewState == nil || previewState == .idle,
         let cachedPreview = DecodedPreviewCache.shared.decoded(for: detectedURL) {
        rehydratedPreview = cachedPreview
        previewState = .loaded
        loadedPreview = cachedPreview.dto
        hasPreviewImageRef = cachedPreview.hero != nil
        hasPreviewIconRef = cachedPreview.icon != nil
      }
    }

    let detectedLanguage: DetectedLanguage?
    let newDetectedLanguage: DetectedLanguage?
    if let existingDetectedLanguage = cached.detectedLanguage {
      detectedLanguage = existingDetectedLanguage
      newDetectedLanguage = nil
    } else if envInputs.translationOffersEnabled, !isRichStructuredPayload, !message.isOutgoing {
      let detected = MessageLanguageDetector.dominantLanguage(for: effectiveProse)
      detectedLanguage = detected
      newDetectedLanguage = detected
    } else {
      detectedLanguage = nil
      newDetectedLanguage = nil
    }

    return PreparedRow(
      mcoImage: mcoImage,
      newMCOImage: newMCOImage,
      seqParse: seqParse,
      newMeshSeqParse: newMeshSeqParse,
      effectiveProse: effectiveProse,
      formatted: formatted,
      newFormattedText: newFormattedText,
      cachedURL: cachedURL,
      didComputeCachedURL: didComputeCachedURL,
      rehydratedImage: rehydratedImage,
      rehydratedPreview: rehydratedPreview,
      previewState: previewState ?? .idle,
      loadedPreview: loadedPreview,
      hasInlineImageRef: hasInlineImageRef,
      hasPreviewImageRef: hasPreviewImageRef,
      hasPreviewIconRef: hasPreviewIconRef,
      imageIsGIF: isGIF,
      detectedLanguage: detectedLanguage,
      newDetectedLanguage: newDetectedLanguage
    )
  }

  private nonisolated static func assembleBuildInputs(
    _ context: RowBakeContext
  ) -> (inputs: MessageBuildInputs, mapRequest: MapSnapshotRequest?) {
    let message = context.message
    let envInputs = context.envInputs
    let prepared = context.prepared
    let flags = computeDisplayFlags(for: message, previous: context.previous, next: context.next)
    let isInlineImageURL = prepared.cachedURL.map {
      routesToInlineImage($0, servingPages: context.imageURLsServingPages)
    } ?? false
    let inlineImageAspect: Double? = if isInlineImageURL, let url = prepared.cachedURL, let store = context.dimensionsStore {
      store.aspect(for: ImageURLClassifier.directImageURL(for: url)) ?? store.aspect(for: url)
    } else {
      nil
    }
    let previewHeroAspect: Double? = if !isInlineImageURL, let url = prepared.cachedURL, let store = context.dimensionsStore {
      store.aspect(for: url)
    } else {
      nil
    }

    var mapRequest: MapSnapshotRequest?
    var isMapPreviewReady = false
    if envInputs.showMapPreviews, let latitude = prepared.formatted.latitude, let longitude = prepared.formatted.longitude {
      let request = MapSnapshotRequest(
        latitude: latitude,
        longitude: longitude,
        isDark: envInputs.mapBasemapIsDark,
        isOffline: envInputs.isOffline
      )
      mapRequest = request
      isMapPreviewReady = context.isMapRequestResolved(request)
    }

    let translation: MessageTranslationChrome? = if message.isOutgoing || !envInputs.translationOffersEnabled {
      nil
    } else {
      MessageTranslationChrome.resolved(
        detected: prepared.detectedLanguage,
        phase: context.translationPhase,
        preferredLanguageCode: envInputs.preferredLanguageCode,
        text: prepared.effectiveProse
      )
    }
    let senderResolution = senderResolutionFor(message, senderTables: context.senderTables)
    let incomingAvatar: IncomingAvatarIdentity? = if flags.isClusterEnd {
      IncomingAvatarIdentity.resolve(
        senderNodeName: message.senderNodeName,
        displayName: senderResolution.displayName,
        table: context.senderTables.incomingAvatars
      )
    } else {
      nil
    }

    let inputs = MessageBuildInputs(
      messageID: message.id,
      previewState: prepared.previewState,
      loadedPreview: prepared.loadedPreview,
      cachedURL: prepared.cachedURL,
      isInlineImageURL: isInlineImageURL,
      hasInlineImageRef: prepared.hasInlineImageRef,
      hasPreviewImageRef: prepared.hasPreviewImageRef,
      hasPreviewIconRef: prepared.hasPreviewIconRef,
      imageIsGIF: prepared.imageIsGIF,
      inlineImageAspect: inlineImageAspect,
      previewHeroAspect: previewHeroAspect,
      mapPreviewLatitude: prepared.formatted.latitude,
      mapPreviewLongitude: prepared.formatted.longitude,
      isMapPreviewReady: isMapPreviewReady,
      formattedText: prepared.formatted.text,
      baseColor: message.isOutgoing ? .outgoing : .incoming,
      formattedPath: (envInputs.showIncomingPath && !message.isOutgoing)
        ? MessagePathFormatter.format(message)
        : nil,
      senderResolution: senderResolution,
      showTimestamp: flags.showTimestamp,
      showDirectionGap: flags.showDirectionGap,
      showSenderName: flags.showSenderName,
      showNewMessagesDivider: message.id == context.dividerMessageID,
      showDayDivider: flags.showDayDivider,
      incomingAvatar: incomingAvatar,
      translation: translation,
      parsedMeshSeq: prepared.seqParse,
      mcoImage: prepared.mcoImage
    )
    return (inputs, mapRequest)
  }

  func makeBuildInputs(
    for message: MessageDTO,
    previous: MessageDTO?,
    next: MessageDTO?,
    envInputs: EnvInputs,
    senderTables: ChatSenderTables,
    formattingStyle: MessageFormattingStyle? = nil
  ) -> MessageBuildInputs {
    let id = message.id
    let prepared = Self.prepareRow(
      for: message,
      envInputs: envInputs,
      formattingStyle: formattingStyle ?? MessageFormattingStyle(envInputs: envInputs),
      cached: RowCacheInputs(
        mcoImage: mcoImageCache[id].map { MCOImageEntry(content: $0.content, image: $0.image) },
        meshSeq: meshSeqParseCache[id].map { MeshSeqEntry(content: $0.content, parsed: $0.parsed) },
        formattedText: formattedTextCache[id].map {
          FormattedTextEntry(text: $0.text, mapCoordinate: $0.mapCoordinate, firstURL: $0.firstURL)
        },
        cachedURL: cachedURLs[id],
        detectedLanguage: detectedLanguages[id],
        previewState: previewStates[id],
        loadedPreview: loadedPreviews[id],
        hasInlineImageRef: decodedImages[id] != nil,
        hasPreviewImageRef: decodedPreviewAssets[id]?.image != nil,
        hasPreviewIconRef: decodedPreviewAssets[id]?.icon != nil,
        imageIsGIF: imageIsGIF[id] ?? false
      ),
      decoders: mediaDecoders
    )

    if let entry = prepared.newMCOImage {
      mcoImageCache[id] = (content: entry.content, image: entry.image)
    }
    if let entry = prepared.newMeshSeqParse {
      meshSeqParseCache[id] = (content: entry.content, parsed: entry.parsed)
    }
    if let entry = prepared.newFormattedText {
      formattedTextCache[id] = entry.tuple
    }
    if prepared.didComputeCachedURL {
      cachedURLs[id] = prepared.cachedURL
    }
    if let rehydratedImage = prepared.rehydratedImage {
      applyDecodedImage(rehydratedImage, for: id)
    }
    if let rehydratedPreview = prepared.rehydratedPreview {
      applyDecodedPreview(rehydratedPreview, for: id)
    }
    if let language = prepared.newDetectedLanguage {
      detectedLanguages[id] = language
    }

    let assembled = Self.assembleBuildInputs(RowBakeContext(
      message: message,
      previous: previous,
      next: next,
      envInputs: envInputs,
      senderTables: senderTables,
      dividerMessageID: newMessagesDividerMessageID,
      dimensionsStore: inlineImageDimensionsStore,
      imageURLsServingPages: imageURLsServingPages,
      prepared: prepared,
      translationPhase: translationPhases[id],
      isMapRequestResolved: { MapSnapshotStore.shared.isResolved($0) }
    ))
    if let request = assembled.mapRequest {
      mapPreviewRequestIndex[request, default: []].insert(id)
    }
    return assembled.inputs
  }

  func applyDecodedPreview(_ cached: CachedDecodedPreview, for messageID: UUID) {
    loadedPreviews[messageID] = cached.dto
    decodedPreviewAssets[messageID] = DecodedPreviewAssets(image: cached.hero, icon: cached.icon)
    previewStates[messageID] = .loaded
  }

  func applyDecodedImage(_ cached: CachedDecodedImage, for messageID: UUID) {
    decodedImages[messageID] = cached.image
    imageIsGIF[messageID] = cached.isGIF
    if let data = cached.data {
      loadedImageData.setObject(data as NSData, forKey: messageID as NSUUID, cost: data.count)
    }
    previewStates[messageID] = .loaded
  }

  func routesToInlineImage(_ url: URL) -> Bool {
    Self.routesToInlineImage(url, servingPages: imageURLsServingPages)
  }

  nonisolated static func routesToInlineImage(_ url: URL, servingPages: Set<String>) -> Bool {
    guard ImageURLClassifier.isImageURL(url),
          !servingPages.contains(url.absoluteString) else { return false }
    return !InlineImageCache.shared.servesHTMLPage(ImageURLClassifier.directImageURL(for: url))
  }

  func senderResolutionFor(
    _ message: MessageDTO,
    senderTables: ChatSenderTables
  ) -> NodeNameResolution {
    Self.senderResolutionFor(message, senderTables: senderTables)
  }

  /// Dispatch is keyed on `message.channelID` rather than a conversation
  /// context flag so early rebuilds never mis-route channel rows to DMs.
  nonisolated static func senderResolutionFor(
    _ message: MessageDTO,
    senderTables: ChatSenderTables
  ) -> NodeNameResolution {
    if message.channelID != nil {
      return MessageBubbleConfiguration.resolveSenderName(
        for: message,
        contacts: senderTables.contacts,
        nicknamesByLoweredName: senderTables.nicknamesByLoweredName
      )
    }
    return NodeNameResolution(
      displayName: L10n.Chats.Chats.Message.Sender.unknown,
      matchKind: .unresolved
    )
  }

  // MARK: - Divider

  /// Computes the divider message ID from a fetched (unfiltered) message array.
  /// Must be called before filtering. Sets `dividerComputed = true`.
  ///
  /// Positional: the divider sits `unreadCount` rows from the end. This relies on unread
  /// messages occupying the array tail, which block-at-reconnect upholds — every unread row
  /// (live or drained) takes a sortDate at or after its receive/drain time, later than any
  /// already-read row, so unread always sorts to the tail. Do not switch this to a
  /// `first(where: { !$0.isRead })` scan: per-message `isRead` is not maintained on chat open
  /// (only the unread counter is cleared), so the scan would land on the first row of the page.
  ///
  /// The boundary row may be a sent outgoing reaction that `filterOutgoingReactionMessages`
  /// drops before the items are built; the divider id must survive that filter, so advance
  /// past any hidden row to the next visible one (toward newer), which renders at the same
  /// visual position.
  func computeDividerPosition(from messages: [MessageDTO], unreadCount: Int) {
    guard !dividerComputed, unreadCount > Self.newMessagesDividerThreshold else { return }
    let dividerIndex = max(0, messages.count - unreadCount)
    if dividerIndex < messages.count {
      newMessagesDividerMessageID = messages[dividerIndex].id
    }
    dividerComputed = true
  }

  // MARK: - Unified Off-Main Bake

  func makeBakeSnapshot(
    messages: [MessageDTO],
    envInputs: EnvInputs,
    senderTables: ChatSenderTables
  ) -> BakeSnapshot {
    let formattedSnapshot = formattedTextCache.mapValues {
      FormattedTextEntry(text: $0.text, mapCoordinate: $0.mapCoordinate, firstURL: $0.firstURL)
    }
    let mcoImageSnapshot = mcoImageCache.mapValues {
      MCOImageEntry(content: $0.content, image: $0.image)
    }
    let meshSeqSnapshot = meshSeqParseCache.mapValues {
      MeshSeqEntry(content: $0.content, parsed: $0.parsed)
    }
    var previewImageRefs = Set<UUID>()
    var previewIconRefs = Set<UUID>()
    for (id, assets) in decodedPreviewAssets {
      if assets.image != nil { previewImageRefs.insert(id) }
      if assets.icon != nil { previewIconRefs.insert(id) }
    }
    return BakeSnapshot(
      messages: messages,
      envInputs: envInputs,
      formattingStyle: MessageFormattingStyle(envInputs: envInputs),
      senderTables: senderTables,
      dividerMessageID: newMessagesDividerMessageID,
      resolvedMapRequests: envInputs.showMapPreviews ? MapSnapshotStore.shared.resolvedKeys : [],
      dimensionsStore: inlineImageDimensionsStore,
      imageURLsServingPages: imageURLsServingPages,
      formattedTextCache: formattedSnapshot,
      mcoImageCache: mcoImageSnapshot,
      meshSeqParseCache: meshSeqSnapshot,
      cachedURLs: cachedURLs,
      detectedLanguages: detectedLanguages,
      translationPhases: translationPhases,
      previewStates: previewStates,
      loadedPreviews: loadedPreviews,
      hasInlineImageRef: Set(decodedImages.keys),
      hasPreviewImageRef: previewImageRefs,
      hasPreviewIconRef: previewIconRefs,
      imageIsGIF: imageIsGIF,
      mediaDecoders: mediaDecoders
    )
  }

  /// Single cancellable off-main Bake pass combining MCOimg/MeshSeq decoding,
  /// text formatting, URL extraction, wait-free decoded-cache rehydration,
  /// language detection, and `MessageItem` construction with Anchor metadata.
  @concurrent
  nonisolated static func performBakeOffMain(_ snapshot: BakeSnapshot) async -> BakeOutput? {
    let messages = snapshot.messages
    let envInputs = snapshot.envInputs
    let style = snapshot.formattingStyle

    var items: [MessageItem] = []
    items.reserveCapacity(messages.count)
    var newFormattedTexts: [(UUID, FormattedTextEntry)] = []
    var newMCOImages: [(UUID, MCOImageEntry)] = []
    var newMeshSeqParses: [(UUID, MeshSeqEntry)] = []
    var newCachedURLs: [(UUID, URL?)] = []
    var newDetectedLanguages: [(UUID, DetectedLanguage)] = []
    var rehydratedImages: [(UUID, CachedDecodedImage)] = []
    var rehydratedPreviews: [(UUID, CachedDecodedPreview)] = []
    var mapPreviewRequestIndex: [MapSnapshotRequest: Set<UUID>] = [:]

    for (index, message) in messages.enumerated() {
      if Task.isCancelled { return nil }

      let id = message.id
      let prepared = Self.prepareRow(
        for: message,
        envInputs: envInputs,
        formattingStyle: style,
        cached: RowCacheInputs(
          mcoImage: snapshot.mcoImageCache[id],
          meshSeq: snapshot.meshSeqParseCache[id],
          formattedText: snapshot.formattedTextCache[id],
          cachedURL: snapshot.cachedURLs[id],
          detectedLanguage: snapshot.detectedLanguages[id],
          previewState: snapshot.previewStates[id],
          loadedPreview: snapshot.loadedPreviews[id],
          hasInlineImageRef: snapshot.hasInlineImageRef.contains(id),
          hasPreviewImageRef: snapshot.hasPreviewImageRef.contains(id),
          hasPreviewIconRef: snapshot.hasPreviewIconRef.contains(id),
          imageIsGIF: snapshot.imageIsGIF[id] ?? false
        ),
        decoders: snapshot.mediaDecoders
      )

      if let entry = prepared.newMCOImage {
        newMCOImages.append((id, entry))
      }
      if let entry = prepared.newMeshSeqParse {
        newMeshSeqParses.append((id, entry))
      }
      if let entry = prepared.newFormattedText {
        newFormattedTexts.append((id, entry))
      }
      if prepared.didComputeCachedURL {
        newCachedURLs.append((id, prepared.cachedURL))
      }
      if let cachedImage = prepared.rehydratedImage {
        rehydratedImages.append((id, cachedImage))
      }
      if let cachedPreview = prepared.rehydratedPreview {
        rehydratedPreviews.append((id, cachedPreview))
      }
      if let detected = prepared.newDetectedLanguage {
        newDetectedLanguages.append((id, detected))
      }

      let previous: MessageDTO? = index > 0 ? messages[index - 1] : nil
      let next: MessageDTO? = index + 1 < messages.count ? messages[index + 1] : nil
      let assembled = Self.assembleBuildInputs(RowBakeContext(
        message: message,
        previous: previous,
        next: next,
        envInputs: envInputs,
        senderTables: snapshot.senderTables,
        dividerMessageID: snapshot.dividerMessageID,
        dimensionsStore: snapshot.dimensionsStore,
        imageURLsServingPages: snapshot.imageURLsServingPages,
        prepared: prepared,
        translationPhase: snapshot.translationPhases[id],
        isMapRequestResolved: { snapshot.resolvedMapRequests.contains($0) }
      ))
      if let request = assembled.mapRequest {
        mapPreviewRequestIndex[request, default: []].insert(id)
      }
      items.append(MessageFragmentBuilder.makeItem(for: message, inputs: assembled.inputs, envInputs: envInputs))
    }

    if Task.isCancelled { return nil }
    return BakeOutput(
      items: items,
      itemIndexByID: items.indexByID(),
      dividerMessageID: snapshot.dividerMessageID,
      newFormattedTexts: newFormattedTexts,
      newMCOImages: newMCOImages,
      newMeshSeqParses: newMeshSeqParses,
      newCachedURLs: newCachedURLs,
      newDetectedLanguages: newDetectedLanguages,
      rehydratedImages: rehydratedImages,
      rehydratedPreviews: rehydratedPreviews,
      mapPreviewRequestIndex: mapPreviewRequestIndex
    )
  }

  /// Commits off-main bake deltas into the shared cache and prunes stale entries.
  func applyBakeOutput(_ output: BakeOutput, liveMessages: [MessageDTO]) {
    for (id, entry) in output.newMCOImages {
      mcoImageCache[id] = (content: entry.content, image: entry.image)
    }
    for (id, entry) in output.newMeshSeqParses {
      meshSeqParseCache[id] = (content: entry.content, parsed: entry.parsed)
    }
    for (id, entry) in output.newFormattedTexts where formattedTextCache[id] == nil {
      formattedTextCache[id] = entry.tuple
    }
    for (id, url) in output.newCachedURLs where cachedURLs[id] == nil {
      cachedURLs[id] = url
    }
    for (id, language) in output.newDetectedLanguages where detectedLanguages[id] == nil {
      detectedLanguages[id] = language
    }
    for (id, cachedImage) in output.rehydratedImages {
      let existingState = previewStates[id]
      if existingState == nil || existingState == .idle || existingState == .disabled {
        applyDecodedImage(cachedImage, for: id)
      }
    }
    for (id, cachedPreview) in output.rehydratedPreviews {
      let existingState = previewStates[id]
      if existingState == nil || existingState == .idle {
        applyDecodedPreview(cachedPreview, for: id)
      }
    }
    mapPreviewRequestIndex = output.mapPreviewRequestIndex

    if formattedTextCache.count > liveMessages.count
      || mcoImageCache.count > liveMessages.count
      || meshSeqParseCache.count > liveMessages.count {
      let liveIDs = Set(liveMessages.map(\.id))
      formattedTextCache = formattedTextCache.filter { liveIDs.contains($0.key) }
      mcoImageCache = mcoImageCache.filter { liveIDs.contains($0.key) }
      meshSeqParseCache = meshSeqParseCache.filter { liveIDs.contains($0.key) }
    }
  }

  /// Schedules a single `@concurrent` Bake pass on `coordinator`, fenced by
  /// `coordinator.renderStateID` and owner identity.
  func scheduleBake(
    messages: [MessageDTO],
    on coordinator: ChatCoordinator,
    owner: AnyObject,
    priority: TaskPriority,
    envInputs: EnvInputs,
    senderTables: ChatSenderTables,
    postApply: (@MainActor () -> Void)?
  ) {
    let snapshot = makeBakeSnapshot(
      messages: messages,
      envInputs: envInputs,
      senderTables: senderTables
    )
    coordinator.scheduleBake(
      owner: owner,
      priority: priority,
      work: { await Self.performBakeOffMain(snapshot) },
      apply: { [weak self, weak coordinator] output in
        guard let self, let coordinator else { return .empty }
        self.applyBakeOutput(output, liveMessages: coordinator.messages)
        return coordinator.renderState.with(
          items: output.items,
          itemIndexByID: output.itemIndexByID
        )
      },
      postApply: postApply
    )
  }
}
