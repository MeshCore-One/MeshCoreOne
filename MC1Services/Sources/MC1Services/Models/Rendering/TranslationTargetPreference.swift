import Foundation

/// In-bubble Translate target: follows the app locale, opens the system Translate
/// overlay, or targets an explicit language subtag.
public enum TranslationTargetPreference: Sendable, Equatable, Hashable, Codable {
  case matchAppLanguage
  case systemOverlay
  case language(String)

  private static let matchAppRawValue = "app"
  private static let systemOverlayRawValue = "overlay"
  private static let unavailableSearchQueryMinimumLength = 2

  public init(rawValue: String) {
    let trimmed = rawValue.trimmingCharacters(in: .whitespacesAndNewlines)
    if trimmed.isEmpty || trimmed == Self.matchAppRawValue {
      self = .matchAppLanguage
    } else if trimmed == Self.systemOverlayRawValue {
      self = .systemOverlay
    } else {
      self = .language(trimmed)
    }
  }

  public var rawValue: String {
    switch self {
    case .matchAppLanguage: Self.matchAppRawValue
    case .systemOverlay: Self.systemOverlayRawValue
    case let .language(code): code
    }
  }

  public static func fromUserDefaults(
    languageRawValue: String?,
    useDefaultTranslationApp: Bool?
  ) -> TranslationTargetPreference? {
    if useDefaultTranslationApp == true {
      return .systemOverlay
    }
    if let languageRawValue {
      return TranslationTargetPreference(rawValue: languageRawValue)
    }
    if useDefaultTranslationApp == false {
      return .matchAppLanguage
    }
    return nil
  }

  public var userDefaultsRepresentation: (language: String, useDefaultTranslationApp: Bool) {
    switch self {
    case .matchAppLanguage: (Self.matchAppRawValue, false)
    case .systemOverlay: (Self.systemOverlayRawValue, true)
    case let .language(code): (code, false)
    }
  }

  public func resolvedLanguageCode(appLocale: Locale) -> String {
    switch self {
    case .matchAppLanguage, .systemOverlay:
      EnvInputs.preferredLanguageCode(from: appLocale)
    case let .language(code):
      MessageLanguageDetector.collapsedLanguageCode(code)
    }
  }

  public var isMatchAppLanguage: Bool {
    self == .matchAppLanguage
  }

  public var isSystemOverlay: Bool {
    self == .systemOverlay
  }

  public static func usesSystemOverlay(
    languageRawValue: String,
    useDefaultTranslationApp: Bool
  ) -> Bool {
    useDefaultTranslationApp || TranslationTargetPreference(rawValue: languageRawValue).isSystemOverlay
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.singleValueContainer()
    try self.init(rawValue: container.decode(String.self))
  }

  public func encode(to encoder: Encoder) throws {
    var container = encoder.singleValueContainer()
    try container.encode(rawValue)
  }

  public static func suggestedLanguageCodes(
    preferredLanguages: [String],
    appLocale: Locale,
    catalog: [String]
  ) -> [String] {
    let catalogSet = Set(catalog)
    let app = EnvInputs.preferredLanguageCode(from: appLocale)
    var seen = Set<String>()
    var result: [String] = []
    for identifier in preferredLanguages {
      let code = MessageLanguageDetector.collapsedLanguageCode(identifier)
      guard catalogSet.contains(code), code != app, seen.insert(code).inserted else { continue }
      result.append(code)
    }
    return result
  }

  public static func uniqueCompactCodes(from identifiers: [String]) -> [String] {
    var seen = Set<String>()
    var result: [String] = []
    for identifier in identifiers {
      let code = MessageLanguageDetector.collapsedLanguageCode(identifier)
      guard !code.isEmpty, seen.insert(code).inserted else { continue }
      result.append(code)
    }
    return result
  }

  public static func localizedName(forLanguageCode code: String, locale: Locale = .current) -> String {
    locale.localizedString(forLanguageCode: code) ?? code
  }

  public static func displayName(
    forLanguageCode code: String,
    in locale: Locale
  ) -> DisplayName {
    let rawAutonym = Locale(identifier: code).localizedString(forLanguageCode: code) ?? code
    let autonym = rawAutonym.localizedCapitalized
    let localized = localizedName(forLanguageCode: code, locale: locale)
    return DisplayName(autonym: autonym, localizedName: localized)
  }

  public static func matchesSearchQuery(
    _ query: String,
    languageCode: String,
    locale: Locale
  ) -> Bool {
    let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { return true }
    let name = displayName(forLanguageCode: languageCode, in: locale)
    return name.autonym.localizedStandardContains(trimmed)
      || name.localizedName.localizedStandardContains(trimmed)
      || languageCode.localizedStandardContains(trimmed)
  }

  public static func unavailableLanguageCode(
    matchingSearchQuery query: String,
    locale: Locale,
    catalog: [String]
  ) -> String? {
    let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
    guard trimmed.count >= Self.unavailableSearchQueryMinimumLength else { return nil }

    let excluded = Set(catalog.map { MessageLanguageDetector.collapsedLanguageCode($0) })
    var exact: String?
    var prefixMatches: [String] = []
    var seen = Set<String>()

    for languageCode in Locale.LanguageCode.isoLanguageCodes {
      let compact = MessageLanguageDetector.collapsedLanguageCode(languageCode.identifier)
      guard !compact.isEmpty, !excluded.contains(compact), seen.insert(compact).inserted else {
        continue
      }
      let name = displayName(forLanguageCode: compact, in: locale)
      if isExactLanguageMatch(trimmed, code: compact, name: name) {
        exact = compact
        break
      }
      if isPrefixLanguageMatch(trimmed, name: name, locale: locale) {
        prefixMatches.append(compact)
      }
    }

    if let exact { return exact }
    if prefixMatches.count == 1 { return prefixMatches[0] }
    return nil
  }

  private static func isExactLanguageMatch(_ query: String, code: String, name: DisplayName) -> Bool {
    name.autonym.caseInsensitiveCompare(query) == .orderedSame
      || name.localizedName.caseInsensitiveCompare(query) == .orderedSame
      || code.caseInsensitiveCompare(query) == .orderedSame
  }

  private static func isPrefixLanguageMatch(
    _ query: String,
    name: DisplayName,
    locale: Locale
  ) -> Bool {
    let options: String.CompareOptions = [.anchored, .caseInsensitive, .diacriticInsensitive]
    return name.autonym.range(of: query, options: options, locale: locale) != nil
      || name.localizedName.range(of: query, options: options, locale: locale) != nil
  }

  public func detailLabel(appLocale: Locale, displayLocale: Locale) -> String {
    let code = resolvedLanguageCode(appLocale: appLocale)
    return Self.localizedName(forLanguageCode: code, locale: displayLocale)
  }

  public struct DisplayName: Sendable, Equatable {
    public let autonym: String
    public let localizedName: String

    public var subtitle: String? {
      autonym.caseInsensitiveCompare(localizedName) == .orderedSame ? nil : localizedName
    }
  }
}
