import Foundation
internal import MC1FFIBindings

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
