import Foundation
internal import MC1FFIBindings

public enum RemoteCLICommandRewriter: Sendable {
  public static let clockSyncCommand = "clock sync"

  public static func rewrite(_ command: String, now: Date = Date()) -> String {
    rewriteRemoteCliCommand(command: command, unixSecs: Int64(epochSeconds32(now)))
  }

  private static func epochSeconds32(_ date: Date) -> UInt32 {
    let seconds = date.timeIntervalSince1970
    guard seconds.isFinite, seconds > 0 else { return 0 }
    guard seconds < Double(UInt32.max) else { return UInt32.max }
    return UInt32(seconds)
  }
}
