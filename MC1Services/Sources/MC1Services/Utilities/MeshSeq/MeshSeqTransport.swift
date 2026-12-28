import Foundation
internal import MC1FFIBindings

public enum MeshSeqTransport: Sendable {
  /// Registered MeshCore channel app data type for MeshSeq.
  public static let applicationDataType: UInt16 = 0x0180

  public static func dataField(text: String, senderName: String, sendTime: UInt32) throws -> Data {
    guard MeshSeqCodec.containsTextPrefix(text),
          let field = meshSeqDataField(text: text, senderName: senderName, sendTime: sendTime) else {
      throw MeshSeqCodecError.damaged
    }
    return field
  }
}
