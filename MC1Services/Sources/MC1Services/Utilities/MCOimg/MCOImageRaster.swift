import Foundation
internal import MC1FFIBindings

public struct MCOImageRaster: Sendable, Hashable {
  public let width: Int
  public let height: Int
  public let profile: Int
  public let pixels: [Int]
  public let transparentColor: Int?

  public init(width: Int, height: Int, profile: Int, pixels: [Int], transparentColor: Int? = nil) {
    self.width = width
    self.height = height
    self.profile = profile
    self.pixels = pixels
    self.transparentColor = transparentColor
  }
}

extension MCOImageRaster {
  private static let bytesPerPixel = 2
  private static let byteBits = 8

  init(_ ffi: McoImageRaster) {
    let count = ffi.pixelsLe.count / Self.bytesPerPixel
    var pixels: [Int] = []
    pixels.reserveCapacity(count)
    ffi.pixelsLe.withUnsafeBytes { raw in
      let bytes = raw.bindMemory(to: UInt8.self)
      for index in 0..<count {
        let base = index * Self.bytesPerPixel
        let value = UInt16(bytes[base]) | (UInt16(bytes[base + 1]) << Self.byteBits)
        pixels.append(Int(value))
      }
    }
    self.width = Int(ffi.width)
    self.height = Int(ffi.height)
    self.profile = Int(ffi.profile)
    self.pixels = pixels
    self.transparentColor = ffi.transparentColor.map(Int.init)
  }

  func toFFI() throws -> McoImageRaster {
    guard let width = UInt16(exactly: width),
          let height = UInt16(exactly: height),
          let profile = UInt8(exactly: profile) else {
      throw MCOImageCodecError.damaged
    }
    let transparent: UInt16?
    if let transparentColor {
      guard let converted = UInt16(exactly: transparentColor) else {
        throw MCOImageCodecError.damaged
      }
      transparent = converted
    } else {
      transparent = nil
    }
    var pixelsLe = Data(capacity: pixels.count * Self.bytesPerPixel)
    for pixel in pixels {
      guard let value = UInt16(exactly: pixel) else {
        throw MCOImageCodecError.damaged
      }
      pixelsLe.append(UInt8(truncatingIfNeeded: value))
      pixelsLe.append(UInt8(truncatingIfNeeded: value >> Self.byteBits))
    }
    return McoImageRaster(
      width: width,
      height: height,
      profile: profile,
      pixelsLe: pixelsLe,
      transparentColor: transparent
    )
  }
}
