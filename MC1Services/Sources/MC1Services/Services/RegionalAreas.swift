import Foundation
internal import MC1FFIBindings

/// Geographic catalog used to translate `CLPlacemark` results into the
/// `RegionSelection` keys consumed by `RadioPresets.recommended(for:)`.
///
/// Vocabulary note: the existing `RegionDiscoveryService` uses "region" to
/// mean a *firmware mesh region* (named flood-routing scope on a repeater).
/// This file's "region" vocabulary refers to *user geographic location*.
public enum RegionalAreas {
  public struct Country: Sendable, Identifiable {
    public let id: String // ISO α-2
    public let subdivisions: [Subdivision]?

    public var localizedName: String {
      Locale.current.localizedString(forRegionCode: id) ?? id
    }
  }

  public struct Subdivision: Sendable, Identifiable {
    public let id: String
    public let englishName: String
  }

  /// Label for the administrative-area picker row. The row is hidden unless
  /// `subdivisions(for:)` returns more than one entry.
  public enum AdministrativeAreaKind: Sendable, Equatable {
    case state
    case province
  }

  public static func administrativeAreaKind(for countryCode: String?) -> AdministrativeAreaKind {
    switch countryCode {
    case "CA": .province
    default: .state
    }
  }

  public static let countries: [Country] = RadioPresets.catalog.countries.map { entry in
    Country(
      id: entry.id,
      subdivisions: entry.subdivisions.isEmpty
        ? nil
        : entry.subdivisions.map { Subdivision(id: $0.id, englishName: $0.englishName) }
    )
  }

  public static let usSubdivisions: [Subdivision] = countries.first { $0.id == "US" }?.subdivisions ?? []
  public static let auSubdivisions: [Subdivision] = countries.first { $0.id == "AU" }?.subdivisions ?? []
  public static let caSubdivisions: [Subdivision] = countries.first { $0.id == "CA" }?.subdivisions ?? []

  public static var continents: [String: RadioRegion] { RadioPresets.continents }

  /// `countries` sorted by `localizedName` once at first access. The order freezes for
  /// the process lifetime — acceptable because iOS app-language changes require relaunch,
  /// so the user never sees a stale order in practice.
  public static let countriesSortedByLocalizedName: [Country] = countries.sorted {
    $0.localizedName < $1.localizedName
  }

  public static func showsSubdivisionPicker(for countryCode: String?) -> Bool {
    subdivisions(for: countryCode).count > 1
  }

  /// Returns the subdivisions catalog for an ISO α-2 country code, sorted by
  /// localized display name, or an empty array when the country has no state
  /// picker (or the code is unknown).
  public static func subdivisions(for country: String?) -> [Subdivision] {
    guard let country,
          let entry = countries.first(where: { $0.id == country }) else { return [] }
    let list = entry.subdivisions ?? []
    return list.sorted {
      let lhs = subdivisionDisplayName($0.id) ?? $0.englishName
      let rhs = subdivisionDisplayName($1.id) ?? $1.englishName
      return lhs.localizedStandardCompare(rhs) == .orderedAscending
    }
  }

  public static func matchSubdivision(country: String, normalized: String?) -> String? {
    guard let normalized else { return nil }
    return MC1FFIBindings.matchSubdivision(countryCode: country, normalized: normalized)
  }

  public static func matchCounty(country: String, state: String?, normalized: String?) -> String? {
    guard let state, let normalized else { return nil }
    return MC1FFIBindings.matchCounty(countryCode: country, stateCode: state, normalized: normalized)
  }

  /// Returns a localized display name for Settings detail and Radio footer.
  /// Short form for unambiguous US states; disambiguated "State, Country" for ambiguous regions.
  public static func displayName(for region: RegionSelection, locale: Locale = .current) -> String {
    let countryName = locale.localizedString(forRegionCode: region.countryCode) ?? region.countryCode
    guard let admin = region.administrativeAreaCode else { return countryName }
    let stateName = subdivisionDisplayName(admin) ?? admin
    if region.countryCode == "US" || region.countryCode == "CA" {
      return stateName
    }
    return "\(stateName), \(countryName)"
  }

  /// Returns the localized subdivision name for an ISO 3166-2 code (e.g. "US-CA" → "California").
  /// Looks up `region.subdivision.<code>` in the host app bundle's `Settings.strings` and falls
  /// back to the English catalog name when the key is missing, so unit tests running outside an
  /// app bundle still resolve a deterministic name.
  public static func subdivisionDisplayName(_ code: String) -> String? {
    guard let englishFallback = englishSubdivisionFallbacks[code] else { return nil }
    let key = "region.subdivision.\(code)"
    return Bundle.main.localizedString(forKey: key, value: englishFallback, table: "Settings")
  }

  /// English values used as the `value:` fallback in `bundle.localizedString` and as the source
  /// of truth for `Settings.strings` `region.subdivision.*` entries.
  private static let englishSubdivisionFallbacks: [String: String] = Dictionary(
    uniqueKeysWithValues: (usSubdivisions + auSubdivisions + caSubdivisions).map { ($0.id, $0.englishName) }
  )
}
