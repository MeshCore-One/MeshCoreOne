import Foundation

/// Centralized redaction utility for logging sensitive data.
public enum LogRedaction {
  private static let maxUnredactedCommandLength = 40
  private static let passwordCommand = "password"
  private static let setCommand = "set"
  private static let redactedSetKeys: Set<String> = [
    "password",
    "guest.password",
    "wifi.pwd",
    "pin",
    "bridge.secret",
    "prv.key",
    "ro.password",
  ]

  /// Formats public key prefix as hex string.
  /// Public keys are not redacted since they're public.
  /// - Parameters:
  ///   - key: The public key data
  ///   - prefixLength: Number of bytes to include (default 6)
  /// - Returns: Hex string representation
  static func publicKeyHex(_ key: Data, prefixLength: Int = 6) -> String {
    key.prefix(prefixLength).map { String(format: "%02x", $0) }.joined()
  }

  /// Redacts a node/room name to first 3 chars + "***".
  /// - Parameter name: The node or room name
  /// - Returns: Redacted name
  static func nodeName(_ name: String) -> String {
    guard name.count > 3 else { return "***" }
    return String(name.prefix(3)) + "***"
  }

  /// Redacts secret values in CLI commands (passwords, PINs, bridge secrets, private keys).
  public static func cliCommand(_ command: String) -> String {
    let trimmed = command.trimmingCharacters(in: .whitespacesAndNewlines)
    let parts = trimmed.split(maxSplits: 2, omittingEmptySubsequences: true, whereSeparator: \.isWhitespace)
    if parts.count >= 2, parts[0].lowercased() == passwordCommand {
      return "\(parts[0]) \(passwordPlaceholder)"
    }
    if parts.count >= 3,
       parts[0].lowercased() == setCommand,
       redactedSetKeys.contains(parts[1].lowercased()) {
      return "\(parts[0]) \(parts[1]) \(passwordPlaceholder)"
    }
    return command.count <= maxUnredactedCommandLength
      ? command
      : String(command.prefix(maxUnredactedCommandLength)) + "..."
  }

  private static let barePrivateKeyHexRegex = try? NSRegularExpression(
    pattern: #"\b[0-9a-f]{64,}\b"#,
    options: .caseInsensitive
  )
  private static let bareChannelSecretHexRegex = try? NSRegularExpression(
    pattern: #"(?<![0-9a-f-])[0-9a-f]{32}(?![0-9a-f-])"#,
    options: .caseInsensitive
  )
  private static let meshcoreURIRegex = try? NSRegularExpression(
    pattern: #"meshcore://[^\s"'<>),;\]]+"#,
    options: .caseInsensitive
  )
  private static let meshcoreURIParamSecretRegex = try? NSRegularExpression(
    pattern: #"([?&#](?:secret|key|psk|password)=)[^\s&#"'<>),;\]]+"#,
    options: .caseInsensitive
  )
  private static let sensitiveKVRegex = try? NSRegularExpression(
    pattern: #"\b(prv\.key|wifi\.(?:pwd|password)|guest\.password|admin\.password|ro\.password|bridge\.secret|password|pin|secret)\b(\s*[:=]\s*)(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s"'<>),;\]]+)"#,
    options: .caseInsensitive
  )

  /// Redacts secret URI parameters, sensitive key-value pairs, and bare secret hex strings.
  public static func redactText(_ text: String) -> String {
    let nsText = text as NSString
    let fullRange = NSRange(location: 0, length: nsText.length)
    var scrubbed = ""
    scrubbed.reserveCapacity(text.count)

    if let meshcoreURIRegex {
      var cursor = 0
      for match in meshcoreURIRegex.matches(in: text, range: fullRange) {
        if match.range.location > cursor {
          let prefix = nsText.substring(with: NSRange(location: cursor, length: match.range.location - cursor))
          scrubbed.append(scrubSensitiveKV(prefix))
        }
        let uri = nsText.substring(with: match.range)
        scrubbed.append(
          replaceMatches(
            in: uri,
            regex: meshcoreURIParamSecretRegex,
            template: "$1\(passwordPlaceholder)"
          )
        )
        cursor = match.range.location + match.range.length
      }
      if cursor < nsText.length {
        scrubbed.append(scrubSensitiveKV(nsText.substring(from: cursor)))
      }
    } else {
      scrubbed = scrubSensitiveKV(text)
    }

    let longHexScrubbed = replaceMatches(
      in: scrubbed,
      regex: barePrivateKeyHexRegex,
      template: passwordPlaceholder
    )
    return replaceMatches(
      in: longHexScrubbed,
      regex: bareChannelSecretHexRegex,
      template: passwordPlaceholder
    )
  }

  private static func scrubSensitiveKV(_ segment: String) -> String {
    replaceMatches(
      in: segment,
      regex: sensitiveKVRegex,
      template: "$1$2\(passwordPlaceholder)"
    )
  }

  private static func replaceMatches(
    in text: String,
    regex: NSRegularExpression?,
    template: String
  ) -> String {
    guard let regex else { return text }
    let range = NSRange(location: 0, length: (text as NSString).length)
    return regex.stringByReplacingMatches(in: text, range: range, withTemplate: template)
  }

  /// Placeholder for password values that should never be logged.
  static let passwordPlaceholder = "[REDACTED]"
}
