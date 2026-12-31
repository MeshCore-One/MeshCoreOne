import Foundation
internal import MC1FFIBindings

public struct MECPLocaleMetadata: Sendable, Equatable, Hashable {
  public let stem: String
  public let language: String
  public let languageName: String
  public let languageNameEn: String
  public let languageNameLatin: String
  public let flagEmoji: String
  public let textDirection: String
}

public struct MECPCategoryInfo: Sendable, Equatable, Hashable {
  public let id: String
  public let name: String
  public let icon: String
}

public struct MECPCodeEntry: Sendable, Equatable, Hashable {
  public let code: String
  public let categoryID: String
  public let text: String
}

public enum MECPSeverity: Sendable, Equatable, Hashable, CaseIterable {
  case mayday
  case urgent
  case safety
  case routine

  var ffiValue: MecpSeverity {
    switch self {
    case .mayday: .mayday
    case .urgent: .urgent
    case .safety: .safety
    case .routine: .routine
    }
  }

  init(ffi: MecpSeverity) {
    switch ffi {
    case .mayday: self = .mayday
    case .urgent: self = .urgent
    case .safety: self = .safety
    case .routine: self = .routine
    }
  }
}

public struct MECPDecodedMessage: Sendable, Equatable, Hashable {
  public let severity: MECPSeverity
  public let codes: [String]
  public let freetext: String?
  public let personCount: Int64?
  public let timestampHHMM: String?
  public let etaMinutes: Int64?
  public let displayTail: String?

  var ffiValue: MecpMessage {
    MecpMessage(
      severity: severity.ffiValue,
      codes: codes,
      freetext: freetext,
      personCount: personCount,
      timestampHhmm: timestampHHMM,
      etaMinutes: etaMinutes,
      displayTail: displayTail
    )
  }

  init(ffi: MecpMessage) {
    severity = MECPSeverity(ffi: ffi.severity)
    codes = ffi.codes
    freetext = ffi.freetext
    personCount = ffi.personCount
    timestampHHMM = ffi.timestampHhmm
    etaMinutes = ffi.etaMinutes
    displayTail = ffi.displayTail
  }
}

public struct MECPSeverityInfo: Sendable, Equatable, Hashable {
  public let key: String
  public let local: String
  public let label: String
}

public struct MECPPresentedReading: Sendable, Equatable, Hashable {
  public let reading: String?
  public let display: String
}

public enum MECPCatalog {
  public static let quantityKey = "chats.message.mecpPersonCount"
  public static let quantityTable = "Chats"
  public static let englishStem = "en"
  public static let simplifiedChineseStem = "zh-cn"
  public static let simplifiedChineseLocalization = "zh-Hans"
  public static let absentUnknownCode = "Unknown code"

  public static func supportedLocales() -> [MECPLocaleMetadata] {
    MC1FFIBindings.mecpSupportedLocales().map {
      MECPLocaleMetadata(
        stem: $0.stem,
        language: $0.language,
        languageName: $0.languageName,
        languageNameEn: $0.languageNameEn,
        languageNameLatin: $0.languageNameLatin,
        flagEmoji: $0.flagEmoji,
        textDirection: $0.textDirection
      )
    }
  }

  public static func licenseText() -> String {
    MC1FFIBindings.mecpLicenseText()
  }

  public static func canRead(_ text: String) -> Bool {
    MC1FFIBindings.mecpCanRead(text: text)
  }

  public static func matchesEnvelope(_ text: String) -> Bool {
    MC1FFIBindings.matchesMecpEnvelope(text: text)
  }

  public static func decodeMessage(_ text: String) -> MECPDecodedMessage? {
    MC1FFIBindings.decodeMecpMessage(text: text).map(MECPDecodedMessage.init(ffi:))
  }

  public static func normalizeLocale(_ preferredLocalization: String) -> String {
    MC1FFIBindings.mecpNormalizeLocale(preferredLocalization: preferredLocalization)
  }

  public static func preferredLocalization(language: String, region: String) -> String {
    MC1FFIBindings.mecpPreferredLocalization(language: language, region: region)
  }

  public static func firstPreferredLocalization(_ preferredLocalizations: [String]) -> String {
    MC1FFIBindings.mecpFirstPreferredLocalization(preferred: preferredLocalizations)
  }

  public static func lprojName(for preferredLocalization: String) -> String {
    MC1FFIBindings.mecpLocalizationTag(preferredLocalization: preferredLocalization)
  }

