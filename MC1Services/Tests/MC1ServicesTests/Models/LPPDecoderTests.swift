import Foundation
@testable import MC1Services
import Testing

@Suite("LPP Decoder")
struct LPPDecoderTests {
  @Test(arguments: [
    ([UInt8(0x01), 0x75, 0x80, 0x00], -32.768),
    ([UInt8(0x01), 0x75, 0xFF, 0xF4], -0.012),
    ([UInt8(0x01), 0x75, 0x00, 0x00], 0.0),
    ([UInt8(0x01), 0x75, 0x7F, 0xFF], 32.767),
  ])
  func `current decodes signed milliamps`(
    bytes: [UInt8],
    expectedAmps: Double
  ) throws {
    let reading = try #require(LPPDecoder.decode(Data(bytes)).first)
    #expect(reading.channel == 1)
    #expect(reading.type == .current)
    #expect(reading.value == .float(expectedAmps))
  }

  @Test
  func `stops on channel zero padding sentinel`() {
    var payload = Data([0x01, 0x75, 0xFF, 0x83])
    payload.append(Data(repeating: 0x00, count: 12))

    let points = LPPDecoder.decode(payload)
    #expect(points == [
      LPPDataPoint(channel: 1, type: .current, value: .float(-0.125)),
    ])
  }

  @Test
  func `skips variable-length polyline records and decodes following sensors`() {
    let payload = Data([
      0x01, 0xF0, 0x08, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x02,
      0x02, 0x67, 0x00, 0xFF,
      0x03, 0xFA, 0x01,
    ])

    let points = LPPDecoder.decode(payload)
    #expect(points == [
      LPPDataPoint(channel: 2, type: .temperature, value: .float(25.5)),
    ])
  }

  @Test
  func `skips polyline with delta bytes and rejects malformed polyline lengths`() {
    let validWithDeltas = Data([
      0x01, 0xF0, 0x0A, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x02, 0x11, 0x22,
      0x02, 0x67, 0x00, 0x64,
    ])
    #expect(LPPDecoder.decode(validWithDeltas) == [
      LPPDataPoint(channel: 2, type: .temperature, value: .float(10.0)),
    ])

    let tooSmallLength = Data([0x01, 0xF0, 0x07, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x02, 0x02, 0x67, 0x00, 0x64])
    #expect(LPPDecoder.decode(tooSmallLength).isEmpty)

    let truncatedPolyline = Data([0x01, 0xF0, 0x08, 0x01, 0x00, 0x00])
    #expect(LPPDecoder.decode(truncatedPolyline).isEmpty)
  }

  @Test
  func `decodes non-zero startIndex Data slices`() {
    let prefixed = Data([
      0xDE, 0xAD,
      0x01, 0xF0, 0x08, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x02,
      0x02, 0x67, 0x00, 0xFF,
      0x00, 0x00, 0x00,
    ])
    let slice = prefixed[2...]
    #expect(slice.startIndex == 2)
    #expect(LPPDecoder.decode(slice) == [
      LPPDataPoint(channel: 2, type: .temperature, value: .float(25.5)),
    ])
  }
}
