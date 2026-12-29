import Foundation
internal import MC1FFIBindings

public extension MessageDTO {
  func isHiddenOutgoingReaction(isDM: Bool) -> Bool {
    guard direction == .outgoing else { return false }
    guard isReactionText(text: text, isDm: isDM) else { return false }
    return status != .failed
  }
}
