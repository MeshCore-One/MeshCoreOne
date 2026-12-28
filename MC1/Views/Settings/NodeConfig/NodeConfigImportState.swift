import Foundation
import MC1Services

enum NodeConfigImportState {
  case selectingFile
  case preview(Input)
  case preparing(Preview)
  case confirming(Confirmation)
  case applying(Application)
  case completed(Application)
  case failed(Application)

  var input: Input? {
    switch self {
    case .selectingFile: nil
    case let .preview(input): input
    case let .preparing(preview): preview.input
    case let .confirming(confirmation): confirmation.input
    case let .applying(application), let .completed(application), let .failed(application):
      application.confirmation.input
    }
  }

  var application: Application? {
    switch self {
    case let .applying(application), let .completed(application), let .failed(application):
      application
    default: nil
    }
  }

  var editable: Self {
    if let input { return .preview(input) }
    return .selectingFile
  }
}
