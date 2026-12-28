import Foundation
internal import MC1FFIBindings

public enum LogRedaction {
  static let passwordPlaceholder = "[REDACTED]"

  static func publicKeyHex(_ key: Data, prefixLength: Int = 6) -> String {
    key.prefix(prefixLength).map { String(format: "%02x", $0) }.joined()
  }

  static func nodeName(_ name: String) -> String {
    redactNodeName(name: name)
  }

  public static func cliCommand(_ command: String) -> String {
    redactCliCommand(command: command)
  }

  public static func cliResponse(_ response: String, command: String? = nil, maxGraphemes: Int = 40) -> String {
    redactCliResponse(response: response, command: command, maxGraphemes: UInt32(max(0, maxGraphemes)))
  }

  public static func redactText(_ text: String) -> String {
    redactLogText(text: text)
  }
}
