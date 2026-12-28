import Foundation
internal import MC1FFIBindings

/// Phrase reading for a decoded MECP string. The JSON packs are the phrase source.
public enum MECPCatalog {
  /// Nil when `text` does not decode. Otherwise each part is one line.
  public static func reading(
    _ text: String,
    bundle: Bundle = .main,
    preferredLocalizations: [String]? = nil
  ) -> String? {
    renderedLines(
      text,
      bundle: bundle,
      preferredLocalizations: preferredLocalizations,
      resourceBundle: .module
    )?.joined(separator: "\n")
  }

  public static func displayText(
    _ text: String,
    bundle: Bundle = .main,
    preferredLocalizations: [String]? = nil
  ) -> String {
    displayText(text, bundle: bundle, preferredLocalizations: preferredLocalizations, resourceBundle: .module)
  }

  static func displayText(
    _ text: String,
    bundle: Bundle,
    preferredLocalizations: [String]?,
    resourceBundle: Bundle
  ) -> String {
    renderedLines(
      text,
      bundle: bundle,
      preferredLocalizations: preferredLocalizations,
      resourceBundle: resourceBundle
    )?.joined(separator: " ") ?? text
  }

  public static func canRead(_ text: String) -> Bool {
    canRead(text, resourceBundle: .module)
  }

  static func canRead(_ text: String, resourceBundle: Bundle) -> Bool {
    guard text.utf8.starts(with: wirePrefix.utf8), matchesMecpEnvelope(text: text) else { return false }
    return languagePacks(in: resourceBundle)[englishStem] != nil
  }

  static func firstPreferredLocalization(_ preferredLocalizations: [String]) -> String {
    preferredLocalizations.first ?? fallbackLocalization
  }

  static func renderedLines(
    _ text: String,
    bundle: Bundle = .main,
    preferredLocalizations: [String]? = nil,
    resourceBundle: Bundle = .module
  ) -> [String]? {
    guard text.utf8.starts(with: wirePrefix.utf8),
          let message = decodeMecpMessage(text: text) else { return nil }
    let preferred = firstPreferredLocalization(preferredLocalizations ?? bundle.preferredLocalizations)
    let packs = languagePacks(in: resourceBundle)
    let stem = packStem(for: preferred)
    guard let english = packs[englishStem] else { return nil }
    let pack = packs[stem] ?? english
    return lines(for: message, pack: pack, english: english, preferredLocalization: preferred, bundle: bundle)
  }

  struct LanguagePack: Equatable, Sendable {
    var severityLocal: [String: String]
    var codes: [String: String]
    var unknownCode: String?

    init(severityLocal: [String: String], codes: [String: String], unknownCode: String?) {
      self.severityLocal = severityLocal
      self.codes = codes
      self.unknownCode = unknownCode
    }

    init?(data: Data) {
      guard let file = try? JSONDecoder().decode(File.self, from: data) else { return nil }
      severityLocal = file.severities.mapValues(\.local)
      codes = file.codes
      unknownCode = file.ui[unknownCodeKey]
    }

    private struct File: Decodable {
      var severities: [String: Label]
      var codes: [String: String]
      var ui: [String: String]

      struct Label: Decodable {
        var local: String
      }
    }
  }

  static func languagePack(stem: String, resourceBundle: Bundle = .module) -> LanguagePack? {
    languagePacks(in: resourceBundle)[stem]
  }

  static func containsMatchingPhrase(
    tokens: [String],
    bundle: Bundle = .main,
    preferredLocalizations: [String]? = nil,
    resourceBundle: Bundle = .module
  ) -> Bool {
    guard !tokens.isEmpty else { return false }
    let preferred = firstPreferredLocalization(preferredLocalizations ?? bundle.preferredLocalizations)
    let packs = languagePacks(in: resourceBundle)
    let stem = packStem(for: preferred)
    guard let english = packs[englishStem] else { return false }
    let pack = packs[stem] ?? english

    return tokens.contains { token in
      pack.severityLocal.values.contains { $0.localizedStandardContains(token) }
        || pack.codes.values.contains { $0.localizedStandardContains(token) }
        || english.severityLocal.values.contains { $0.localizedStandardContains(token) }
        || english.codes.values.contains { $0.localizedStandardContains(token) }
    }
  }

  static func phrase(
    for code: String,
    message: MecpMessage,
    pack: LanguagePack,
    english: LanguagePack,
    locale: Locale
  ) -> String {
    if let template = pack.codes[code] ?? english.codes[code] {
      return fillingSlots(in: template, code: code, message: message, locale: locale)
    }
    let unknown = pack.unknownCode ?? absentUnknownCode
    return "\(code): \(unknown)"
  }

