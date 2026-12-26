import Foundation
import MC1Services

extension NodeConfigImportState {
  enum Confirmation {
    case config(Preview)

    var input: Input {
      switch self {
      case let .config(preview): preview.input
      }
    }
  }
}
