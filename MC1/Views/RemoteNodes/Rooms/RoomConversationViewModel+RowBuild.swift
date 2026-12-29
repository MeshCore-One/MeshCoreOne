import Foundation
import MC1Services

extension RoomConversationViewModel {
  /// Time gap (in seconds) that breaks message grouping for timestamps.
  static let messageGroupingGapSeconds = 300

  func applyFormattingStyle(_ style: MessageFormattingStyle) {
    guard formattingStyle != style else { return }
    formattingStyle = style
    formattedProseCache.removeAll()
    refreshTiledRows()
  }

  private struct RoomMediaPrebakeResult: Sendable {
    let mcoImages: [(UUID, String, MCOImageContent?)]
    let meshSeqs: [(UUID, String, ParsedMeshSeqMessage?)]
  }

  func isInlineMediaPrebaked(for message: RoomMessageDTO) -> Bool {
    guard message.hasInlineMedia else { return true }
    return mcoImageCache[message.id]?.text == message.text
      && meshSeqCache[message.id]?.text == message.text
  }

  private func pendingInlineMedia(in targetMessages: [RoomMessageDTO]) -> [(id: UUID, text: String)] {
    targetMessages.compactMap { message in
      guard message.hasInlineMedia, !isInlineMediaPrebaked(for: message) else { return nil }
      return (id: message.id, text: message.text)
    }
  }

  func prebakeInlineMediaIfNeeded(for targetMessages: [RoomMessageDTO]) async {
    let pending = pendingInlineMedia(in: targetMessages)
    guard !pending.isEmpty else { return }
    let decoders = mediaDecoders
    guard let result = await Self.prebakeMediaOffMain(pendingMessages: pending, decoders: decoders) else {
      return
    }
    commitPrebakedMedia(result)
  }

  func scheduleMediaPrebakeIfNeeded() {
    let pending = pendingInlineMedia(in: messages)
    guard !pending.isEmpty else { return }
    mediaPrebakeTask?.cancel()
    mediaPrebakeGeneration &+= 1
    let generation = mediaPrebakeGeneration
    let decoders = mediaDecoders
    mediaPrebakeTask = Task { @MainActor [weak self] in
      guard let result = await Self.prebakeMediaOffMain(pendingMessages: pending, decoders: decoders) else {
        return
      }
      guard let self, !Task.isCancelled, mediaPrebakeGeneration == generation else { return }
      commitPrebakedMedia(result)
      refreshTiledRows()
    }
  }

  private func commitPrebakedMedia(_ result: RoomMediaPrebakeResult) {
    for (id, text, content) in result.mcoImages {
      mcoImageCache[id] = (text: text, content: content)
    }
    for (id, text, parsed) in result.meshSeqs {
      meshSeqCache[id] = (text: text, parsed: parsed)
    }
  }

  @concurrent
  private nonisolated static func prebakeMediaOffMain(
    pendingMessages: [(id: UUID, text: String)],
    decoders: MessageMediaDecoders
  ) async -> RoomMediaPrebakeResult? {
    var mcoImages: [(UUID, String, MCOImageContent?)] = []
    var meshSeqs: [(UUID, String, ParsedMeshSeqMessage?)] = []
    mcoImages.reserveCapacity(pendingMessages.count)
    meshSeqs.reserveCapacity(pendingMessages.count)
    for item in pendingMessages {
      if Task.isCancelled { return nil }
      let mcoImage = decoders.decodeMCOImageText(item.text)
      mcoImages.append((item.id, item.text, mcoImage))
      if mcoImage == nil {
        let parsed = decoders.parseMeshSeqText(item.text)
        meshSeqs.append((item.id, item.text, parsed))
      } else {
        meshSeqs.append((item.id, item.text, nil))
      }
    }
    if Task.isCancelled { return nil }
    return RoomMediaPrebakeResult(mcoImages: mcoImages, meshSeqs: meshSeqs)
  }

  func cachedParsedMeshSeqByID() -> [UUID: ParsedMeshSeqMessage] {
    var result: [UUID: ParsedMeshSeqMessage] = [:]
    let liveIDs = Set(messages.map(\.id))
    if mcoImageCache.count > liveIDs.count {
      mcoImageCache = mcoImageCache.filter { liveIDs.contains($0.key) }
    }
    if meshSeqCache.count > liveIDs.count {
      meshSeqCache = meshSeqCache.filter { liveIDs.contains($0.key) }
    }
    if formattedProseCache.count > liveIDs.count {
      formattedProseCache = formattedProseCache.filter { liveIDs.contains($0.key) }
    }
    for message in messages where message.hasInlineMedia {
      if let cached = meshSeqCache[message.id], cached.text == message.text, let parsed = cached.parsed {
        result[message.id] = parsed
      }
    }
    return result
  }

