import Foundation
internal import MC1FFIBindings

public struct ChannelSenderDisplayName: Sendable, Equatable, Hashable {
  public let display: String
  public let matchKey: String

  public init(display: String, matchKey: String) {
    self.display = display
    self.matchKey = matchKey
  }

  public static func normalize(
    _ raw: String,
    isMeshSeqDatagram: Bool = false
  ) -> ChannelSenderDisplayName? {
    normalizeChannelSenderDisplayName(raw: raw, isMeshSeqDatagram: isMeshSeqDatagram)
  }

  public static func matches(_ lhs: String, _ rhs: String) -> Bool {
    channelSenderDisplayNamesMatch(lhs: lhs, rhs: rhs)
  }
}

public func normalizeChannelSenderDisplayName(
  raw: String,
  isMeshSeqDatagram: Bool = false
) -> ChannelSenderDisplayName? {
  MC1FFIBindings.normalizeChannelSenderDisplayName(
    raw: raw,
    isMeshSeqDatagram: isMeshSeqDatagram
  ).map {
    ChannelSenderDisplayName(display: $0.display, matchKey: $0.matchKey)
  }
}

public func channelSenderDisplayNamesMatch(lhs: String, rhs: String) -> Bool {
  MC1FFIBindings.channelSenderDisplayNamesMatch(lhs: lhs, rhs: rhs)
}
