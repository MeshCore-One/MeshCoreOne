import Foundation
internal import MC1FFIBindings

public enum MCOImagePalette {
  public static let profileCount = 16
  public static let firstDynamicProfile = 9

  private static let rgbBytesPerColor = 3
  private static let redShift = 16
  private static let greenShift = 8
  private static let dynamicCountShiftBase = 6

  private struct Tables: Sendable {
    let fixed: [[UInt32]]
    let global512: [UInt32]
  }

  private static let tables: Tables = {
    let raw = mcoImagePalettes()
    return Tables(
      fixed: raw.fixedRgb24.map(unpackRGB24),
      global512: unpackRGB24(raw.global512Rgb24)
    )
  }()

  public static func count(profile: Int) -> Int {
    guard profile >= 0, profile < profileCount else { return 0 }
    if profile < firstDynamicProfile {
      return profile < tables.fixed.count ? tables.fixed[profile].count : 0
    }
    return 1 << (profile - dynamicCountShiftBase)
  }

  public static func color(_ reference: Int, profile: Int) -> UInt32 {
    guard profile >= 0, profile < profileCount, reference >= 0 else { return 0 }
    let table: [UInt32]
    if profile < firstDynamicProfile {
      guard profile < tables.fixed.count else { return 0 }
      table = tables.fixed[profile]
    } else {
      table = tables.global512
    }
    return reference < table.count ? table[reference] : 0
  }

  private static func unpackRGB24(_ data: Data) -> [UInt32] {
    let colorCount = data.count / rgbBytesPerColor
    var colors: [UInt32] = []
    colors.reserveCapacity(colorCount)
    data.withUnsafeBytes { raw in
      let bytes = raw.bindMemory(to: UInt8.self)
      for index in 0..<colorCount {
        let base = index * rgbBytesPerColor
        let rgb = (UInt32(bytes[base]) << redShift)
          | (UInt32(bytes[base + 1]) << greenShift)
          | UInt32(bytes[base + 2])
        colors.append(rgb)
      }
    }
    return colors
  }
}
