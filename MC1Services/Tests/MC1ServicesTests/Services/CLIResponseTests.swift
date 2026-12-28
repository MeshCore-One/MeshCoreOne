import Foundation
@testable import MC1Services
import Testing

@Suite("CLIResponse parsing")
struct CLIResponseTests {
  // MARK: - TX Power

  @Test
  func `Bare integer parses as TX power`() {
    #expect(CLIResponse.parse("> 22", forQuery: "get tx") == .txPower(22))
    #expect(CLIResponse.parse("-5", forQuery: "get tx") == .txPower(-5))
  }

  @Test
  func `Obsolete ZephCore apc annotations remain raw`() {
    #expect(CLIResponse.parse("> 22dBm (apc=off)", forQuery: "get tx") == .raw("22dBm (apc=off)"))
    #expect(CLIResponse.parse(
      "> 16dBm (apc=on max=22 reduction=6 margin=18.5 target=16)",
      forQuery: "get tx"
    ) == .raw("16dBm (apc=on max=22 reduction=6 margin=18.5 target=16)"))
  }

  @Test
  func `Radio CSV never parses as TX power`() {
    // A "get radio" reply misattributed to "get tx" once showed 910 dBm for a
    // 910.525 MHz repeater; the leading integer of a decimal or CSV must not match.
    #expect(CLIResponse.parse("> 910.525,62.500,7,7", forQuery: "get tx") == .raw("910.525,62.500,7,7"))
    #expect(CLIResponse.parse("910.5", forQuery: "get tx") == .raw("910.5"))
  }

  // MARK: - Radio

  @Test
  func `Radio CSV parses only for the radio query`() {
    #expect(CLIResponse.parse("> 915.000,250.0,10,5", forQuery: "get radio")
      == .radio(frequency: 915.0, bandwidth: 250.0, spreadingFactor: 10, codingRate: 5))
    #expect(CLIResponse.parse("> 22", forQuery: "get radio") == .raw("22"))
  }

  // MARK: - Device Time

  @Test
  func `Clock reply parses as device time only for the clock query`() {
    #expect(CLIResponse.parse("06:40 - 18/4/2025 UTC", forQuery: "clock")
      == .deviceTime("06:40 - 18/4/2025 UTC"))
    // The ":" + "/" shape also appears in free-form text; without the clock
    // query it must stay raw instead of being adopted as a timestamp.
    #expect(CLIResponse.parse("Contact: Alex / 145.230") == .raw("Contact: Alex / 145.230"))
    #expect(CLIResponse.parse("06:40 - 18/4/2025 UTC", forQuery: "get radio")
      == .raw("06:40 - 18/4/2025 UTC"))
  }

  // MARK: - RemoteCLINoReplyCommand

  @Test(arguments: ["reboot", "reboot now", "rebooted", "clkreboot"])
  func `reboot verbs match`(command: String) {
    #expect(RemoteCLINoReplyCommand(command) == .reboot)
  }

  @Test(arguments: ["poweroff", "poweroffx", "shutdown"])
  func `power off verbs match`(command: String) {
    #expect(RemoteCLINoReplyCommand(command) == .powerOff)
  }

  @Test(arguments: ["Reboot", " SHUTDOWN ", "get reboot", ""])
  func `other text does not match`(command: String) {
    #expect(RemoteCLINoReplyCommand(command) == nil)
  }
}