  public static func reading(
    _ text: String,
    bundle: Bundle = .main,
    preferredLocalizations: [String]? = nil
  ) -> String? {
    let locale = resolvedLocale(bundle: bundle, preferredLocalizations: preferredLocalizations)
    return MC1FFIBindings.mecpReading(input: text, locale: locale)
  }

  public static func displayText(
    _ text: String,
    bundle: Bundle = .main,
    preferredLocalizations: [String]? = nil
  ) -> String {
    let locale = resolvedLocale(bundle: bundle, preferredLocalizations: preferredLocalizations)
    return MC1FFIBindings.mecpDisplayText(input: text, locale: locale)
  }

  public static func presentedReading(
    _ text: String,
    bundle: Bundle = .main,
    preferredLocalizations: [String]? = nil
  ) -> MECPPresentedReading {
    let locale = resolvedLocale(bundle: bundle, preferredLocalizations: preferredLocalizations)
    let result = MC1FFIBindings.mecpPresentedReading(input: text, locale: locale)
    return MECPPresentedReading(reading: result.reading, display: result.display)
  }

  public static func renderedLines(
    _ text: String,
    bundle: Bundle = .main,
    preferredLocalizations: [String]? = nil
  ) -> [String]? {
    let locale = resolvedLocale(bundle: bundle, preferredLocalizations: preferredLocalizations)
    return MC1FFIBindings.mecpRenderLines(input: text, locale: locale)
  }

  public static func renderMessageLines(
    _ message: MECPDecodedMessage,
    locale: String
  ) -> [String]? {
    MC1FFIBindings.mecpRenderMessageLines(message: message.ffiValue, locale: locale)
  }

  public static func categoryInfo(id: String, locale: String) -> MECPCategoryInfo? {
    MC1FFIBindings.mecpCategoryInfo(categoryId: id, locale: locale).map {
      MECPCategoryInfo(id: $0.id, name: $0.name, icon: $0.icon)
    }
  }

  public static func allCategories(locale: String) -> [MECPCategoryInfo] {
    MC1FFIBindings.mecpAllCategories(locale: locale).map {
      MECPCategoryInfo(id: $0.id, name: $0.name, icon: $0.icon)
    }
  }

  public static func codeText(_ code: String, locale: String) -> String? {
    MC1FFIBindings.mecpCodeText(code: code, locale: locale)
  }

  public static func allCodes(locale: String) -> [MECPCodeEntry] {
    MC1FFIBindings.mecpAllCodes(locale: locale).map {
      MECPCodeEntry(code: $0.code, categoryID: $0.categoryId, text: $0.text)
    }
  }

  public static func uiString(key: String, locale: String) -> String? {
    MC1FFIBindings.mecpUiString(key: key, locale: locale)
  }

  public static func severityInfo(_ severity: MECPSeverity, locale: String) -> MECPSeverityInfo {
    let info = MC1FFIBindings.mecpSeverityInfo(severity: severity.ffiValue, locale: locale)
    return MECPSeverityInfo(key: info.key, local: info.local, label: info.label)
  }

  public static func quantityLine(count: Int, preferredLocalization: String) -> String {
    MC1FFIBindings.mecpQuantityLine(count: Int64(count), locale: preferredLocalization)
  }

  public static func etaText(minutes: Int64, locale: String) -> String {
    MC1FFIBindings.mecpEtaText(minutes: minutes, locale: locale)
  }

  public static func searchableText(_ input: String) -> String? {
    MC1FFIBindings.mecpSearchableText(input: input)
  }

  public static func searchableTextLocalized(
    _ input: String,
    bundle: Bundle = .main,
    preferredLocalizations: [String]? = nil
  ) -> String? {
    let locale = resolvedLocale(bundle: bundle, preferredLocalizations: preferredLocalizations)
    return MC1FFIBindings.mecpSearchableTextLocalized(input: input, locale: locale)
  }

  public static func searchableTextAllLocales(_ input: String) -> String? {
    MC1FFIBindings.mecpSearchableTextAllLocales(input: input)
  }

  public static func containsMatchingPhrase(
    tokens: [String],
    bundle: Bundle = .main,
    preferredLocalizations: [String]? = nil
  ) -> Bool {
    let locale = resolvedLocale(bundle: bundle, preferredLocalizations: preferredLocalizations)
    return MC1FFIBindings.mecpContainsMatchingPhrase(tokens: tokens, locale: locale)
  }

  private static func resolvedLocale(
    bundle: Bundle,
    preferredLocalizations: [String]?
  ) -> String {
    let preferred = firstPreferredLocalization(preferredLocalizations ?? bundle.preferredLocalizations)
    return normalizeLocale(preferred)
  }
}
