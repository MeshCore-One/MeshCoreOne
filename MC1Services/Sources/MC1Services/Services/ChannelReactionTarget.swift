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

  public init(senderName: String, text: String, timestamp: UInt32) {
    self.init(senderName: senderName, messageHash: generateReactionMessageHash(text: text, timestamp: timestamp))
  }
}

public extension MessageDTO {
  /// Nil for a direct message or an unknown sender. An outgoing row uses its stored sender, else
  /// `localNodeName`. A group datagram has no sender clock, so its hash covers the data field.
  func channelReactionTarget(localNodeName: String?) -> ChannelReactionTarget? {
    guard let channelID else { return nil }
    let ffiChannelID = ChannelId(channelID)
    let transport: MC1FFIBindings.MessageTransport = switch payloadKind {
    case .mcoImage:
      .channelDataMcoImage
    case .meshSeq:
      .channelDataMeshSeq
    case .text:
      switch resolvedTransport {
      case .channelDataMCOImage: .channelDataMcoImage
      case .channelDataMeshSeq: .channelDataMeshSeq
      case .text, nil:
        switch content {
        case .mcoImageBytes: .channelDataMcoImage
        case .meshSeqBytes: .channelDataMeshSeq
        case .text: .text
        }
      }
    }
    let resolvedBlob: Data? = if let mediaBlob, !mediaBlob.isEmpty {
      mediaBlob
    } else {
      channelDatagramDataField
    }
    if transport != .text, resolvedBlob == nil {
      return nil
    }
    guard let target = channelReactionTargetForTransport(
      transport: transport,
      channelId: ffiChannelID,
      isOutgoing: isOutgoing,
      text: text,
      timestamp: timestamp,
      senderTimestamp: senderTimestamp,
      senderNodeName: senderNodeName,
      localNodeName: localNodeName,
      mediaBlob: resolvedBlob
    ) else {
      return nil
    }
    return ChannelReactionTarget(senderName: target.senderName, messageHash: target.messageHash)
  }
}
