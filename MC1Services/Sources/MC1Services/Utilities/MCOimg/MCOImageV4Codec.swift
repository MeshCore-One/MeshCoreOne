import Foundation
internal import MC1FFIBindings

public enum MCOImageV4Codec {
  public static func decodeBody(_ body: Data) throws -> MCOImageV4Document {
    do {
      return try MCOImageV4Document(mcoImageDecodeV4Body(body: body))
    } catch let error as McoImageError {
      throw MCOImageCodecError(error)
    }
  }

  public static func wrappingV3Body(_ body: Data) throws -> Data {
    do {
      return try mcoImageWrapV3Body(body: body)
    } catch let error as McoImageError {
      throw MCOImageCodecError(error)
    }
  }
}
