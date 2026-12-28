internal import MC1FFIBindings

public struct MCOImageV4Document: Sendable, Hashable {
  public let width: Int
  public let height: Int
  public let profile: Int
  public let backgroundColor: Int?
  public let figures: [MCOImageFigure]
  public let targetName: String?
  public let replyTimestamp: UInt32?
}

extension MCOImageV4Document {
  init(_ ffi: McoImageV4Document) {
    self.width = Int(ffi.width)
    self.height = Int(ffi.height)
    self.profile = Int(ffi.profile)
    self.backgroundColor = ffi.backgroundColor.map(Int.init)
    self.figures = ffi.ops.map(MCOImageFigure.init)
    self.targetName = ffi.targetName
    self.replyTimestamp = ffi.replyTimestamp
  }
}
