import Foundation
internal import MC1FFIBindings

public enum MCOImageCodec {
  public static let v3Subtype: UInt8 = 0x13
  public static let v4Subtype: UInt8 = 0x14

  private static let v4Version = 4
  private static let maximumVersionDigits = 2
  private static let maximumVersion = 0x0F
  private static let decimalBase = 10
  private static let asciiTab: UInt8 = 0x09
  private static let asciiCarriageReturn: UInt8 = 0x0D
  private static let asciiSpace: UInt8 = 0x20
  private static let asciiZero: UInt8 = 0x30
  private static let asciiNine: UInt8 = 0x39
  private static let asciiColon: UInt8 = 0x3A
  private static let asciiLowerI: UInt8 = 0x69
  private static let asciiLowerM: UInt8 = 0x6D
  private static let nonASCIIStart: UInt8 = 0x80

  public static func isMCOImageText(_ text: String) -> Bool {
    guard hasMCOImagePrefix(text) else { return false }
    return isMcoImageText(text: text)
  }

  public static func isChannelDataText(_ text: String) -> Bool {
    guard hasMCOImagePrefix(text, requireV4: true) else { return false }
    return isMcoImageChannelDataText(text: text)
  }

  public static func content(from text: String) -> MCOImageContent? {
    guard hasMCOImagePrefix(text) else { return nil }
    return mcoImageDecodeText(text: text).map(MCOImageContent.init)
  }

  public static func text(fromAppPayload payload: Data) throws -> String {
    do {
      return try mcoImageTextFromAppPayload(payload: payload)
    } catch let error as McoImageError {
      throw MCOImageCodecError(error)
    }
  }

  public static func appPayload(fromText text: String) throws -> Data {
    guard let payload = mcoImageAppPayloadFromText(text: text) else {
      throw MCOImageCodecError.damaged
    }
    return payload
  }

  public static func refreshNonce(in text: String) throws -> String {
    do {
      return try mcoImageRefreshNonce(text: text, candidateNonce: UInt8.random(in: .min ... .max))
    } catch let error as McoImageError {
      throw MCOImageCodecError(error)
    }
  }

  public static func channelAppPayload(fromText text: String) throws -> Data {
    do {
      return try mcoImageChannelAppPayload(text: text)
    } catch let error as McoImageError {
      throw MCOImageCodecError(error)
    }
  }

  static func hasMCOImagePrefix(_ text: String, requireV4: Bool = false) -> Bool {
    let utf8 = text.utf8
    var index = utf8.startIndex
    let end = utf8.endIndex
    while index < end {
      let byte = utf8[index]
      if byte == asciiSpace || (byte >= asciiTab && byte <= asciiCarriageReturn) {
        index = utf8.index(after: index)
        continue
      }
      if byte >= nonASCIIStart {
        guard let scalarIndex = index.samePosition(in: text.unicodeScalars),
              text.unicodeScalars[scalarIndex].properties.isWhitespace else {
          return false
        }
        index = text.unicodeScalars.index(after: scalarIndex).samePosition(in: utf8) ?? end
        continue
      }
      break
    }

    guard index < end, utf8[index] == asciiLowerI else { return false }
    index = utf8.index(after: index)
    guard index < end, utf8[index] == asciiLowerM else { return false }
    index = utf8.index(after: index)

    var digits = 0
    var version = 0
    while index < end, digits < maximumVersionDigits {
      let byte = utf8[index]
      guard byte >= asciiZero, byte <= asciiNine else { break }
      version = version * decimalBase + Int(byte - asciiZero)
      digits += 1
      index = utf8.index(after: index)
    }
    guard digits >= 1, version <= maximumVersion, index < end, utf8[index] == asciiColon else { return false }
    if requireV4, version != v4Version { return false }
    index = utf8.index(after: index)
    return index < end
  }
}
