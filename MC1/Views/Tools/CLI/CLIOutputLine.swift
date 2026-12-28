import SwiftUI

enum CLIOutputType {
  case command // User-entered command (echoed)
  case success // Success/acknowledgment
  case error // Error message
  case response // Node response data

  var color: Color {
    switch self {
    case .command: .secondary
    case .success: .green
    case .error: .orange
    case .response: .primary
    }
  }
}

struct CLIOutputLine: Identifiable {
  let id = UUID()
  let text: String
  let type: CLIOutputType
  let timestamp = Date()

  static func responseBlock(containing line: CLIOutputLine, in outputLines: [CLIOutputLine]) -> String {
    guard let index = outputLines.firstIndex(where: { $0.id == line.id }) else {
      return line.text
    }
    if line.type == .command {
      if let range = line.text.range(of: "> ") {
        return String(line.text[range.upperBound...])
      }
      return line.text
    }
    var startIndex = index
    while startIndex > 0, outputLines[startIndex - 1].type != .command {
      startIndex -= 1
    }
    var endIndex = index
    while endIndex < outputLines.count - 1, outputLines[endIndex + 1].type != .command {
      endIndex += 1
    }
    return outputLines[startIndex...endIndex]
      .map { $0.text.hasPrefix("> ") ? String($0.text.dropFirst(2)) : $0.text }
      .joined(separator: "\n")
  }
}
