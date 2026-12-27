import Foundation
internal import MC1FFIBindings

public enum RemoteCLINoReplyCommand: Sendable, Equatable {
  case reboot
  case powerOff

  public init?(_ command: String) {
    switch classifyRemoteCliNoReply(command: command) {
    case .reboot:
      self = .reboot
    case .powerOff:
      self = .powerOff
    case nil:
      return nil
    }
  }
}
