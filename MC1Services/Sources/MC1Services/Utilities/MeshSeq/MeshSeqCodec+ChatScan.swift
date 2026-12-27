import Foundation
internal import MC1FFIBindings

public extension MeshSeqCodec {
  static func findSequences(in text: String) -> [MeshSeqTokenMatch] {
    parseChatMessage(text)?.matches ?? []
  }

  static func parseChatMessage(_ text: String) -> MeshSeqChatMessageParse? {
    guard let parsed = parseMeshSeqChat(text: text) else { return nil }
    let matches = parsed.spans.compactMap { span -> MeshSeqTokenMatch? in
      guard let range = utf16Range(in: text, start: Int(span.startUtf16), end: Int(span.endUtf16)),
            let song = decodeSynchronousSong(from: span.rawPayload) else {
        return nil
      }
      return MeshSeqTokenMatch(
        range: range,
        canonicalText: span.canonicalText,
        rawPayload: span.rawPayload,
        song: song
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

  static func displaySummaryText(
    for text: String,
    parsed: MeshSeqChatMessageParse? = nil,
    fallbackTitle: String
  ) -> String {
    guard let resolved = parsed ?? parseChatMessage(text) else { return text }
    if resolved.isPureSequenceMessage, resolved.matches.count == 1 {
      if let title = trimmedTitle(for: resolved.matches[0]) {
        return "♪ \(title)"
      }
      return fallbackTitle
    }
    var output = ""
    var cursor = text.startIndex
    for match in resolved.matches {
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
    if let raw = match.song.message?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty {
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
