import Foundation

public extension MessageDTO {
  var mcoImage: MCOImageContent? {
    switch content {
    case let .mcoImageBytes(bytes):
      return MCOImageCodec.decode(bytes: bytes)
    case .meshSeqBytes:
      return nil
    case let .text(text, hasInlineMedia):
      guard hasInlineMedia else { return nil }
      return MCOImageCodec.content(from: text)
    }
  }

  var isChannelMCOImage: Bool {
    guard channelID != nil else { return false }
    switch content {
    case .mcoImageBytes:
      return true
    case .meshSeqBytes:
      return false
    case let .text(text, hasInlineMedia):
      return hasInlineMedia && MCOImageCodec.isMCOImageText(text)
    }
  }

  var isDatagramMCOImage: Bool {
    guard channelID != nil else { return false }
    return resolvedTransport == .channelDataMCOImage || payloadKind == .mcoImage
  }

  var isChannelDatagram: Bool {
    isDatagramMCOImage || isDatagramMeshSeq
  }

  var channelDatagramDataType: UInt16? {
    if isDatagramMCOImage { return MCOImageCodec.applicationDataType }
    if isDatagramMeshSeq { return MeshSeqTransport.applicationDataType }
    return nil
  }

  /// The group-datagram data field this row went out or arrived as. Nil for any other row.
  var channelDatagramDataField: Data? {
    guard isChannelDatagram else { return nil }
    if let mediaBlob, !mediaBlob.isEmpty {
      return mediaBlob
    }
    if isDatagramMCOImage, !text.isEmpty, let name = senderNodeName, !name.isEmpty {
      return try? MCOImageCodec.dataField(text: text, senderName: name)
    }
    if isDatagramMeshSeq, !text.isEmpty, let name = senderNodeName {
      let sendTime: UInt32 = hasWireSendTime ? (senderTimestamp ?? timestamp) : 0
      return try? MeshSeqTransport.dataField(text: text, senderName: name, sendTime: sendTime)
    }
    return nil
  }

  var datagramDataField: Data? {
    channelDatagramDataField
  }
}
