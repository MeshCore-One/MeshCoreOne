import Foundation

public extension MessageDTO {
  var meshSeq: MeshSeqContent? {
    switch content {
    case let .meshSeqBytes(bytes):
      return MeshSeqCodec.content(fromBytes: bytes)
    case .mcoImageBytes:
      return nil
    case let .text(text, hasInlineMedia):
      guard hasInlineMedia else { return nil }
      return MeshSeqCodec.content(from: text)
    }
  }

  var isMeshSeqText: Bool {
    switch content {
    case .meshSeqBytes:
      true
    case .mcoImageBytes:
      false
    case let .text(text, hasInlineMedia):
      hasInlineMedia && MeshSeqCodec.isMeshSeqText(text)
    }
  }

  var isChannelMeshSeq: Bool {
    channelID != nil && isMeshSeqText
  }

  var isDatagramMeshSeq: Bool {
    guard channelID != nil else { return false }
    return resolvedTransport == .channelDataMeshSeq || payloadKind == .meshSeq
  }
}
