import Foundation
@testable import MC1Services
import Testing

@Suite("Log redaction")
struct LogRedactionTests {
  @Test
  func `cliResponse clamps negative and oversized maxGraphemes without trapping`() {
    #expect(LogRedaction.cliResponse("abcdef", maxGraphemes: -1) == "...")
    #expect(LogRedaction.cliResponse("abcdef", maxGraphemes: .max) == "abcdef")
  }

  private struct RedactionVectors: Decodable {
    struct TextVector: Decodable {
      let label: String
      let input: String
      let expected: String
    }

    struct CLIResponseVector: Decodable {
      let label: String
      let response: String
      let command: String?
      let maxGraphemes: Int
      let expected: String
    }

    let cliCommand: [TextVector]
    let cliResponse: [CLIResponseVector]
    let redactText: [TextVector]
    let nodeName: [TextVector]
  }

  @Test
  func `matches shared redaction vectors fixture`() throws {
    let fixtureURL = URL(fileURLWithPath: #filePath)
      .deletingLastPathComponent()
      .appendingPathComponent("../../../../fixtures/logging/redaction-vectors.json")
      .standardizedFileURL
    let decoder = JSONDecoder()
    decoder.keyDecodingStrategy = .convertFromSnakeCase
    let vectors = try decoder.decode(RedactionVectors.self, from: Data(contentsOf: fixtureURL))

    try #require(!vectors.cliCommand.isEmpty)
    try #require(!vectors.cliResponse.isEmpty)
    try #require(!vectors.redactText.isEmpty)
    try #require(!vectors.nodeName.isEmpty)

    for vector in vectors.cliCommand {
      #expect(LogRedaction.cliCommand(vector.input) == vector.expected, "\(vector.label)")
    }

    for vector in vectors.cliResponse {
      #expect(
        LogRedaction.cliResponse(vector.response, command: vector.command, maxGraphemes: vector.maxGraphemes)
          == vector.expected,
        "\(vector.label)"
      )
    }

    for vector in vectors.redactText {
      let actual = LogRedaction.redactText(vector.input)
      #expect(actual == vector.expected, "\(vector.label)")
      #expect(LogRedaction.redactText(vector.expected) == vector.expected, "\(vector.label) (idempotent)")
    }

    for vector in vectors.nodeName {
      #expect(LogRedaction.nodeName(vector.input) == vector.expected, "\(vector.label)")
    }
  }
}
