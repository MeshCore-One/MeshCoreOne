import Foundation
internal import MC1FFIBindings

/// Parsed CLI response from repeater
public enum CLIResponse: Sendable, Equatable {
  case ok
  case error(String)
  case unknownCommand(String)
  case version(String)
  case deviceTime(String)
  case name(String)
  case radio(frequency: Double, bandwidth: Double, spreadingFactor: Int, codingRate: Int)
  case txPower(Int)
  case repeatMode(Bool)
  case advertInterval(Int)
  case floodAdvertInterval(Int)
  case floodMax(Int)
  case latitude(Double)
  case longitude(Double)
  case ownerInfo(String)
  case raw(String)

  private static let structuredQueries: Set<String> = [
    "get radio", "get tx", "get repeat", "get advert.interval",
    "get flood.advert.interval", "get flood.max", "get lat", "get lon",
    "clock",
  ]

  public static func parse(_ text: String, forQuery query: String? = nil) -> CLIResponse {
    switch parseCliResponse(text: text, query: query) {
    case .ok:
      .ok
    case let .error(message):
      .error(message)
    case let .unknownCommand(message):
      .unknownCommand(message)
    case let .version(version):
      .version(version)
    case let .deviceTime(time):
      .deviceTime(time)
    case let .name(name):
      .name(name)
    case let .radio(frequency, bandwidth, spreadingFactor, codingRate):
      .radio(
        frequency: frequency,
        bandwidth: bandwidth,
        spreadingFactor: Int(spreadingFactor),
        codingRate: Int(codingRate)
      )
    case let .txPower(power):
      .txPower(Int(power))
    case let .repeatMode(enabled):
      .repeatMode(enabled)
    case let .advertInterval(interval):
      .advertInterval(Int(interval))
    case let .floodAdvertInterval(interval):
      .floodAdvertInterval(Int(interval))
    case let .floodMax(maxHops):
      .floodMax(Int(maxHops))
    case let .latitude(lat):
      .latitude(lat)
    case let .longitude(lon):
      .longitude(lon)
    case let .ownerInfo(info):
      .ownerInfo(info)
    case let .raw(raw):
      .raw(raw)
    }
  }

  public static func isStructuredQuery(_ query: String) -> Bool {
    structuredQueries.contains(query)
  }

  public static func isReadOnlyQuery(_ command: String) -> Bool {
    isCliReadOnlyQuery(command: command)
  }

  public static func isPlausibleResponse(_ response: String, forQuery query: String) -> Bool {
    isCliPlausibleResponse(response: response, query: query)
  }

  public static func splitEchoedPrefix(_ text: String) -> (prefix: String, body: String)? {
    guard let split = splitCliEchoedPrefix(text: text) else { return nil }
    return (split.prefix, split.body)
  }
}
