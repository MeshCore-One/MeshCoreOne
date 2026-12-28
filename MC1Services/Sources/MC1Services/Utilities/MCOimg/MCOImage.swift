import Foundation
internal import MC1FFIBindings

public enum MCOImageCodecError: Error, Equatable {
  case unsupported
  case damaged
}

extension MCOImageCodecError {
  init(_ ffi: McoImageError) {
    switch ffi {
    case .Unsupported:
      self = .unsupported
    case .Damaged:
      self = .damaged
    }
  }
}

public enum MCOImageRasterTransport: Sendable, Equatable {
  case direct
  case channelText
  case channelData

  var ffi: McoRasterTransport {
    switch self {
    case .direct: .direct
    case .channelText: .channelText
    case .channelData: .channelData
    }
  }
}

public struct MCOImageEncodedRaster: Sendable, Equatable {
  public let text: String
  public let wireByteCount: Int

  public init(text: String, wireByteCount: Int) {
    self.text = text
    self.wireByteCount = wireByteCount
  }
}

public enum MCOImageContent: Sendable, Hashable {
  case raster(MCOImageRaster)
  case document(MCOImageV4Document)
  case unsupported
  case damaged
}

extension MCOImageContent {
  init(_ ffi: McoImageContent) {
    switch ffi {
    case let .raster(image):
      self = .raster(MCOImageRaster(image))
    case let .document(document):
      self = .document(MCOImageV4Document(document))
    case .unsupported:
      self = .unsupported
    case .damaged:
      self = .damaged
    }
  }
}

public struct MCOImageRaster: Sendable, Hashable {
  public let width: Int
  public let height: Int
  public let profile: Int
  public let pixels: [UInt16]
  public let transparentColor: Int?

  public init(width: Int, height: Int, profile: Int, pixels: [UInt16], transparentColor: Int? = nil) {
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
    var pixels: [UInt16] = []
    pixels.reserveCapacity(count)
    ffi.pixelsLe.withUnsafeBytes { raw in
      let bytes = raw.bindMemory(to: UInt8.self)
      for index in 0..<count {
        let base = index * Self.bytesPerPixel
        let value = UInt16(bytes[base]) | (UInt16(bytes[base + 1]) << Self.byteBits)
        pixels.append(value)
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
    for value in pixels {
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

public struct MCOImageV4Point: Sendable, Hashable {
  public let x: Int
  public let y: Int

  public init(x: Int, y: Int) {
    self.x = x
    self.y = y
  }
}

extension MCOImageV4Point {
  init(_ ffi: McoImageV4Point) {
    self.x = Int(ffi.x)
    self.y = Int(ffi.y)
  }
}

public struct MCOImageV4Style: Sendable, Hashable {
  public let fillColor: Int?
  public let strokeColor: Int?
  public let strokeWidth: Int

  public init(fillColor: Int?, strokeColor: Int?, strokeWidth: Int) {
    self.fillColor = fillColor
    self.strokeColor = strokeColor
    self.strokeWidth = strokeWidth
  }
}

extension MCOImageV4Style {
  init(_ ffi: McoImageV4Style) {
    self.fillColor = ffi.fillColor.map(Int.init)
    self.strokeColor = ffi.strokeColor.map(Int.init)
    self.strokeWidth = Int(ffi.strokeWidth)
  }
}

public enum MCOImageFigure: Sendable, Hashable {
  case dot(MCOImageV4Point, MCOImageV4Style)
  case line(MCOImageV4Point, MCOImageV4Point, MCOImageV4Style)
  case rectangle(MCOImageV4Point, MCOImageV4Point, MCOImageV4Point, MCOImageV4Style)
  case ellipse(MCOImageV4Point, MCOImageV4Point, MCOImageV4Point, MCOImageV4Style)
  case path([MCOImageV4Point], closed: Bool, MCOImageV4Style)
  case wave(MCOImageV4Point, MCOImageV4Point, depth: Int, closed: Bool, MCOImageV4Style)
  case text(origin: MCOImageV4Point, width: Int?, alignment: Int, fontSize: Int, text: String, MCOImageV4Style)
  case raster(origin: MCOImageV4Point, image: MCOImageRaster)

  public var style: MCOImageV4Style {
    switch self {
    case let .dot(_, style), let .line(_, _, style), let .rectangle(_, _, _, style),
         let .ellipse(_, _, _, style), let .path(_, _, style), let .wave(_, _, _, _, style),
         let .text(_, _, _, _, _, style): style
    case .raster: MCOImageV4Style(fillColor: nil, strokeColor: nil, strokeWidth: 1)
    }
  }
}

extension MCOImageFigure {
  private static let bytesPerPathPoint = 4
  private static let yOffset = 2
  private static let byteBits = 8

  init(_ op: McoDrawOp) {
    switch op {
    case let .dot(point, style):
      self = .dot(MCOImageV4Point(point), MCOImageV4Style(style))
    case let .line(start, end, style):
      self = .line(MCOImageV4Point(start), MCOImageV4Point(end), MCOImageV4Style(style))
    case let .rectangle(first, second, third, style):
      self = .rectangle(
        MCOImageV4Point(first),
        MCOImageV4Point(second),
        MCOImageV4Point(third),
        MCOImageV4Style(style)
      )
    case let .ellipse(first, second, third, style):
      self = .ellipse(
        MCOImageV4Point(first),
        MCOImageV4Point(second),
        MCOImageV4Point(third),
        MCOImageV4Style(style)
      )
    case let .path(pointsI16Le, closed, style):
      self = .path(Self.unpackPathPoints(pointsI16Le), closed: closed, MCOImageV4Style(style))
    case let .wave(start, end, depth, closed, style):
      self = .wave(
        MCOImageV4Point(start),
        MCOImageV4Point(end),
        depth: Int(depth),
        closed: closed,
        MCOImageV4Style(style)
      )
    case let .text(origin, width, alignment, fontSize, text, style):
      self = .text(
        origin: MCOImageV4Point(origin),
        width: width.map(Int.init),
        alignment: Int(alignment),
        fontSize: Int(fontSize),
        text: text,
        MCOImageV4Style(style)
      )
    case let .raster(origin, image):
      self = .raster(origin: MCOImageV4Point(origin), image: MCOImageRaster(image))
    }
  }

  private static func unpackPathPoints(_ data: Data) -> [MCOImageV4Point] {
    let count = data.count / bytesPerPathPoint
    var points: [MCOImageV4Point] = []
    points.reserveCapacity(count)
    data.withUnsafeBytes { raw in
      let bytes = raw.bindMemory(to: UInt8.self)
      for index in 0..<count {
        let base = index * bytesPerPathPoint
        let xBits = UInt16(bytes[base]) | (UInt16(bytes[base + 1]) << byteBits)
        let yBits = UInt16(bytes[base + yOffset]) | (UInt16(bytes[base + yOffset + 1]) << byteBits)
        points.append(MCOImageV4Point(x: Int(Int16(bitPattern: xBits)), y: Int(Int16(bitPattern: yBits))))
      }
    }
    return points
  }
}

public struct MCOImageV4Document: Sendable, Hashable {
  public let width: Int
  public let height: Int
  public let profile: Int
  public let backgroundColor: Int?
  public let figures: [MCOImageFigure]
}

extension MCOImageV4Document {
  init(_ ffi: McoImageV4Document) {
    self.width = Int(ffi.width)
    self.height = Int(ffi.height)
    self.profile = Int(ffi.profile)
    self.backgroundColor = ffi.backgroundColor.map(Int.init)
    self.figures = ffi.ops.map(MCOImageFigure.init)
  }
}
