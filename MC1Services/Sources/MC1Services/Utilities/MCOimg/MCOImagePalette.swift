import Foundation
internal import MC1FFIBindings
import Synchronization

public enum MCOImagePalette {
  public static let profileCount = 16
  public static let firstDynamicProfile = 9
  public static let dynamic512Profile = 15

  private static let rgbaBytesPerColor = 4
  private static let referenceBytesPerEntry = 2
  private static let redShift = 16
  private static let greenShift = 8
  private static let byteBits = 8

  private struct CachedTable: Sendable {
    let colors: [UInt32]
    let references: [Int]
    let storedByReference: [Int: Int]
    let whiteReference: Int
    let blackReference: Int
  }

  private static let cache = Mutex<[CachedTable?]>(Array(repeating: nil, count: profileCount))

  public static func count(profile: Int) -> Int {
    table(for: profile)?.references.count ?? 0
  }

  public static func colors(profile: Int) -> [UInt32] {
    table(for: profile)?.colors ?? []
  }

  public static func color(_ reference: Int, profile: Int) -> UInt32 {
    guard (0..<profileCount).contains(profile), reference >= 0 else { return 0 }
    let lookupProfile = profile >= firstDynamicProfile ? dynamic512Profile : profile
    guard let colors = table(for: lookupProfile)?.colors, colors.indices.contains(reference) else {
      return 0
    }
    return colors[reference]
  }

  public static func white(profile: Int) -> Int {
    table(for: profile)?.whiteReference ?? 0
  }

  public static func black(profile: Int) -> Int {
    table(for: profile)?.blackReference ?? 0
  }

  public static func ref(fromStored value: Int, profile: Int) throws -> Int {
    guard let references = table(for: profile)?.references, references.indices.contains(value) else {
      throw MCOImageCodecError.damaged
    }
    return references[value]
  }

  public static func stored(fromRef value: Int, profile: Int) throws -> Int {
    guard let index = table(for: profile)?.storedByReference[value] else {
      throw MCOImageCodecError.damaged
    }
    return index
  }

  static func profileReferences(_ profile: Int) -> [Int] {
    table(for: profile)?.references ?? []
  }

  private static func table(for profile: Int) -> CachedTable? {
    guard (0..<profileCount).contains(profile) else { return nil }
    if let cached = cache.withLock({ $0[profile] }) {
      return cached
    }
    guard let raw = mcoImagePaletteTable(profile: UInt8(profile)) else { return nil }
    let unpacked = unpack(raw)
    return cache.withLock { slots in
      if let existing = slots[profile] {
        return existing
      }
      slots[profile] = unpacked
      return unpacked
    }
  }

  private static func unpack(_ table: McoImagePaletteTable) -> CachedTable {
    let colorCount = table.colorsRgba.count / rgbaBytesPerColor
    var colors: [UInt32] = []
    colors.reserveCapacity(colorCount)
    table.colorsRgba.withUnsafeBytes { raw in
      let bytes = raw.bindMemory(to: UInt8.self)
      for index in 0..<colorCount {
        let base = index * rgbaBytesPerColor
        let rgb = (UInt32(bytes[base]) << redShift)
          | (UInt32(bytes[base + 1]) << greenShift)
          | UInt32(bytes[base + 2])
        colors.append(rgb)
      }
    }

    let referenceCount = table.referencesLe.count / referenceBytesPerEntry
    var references: [Int] = []
    references.reserveCapacity(referenceCount)
    var storedByReference: [Int: Int] = [:]
    storedByReference.reserveCapacity(referenceCount)
    table.referencesLe.withUnsafeBytes { raw in
      let bytes = raw.bindMemory(to: UInt8.self)
      for index in 0..<referenceCount {
        let base = index * referenceBytesPerEntry
        let reference = Int(UInt16(bytes[base]) | (UInt16(bytes[base + 1]) << byteBits))
        references.append(reference)
        storedByReference[reference] = index
      }
    }

    return CachedTable(
      colors: colors,
      references: references,
      storedByReference: storedByReference,
      whiteReference: Int(table.whiteRef),
      blackReference: Int(table.blackRef)
    )
  }
}
