import Foundation
internal import MC1FFIBindings

/// Pure parsing of repeater and room CLI responses for the node settings
/// screens: clock parsing, owner-info wire mapping, and success/error
/// classification. Builds on `CLIResponse` and holds no state, so every
/// function is directly unit-testable.
public enum NodeSettingsResponseParser {
  // MARK: - Late Reply Recovery

  /// Attribution by elimination for an out-of-band CLI reply. One command is
  /// in flight per node, so a reply that no pending command claimed can only
  /// answer a command that timed out unanswered. Returns the parsed value when
  /// the reply parses to a query-specific shape for exactly one of the given
  /// queries; several matches are ambiguous, so nothing is returned.
  public static func recoveredResponse(
    _ response: String,
    unansweredQueries: Set<String>
  ) -> (query: String, value: CLIResponse)? {
    let matches = unansweredQueries.compactMap { query -> (query: String, value: CLIResponse)? in
      guard CLIResponse.isStructuredQuery(query) else { return nil }
      switch CLIResponse.parse(response, forQuery: query) {
      case .raw, .ok, .error, .unknownCommand, .version:
        // Query-independent shapes match every query equally; not attributable.
        return nil
      case let value:
        return (query, value)
      }
    }
    guard matches.count == 1, let match = matches.first else { return nil }
    return match
  }

  // MARK: - Device Clock

  private static let clockResponseDateFormat = "HH:mm d/M/yyyy"

  /// The UTC clock shape in firmware text, including inside an `OK - clock set:` reply.
  public static func clockResponseText(in text: String) -> String? {
    // Regex isn't Sendable, so the literal lives here instead of in a static.
    let clockResponseRegex = /(\d{1,2}:\d{2}) - (\d{1,2}\/\d{1,2}\/\d{4}) UTC/
    guard let match = text.firstMatch(of: clockResponseRegex) else { return nil }
    return String(match.output.0)
  }

  static func makeClockDateFormatter() -> DateFormatter {
    let formatter = DateFormatter()
    formatter.locale = Locale(identifier: "en_US_POSIX")
    formatter.calendar = Calendar(identifier: .gregorian)
    formatter.dateFormat = clockResponseDateFormat
    formatter.timeZone = TimeZone(identifier: "UTC")
    return formatter
  }

  /// Parses a firmware clock response like "06:40 - 18/4/2025 UTC" into a `Date`.
  /// Returns `nil` when the text doesn't carry the expected UTC clock shape.
  public static func utcDate(fromClockResponse response: String) -> Date? {
    // Regex isn't Sendable, so the literal lives here instead of in a static.
    let clockResponseRegex = /(\d{1,2}:\d{2}) - (\d{1,2}\/\d{1,2}\/\d{4}) UTC/
    guard let match = response.firstMatch(of: clockResponseRegex) else { return nil }

    // A fresh formatter per call keeps this Sendable; clock parsing is rare.
    let formatter = makeClockDateFormatter()
    return formatter.date(from: "\(match.output.1) \(match.output.2)")
  }

  /// Seconds the node's clock is ahead of `now`. Nil when `response` has no clock shape.
  public static func clockDrift(
    fromClockResponse response: String,
    relativeTo now: Date
  ) -> TimeInterval? {
    guard let nodeDate = utcDate(fromClockResponse: response) else { return nil }
    return nodeDate.timeIntervalSince(now)
  }

  // MARK: - Clock Sync

  /// Outcome of a `clock sync` command response.
  public enum ClockSyncOutcome: Equatable, Sendable {
    case synced
    /// Firmware refused the sync because its clock is ahead of the phone's.
    case clockAhead
    /// Firmware reported an error; `message` is the response with the
    /// "ERR: " prefix stripped and may be empty.
    case failed(message: String)
    case unexpected
  }

  private static let clockAheadErrorFragment = "clock cannot go backwards"
  private static let cliErrorPrefix = "ERR: "

  /// Classifies a `clock sync` response into a typed outcome.
  public static func classifyClockSyncResponse(_ response: String) -> ClockSyncOutcome {
    switch CLIResponse.parse(response) {
    case .ok:
      return .synced
    case let .error(message):
      if message.contains(clockAheadErrorFragment) {
        return .clockAhead
      }
      return .failed(message: message.replacing(cliErrorPrefix, with: ""))
    default:
      return .unexpected
    }
  }

  // MARK: - Password

  /// Firmware echoes "password now: {pw}" on success instead of "OK".
  private static let passwordChangedPrefix = "password now:"

  /// Whether a `password` command response indicates the change was accepted.
  public static func isPasswordChangeSuccessful(_ response: String) -> Bool {
    switch CLIResponse.parse(response) {
    case .ok:
      true
    case let .raw(text):
      text.hasPrefix(passwordChangedPrefix)
    default:
      false
    }
  }

  // MARK: - Owner Info

  /// Firmware stores owner info as a single line with "|" separating rows.
  private static let ownerInfoWireSeparator = "|"
  private static let ownerInfoDisplaySeparator = "\n"

