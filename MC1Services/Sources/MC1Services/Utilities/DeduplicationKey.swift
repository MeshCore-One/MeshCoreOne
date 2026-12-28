import Foundation
internal import MC1FFIBindings

enum DeduplicationKey {
  static let channelPrefix = "ch-"

  static let channelMCOImageMarker = "mcoimg"
  static let channelMeshSeqMarker = "sq1"

  static func channelMCOImage(channelIndex: UInt8, dataField: Data) -> String {
    let encoded = dataField.map { String(format: "%02x", $0) }.joined()
    return "\(channelPrefix)\(channelIndex)-\(channelMCOImageMarker)-\(encoded)"
  }

  static func channelMeshSeq(channelIndex: UInt8, dataField: Data) -> String {
    let encoded = dataField.map { String(format: "%02x", $0) }.joined()
    return "\(channelPrefix)\(channelIndex)-\(channelMeshSeqMarker)-\(encoded)"
  }

  static func contentBased(
    contactID: UUID?,
    channelIndex: UInt8?,
    senderNodeName: String?,
    timestamp: UInt32,
    content: String
  ) -> String {
    guard let key = try? contentBasedDedupKey(
      contactId: contactID?.ffiBytes,
      channelIndex: channelIndex,
      senderNodeName: senderNodeName,
      timestamp: timestamp,
      content: content
    ) else {
      preconditionFailure("contentBasedDedupKey rejected 16-byte UUID input")
    }
    return key
  }
}
