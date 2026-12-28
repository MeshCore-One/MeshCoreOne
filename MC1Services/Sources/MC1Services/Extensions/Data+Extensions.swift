import Foundation

public extension Data {
  /// Converts data to an uppercase hex string with an optional separator between bytes.
  /// Display-only formatting; identity comparisons and serialization use the
  /// lowercase `hexString` property.
  /// - Parameter separator: String to insert between each byte (default: none)
  /// - Returns: Uppercase hex string representation
  func uppercaseHexString(separator: String = "") -> String {
    map { String(format: "%02X", $0) }.joined(separator: separator)
  }

  /// Splits hop bytes into `hashSize`-byte chunks, each re-based to its own `Data` so a slice
  /// indexes from zero. A non-positive `hashSize` returns none instead of trapping in `stride(by:)`.
  internal func pathHopChunks(hashSize: Int) -> [Data] {
    guard hashSize > 0 else { return [] }
    return stride(from: 0, to: count, by: hashSize).map { offset in
      let start = index(startIndex, offsetBy: offset)
      let end = index(start, offsetBy: Swift.min(hashSize, count - offset))
      return Data(self[start..<end])
    }
  }

  /// `pathHopChunks(hashSize:)` paired with each chunk's uppercase display hex.
  func pathHops(hashSize: Int) -> [(data: Data, hex: String)] {
    pathHopChunks(hashSize: hashSize).map { ($0, $0.uppercaseHexString()) }
  }

  /// Initialize Data from a hex string
  /// - Parameter hexString: Hex string (e.g., "AABBCC" or "AA BB CC")
  init?(hexString: String) {
    let hex = hexString.filter(\.isHexDigit).uppercased()
    guard hex.count % 2 == 0 else { return nil }

    var data = Data()
    var index = hex.startIndex

    while index < hex.endIndex {
      let nextIndex = hex.index(index, offsetBy: 2)
      guard let byte = UInt8(hex[index..<nextIndex], radix: 16) else { return nil }
      data.append(byte)
      index = nextIndex
    }

    self = data
  }

  private static let lowercaseHexDigits = Array("0123456789abcdef".utf8)

  var hexString: String {
    var chars = [UInt8](repeating: 0, count: count * 2)
    for (i, byte) in enumerated() {
      chars[i * 2] = Self.lowercaseHexDigits[Int(byte >> 4)]
      chars[i * 2 + 1] = Self.lowercaseHexDigits[Int(byte & 0x0F)]
    }
    return String(decoding: chars, as: UTF8.self)
  }

  func readUInt16LE(at offset: Int) -> UInt16 {
    guard offset + 2 <= count else { return 0 }
    return dropFirst(offset).withUnsafeBytes {
      UInt16(littleEndian: $0.loadUnaligned(as: UInt16.self))
    }
  }

  func paddedOrTruncated(to length: Int) -> Data {
    guard length >= 0 else { return Data() }
    if count >= length {
      return Data(prefix(length))
    }
    return self + Data(repeating: 0, count: length - count)
  }

  mutating func appendLittleEndian(_ value: UInt32) {
    Swift.withUnsafeBytes(of: value.littleEndian) { append(contentsOf: $0) }
  }

  mutating func appendLittleEndian(_ value: Int32) {
    Swift.withUnsafeBytes(of: value.littleEndian) { append(contentsOf: $0) }
  }
}

public extension String {
  func utf8Prefix(maxBytes: Int) -> String {
    guard maxBytes > 0 else { return "" }

    var byteCount = 0
    var endIndex = startIndex
    for character in self {
      let charBytes = character.utf8.count
      if byteCount + charBytes > maxBytes { break }
      byteCount += charBytes
      endIndex = index(after: endIndex)
    }
    return String(self[startIndex..<endIndex])
  }

  func utf8PaddedOrTruncated(to length: Int) -> Data {
    let truncated = utf8Prefix(maxBytes: length)
    return Data(truncated.utf8).paddedOrTruncated(to: length)
  }
}
