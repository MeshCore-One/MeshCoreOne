import Foundation
internal import MC1FFIBindings

public enum MCOImageChannelDraft: Sendable, Equatable {
  case datagram(content: MCOImageContent, byteCount: Int, maxBytes: Int)
  case groupText(content: MCOImageContent, byteCount: Int, maxBytes: Int)
  case oversized(byteCount: Int, maxBytes: Int)
  case requiresChannelDataFirmware(content: MCOImageContent?)
  case damaged
  case unsupported

  public var previewContent: MCOImageContent? {
    switch self {
    case let .datagram(content, _, _), let .groupText(content, _, _):
      content
    case let .requiresChannelDataFirmware(content):
      content
    case .oversized, .damaged, .unsupported:
      nil
    }
  }

  public var isSendable: Bool {
    switch self {
    case let .datagram(_, byteCount, maxBytes), let .groupText(_, byteCount, maxBytes):
      byteCount <= maxBytes
    case .oversized, .requiresChannelDataFirmware, .damaged, .unsupported:
      false
    }
  }

  public var isOverLimit: Bool {
    switch self {
    case let .datagram(_, byteCount, maxBytes), let .groupText(_, byteCount, maxBytes):
      byteCount > maxBytes
    case .oversized:
      true
    case .requiresChannelDataFirmware, .damaged, .unsupported:
      false
    }
  }

  public static func evaluate(
    text: String,
    senderNameByteCount: Int,
    supportsChannelData: Bool?
  ) -> MCOImageChannelDraft? {
    guard MCOImageCodec.hasMCOImagePrefix(text) else { return nil }
    let safeNameBytes = max(0, senderNameByteCount)
    return mcoImageEvaluateChannelDraft(
      text: text,
      senderNameByteCount: UInt32(clamping: safeNameBytes),
      supportsChannelData: supportsChannelData,
      maxChannelDataBytes: UInt32(clamping: MCOImageWireBudget.maximumChannelDataBytes),
      maxChannelTextBytes: UInt32(clamping: ProtocolLimits.maxChannelMessageLength(nodeNameByteCount: safeNameBytes))
    ).map(MCOImageChannelDraft.init)
  }
}

extension MCOImageChannelDraft {
  init(_ ffi: McoImageChannelDraft) {
    switch ffi {
    case let .datagram(content, byteCount, maxBytes):
      self = .datagram(content: MCOImageContent(content), byteCount: Int(byteCount), maxBytes: Int(maxBytes))
    case let .groupText(content, byteCount, maxBytes):
      self = .groupText(content: MCOImageContent(content), byteCount: Int(byteCount), maxBytes: Int(maxBytes))
    case let .oversized(byteCount, maxBytes):
      self = .oversized(byteCount: Int(byteCount), maxBytes: Int(maxBytes))
    case let .requiresChannelDataFirmware(content):
      self = .requiresChannelDataFirmware(content: content.map(MCOImageContent.init))
    case .damaged:
      self = .damaged
    case .unsupported:
      self = .unsupported
    }
  }
}
