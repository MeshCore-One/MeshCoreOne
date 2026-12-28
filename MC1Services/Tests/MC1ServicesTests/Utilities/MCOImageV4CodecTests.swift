import Foundation
import MC1FFIBindings
@testable import MC1Services
import Testing

struct MCOImageV4CodecTests {
  @Test func `decodes empty vector document via FFI seam`() {
    let text = "im4:" + encodeBase91(data: Data([0, 0, 0, 0]))
    guard case let .document(document) = MCOImageCodec.content(from: text) else {
      Issue.record("Expected empty V4 document")
      return
    }
    #expect(document.width == 1)
    #expect(document.height == 1)
    #expect(document.profile == 0)
    #expect(document.figures.isEmpty)
  }

  @Test func `maps reserved mode and truncation errors across FFI seam`() {
    #expect(MCOImageCodec.content(from: "im4:" + encodeBase91(data: Data([0, 2, 0]))) == .unsupported)
    #expect(MCOImageCodec.content(from: "im4:" + encodeBase91(data: Data([0]))) == .damaged)
  }

  @Test func `bounds zero delta repeat expansion before allocating`() {
    let supportedText = "im4:" + encodeBase91(data: repeatedDots(count: 4095))
    guard case let .document(supported) = MCOImageCodec.content(from: supportedText) else {
      Issue.record("Expected 4096-dot V4 document")
      return
    }
    #expect(supported.figures.count == 4096)

    let amplified = repeatedDots(count: 1 << 30)
    #expect(amplified.count < 20)
    #expect(MCOImageCodec.content(from: "im4:" + encodeBase91(data: amplified)) == .unsupported)
  }

  @Test func `bounds nested group depth`() {
    guard case let .document(supported) = MCOImageCodec.content(from: "im4:" + encodeBase91(data: nestedGroups(depth: 64))) else {
      Issue.record("Expected depth-64 group document")
      return
    }
    #expect(supported.figures.count == 1)
    #expect(MCOImageCodec.content(from: "im4:" + encodeBase91(data: nestedGroups(depth: 65))) == .unsupported)
  }

  @Test func `bounds expanded text figures and UTF-16 budget before allocating`() {
    guard case let .document(sixtyFourText) = MCOImageCodec.content(from: "im4:" + encodeBase91(data: repeatedText("x", totalCount: 64))) else {
      Issue.record("Expected 64-text V4 document")
      return
    }
    #expect(sixtyFourText.figures.count == 64)
    #expect(MCOImageCodec.content(from: "im4:" + encodeBase91(data: repeatedText("x", totalCount: 65))) == .unsupported)
    #expect(MCOImageCodec.content(from: "im4:" + encodeBase91(data: repeatedText(String(repeating: "a", count: 18), totalCount: 58))) == .unsupported)
  }

  private func repeatedDots(count: Int) -> Data {
    var bits = FixtureBits()
    bits.dot()
    bits.put(15, 4)
    bits.put(12, 4)
    bits.put(1, 1)
    bits.put(1, 1)
    bits.put(0, 2)
    bits.put(0, 3)
    bits.put(0, 3)
    bits.compact(count - 2)
    bits.put(0, 1)
    return bits.body()
  }

  private func nestedGroups(depth: Int) -> Data {
    var bits = FixtureBits()
    for _ in 0..<depth {
      bits.put(15, 4)
      bits.put(13, 4)
      bits.compact(0)
    }
    bits.dot()
    return bits.body()
  }

  private func repeatedText(_ string: String, totalCount: Int) -> Data {
    var bits = FixtureBits()
    bits.text(string)
    let repeatCount = totalCount - 1
    if repeatCount >= 2 {
      bits.put(15, 4)
      bits.put(12, 4)
      bits.put(1, 1)
      bits.put(1, 1)
      bits.put(0, 2)
      bits.put(0, 3)
      bits.put(0, 3)
      bits.compact(repeatCount - 2)
      bits.put(0, 1)
    }
    return bits.body()
  }

  private struct FixtureBits {
    private var bits = [Int](repeating: 0, count: 15)

    mutating func put(_ value: Int, _ count: Int) {
      for shift in 0..<count {
        bits.append((value >> shift) & 1)
      }
    }

    mutating func compact(_ value: Int) {
      if value <= 3 { put(0, 1); put(value, 2) } else if value <= 19 {
        put(1, 2); put(value - 4, 4)
      } else if value <= 275 { put(3, 3); put(value - 20, 8) } else {
        put(7, 3)
        var remaining = value
        repeat {
          let low = remaining & 0x7F
          remaining >>= 7
          put(low | (remaining == 0 ? 0 : 0x80), 8)
        } while remaining != 0
      }
    }

    mutating func dot() {
      put(4, 4); put(1, 2); put(1, 2)
    }

    mutating func text(_ value: String) {
      put(15, 4)
      put(15, 4)
      put(0, 4)
      put(1, 2); put(1, 2)
      put(0, 3)
      let payload = Data([0x23, 0x90] + Array(value.utf8))
      let bitLength = payload.count * 8
      compact(bitLength)
      for index in 0..<bitLength {
        let bit = (payload[index / 8] >> (7 - index % 8)) & 1
        put(Int(bit), 1)
      }
    }

    mutating func body() -> Data {
      put(0, 4)
      var bytes = [UInt8](repeating: 0, count: (bits.count + 7) / 8)
      for (index, bit) in bits.enumerated() where bit != 0 {
        bytes[index / 8] |= 1 << (index % 8)
      }
      return Data([0] + bytes)
    }
  }
}
