import Foundation
internal import MC1FFIBindings

public enum MCOImageV3Codec {
  public static func decodeBody(_ body: Data) throws -> MCOImageRaster {
    do {
      return try MCOImageRaster(mcoImageDecodeV3Body(body: body))
    } catch let error as McoImageError {
      throw MCOImageCodecError(error)
    }
  }

  public static func decodeBodyWithoutPacketNonce(_ body: Data) throws -> MCOImageRaster {
    try decodeBody(Data([0]) + body)
  }

  public static func encode(_ image: MCOImageRaster, nonce: UInt8) throws -> Data {
    do {
      return try mcoImageEncodeV3(image: image.toFFI(), nonce: nonce)
    } catch let error as McoImageError {
      throw MCOImageCodecError(error)
    }
  }
}