  func cachedFormattedProse(
    for message: RoomMessageDTO,
    proseText: String,
    isPureSequence: Bool
  ) -> AttributedString? {
    guard !isPureSequence, !proseText.isEmpty, let style = formattingStyle else { return nil }
    if let cached = formattedProseCache[message.id],
       cached.prose == proseText,
       cached.isFromSelf == message.isFromSelf {
      return cached.attributed
    }
    let attributed = MessageText.buildFormattedText(
      text: proseText,
      isOutgoing: message.isFromSelf,
      style: style,
      stripMeshSeqTokens: false
    ).text
    formattedProseCache[message.id] = (
      prose: proseText,
      isFromSelf: message.isFromSelf,
      attributed: attributed
    )
    return attributed
  }

  // MARK: - Timestamp Helpers

  /// Determines if a timestamp should be shown for a message at the given index.
  /// Shows timestamp for first message or when there's a gap > 5 minutes.
  static func shouldShowTimestamp(at index: Int, in messages: [RoomMessageDTO]) -> Bool {
    guard index > 0 else { return true }

    let currentMessage = messages[index]
    let previousMessage = messages[index - 1]

    let gap = abs(Int(currentMessage.timestamp) - Int(previousMessage.timestamp))
    return gap > messageGroupingGapSeconds
  }

  /// Incoming rooms cluster on `authorKeyPrefix` plus `messageGroupingGapSeconds`.
  /// Display-name matches do not merge prefixes.
  static func incomingClusterContinues(from earlier: RoomMessageDTO, to later: RoomMessageDTO) -> Bool {
    guard !earlier.isFromSelf, !later.isFromSelf else { return false }
    let gap = abs(Int(later.timestamp) - Int(earlier.timestamp))
    guard gap <= messageGroupingGapSeconds else { return false }
    return earlier.authorKeyPrefix == later.authorKeyPrefix
  }

  /// Name on cluster-start, avatar on cluster-end.
  static func incomingBookends(in messages: [RoomMessageDTO]) -> (nameIDs: Set<UUID>, avatarIDs: Set<UUID>) {
    var nameIDs: Set<UUID> = []
    var avatarIDs: Set<UUID> = []
    for (index, message) in messages.enumerated() {
      guard !message.isFromSelf else { continue }
      let previous = index > 0 ? messages[index - 1] : nil
      let next = index + 1 < messages.count ? messages[index + 1] : nil
      let continuesFromPrevious = previous.map { incomingClusterContinues(from: $0, to: message) } ?? false
      let continuesToNext = next.map { incomingClusterContinues(from: message, to: $0) } ?? false
      if !continuesFromPrevious { nameIDs.insert(message.id) }
      if !continuesToNext { avatarIDs.insert(message.id) }
    }
    return (nameIDs, avatarIDs)
  }

  func cachedMCOImageByID() -> [UUID: MCOImageContent] {
    var result: [UUID: MCOImageContent] = [:]
    for message in messages where message.hasInlineMedia {
      if let cached = mcoImageCache[message.id], cached.text == message.text, let content = cached.content {
        result[message.id] = content
      }
    }
    return result
  }

  func buildTiledRows(
    parseByID: [UUID: ParsedMeshSeqMessage],
    mcoImageByID: [UUID: MCOImageContent],
    translations: [UUID: MessageTranslationChrome] = [:]
  ) -> [RoomTiledRow] {
    Self.tiledRows(
      in: messages,
      translations: translations,
      mcoImageByID: mcoImageByID,
      parseByID: parseByID,
      formattedProse: { message, proseText, isPureSequence in
        self.cachedFormattedProse(
          for: message,
          proseText: proseText,
          isPureSequence: isPureSequence
        )
      }
    )
  }

  static func tiledRows(
    in messages: [RoomMessageDTO],
    translations: [UUID: MessageTranslationChrome] = [:],
    mcoImageByID: [UUID: MCOImageContent]? = nil,
    parseByID: [UUID: ParsedMeshSeqMessage]? = nil,
    formattedProse: ((RoomMessageDTO, String, Bool) -> AttributedString?)? = nil
  ) -> [RoomTiledRow] {
    let bookends = incomingBookends(in: messages)
    return messages.enumerated().map { index, message in
      let mcoImage: MCOImageContent? = if let mcoImageByID {
        mcoImageByID[message.id]
      } else if message.hasInlineMedia {
        MCOImageCodec.content(from: message.text)
      } else {
        nil
      }
      let parsed: ParsedMeshSeqMessage? = if let parseByID {
        parseByID[message.id]
      } else if message.hasInlineMedia {
        MeshSeqCodec.parsedSequenceMessage(from: message.text)
      } else {
        nil
      }
      let proseText = parsed?.proseText
      let effectiveProse = proseText ?? message.text
      let formatted = formattedProse?(
        message,
        effectiveProse,
        parsed?.isPureSequenceMessage ?? false
      )
      return RoomTiledRow(
        message: message,
        showTimestamp: shouldShowTimestamp(at: index, in: messages),
        showSenderName: bookends.nameIDs.contains(message.id),
        showAvatar: bookends.avatarIDs.contains(message.id),
        translation: translations[message.id],
        mcoImage: mcoImage,
        meshSeqs: parsed?.contents ?? [],
        proseText: proseText,
        formattedProse: formatted
      )
    }
  }
}
