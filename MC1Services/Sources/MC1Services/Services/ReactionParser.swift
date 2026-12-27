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

  static func buildDMReactionText(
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

  public static func generateUntimedHash(_ data: Data) -> String {
    generateReactionUntimedHash(data: data)
  }

  static let summaryRowLimit = 100

  static func buildSummary(from reactions: [(emoji: String, count: Int)]) -> String {
    reactions
      .sorted { $0.count > $1.count }
      .map { "\($0.emoji):\($0.count)" }
      .joined(separator: ",")
  }

  static func buildSummary(from reactions: [ReactionDTO]) -> String {
    let entries = reactions.map {
      ReactionSummaryInput(emoji: $0.emoji, receivedAt: $0.receivedAt.timeIntervalSince1970)
    }
    return formatReactionSummary(entries: entries) ?? ""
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
