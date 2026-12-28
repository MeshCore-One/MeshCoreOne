import Foundation
@testable import MC1
@testable import MC1Services
import Testing

struct RegionalSubdivisionLocalizationTests {
  private static let table = "Settings"
  private static let locales = [
    "de", "en", "es", "fr", "it", "ko", "nl", "pl", "pt", "ru", "uk", "zh-Hans",
  ]
  private static let sentinel = "\u{0}__subdivision_key_missing__\u{0}"

  @Test
  func `every catalog subdivision key resolves in every locale`() throws {
    let keys = (RegionalAreas.subdivisions(for: "US") + RegionalAreas.subdivisions(for: "AU")).map {
      "region.subdivision.\($0.id)"
    }
    #expect(keys.count == 59)
    for locale in Self.locales {
      let bundle = try #require(
        Self.localeBundle(locale),
        "Missing \(locale).lproj in the app bundle"
      )
      for key in keys {
        let resolved = bundle.localizedString(
          forKey: key,
          value: Self.sentinel,
          table: Self.table
        )
        #expect(
          resolved != Self.sentinel && resolved != key,
          "\(key) falls back to the raw key in \(locale).lproj"
        )
      }
    }
  }

  private static func localeBundle(_ locale: String) -> Bundle? {
    guard let url = Bundle.main.url(forResource: locale, withExtension: "lproj") else {
      return nil
    }
    return Bundle(url: url)
  }

  private static let requiredStringsTables: Set<String> = [
    "Chats", "Contacts", "Localizable", "Map", "Onboarding", "RemoteNodes", "Settings", "Tools", "WhatsNew",
  ]

  @Test
  func `every localized strings table matches English format specifiers with no bare percent`() throws {
    let englishBundle = try #require(Self.localeBundle("en"), "Missing en.lproj in the app bundle")
    let englishURLs = try #require(
      englishBundle.urls(forResourcesWithExtension: "strings", subdirectory: nil),
      "Missing .strings tables in en.lproj"
    )
    let discoveredTables = Set(englishURLs.map { $0.deletingPathExtension().lastPathComponent })
    #expect(Self.requiredStringsTables.isSubset(of: discoveredTables))

    var failures: [String] = []
    for englishURL in englishURLs.sorted(by: { $0.lastPathComponent < $1.lastPathComponent }) {
      let tableName = englishURL.deletingPathExtension().lastPathComponent
      let fileName = englishURL.lastPathComponent
      let englishTable = try Self.loadStringTable(at: englishURL)

      for locale in Self.locales {
        guard let localeBundle = Self.localeBundle(locale) else {
          failures.append("Missing \(locale).lproj")
          continue
        }
        guard let localeURL = localeBundle.url(forResource: tableName, withExtension: "strings") else {
          if Self.requiredStringsTables.contains(tableName) {
            failures.append("Missing \(locale).lproj/\(fileName)")
          }
          continue
        }
        let localeTable = try Self.loadStringTable(at: localeURL)
        for (key, englishValue) in englishTable {
          guard let localizedValue = localeTable[key] else { continue }
          for issue in Self.validateLocalizedFormat(english: englishValue, localized: localizedValue, allowStringsDictVariables: false) {
            failures.append("\(locale).lproj/\(fileName) [\(key)]: \(issue)")
          }
        }
      }
    }

    #expect(failures.isEmpty, "Format specifier violations:\n\(failures.joined(separator: "\n"))")
  }

  @Test
  func `every localized stringsdict matches English plural format specifiers with no bare percent`() throws {
    let englishBundle = try #require(Self.localeBundle("en"), "Missing en.lproj in the app bundle")
    let englishURLs = try #require(
      englishBundle.urls(forResourcesWithExtension: "stringsdict", subdirectory: nil),
      "Missing .stringsdict files in en.lproj"
    )
    #expect(!englishURLs.isEmpty)

    let pluralForms = ["zero", "one", "two", "few", "many", "other"]
    var failures: [String] = []

    for englishURL in englishURLs.sorted(by: { $0.lastPathComponent < $1.lastPathComponent }) {
      let fileName = englishURL.lastPathComponent
      let englishDict = try Self.loadPlistDictionary(at: englishURL)

      for locale in Self.locales {
        guard let localeBundle = Self.localeBundle(locale),
              let localeURL = localeBundle.url(forResource: englishURL.deletingPathExtension().lastPathComponent, withExtension: "stringsdict") else {
          failures.append("Missing \(locale).lproj/\(fileName)")
          continue
        }
        let localeDict = try Self.loadPlistDictionary(at: localeURL)
        for (key, rawEnglishEntry) in englishDict {
          guard let englishEntry = rawEnglishEntry as? [String: Any] else { continue }
          guard let localeEntry = localeDict[key] as? [String: Any] else {
            failures.append("Missing key \(key) in \(locale).lproj/\(fileName)")
            continue
          }

          let englishFormat = englishEntry["NSStringLocalizedFormatKey"] as? String ?? ""
          let localeFormat = localeEntry["NSStringLocalizedFormatKey"] as? String ?? ""
          for issue in Self.validateLocalizedFormat(english: englishFormat, localized: localeFormat, allowStringsDictVariables: true) {
            failures.append("\(locale).lproj/\(fileName) [\(key).NSStringLocalizedFormatKey]: \(issue)")
          }

          for (variableKey, rawEnglishRule) in englishEntry {
            guard let englishRule = rawEnglishRule as? [String: Any] else { continue }
            guard let localeRule = localeEntry[variableKey] as? [String: Any] else {
              failures.append("Missing variable \(variableKey) in \(locale).lproj/\(fileName) [\(key)]")
              continue
            }
            let englishValueType = englishRule["NSStringFormatValueTypeKey"] as? String
            let localeValueType = localeRule["NSStringFormatValueTypeKey"] as? String
            if englishValueType != localeValueType {
              failures.append("\(locale).lproj/\(fileName) [\(key).\(variableKey)]: value type \(localeValueType ?? "nil") != \(englishValueType ?? "nil")")
            }
            let englishOther = englishRule["other"] as? String ?? ""
            for form in pluralForms {
              guard let localizedForm = localeRule[form] as? String else { continue }
              for issue in Self.validateLocalizedFormat(english: englishOther, localized: localizedForm, allowStringsDictVariables: false) {
                failures.append("\(locale).lproj/\(fileName) [\(key).\(variableKey).\(form)]: \(issue)")
              }
            }
          }
        }
      }
    }

    #expect(failures.isEmpty, "Stringsdict format specifier violations:\n\(failures.joined(separator: "\n"))")
  }

  @Test
  func `format specifier validator rejects mismatches and bare percent while allowing positional reordering`() {
    #expect(Self.validateLocalizedFormat(english: "%@ has %d nodes (%d%%)", localized: "%2$d Knoten (%3$d%%) bei %1$@", allowStringsDictVariables: false).isEmpty)
    #expect(!Self.validateLocalizedFormat(english: "Hello %@", localized: "Hallo %d", allowStringsDictVariables: false).isEmpty)
    #expect(!Self.validateLocalizedFormat(english: "%1$@ at %2$lld%%", localized: "%1$@ at %2$d%%", allowStringsDictVariables: false).isEmpty)
    #expect(!Self.validateLocalizedFormat(english: "50%% battery", localized: "50% battery", allowStringsDictVariables: false).isEmpty)
    #expect(!Self.validateLocalizedFormat(english: "50%% done", localized: "50% done", allowStringsDictVariables: false).isEmpty)
  }

  private struct FormatSpecifier: Equatable, Comparable {
    let position: Int
    let conversion: String

    static func < (lhs: FormatSpecifier, rhs: FormatSpecifier) -> Bool {
      if lhs.position != rhs.position { return lhs.position < rhs.position }
      return lhs.conversion < rhs.conversion
    }
  }

  private struct FormatAnalysis {
    let specifiers: [FormatSpecifier]
    let barePercentOffsets: [Int]
  }

  private static func loadStringTable(at url: URL) throws -> [String: String] {
    guard let dictionary = NSDictionary(contentsOf: url) as? [String: String] else {
      throw NSError(domain: "LocalizationFormatTests", code: 1, userInfo: [NSLocalizedDescriptionKey: "Could not read \(url.path)"])
    }
    return dictionary
  }

  private static func loadPlistDictionary(at url: URL) throws -> [String: Any] {
    guard let dictionary = NSDictionary(contentsOf: url) as? [String: Any] else {
      throw NSError(domain: "LocalizationFormatTests", code: 2, userInfo: [NSLocalizedDescriptionKey: "Could not read \(url.path)"])
    }
    return dictionary
  }

  private static func validateLocalizedFormat(
    english: String,
    localized: String,
    allowStringsDictVariables: Bool
  ) -> [String] {
    let englishAnalysis = Self.analyzeFormatString(english, allowStringsDictVariables: allowStringsDictVariables)
    let localizedAnalysis = Self.analyzeFormatString(localized, allowStringsDictVariables: allowStringsDictVariables)
    var issues: [String] = []
    if !englishAnalysis.barePercentOffsets.isEmpty {
      issues.append("bare unescaped % in English value '\(english)'")
    }
    if !localizedAnalysis.barePercentOffsets.isEmpty {
      issues.append("bare unescaped % in localized value '\(localized)'")
    }
    let expected = englishAnalysis.specifiers.sorted()
    let actual = localizedAnalysis.specifiers.sorted()
    if expected != actual {
      issues.append("specifiers \(actual) != expected \(expected)")
    }
    return issues
  }

  private static func analyzeFormatString(_ string: String, allowStringsDictVariables: Bool) -> FormatAnalysis {
    let scalars = Array(string.unicodeScalars)
    let flags: Set<UnicodeScalar> = ["-", "+", "0", "#"]
    let conversions: Set<UnicodeScalar> = [
      "@", "d", "D", "u", "U", "x", "X", "o", "O", "f", "e", "E", "g", "G", "c", "C", "s", "S", "p", "P", "a", "A", "F",
    ]
    let singleLengthModifiers: Set<UnicodeScalar> = ["h", "l", "q", "L", "z", "t", "j"]

    var specifiers: [FormatSpecifier] = []
    var barePercentOffsets: [Int] = []
    var sequentialPosition = 1
    var index = 0

    while index < scalars.count {
      guard scalars[index] == "%" else {
        index += 1
        continue
      }
      let percentIndex = index
      var cursor = index + 1
      guard cursor < scalars.count else {
        barePercentOffsets.append(percentIndex)
        break
      }
      if scalars[cursor] == "%" {
        index = cursor + 1
        continue
      }

      var explicitPosition: Int?
      let digitStart = cursor
      while cursor < scalars.count, scalars[cursor].value >= 48, scalars[cursor].value <= 57 {
        cursor += 1
      }
      if cursor > digitStart, cursor < scalars.count, scalars[cursor] == "$" {
        let digits = String(String.UnicodeScalarView(scalars[digitStart..<cursor]))
        explicitPosition = Int(digits)
        cursor += 1
      } else {
        cursor = digitStart
      }

      if allowStringsDictVariables,
         cursor + 2 < scalars.count,
         scalars[cursor] == "#",
         scalars[cursor + 1] == "@" {
        var endCursor = cursor + 2
        while endCursor < scalars.count, scalars[endCursor] != "@" {
          endCursor += 1
        }
        if endCursor > cursor + 2, endCursor < scalars.count, scalars[endCursor] == "@" {
          let variable = String(String.UnicodeScalarView(scalars[cursor...endCursor]))
          let position = explicitPosition ?? sequentialPosition
          if explicitPosition == nil { sequentialPosition += 1 }
          specifiers.append(FormatSpecifier(position: position, conversion: variable))
          index = endCursor + 1
          continue
        }
      }

      let specStart = cursor
      while cursor < scalars.count, flags.contains(scalars[cursor]) {
        cursor += 1
      }
      while cursor < scalars.count, scalars[cursor].value >= 48, scalars[cursor].value <= 57 {
        cursor += 1
      }
      if cursor < scalars.count, scalars[cursor] == "." {
        cursor += 1
        while cursor < scalars.count, scalars[cursor].value >= 48, scalars[cursor].value <= 57 {
          cursor += 1
        }
      }
      if cursor < scalars.count, singleLengthModifiers.contains(scalars[cursor]) {
        let first = scalars[cursor]
        cursor += 1
        if first == "h" || first == "l", cursor < scalars.count, scalars[cursor] == first {
          cursor += 1
        }
      }

      if cursor < scalars.count, conversions.contains(scalars[cursor]) {
        let conversion = String(String.UnicodeScalarView(scalars[specStart...cursor]))
        let position = explicitPosition ?? sequentialPosition
        if explicitPosition == nil { sequentialPosition += 1 }
        specifiers.append(FormatSpecifier(position: position, conversion: conversion))
        index = cursor + 1
      } else {
        barePercentOffsets.append(percentIndex)
        index = percentIndex + 1
      }
    }

    return FormatAnalysis(specifiers: specifiers, barePercentOffsets: barePercentOffsets)
  }
}
