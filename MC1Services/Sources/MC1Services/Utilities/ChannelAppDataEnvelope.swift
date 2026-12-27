import Foundation
internal import MC1FFIBindings

public enum ChannelAppDataEnvelope: Sendable {
  public static let maximumChannelDataBytes = ProtocolLimits.channelDataMaxPayloadBytes
  public static let maximumReceiveChannelDataBytes = ProtocolLimits.channelDataMaxReceiveBytes
  public static let datagramMatchWindowSeconds: UInt32 = 300

  public static func datagramMatchWindow(around anchor: UInt32) -> ClosedRange<UInt32> {
    let lower = anchor > datagramMatchWindowSeconds ? anchor - datagramMatchWindowSeconds : 0
    let upper = anchor > UInt32.max - datagramMatchWindowSeconds ? UInt32.max : anchor + datagramMatchWindowSeconds
    return lower...upper
  }

  public static func datagramMatchWindow(around date: Date) -> ClosedRange<UInt32> {
    datagramMatchWindow(around: UInt32(clamping: Int64(date.timeIntervalSince1970)))
  }

  public static func datagramReceiveWindow(around anchor: Date) -> ClosedRange<Date> {
    let span = TimeInterval(datagramMatchWindowSeconds)
    return anchor.addingTimeInterval(-span)...anchor.addingTimeInterval(span)
  }

  public static func datagramReceiveWindow(around timestamp: UInt32) -> ClosedRange<Date> {
    datagramReceiveWindow(around: Date(timeIntervalSince1970: TimeInterval(timestamp)))
  }

  public static func encode(appPayload: Data, senderName: String) -> Data {
    encodeChannelAppDataEnvelope(appPayload: appPayload, senderName: senderName)
  }

  public static func framedByteCount(appPayloadByteCount: Int, senderNameByteCount: Int) -> Int {
    let safeName = max(0, senderNameByteCount)
    let safePayload = max(0, appPayloadByteCount)
    guard let nameLen = UInt32(exactly: safeName),
          let payloadLen = UInt32(exactly: safePayload) else {
      return Int.max
    }
    let framed = channelAppDataEnvelopeFramedLen(appPayloadLen: payloadLen, senderNameLen: nameLen)
    return framed == UInt32.max ? Int.max : Int(framed)
  }

  public static func decode(_ data: Data) -> (senderName: String, appPayload: Data)? {
    guard let envelope = decodeChannelAppDataEnvelope(raw: data) else { return nil }
    return (senderName: envelope.senderName, appPayload: envelope.appPayload)
  }
}
