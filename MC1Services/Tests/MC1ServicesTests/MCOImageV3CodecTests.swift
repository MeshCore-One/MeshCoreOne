import Foundation
@testable import MC1Services
import Testing

struct MCOImageV3CodecTests {
  @Test func `encodeRaster round-trips across transports and profiles`() throws {
    let image = MCOImageRaster(width: 4, height: 2, profile: 2, pixels: [0, 1, 2, 3, 4, 5, 6, 7], transparentColor: 0)
    let direct = try MCOImageCodec.encodeRaster(image, transport: .direct, senderNameByteCount: 0, nonce: 0x2A)
    #expect(direct.text.hasPrefix("im3:"))
    #expect(direct.wireByteCount == direct.text.utf8.count)
    #expect(MCOImageCodec.content(from: direct.text) == .raster(image))

    let channelText = try MCOImageCodec.encodeRaster(image, transport: .channelText, senderNameByteCount: 5, nonce: 0x2A)
    #expect(channelText.text == direct.text)
    #expect(channelText.wireByteCount == 5 + ProtocolLimits.channelSenderPrefixSeparatorUTF8Count + direct.text.utf8.count)

    let channelData = try MCOImageCodec.encodeRaster(image, transport: .channelData, senderNameByteCount: 5, nonce: 0x2A)
    #expect(channelData.text.hasPrefix("im4:"))
    guard case let .document(document) = MCOImageCodec.content(from: channelData.text) else {
      Issue.record("Expected wrapped V4 document for channelData raster")
      return
    }
    #expect(document.width == 4)
    #expect(document.height == 2)
    #expect(document.profile == 2)
    #expect(document.figures.count == 1)
    guard case let .raster(_, embedded) = document.figures[0] else {
      Issue.record("Expected embedded raster figure")
      return
    }
    #expect(embedded == image)
  }

  @Test func `rejects invalid pixel references and dimensions`() {
    for image in [
      MCOImageRaster(width: 0, height: 1, profile: 0, pixels: []),
      MCOImageRaster(width: 257, height: 1, profile: 0, pixels: Array(repeating: 0, count: 257)),
      MCOImageRaster(width: 1, height: 1, profile: 16, pixels: [0]),
      MCOImageRaster(width: 1, height: 1, profile: 9, pixels: [1]),
      MCOImageRaster(width: 2, height: 2, profile: 0, pixels: [0])
    ] {
      #expect(throws: MCOImageCodecError.damaged) {
        try MCOImageCodec.encodeRaster(image, transport: .direct, senderNameByteCount: 0, nonce: 0)
      }
    }
    #expect(MCOImageCodec.content(from: "im3:A\\") == nil)
    #expect(MCOImageCodec.content(from: "im3:!") == .damaged)
    #expect(MCOImageCodec.content(from: "im5:AA") == .unsupported)
    #expect(MCOImageCodec.content(from: "hello world") == nil)
  }

  @Test func `palettes preserve counts and chromatic RGB24 channel ordering`() {
    let expectedCounts = [2, 4, 8, 16, 32, 64, 16, 32, 8, 8, 16, 32, 64, 128, 256, 512]
    for (profile, expected) in expectedCounts.enumerated() {
      #expect(MCOImagePalette.count(profile: profile) == expected)
    }
    #expect(MCOImagePalette.count(profile: -1) == 0)
    #expect(MCOImagePalette.count(profile: 16) == 0)

    #expect(MCOImagePalette.color(0, profile: 2) == 0xFFFFFF)
    #expect(MCOImagePalette.color(2, profile: 2) == 0x000000)
    #expect(MCOImagePalette.color(3, profile: 2) == 0xFE2400)
    #expect(MCOImagePalette.color(4, profile: 2) == 0xF1D100)
    #expect(MCOImagePalette.color(6, profile: 2) == 0x3D69FF)

    #expect(MCOImagePalette.color(5, profile: 3) == 0xFF8400)
    #expect(MCOImagePalette.color(11, profile: 3) == 0x7FDCFF)

    #expect(MCOImagePalette.color(1, profile: 9) == 0xF1D3B3)
    #expect(MCOImagePalette.color(4, profile: 15) == 0x9B633E)
    #expect(MCOImagePalette.color(63, profile: 15) == 0x000000)
    #expect(MCOImagePalette.color(512, profile: 15) == 0)
  }
}
