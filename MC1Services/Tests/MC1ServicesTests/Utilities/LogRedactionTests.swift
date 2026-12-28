import Foundation
@testable import MC1Services
import Testing

@Suite("Log redaction")
struct LogRedactionTests {
  @Test
  func `set wifi pwd redacts the value`() {
    let redacted = LogRedaction.cliCommand("set wifi.pwd hunter2")
    #expect(redacted == "set wifi.pwd [REDACTED]")
    #expect(!redacted.contains("hunter2"))
  }

  @Test
  func `set pin redacts the value`() {
    let redacted = LogRedaction.cliCommand("set pin 123456")
    #expect(redacted == "set pin [REDACTED]")
    #expect(!redacted.contains("123456"))
  }

  @Test
  func `set guest password redacts single and multi word values`() {
    let single = LogRedaction.cliCommand("set guest.password openSesame")
    #expect(single == "set guest.password [REDACTED]")
    #expect(!single.contains("openSesame"))

    let multi = LogRedaction.cliCommand("set guest.password correct horse battery")
    #expect(multi == "set guest.password [REDACTED]")
    #expect(!multi.contains("correct"))
    #expect(!multi.contains("battery"))
  }

  @Test
  func `password and set password redact multi word values`() {
    let bare = LogRedaction.cliCommand("password first second")
    #expect(bare == "password [REDACTED]")
    #expect(!bare.contains("first"))
    #expect(!bare.contains("second"))

    let viaSet = LogRedaction.cliCommand("set password first second")
    #expect(viaSet == "set password [REDACTED]")
    #expect(!viaSet.contains("first"))
    #expect(!viaSet.contains("second"))
  }

  @Test
  func `set bridge secret and prv key redact their values`() {
    let bridge = LogRedaction.cliCommand("set bridge.secret myBridgeSecret")
    #expect(bridge == "set bridge.secret [REDACTED]")
    #expect(!bridge.contains("myBridgeSecret"))

    let key = String(repeating: "ab", count: 64)
    let prvKey = LogRedaction.cliCommand("set prv.key \(key)")
    #expect(prvKey == "set prv.key [REDACTED]")
    #expect(!prvKey.contains(key))
  }

  @Test
  func `leading whitespace and tabs still trigger sensitive command redaction`() {
    let pin = LogRedaction.cliCommand("  \tset pin 123456")
    #expect(pin == "set pin [REDACTED]")
    #expect(!pin.contains("123456"))

    let wifi = LogRedaction.cliCommand("  set wifi.pwd secret")
    #expect(wifi == "set wifi.pwd [REDACTED]")
    #expect(!wifi.contains("secret"))

    let tabSeparated = LogRedaction.cliCommand("set guest.password\tsecret")
    #expect(tabSeparated == "set guest.password [REDACTED]")
    #expect(!tabSeparated.contains("secret"))
  }

  @Test
  func `get wifi pwd and non-secret set commands are unchanged`() {
    #expect(LogRedaction.cliCommand("get wifi.pwd") == "get wifi.pwd")
    #expect(LogRedaction.cliCommand("get guest.password") == "get guest.password")
    #expect(LogRedaction.cliCommand("set name RepeaterOne") == "set name RepeaterOne")
  }

  @Test
  func `set ro password redacts single and multi word values`() {
    let single = LogRedaction.cliCommand("set ro.password openSesame")
    #expect(single == "set ro.password [REDACTED]")
    #expect(!single.contains("openSesame"))

    let multi = LogRedaction.cliCommand("set ro.password correct horse battery")
    #expect(multi == "set ro.password [REDACTED]")
    #expect(!multi.contains("correct"))
    #expect(!multi.contains("battery"))

    let mixedCase = LogRedaction.cliCommand("SET RO.PASSWORD secret")
    #expect(mixedCase == "SET RO.PASSWORD [REDACTED]")
    #expect(!mixedCase.contains("secret"))
  }

  @Test
  func `bare set ro password and get ro password stay unredacted`() {
    #expect(LogRedaction.cliCommand("set ro.password") == "set ro.password")
    #expect(LogRedaction.cliCommand("  set ro.password   ") == "  set ro.password   ")
    #expect(LogRedaction.cliCommand("get ro.password") == "get ro.password")
  }

  @Test
  func `redactText scrubs meshcore URI secrets kv secrets and bare hex while preserving UUIDs`() {
    let uri = "share meshcore://channel?name=ops&key=deadbeef01234567&psk=cafebabe99887766#secret=topsecret"
    let redactedURI = LogRedaction.redactText(uri)
    #expect(redactedURI == "share meshcore://channel?name=ops&key=[REDACTED]&psk=[REDACTED]#secret=[REDACTED]")

    let kvLine = [
      "prv.key=abcdef",
      "wifi.pwd: hunter2",
      "wifi.password=\"space pass\"",
      "guest.password='single pass'",
      "admin.password=admSecret",
      "ro.password=readonly",
      "bridge.secret=brg",
      "password=pwSecret",
      "pin=1234",
      "secret=shh"
    ].joined(separator: " ")
    let redactedKV = LogRedaction.redactText(kvLine)
    for leaked in ["abcdef", "hunter2", "space pass", "single pass", "admSecret", "readonly", "brg", "pwSecret", "1234", "shh"] {
      #expect(!redactedKV.contains(leaked))
    }
    #expect(redactedKV.contains("ro.password=[REDACTED]"))
    #expect(redactedKV.contains("wifi.pwd: [REDACTED]"))

    let mixedURI = "Channel(uri=meshcore://channel?name=ops,password=hunter2)"
    #expect(LogRedaction.redactText(mixedURI) == "Channel(uri=meshcore://channel?name=ops,password=[REDACTED])")

    let key64 = String(repeating: "ab", count: 32)
    let secret32 = String(repeating: "cd", count: 16)
    let uuid = "12345678-1234-5678-1234-567812345678"
    let redactedHex = LogRedaction.redactText("key=\(key64) raw=\(secret32) id=\(uuid)")
    #expect(!redactedHex.contains(key64))
    #expect(!redactedHex.contains(secret32))
    #expect(redactedHex.contains(uuid))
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
