import Foundation
internal import MC1FFIBindings

extension ConnectionManager {
  static let textRulesFilename = "TextRules.json"

  static var defaultRustRootDirectory: URL {
    FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
      .appending(path: RustRuntimeHost.rootDirectoryName, directoryHint: .isDirectory)
  }

  static func defaultLegacyTextRulesURL(forRustRoot rustRoot: URL) -> URL? {
    guard rustRoot.lastPathComponent == RustRuntimeHost.rootDirectoryName else {
      return nil
    }
    return rustRoot.deletingLastPathComponent().appending(path: textRulesFilename)
  }

  func loadTextRules() {
    defer {
      isTextRulesLoading = false
      Task { @MainActor [weak self] in
        await self?.pushTextRulesToRuntime()
      }
    }
    do {
      let data = try Data(contentsOf: textRulesURL)
      textRulesPreference = try decodeValidatedTextRules(from: data)
    } catch let error as CocoaError where error.code == .fileReadNoSuchFile {
      loadLegacyTextRulesFallback()
    } catch {
      textRulesPreference = nil
      logger.error("Could not load Text Rules: \(error.localizedDescription)")
    }
  }

  private func loadLegacyTextRulesFallback() {
    guard let legacyURL = legacyTextRulesURL else {
      textRulesPreference = TextRulesPreference()
      return
    }
    do {
      let data = try Data(contentsOf: legacyURL)
      textRulesPreference = try decodeValidatedTextRules(from: data)
    } catch let error as CocoaError where error.code == .fileReadNoSuchFile {
      textRulesPreference = TextRulesPreference()
    } catch {
      textRulesPreference = nil
      logger.error("Could not load legacy Text Rules: \(error.localizedDescription)")
    }
  }

  private func decodeValidatedTextRules(from data: Data) throws -> TextRulesPreference {
    let preference = try JSONDecoder().decode(TextRulesPreference.self, from: data)
    guard preference.isValid else { throw CocoaError(.fileReadCorruptFile) }
    return preference
  }

  public func retryTextRulesLoad() async {
    guard !isTextRulesLoading, textRulesPreference == nil else { return }
    isTextRulesLoading = true
    await Task.yield()
    loadTextRules()
  }

  public func updateTextRules(_ update: (inout TextRulesPreference) -> Void) throws {
    guard !isTextRulesLoading, var preference = textRulesPreference else {
      throw CocoaError(.fileReadCorruptFile)
    }
    update(&preference)
    guard preference.isValid else { throw CocoaError(.fileWriteInapplicableStringEncoding) }
    guard preference != textRulesPreference else { return }
    let data = try JSONEncoder().encode(preference)
    let parentDir = textRulesURL.deletingLastPathComponent()
    if parentDir.lastPathComponent == RustRuntimeHost.rootDirectoryName {
      _ = try RustRuntimeHost.configureStorageDirectories(rootDirectory: parentDir)
    } else {
      try FileManager.default.createDirectory(at: parentDir, withIntermediateDirectories: true)
    }
    try data.write(to: textRulesURL, options: .atomic)
    textRulesPreference = preference
    Task { @MainActor [weak self] in
      await self?.pushTextRulesToRuntime()
    }
  }

  func pushTextRulesToRuntime() async {
    guard let host = rustHost, !host.isClosed else { return }
    let ffiPreference = textRulesPreference?.ffiValue
    do {
      try await host.dispatch(.setTextRulesPreference(preference: ffiPreference))
    } catch FfiError.Closed, FfiError.DeviceLocked {
    } catch {
      logger.warning("Failed to push Text Rules preference: \(RustErrorBridge.describeError(error))")
    }
  }
}
