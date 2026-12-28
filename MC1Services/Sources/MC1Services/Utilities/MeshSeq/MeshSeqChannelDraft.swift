import Foundation
internal import MC1FFIBindings

public enum MeshSeqChannelDraft: Sendable, Equatable {
  case datagram(content: MeshSeqContent, byteCount: Int, maxBytes: Int)
  case groupText(content: MeshSeqContent, byteCount: Int, maxBytes: Int)
  case oversized(byteCount: Int, maxBytes: Int)
  case requiresChannelDataFirmware(content: MeshSeqContent?)

  public var previewContent: MeshSeqContent? {
    switch self {
    case let .datagram(content, _, _), let .groupText(content, _, _):
      content
    case let .requiresChannelDataFirmware(content):
      content
    case .oversized:
      nil
    }
  }

  public var isSendable: Bool {
    switch self {
    case let .datagram(_, byteCount, maxBytes), let .groupText(_, byteCount, maxBytes):
      byteCount <= maxBytes
    case .oversized, .requiresChannelDataFirmware:
      false
    }
  }

  public var isOverLimit: Bool {
    switch self {
    case let .datagram(_, byteCount, maxBytes), let .groupText(_, byteCount, maxBytes):
      byteCount > maxBytes
    case .oversized:
      true
    case .requiresChannelDataFirmware:
      false
    }
  }

  public static func evaluate(
    text: String,
    senderNameByteCount: Int,
    supportsChannelData: Bool?,
    senderName: String? = nil
  ) -> MeshSeqChannelDraft? {
    guard MeshSeqCodec.containsTextPrefix(text),
          let draft = meshSeqEvaluateChannelDraft(
            text: text,
            senderNameByteCount: UInt32(clamping: max(0, senderNameByteCount)),
            supportsChannelData: supportsChannelData,
            senderName: senderName
          ) else {
      return nil
    }
    switch draft {
    case let .datagram(summary, byteCount, maxBytes):
      return .datagram(
        content: .sequence(MeshSeqCodec.makeSummary(from: summary)),
        byteCount: Int(byteCount),
        maxBytes: Int(maxBytes)
      )
    case let .groupText(summary, byteCount, maxBytes):
      return .groupText(
        content: .sequence(MeshSeqCodec.makeSummary(from: summary)),
        byteCount: Int(byteCount),
        maxBytes: Int(maxBytes)
      )
    case let .oversized(byteCount, maxBytes):
      return .oversized(byteCount: Int(byteCount), maxBytes: Int(maxBytes))
    case let .requiresChannelDataFirmware(summary):
      return .requiresChannelDataFirmware(
        content: summary.map { .sequence(MeshSeqCodec.makeSummary(from: $0)) }
      )
    }
  }
}
