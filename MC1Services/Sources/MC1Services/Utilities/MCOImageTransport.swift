import Foundation
internal import MC1FFIBindings

public enum MCOImageTransport {
  public static let applicationDataType: UInt16 = 0x0120

  /// A datagram has no clock, so two copies with the same data field are one picture only
  /// within this many seconds of each other. Flood repeats land well inside it; a later
  /// identical drawing is a new picture.
  public static let datagramMatchWindowSeconds: UInt32 = ChannelAppDataEnvelope.datagramMatchWindowSeconds

  /// Unix seconds within `datagramMatchWindowSeconds` either side of `anchor`, clamped to `UInt32`.
  public static func datagramMatchWindow(around anchor: UInt32) -> ClosedRange<UInt32> {
    ChannelAppDataEnvelope.datagramMatchWindow(around: anchor)
  }

  public static func datagramMatchWindow(around date: Date) -> ClosedRange<UInt32> {
    ChannelAppDataEnvelope.datagramMatchWindow(around: date)
  }

  /// RX receive times within `datagramMatchWindowSeconds` either side of `anchor`.
  public static func datagramReceiveWindow(around anchor: Date) -> ClosedRange<Date> {
    ChannelAppDataEnvelope.datagramReceiveWindow(around: anchor)
  }

  /// RX receive times within the window of a row's `timestamp` (Unix seconds).
  public static func datagramReceiveWindow(around timestamp: UInt32) -> ClosedRange<Date> {
    ChannelAppDataEnvelope.datagramReceiveWindow(around: timestamp)
  }

  public static func encode(text: String, senderName: String) throws -> Data {
    try ChannelAppDataEnvelope.encode(appPayload: MCOImageCodec.channelAppPayload(fromText: text), senderName: senderName)
  }

  public static func dataField(text: String, senderName: String) throws -> Data {
    guard let field = mcoImageDataField(text: text, senderName: senderName) else {
      throw MCOImageCodecError.damaged
    }
    return field
  }

  public static func framedByteCount(appPayloadByteCount: Int, senderNameByteCount: Int) -> Int {
    ChannelAppDataEnvelope.framedByteCount(
      appPayloadByteCount: appPayloadByteCount,
      senderNameByteCount: senderNameByteCount
    )
  }
}
