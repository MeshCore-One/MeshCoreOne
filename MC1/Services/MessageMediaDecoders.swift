import Foundation
import MC1Services

struct MessageMediaDecoders: Sendable {
  var decodeMCOImageText: @Sendable (String) -> MCOImageContent?
  var decodeMCOImageBytes: @Sendable (Data) -> MCOImageContent
  var parseMeshSeqText: @Sendable (String) -> ParsedMeshSeqMessage?
  var parseMeshSeqBytes: @Sendable (Data) -> ParsedMeshSeqMessage?

  static let live = MessageMediaDecoders(
    decodeMCOImageText: { MCOImageCodec.content(from: $0) },
    decodeMCOImageBytes: { MCOImageCodec.decode(bytes: $0) },
    parseMeshSeqText: { MeshSeqCodec.parsedSequenceMessage(from: $0) },
    parseMeshSeqBytes: { MeshSeqCodec.parsedSequenceMessage(fromBytes: $0) }
  )
}
