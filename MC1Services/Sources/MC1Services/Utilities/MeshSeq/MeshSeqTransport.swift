import Foundation
internal import MC1FFIBindings

public enum MeshSeqTransport: Sendable {
  /// Registered MeshCore channel app data type for MeshSeq.
  public static let applicationDataType: UInt16 = 0x0180
  public static let formatByte: UInt8 = MeshSeqCodec.formatByte
  public static let sendTimeByteCount = 4

  public static func encode(text: String, senderName: String, sendTime: UInt32) throws -> Data {
    let raw = try MeshSeqCodec.validatedRawPayload(fromText: text)
    return try encode(rawPayload: raw, senderName: senderName, sendTime: sendTime)
  }

  public static func encode(rawPayload: Data, senderName: String, sendTime: UInt32) throws -> Data {
    guard !rawPayload.isEmpty else { throw MeshSeqCodecError.damaged }
    let name = MeshSeqTextCleaner.cleanName(senderName)
    return ChannelAppDataEnvelope.encode(
      appPayload: applicationPayload(body: rawPayload, sendTime: sendTime),
      senderName: name
    )
  }

  public static func dataField(text: String, senderName: String, sendTime: UInt32) throws -> Data {
    guard text.contains(MeshSeqCodec.textPrefix),
          let field = meshSeqDataField(text: text, senderName: senderName, sendTime: sendTime) else {
      throw MeshSeqCodecError.damaged
    }
    return field
  }

  static func applicationPayload(body: Data, sendTime: UInt32) -> Data {
    var payload = Data(capacity: 1 + sendTimeByteCount + body.count)
    payload.append(formatByte)
    var time = sendTime.littleEndian
    withUnsafeBytes(of: &time) { payload.append(contentsOf: $0) }
    payload.append(body)
    return payload
  }
}
