internal import MC1FFIBindings

public struct MCOImageV4Style: Sendable, Hashable {
  public var fillColor: Int?
  public var strokeColor: Int?
  public var strokeWidth: Int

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
