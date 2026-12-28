import Foundation
internal import MC1FFIBindings

public struct ParsedReaction: Sendable, Equatable {
  public let emoji: String
  public let targetSender: String
  public let messageHash: String
}

public struct ParsedDMReaction: Sendable, Equatable {
  public let emoji: String
  public let messageHash: String
}

public enum ReactionParser {
  public static func parse(_ text: String) -> ParsedReaction? {
    guard let parsed = parseChannelReaction(text: text) else { return nil }
    return ParsedReaction(
      emoji: parsed.emoji,
      targetSender: parsed.targetSender,
      messageHash: parsed.messageHash
    )
  }

  public static func parseDM(_ text: String) -> ParsedDMReaction? {
    guard let parsed = parseDmReaction(text: text) else { return nil }
    return ParsedDMReaction(emoji: parsed.emoji, messageHash: parsed.messageHash)
  }

  public static func buildReactionText(
    emoji: String,
    targetSender: String,
    targetText: String,
    targetTimestamp: UInt32
  ) -> String {
    let target = ChannelReactionTarget(
      senderName: targetSender,
      text: targetText,
      timestamp: targetTimestamp
    )
    return "@[\(target.senderName)]\(emoji)\n\(target.messageHash)"
  }

  public static func buildDMReactionText(
    emoji: String,
    targetText: String,
    targetTimestamp: UInt32
  ) -> String {
    let hash = generateMessageHash(text: targetText, timestamp: targetTimestamp)
    return "\(emoji)\n\(hash)"
  }

  public static func generateMessageHash(text: String, timestamp: UInt32) -> String {
    generateReactionMessageHash(text: text, timestamp: timestamp)
  }

  static let summaryRowLimit = 100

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
