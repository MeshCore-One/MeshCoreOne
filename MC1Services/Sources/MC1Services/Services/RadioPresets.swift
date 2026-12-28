import Foundation
internal import MC1FFIBindings

public enum RadioRegion: String, CaseIterable, Sendable {
  case northAmerica = "North America"
  case southAmerica = "South America"
  case europe = "Europe"
  case oceania = "Oceania"
  case asia = "Asia"

  init(ffi: MC1FFIBindings.RadioRegion) {
    switch ffi {
    case .northAmerica: self = .northAmerica
    case .southAmerica: self = .southAmerica
    case .europe: self = .europe
    case .oceania: self = .oceania
    case .asia: self = .asia
    }
  }

  public static func regionsForLocale(_ locale: Locale = .current) -> [RadioRegion] {
    regionsForCountry(countryCode: locale.region?.identifier).map(RadioRegion.init(ffi:))
  }

  public var shortCode: String {
    switch self {
    case .northAmerica: "NA"
    case .southAmerica: "SA"
    case .europe: "EU"
    case .oceania: "AU"
    case .asia: "AS"
    }
  }
}

public struct RadioPreset: Identifiable, Sendable, Equatable {
  public let id: String
  public let name: String
  public let region: RadioRegion
  public let frequencyMHz: Double
  public let bandwidthKHz: Double
  public let spreadingFactor: UInt8
  public let codingRate: UInt8
  public let repeatSectionHeader: String?
  public let pathHashSize: Int?
  public let recommendationPriority: Int

  public var frequencyKHz: UInt32 {
    UInt32((frequencyMHz * 1000).rounded())
  }

  public var bandwidthHz: UInt32 {
    UInt32((bandwidthKHz * 1000).rounded())
  }

  public var pathHashMode: UInt8? {
    guard let pathHashSize else { return nil }
    return UInt8(pathHashSize - 1)
  }

  init(
    id: String,
    name: String,
    region: RadioRegion,
    frequencyMHz: Double,
    bandwidthKHz: Double,
    spreadingFactor: UInt8,
    codingRate: UInt8,
    repeatSectionHeader: String? = nil,
    pathHashSize: Int? = nil,
    recommendationPriority: Int = 100
  ) {
    self.id = id
    self.name = name
    self.region = region
    self.frequencyMHz = frequencyMHz
    self.bandwidthKHz = bandwidthKHz
    self.spreadingFactor = spreadingFactor
    self.codingRate = codingRate
    self.repeatSectionHeader = repeatSectionHeader
    self.pathHashSize = pathHashSize
    self.recommendationPriority = recommendationPriority
  }

  init(ffi: RadioPresetEntry) {
    id = ffi.id
    name = ffi.name
    region = RadioRegion(ffi: ffi.region)
    frequencyMHz = Double(ffi.frequencyKhz) / 1000.0
    bandwidthKHz = Double(ffi.bandwidthHz) / 1000.0
    spreadingFactor = ffi.spreadingFactor
    codingRate = ffi.codingRate
    repeatSectionHeader = ffi.repeatSectionHeader
    pathHashSize = ffi.pathHashSize.map(Int.init)
    recommendationPriority = Int(ffi.recommendationPriority)
  }
}

private extension RegionSelection {
  var ffiFilter: RadioRegionFilter {
    RadioRegionFilter(
      countryCode: countryCode,
      administrativeAreaCode: administrativeAreaCode,
      countyKey: countyKey
    )
  }
}

public enum RadioPresets {
  static let catalog = radioPresetCatalog()

  public static let all: [RadioPreset] = catalog.presets.map(RadioPreset.init(ffi:))
  public static let repeatPresets: [RadioPreset] = catalog.repeatPresets.map(RadioPreset.init(ffi:))
  public static let continents: [String: RadioRegion] = Dictionary(
    uniqueKeysWithValues: catalog.continents.map { ($0.countryCode, RadioRegion(ffi: $0.region)) }
  )

  private static let byID: [String: RadioPreset] = Dictionary(uniqueKeysWithValues: all.map { ($0.id, $0) })
  private static let repeatByID: [String: RadioPreset] = Dictionary(uniqueKeysWithValues: repeatPresets.map { ($0.id, $0) })

  public static func presetsForLocale(_ locale: Locale = .current) -> [RadioPreset] {
    radioPresetIdsForLocale(countryCode: locale.region?.identifier).compactMap { byID[$0] }
  }

  public static func matchingPresets(
    frequencyKHz: UInt32,
    bandwidthKHz: UInt32,
    spreadingFactor: UInt8,
    codingRate: UInt8
  ) -> [RadioPreset] {
    matchingRadioPresetIds(
      frequencyKhz: frequencyKHz,
      bandwidthHz: bandwidthKHz,
      spreadingFactor: spreadingFactor,
      codingRate: codingRate
    ).compactMap { byID[$0] }
  }

  public static func resolvedPreset(
    frequencyKHz: UInt32,
    bandwidthKHz: UInt32,
    spreadingFactor: UInt8,
    codingRate: UInt8,
    preferredID: String?,
    region: RegionSelection?
  ) -> RadioPreset? {
    guard let id = resolveRadioPresetId(
      frequencyKhz: frequencyKHz,
      bandwidthHz: bandwidthKHz,
      spreadingFactor: spreadingFactor,
      codingRate: codingRate,
      preferredId: preferredID,
      region: region?.ffiFilter
    ) else { return nil }
    return byID[id]
  }

  public static func matchingPreset(
    frequencyKHz: UInt32,
    bandwidthKHz: UInt32,
    spreadingFactor: UInt8,
    codingRate: UInt8
  ) -> RadioPreset? {
    resolvedPreset(
      frequencyKHz: frequencyKHz,
      bandwidthKHz: bandwidthKHz,
      spreadingFactor: spreadingFactor,
      codingRate: codingRate,
      preferredID: nil,
      region: nil
    )
  }

  public static func matchingRepeatPreset(frequencyKHz: UInt32) -> RadioPreset? {
    repeatPresets.first { $0.frequencyKHz == frequencyKHz }
  }

  public static func nearestRepeatPreset(toFrequencyKHz frequencyKHz: UInt32) -> RadioPreset? {
    guard let id = nearestRepeatPresetId(frequencyKhz: frequencyKHz) else { return nil }
    return repeatByID[id]
  }

  public static func recommended(for region: RegionSelection) -> RadioPreset? {
    guard let id = recommendedRadioPresetId(region: region.ffiFilter) else { return nil }
    return byID[id]
  }

  public static func presets(for region: RegionSelection) -> [RadioPreset] {
    radioPresetIdsForRegion(region: region.ffiFilter).compactMap { byID[$0] }
  }

  public static func isSelectable(_ preset: RadioPreset, in region: RegionSelection?) -> Bool {
    isRadioPresetSelectable(presetId: preset.id, region: region?.ffiFilter)
  }

  public static func visiblePresets(
    for region: RegionSelection?,
    activeID: String?
  ) -> [RadioPreset] {
    visibleRadioPresetIds(region: region?.ffiFilter, activePresetId: activeID).compactMap { byID[$0] }
  }
}
