internal import MC1FFIBindings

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
