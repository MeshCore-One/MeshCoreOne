import Foundation
internal import MC1FFIBindings

public extension MeshSeqCodec {
  static func findSequences(in text: String) -> [MeshSeqTokenMatch] {
    parseChatMessage(text)?.matches ?? []
  }

  static func parseChatMessage(_ text: String) -> MeshSeqChatMessageParse? {
    guard text.contains(textPrefix),
          let parsed = parseMeshSeqChat(text: text) else { return nil }
    let matches = parsed.matches.compactMap { match -> MeshSeqTokenMatch? in
      guard let range = utf16Range(in: text, start: Int(match.startUtf16), end: Int(match.endUtf16)) else {
        return nil
      }
      return MeshSeqTokenMatch(
        range: range,
        canonicalText: match.canonicalText,
        rawPayload: match.rawPayload,
        summary: makeSummary(from: match.summary)
      )
    }
    guard !matches.isEmpty else { return nil }
    return MeshSeqChatMessageParse(matches: matches, proseText: parsed.proseText)
  }

  static func parsedSequenceMessage(from text: String) -> ParsedMeshSeqMessage? {
    parseChatMessage(text)?.makeParsedMessage()
  }

  static func proseExcludingSequences(from text: String) -> String {
    guard text.contains(textPrefix) else { return text }
    return parseChatMessage(text)?.proseText ?? text
  }

  static func fastDisplaySummaryText(for text: String, fallbackTitle: String) -> String? {
    guard text.contains(textPrefix) else { return nil }
    return fastMeshSeqDisplaySummary(text: text, fallbackTitle: fallbackTitle)
  }

  static func displaySummaryText(
    for text: String,
    parsed: MeshSeqChatMessageParse? = nil,
    fallbackTitle: String
  ) -> String {
    if let parsed {
      return formatDisplaySummaryText(for: text, parsed: parsed, fallbackTitle: fallbackTitle)
    }
    return fastDisplaySummaryText(for: text, fallbackTitle: fallbackTitle) ?? text
  }

  private static func formatDisplaySummaryText(
    for text: String,
    parsed: MeshSeqChatMessageParse,
    fallbackTitle: String
  ) -> String {
    if parsed.isPureSequenceMessage, parsed.matches.count == 1 {
      if let title = trimmedTitle(for: parsed.matches[0]) {
        return "♪ \(title)"
      }
      return fallbackTitle
    }
    var output = ""
    var cursor = text.startIndex
    for match in parsed.matches {
      output.append(contentsOf: text[cursor..<match.range.lowerBound])
      if let title = trimmedTitle(for: match) {
        output.append("♪ \(title)")
      } else if !fallbackTitle.isEmpty {
        output.append(fallbackTitle == "♪" ? "♪" : "♪ \(fallbackTitle)")
      } else {
        output.append("♪")
      }
      cursor = match.range.upperBound
    }
    output.append(contentsOf: text[cursor..<text.endIndex])
    return trimMeshSeqTextEdges(text: output)
  }

  private static func trimmedTitle(for match: MeshSeqTokenMatch) -> String? {
    if let raw = match.summary.message?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty {
      return raw
    }
    return nil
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
