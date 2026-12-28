import MC1Services

extension SettingsServiceError {
  /// L10n-routed user-facing message for settings service errors. The
  /// package-level `errorDescription` stays the developer-facing fallback.
  var userFacingMessage: String {
    switch self {
    case .notConnected:
      L10n.Localizable.Error.Settings.notConnected
    case .sendFailed:
      L10n.Localizable.Error.Settings.sendFailed
    case .invalidResponse:
      L10n.Localizable.Error.Settings.invalidResponse
    case let .radioCLIRejected(text):
      L10n.Localizable.Error.Settings.radioCLIRejected(text)
    case .powerOffUnsupported:
      L10n.Localizable.Error.Settings.powerOffUnsupported
    case let .sessionError(error):
      error.userFacingMessage
    case let .verificationFailed(expected, actual):
      L10n.Localizable.Error.Settings.verificationFailed(expected, actual)
    }
  }
}