  static let packStems = ["en", "de", "es", "fr", "it", "nl", "pl", "pt", "ru", "uk", "zh-cn"]
  static let englishStem = "en"
  static let simplifiedChineseStem = "zh-cn"
  static let simplifiedChineseLocalization = "zh-Hans"
  static let absentUnknownCode = "Unknown code"

  private static let wirePrefix = "MECP/"
  private static let fallbackLocalization = "en"
  private static let etaCode = "R03"
  private static let shelterCode = "H07"
  private static let unknownCodeKey = "unknown_code"
  private static let knownLocalizationStems = Set(packStems.filter { $0 != simplifiedChineseStem })
  private static let cachedPacks: [String: LanguagePack] = loadPacks(in: .module)

  private static func languagePacks(in bundle: Bundle) -> [String: LanguagePack] {
    if bundle.bundleURL == Bundle.module.bundleURL {
      return cachedPacks
    }
    return loadPacks(in: bundle)
  }

  private static func loadPacks(in bundle: Bundle) -> [String: LanguagePack] {
    var packs: [String: LanguagePack] = [:]
    for stem in packStems {
      guard let url = bundle.url(forResource: stem, withExtension: "json"),
            let data = try? Data(contentsOf: url),
            let pack = LanguagePack(data: data) else {
        continue
      }
      packs[stem] = pack
    }
    return packs
  }

  private static func packStem(for preferredLocalization: String) -> String {
    let normalized = preferredLocalization.replacingOccurrences(of: "_", with: "-")
    if normalized == simplifiedChineseLocalization || normalized.hasPrefix("\(simplifiedChineseLocalization)-") {
      return simplifiedChineseStem
    }
    let stem = normalized.split(separator: "-").first.map(String.init) ?? normalized
    return knownLocalizationStems.contains(stem) ? stem : englishStem
  }

  static func lprojName(for preferredLocalization: String) -> String {
    let stem = packStem(for: preferredLocalization)
    return stem == simplifiedChineseStem ? simplifiedChineseLocalization : stem
  }

  private static func severityKey(for severity: MecpSeverity) -> String {
    switch severity {
    case .mayday: "0"
    case .urgent: "1"
    case .safety: "2"
    case .routine: "3"
    }
  }

  private static func lines(
    for message: MecpMessage,
    pack: LanguagePack,
    english: LanguagePack,
    preferredLocalization: String,
    bundle: Bundle
  ) -> [String]? {
    var parts: [String] = []
    let locale = Locale(identifier: lprojName(for: preferredLocalization))
    let severityKey = severityKey(for: message.severity)
    if let label = pack.severityLocal[severityKey] ?? english.severityLocal[severityKey], !label.isEmpty {
      parts.append(label)
    }
    for code in message.codes {
      parts.append(phrase(for: code, message: message, pack: pack, english: english, locale: locale))
    }
    if let count = message.personCount {
      parts.append(quantityLine(count: Int(count), preferredLocalization: preferredLocalization, bundle: bundle))
    }
    if let hhmm = message.timestampHhmm {
      parts.append(clockLine(hhmm))
    }
    if let tail = message.displayTail {
      parts.append(tail)
    }
    return parts.isEmpty ? nil : parts
  }

  /// Pack slot names are translated (`[time]`, `[Zeit]`), so a slot is found by position, not by name.
  private static func fillingSlots(in template: String, code: String, message: MecpMessage, locale: Locale) -> String {
    if code == etaCode, let eta = message.etaMinutes,
       let replaced = replacingBracket(in: template, with: { _ in etaText(minutes: eta, locale: locale) }) {
      return replaced
    }
    if code == shelterCode, let count = message.personCount,
       let replaced = replacingBracket(in: template, with: { _ in String(count) }) {
      return replaced
    }
    return template
  }

  private static func replacingBracket(in template: String, with replacement: (String) -> String) -> String? {
    guard let open = template.firstIndex(of: "["),
          let close = template[template.index(after: open)...].firstIndex(of: "]") else {
      return nil
    }
    let inner = String(template[template.index(after: open)..<close])
    var result = template
    let throughClose = template.index(after: close)
    result.replaceSubrange(open..<throughClose, with: replacement(inner))
    return result
  }

  /// MECP timestamps are the sender's local time with no zone, so the clock is shown as sent.
  private static func clockLine(_ hhmm: String) -> String {
    "\(hhmm.prefix(2)):\(hhmm.suffix(2))"
  }

  private static let secondsPerMinute: Int64 = 60

  /// The decoder has no upper bound, so a value too large for `Duration` shows as a plain minute count.
  private static func etaText(minutes: Int64, locale: Locale) -> String {
    let (seconds, overflow) = minutes.multipliedReportingOverflow(by: secondsPerMinute)
    guard !overflow else { return String(minutes) }
    return Duration.seconds(seconds)
      .formatted(.units(allowed: [.days, .hours, .minutes], width: .wide).locale(locale))
  }
}
