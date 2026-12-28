import Foundation
internal import MC1FFIBindings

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