  /// Maps the wire form ("|"-separated) to the multi-line display form.
  public static func displayOwnerInfo(fromWire wire: String) -> String {
    wire.replacing(ownerInfoWireSeparator, with: ownerInfoDisplaySeparator)
  }

  /// Maps the multi-line display form back to the "|"-separated wire form.
  public static func wireOwnerInfo(fromDisplay display: String) -> String {
    display.replacing(ownerInfoDisplaySeparator, with: ownerInfoWireSeparator)
  }

  // MARK: - Region Tree & Scope Parsing

  public struct RegionEntry: Sendable, Equatable {
    public let name: String
    public let parentName: String?
    public let depth: Int
    public let floodAllowed: Bool
    public let isHome: Bool
  }

  public enum ParsedDefaultScope: Sendable, Equatable {
    case cleared
    case named(String)
  }

  public static func parseRegionTree(_ response: String) -> [RegionEntry] {
    MC1FFIBindings.parseRegionTree(response: response).map { entry in
      RegionEntry(
        name: entry.name,
        parentName: entry.parentName,
        depth: Int(entry.depth),
        floodAllowed: entry.floodAllowed,
        isHome: entry.isHome
      )
    }
  }

  public static func parseDefaultScopeReply(_ response: String) -> ParsedDefaultScope? {
    guard let parsed = MC1FFIBindings.parseDefaultScopeReply(response: response) else {
      return nil
    }
    switch parsed {
    case .cleared:
      return .cleared
    case let .named(name):
      return .named(name)
    }
  }

  // MARK: - Settings Limits & Field Validation

  public struct SettingsLimits: Sendable, Equatable {
    public let ownerInfoMaxLength: Int
    public let advertIntervalMinutesRange: ClosedRange<Int>
    public let floodIntervalHoursRange: ClosedRange<Int>
    public let floodMaxHopsRange: ClosedRange<Int>
    public let maxNodeNameBytes: Int
    public let maxRegionNameBytes: Int
    public let firmwareRegionDumpMaxPayloadBytes: Int
    public let latitudeRange: ClosedRange<Double>
    public let longitudeRange: ClosedRange<Double>
  }

  public struct BehaviorValidation: Sendable, Equatable {
    public let advertIntervalInvalid: Bool
    public let floodIntervalInvalid: Bool
    public let floodMaxHopsInvalid: Bool
  }

  public struct IdentityValidation: Sendable, Equatable {
    public let nameTooLong: Bool
    public let latitudeOutOfRange: Bool
    public let longitudeOutOfRange: Bool
  }

  public static var settingsLimits: SettingsLimits {
    let limits = MC1FFIBindings.remoteNodeSettingsLimits()
    return SettingsLimits(
      ownerInfoMaxLength: Int(limits.ownerInfoMaxLength),
      advertIntervalMinutesRange: Int(limits.advertIntervalMinMinutes)...Int(limits.advertIntervalMaxMinutes),
      floodIntervalHoursRange: Int(limits.floodIntervalMinHours)...Int(limits.floodIntervalMaxHours),
      floodMaxHopsRange: Int(limits.floodMaxHopsMin)...Int(limits.floodMaxHopsMax),
      maxNodeNameBytes: Int(limits.maxNodeNameBytes),
      maxRegionNameBytes: Int(limits.maxRegionNameBytes),
      firmwareRegionDumpMaxPayloadBytes: Int(limits.firmwareRegionDumpMaxPayloadBytes),
      latitudeRange: limits.latitudeMin...limits.latitudeMax,
      longitudeRange: limits.longitudeMin...limits.longitudeMax
    )
  }

  public static func validateBehaviorFields(
    advertIntervalMinutes: Int?,
    floodIntervalHours: Int?,
    floodMaxHops: Int?
  ) -> BehaviorValidation {
    let result = MC1FFIBindings.validateRemoteBehaviorFields(
      advertIntervalMinutes: advertIntervalMinutes.map { Int32(clamping: $0) },
      floodIntervalHours: floodIntervalHours.map { Int32(clamping: $0) },
      floodMaxHops: floodMaxHops.map { Int32(clamping: $0) }
    )
    return BehaviorValidation(
      advertIntervalInvalid: result.advertIntervalInvalid,
      floodIntervalInvalid: result.floodIntervalInvalid,
      floodMaxHopsInvalid: result.floodMaxHopsInvalid
    )
  }

  public static func validateIdentityFields(
    name: String?,
    latitude: Double?,
    longitude: Double?
  ) -> IdentityValidation {
    let result = MC1FFIBindings.validateRemoteIdentityFields(
      name: name,
      latitude: latitude,
      longitude: longitude
    )
    return IdentityValidation(
      nameTooLong: result.nameTooLong,
      latitudeOutOfRange: result.latitudeOutOfRange,
      longitudeOutOfRange: result.longitudeOutOfRange
    )
  }
}
