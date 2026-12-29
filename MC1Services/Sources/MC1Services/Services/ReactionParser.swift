import Foundation
internal import MC1FFIBindings

public struct ParsedReaction: Sendable, Equatable {
  public let emoji: String
  public let targetSender: String
  public let messageHash: String
}

public enum ReactionParser {
  public static func isReactionText(_ text: String, isDM: Bool) -> Bool {
    MC1FFIBindings.isReactionText(text: text, isDm: isDM)
  }

  public static func parse(_ text: String) -> ParsedReaction? {
    guard let parsed = parseChannelReaction(text: text) else { return nil }
    return ParsedReaction(
      emoji: parsed.emoji,
      targetSender: parsed.targetSender,
      messageHash: parsed.messageHash
    )
  }

  public static func parseSummary(_ summary: String?) -> [(emoji: String, count: Int)] {
    guard let summary, !summary.isEmpty else { return [] }

    return summary.split(separator: ",").compactMap { part in
      let components = part.split(separator: ":")
      guard components.count == 2,
            let count = Int(components[1]) else { return nil }
      return (String(components[0]), count)
    }
  }
}
