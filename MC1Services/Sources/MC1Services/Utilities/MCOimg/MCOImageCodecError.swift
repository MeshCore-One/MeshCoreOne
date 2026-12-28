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
