import Foundation
internal import MC1FFIBindings

/// The sender name and message hash a channel reaction carries to reach one message.
public struct ChannelReactionTarget: Sendable, Hashable {
  public let senderName: String
  public let messageHash: String

  public init(senderName: String, messageHash: String) {
    self.senderName = senderName
    self.messageHash = messageHash
  }

  /// Group text: the hash covers the body and the sender timestamp.
  public init(senderName: String, text: String, timestamp: UInt32) {
    self.init(senderName: senderName, messageHash: ReactionParser.generateMessageHash(text: text, timestamp: timestamp))
  }
}

public extension MessageDTO {
  /// Nil for a direct message or an unknown sender. An outgoing row uses its stored sender, else
  /// `localNodeName`. A group datagram has no sender clock, so its hash covers the data field.
  func channelReactionTarget(localNodeName: String?) -> ChannelReactionTarget? {
    guard let channelIndex else { return nil }
    let transport: MC1FFIBindings.MessageTransport = switch resolvedTransport {
    case .text: .text
    case .channelDataMCOImage: .channelDataMcoImage
    case .channelDataMeshSeq: .channelDataMeshSeq
    case nil:
      inferMessageTransport(
        channelIndex: channelIndex,
        isOutgoing: isOutgoing,
        text: text,
        senderTimestamp: senderTimestamp,
        senderNodeName: senderNodeName,
        deduplicationKey: deduplicationKey
      )
    }
    if transport != .text, channelDatagramDataField == nil {
      return nil
    }
    guard let target = channelReactionTargetForTransport(
      transport: transport,
      channelIndex: channelIndex,
      isOutgoing: isOutgoing,
      text: text,
      timestamp: timestamp,
      senderTimestamp: senderTimestamp,
      senderNodeName: senderNodeName,
      localNodeName: localNodeName
    ) else {
      return nil
    }
    return ChannelReactionTarget(senderName: target.senderName, messageHash: target.messageHash)
  }
}
