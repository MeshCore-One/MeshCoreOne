import Foundation
internal import MC1FFIBindings

public enum MCOImageCodec {
  public static let v3Subtype: UInt8 = 0x13
  public static let v4Subtype: UInt8 = 0x14
  public static let applicationDataType: UInt16 = 0x0120

  public static func isMCOImageText(_ text: String) -> Bool {
    guard hasMCOImagePrefix(text) else { return false }
    return isMcoImageText(text: text)
  }

  public static func content(from text: String) -> MCOImageContent? {
    guard hasMCOImagePrefix(text) else { return nil }
    return mcoImageDecodeText(text: text).map(MCOImageContent.init)
  }

  public static func decode(bytes: Data) -> MCOImageContent {
    MCOImageContent(mcoImageDecodeBytes(bytes: bytes))
  }

  public static func refreshNonce(in text: String) throws -> String {
    do {
      return try mcoImageRefreshNonce(text: text, candidateNonce: UInt32(UInt8.random(in: .min ... .max)))
    } catch let error as McoImageError {
      throw MCOImageCodecError(error)
    }
  }

  public static func dataField(text: String, senderName: String) throws -> Data {
    guard let field = mcoImageDataField(text: text, senderName: senderName) else {
      throw MCOImageCodecError.damaged
    }
    return field
  }

  public static func encodeRaster(
    _ image: MCOImageRaster,
    transport: MCOImageRasterTransport,
    senderNameByteCount: Int,
    nonce: UInt8
  ) throws -> MCOImageEncodedRaster {
    do {
      let encoded = try mcoImageEncodeRaster(
        image: image.toFFI(),
        transport: transport.ffi,
        senderNameByteCount: UInt32(clamping: max(0, senderNameByteCount)),
        nonce: UInt32(nonce)
      )
      return MCOImageEncodedRaster(
        text: encoded.text,
        wireByteCount: Int(encoded.wireByteCount)
      )
    } catch let error as McoImageError {
      throw MCOImageCodecError(error)
    }
  }

  static func hasMCOImagePrefix(_ text: String) -> Bool {
    let utf8 = text.utf8
    var i = utf8.startIndex
    let end = utf8.endIndex
    while i < end, utf8[i] == 0x20 || (utf8[i] >= 0x09 && utf8[i] <= 0x0D) {
      i = utf8.index(after: i)
    }
    if i < end, utf8[i] >= 0x80,
       let s = text.unicodeScalars.firstIndex(where: { !$0.properties.isWhitespace }) {
      i = s.samePosition(in: utf8) ?? end
    }
    guard i < end, utf8[i] == 0x69 else { return false }
    let m = utf8.index(after: i)
    guard m < end, utf8[m] == 0x6D else { return false }
    let d = utf8.index(after: m)
    return d < end && utf8[d] >= 0x30 && utf8[d] <= 0x39
  }
}
