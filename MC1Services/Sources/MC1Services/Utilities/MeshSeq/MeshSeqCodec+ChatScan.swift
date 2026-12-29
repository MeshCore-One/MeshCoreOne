import Foundation
internal import MC1FFIBindings

public extension MeshSeqCodec {
  static func findSequences(in text: String) -> [MeshSeqTokenMatch] {
    parseChatMessage(text)?.matches ?? []
  }

  static func parseChatMessage(_ text: String) -> MeshSeqChatMessageParse? {
    guard containsTextPrefix(text),
          let parsed = parseMeshSeqChat(text: text) else { return nil }
    let matches = parsed.matches.compactMap { match -> MeshSeqTokenMatch? in
      guard let range = utf16Range(in: text, start: Int(match.startUtf16), end: Int(match.endUtf16)) else {
        return nil
      }
      return MeshSeqTokenMatch(
        range: range,
        canonicalText: match.canonicalText,
        rawPayload: match.rawPayload,
        summary: makeSummary(from: match.summary, payloadBytes: match.rawPayload)
      )
    }
    guard !matches.isEmpty else { return nil }
    return MeshSeqChatMessageParse(matches: matches, proseText: parsed.proseText)
  }

  static func parsedSequenceMessage(from text: String) -> ParsedMeshSeqMessage? {
    parseChatMessage(text)?.makeParsedMessage()
  }

  static func parsedSequenceMessage(fromBytes bytes: Data) -> ParsedMeshSeqMessage? {
    guard let summary = parse(bytes: bytes) else { return nil }
    return ParsedMeshSeqMessage(proseText: "", contents: [.sequence(summary)])
  }

  static func proseExcludingSequences(from text: String) -> String {
    guard containsTextPrefix(text) else { return text }
    return proseExcludingMeshSeq(text: text)
  }

  static func fastDisplaySummaryText(for text: String, fallbackTitle: String) -> String? {
    guard containsTextPrefix(text) else { return nil }
    return fastMeshSeqDisplaySummary(text: text, fallbackTitle: fallbackTitle)
  }

  static func displaySummaryText(
    for text: String,
    fallbackTitle: String
  ) -> String {
    fastDisplaySummaryText(for: text, fallbackTitle: fallbackTitle) ?? text
  }

  private static func utf16Range(in text: String, start: Int, end: Int) -> Range<String.Index>? {
    let utf16 = text.utf16
    guard start >= 0, end >= start, end <= utf16.count else { return nil }
    let startIndex = utf16.index(utf16.startIndex, offsetBy: start)
    let endIndex = utf16.index(utf16.startIndex, offsetBy: end)
    guard let lower = String.Index(startIndex, within: text),
          let upper = String.Index(endIndex, within: text) else {
      return nil
    }
    return lower..<upper
  }
}
