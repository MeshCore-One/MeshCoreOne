import Foundation

public enum PathEncoding {
  public static let maxPathHashMode = 2
  public static let maxHopCount = 63
  public static let maxPathBytes = 64
  fileprivate static let hopCountMask: UInt8 = 63
  fileprivate static let reservedMode: UInt8 = 3
  fileprivate static let modeShift = 6
  fileprivate static let validHashSizeRange = 1...3
}

public struct PathLenDecoded: Sendable {
  public let hashSize: Int
  public let hopCount: Int
  public let byteLength: Int
}

public func decodePathLen(_ encoded: UInt8) -> PathLenDecoded? {
  let mode = encoded >> PathEncoding.modeShift
  guard mode < PathEncoding.reservedMode else { return nil }
  let hashSize = Int(mode) + 1
  let hopCount = Int(encoded & PathEncoding.hopCountMask)
  let byteLength = hashSize * hopCount
  guard byteLength <= PathEncoding.maxPathBytes else { return nil }
  return PathLenDecoded(hashSize: hashSize, hopCount: hopCount, byteLength: byteLength)
}

public func encodePathLen(hashSize: Int, hopCount: Int) -> UInt8 {
  precondition(PathEncoding.validHashSizeRange ~= hashSize, "hashSize must be 1, 2, or 3")
  let mode = UInt8(hashSize - 1)
  let maxHops = min(PathEncoding.maxHopCount, PathEncoding.maxPathBytes / hashSize)
  let hops = UInt8(max(0, min(hopCount, maxHops)))
  return (mode << PathEncoding.modeShift) | hops
}
