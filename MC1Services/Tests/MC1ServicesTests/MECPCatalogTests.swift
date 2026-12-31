import Foundation
import MC1FFIBindings
@testable import MC1Services
import Testing

@Suite("MECP catalog")
struct MECPCatalogTests {
  private let canonical = "MECP/0/M01 M02 T04 3pax 48.8566,2.3522 @1430 @en"
  private let englishReading = [
    "MAYDAY",
    "Injury",
    "Unconscious person",
    "Flooding",
    "3 people",
    "14:30",
    "48.8566,2.3522 @en",
  ].joined(separator: "\n")

  @Test
  func `the canonical reading joins severity, phrases, the count, the clock, and the leftover tail`() throws {
    let reading = try #require(MECPCatalog.reading(canonical, bundle: .module, preferredLocalizations: ["en"]))
    #expect(reading == englishReading)
    let display = MECPCatalog.displayText(canonical, bundle: .module, preferredLocalizations: ["en"])
    #expect(display == englishReading.replacingOccurrences(of: "\n", with: " "))
    #expect(!display.contains("3pax"))
    #expect(!display.contains("@1430"))
    #expect(!display.contains("Person count"))
  }

  @Test
  func `one person uses the singular quantity line`() {
    let display = MECPCatalog.displayText("MECP/3/M01 1pax", bundle: .module, preferredLocalizations: ["en"])
    #expect(display.contains("1 person"))
    #expect(!display.contains("1 people"))
  }

  @Test
  func `an R03 eta fills the bracket slot with a localized duration`() {
    #expect(display("MECP/1/R03 15", localization: "en") == "URGENT ETA 15 minutes")
    #expect(display("MECP/1/R03 2h", localization: "en") == "URGENT ETA 2 hours")
    #expect(display("MECP/1/R03 1h30min", localization: "en") == "URGENT ETA 1 hour, 30 minutes")

    for localization in ["de", "es", "fr", "it", "ko", "nl", "pl", "pt", "ru", "uk", "zh-Hans"] {
      let text = display("MECP/1/R03 15", localization: localization)
      #expect(!text.contains("["), "\(localization)")
      #expect(text.contains("15"), "\(localization)")
    }

    let unset = display("MECP/1/R03 near", localization: "en")
    #expect(unset.contains("[time]"))
  }

  @Test
  func `a timestamp shows as sent with no time zone`() {
    let text = display("MECP/2/T01 @630", localization: "en")
    #expect(text.hasSuffix("06:30"))
    #expect(!text.contains("UTC"))
  }

  @Test
  func `H07 replaces the N slot with the person count`() {
    let text = display("MECP/3/H07 4pax", localization: "en")
    #expect(text.contains("Have shelter / space for 4pax"))
    #expect(!text.contains("[N]"))
  }

  @Test
  func `pack choice uses the first preferred localization`() {
    let available = ["en", "de", "zh-Hans", "ko"]
    let simplified = Bundle.preferredLocalizations(from: available, forPreferences: ["zh-Hans"])
    #expect(MECPCatalog.firstPreferredLocalization(simplified) == "zh-Hans")
    let simplifiedText = MECPCatalog.displayText(
      "MECP/0/M01",
      bundle: .module,
      preferredLocalizations: simplified
    )
    #expect(simplifiedText.contains("受伤"))
    #expect(!simplifiedText.contains("Injury"))

    #expect(display("MECP/0/M01", localization: "de").contains("Verletzung"))

    let korean = display("MECP/0/M01 1pax", localization: "ko")
    #expect(korean.contains("부상"))
    #expect(korean.contains("1명"))
    #expect(!korean.contains("Injury"))
    let koreanMany = display("MECP/0/M01 3pax", localization: "ko")
    #expect(koreanMany.contains("3명"))
    #expect(!koreanMany.contains("3 people"))
  }

  @Test
  func `a code missing from English uses the active pack unknown label`() throws {
    let unknown = try #require(MECPCatalog.uiString(key: "unknown_code", locale: "en"))
    #expect(unknown == "Unknown code")
    let englishText = display("MECP/0/Z99", localization: "en")
    #expect(englishText.hasSuffix("Z99: \(unknown)"))

    let german = display("MECP/0/Z99", localization: "de")
    #expect(german.hasSuffix("Unbekannter Code"))
  }

  @Test
  func `every English code exists in the other packs`() {
    let englishCodes = Set(MECPCatalog.allCodes(locale: "en").map(\.code))
    let others = MECPCatalog.supportedLocales().map(\.stem).filter { $0 != "en" }
    for stem in others {
      let packCodes = Set(MECPCatalog.allCodes(locale: stem).map(\.code))
      let missing = englishCodes.subtracting(packCodes).sorted()
      #expect(missing.isEmpty, "\(stem) missing \(missing)")
    }
  }

  @Test
  func `text that does not decode is unchanged`() {
    #expect(MECPCatalog.displayText("hello", bundle: .module, preferredLocalizations: ["en"]) == "hello")
  }

  @Test
  func `canRead and reading decode valid envelopes and reject non-MECP or malformed text`() throws {
    let decoded = try #require(decodeMecpMessage(text: "MECP/0/M01"))
    #expect(decoded.severity == .mayday)
    #expect(decoded.codes == ["M01"])
    #expect(MECPCatalog.canRead("MECP/0/M01"))
    #expect(MECPCatalog.reading("MECP/0/M01", bundle: .module, preferredLocalizations: ["en"]) == "MAYDAY\nInjury")

    for rejected in ["", "hello", "mecp/0/M01", " MECP/0/M01", "MECP/5/M01"] {
      #expect(!MECPCatalog.canRead(rejected), "\(rejected)")
      #expect(MECPCatalog.reading(rejected, bundle: .module, preferredLocalizations: ["en"]) == nil, "\(rejected)")
      #expect(MECPCatalog.displayText(rejected, bundle: .module, preferredLocalizations: ["en"]) == rejected, "\(rejected)")
    }
  }

  private func display(_ text: String, localization: String) -> String {
    MECPCatalog.displayText(text, bundle: .module, preferredLocalizations: [localization])
  }
}
