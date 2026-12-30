import Foundation

/// User's geographic location used to recommend community-curated radio presets.
/// Distinct from firmware mesh flood-scope regions in `RegionDiscoveryService`.
public struct PresetLocation: Codable, Sendable, Equatable, Hashable {
  public let countryCode: String
  public let administrativeAreaCode: String?
  public let countyKey: String?
  public let source: Source

  // swiftformat:disable redundantRawValues
  // swiftlint:disable redundant_string_enum_value
  public enum Source: String, Codable, Sendable, Hashable {
    // Raw values are pinned to match the persisted 1.x JSON format under "userPrefs.region".
    case location = "location"
    case manual = "manual"
  }

  // swiftlint:enable redundant_string_enum_value
  // swiftformat:enable redundantRawValues

  public init(
    countryCode: String,
    administrativeAreaCode: String? = nil,
    countyKey: String? = nil,
    source: Source
  ) {
    self.countryCode = countryCode
    self.administrativeAreaCode = administrativeAreaCode
    self.countyKey = countyKey
    self.source = source
  }

  /// `nil` means do not write: the tapped country is already selected.
  public static func afterChoosingCountry(
    _ newCountry: String,
    current: PresetLocation?
  ) -> PresetLocation? {
    if let current, current.countryCode == newCountry {
      return nil
    }
    return PresetLocation(countryCode: newCountry, source: .manual)
  }

  /// `nil` means do not write: the tapped subdivision is already selected.
  public static func afterChoosingSubdivision(
    _ newSubdivision: String,
    current: PresetLocation?
  ) -> PresetLocation? {
    guard let current else { return nil }
    if current.administrativeAreaCode == newSubdivision {
      return nil
    }
    return PresetLocation(
      countryCode: current.countryCode,
      administrativeAreaCode: newSubdivision,
      source: .manual
    )
  }

  private enum CodingKeys: String, CodingKey {
    case countryCode, administrativeAreaCode, countyKey, source
  }

  public init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    countryCode = try c.decode(String.self, forKey: .countryCode)
    administrativeAreaCode = try c.decodeIfPresent(String.self, forKey: .administrativeAreaCode)
    countyKey = try c.decodeIfPresent(String.self, forKey: .countyKey)
    source = try c.decode(Source.self, forKey: .source)
  }
}
