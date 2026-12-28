import Foundation
internal import MC1FFIBindings

public extension MessageDTO {
  var meshSeq: MeshSeqContent? {
    MeshSeqCodec.content(from: text)
  }

  var isMeshSeqText: Bool {
    MeshSeqCodec.isMeshSeqText(text)
  }

  var isChannelMeshSeq: Bool {
    channelIndex != nil && MeshSeqCodec.isMeshSeqText(text)
  }

  var isDatagramMeshSeq: Bool {
    guard let channelIndex, MeshSeqCodec.containsTextPrefix(text) else { return false }
    if let resolvedTransport {
      return resolvedTransport == .channelDataMeshSeq
        && (try? MeshSeqCodec.rawPayload(fromText: text)) != nil
    }
    return inferMessageTransport(
      channelIndex: channelIndex,
      isOutgoing: isOutgoing,
      text: text,
      senderTimestamp: senderTimestamp,
      senderNodeName: senderNodeName,
      deduplicationKey: deduplicationKey
    ) == .channelDataMeshSeq
  }
}
