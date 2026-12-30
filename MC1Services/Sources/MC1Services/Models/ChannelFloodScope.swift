import Foundation

/// Channel flood-scope override orthogonal to the device-level default flood scope.
public enum FloodScope: Sendable, Equatable, Hashable {
  case inherit
  case unscoped
  case named(String)
}

/// Bridges legacy two-field backup JSON (`floodScopeModeRawValue` + `regionScope`)
/// and ``FloodScope``.
enum ChannelFloodScopeStorage {
  // swiftformat:disable redundantRawValues
  // swiftlint:disable redundant_string_enum_value
  enum Mode: String {
    // Raw values stay pinned for legacy 1.x backup fixtures.
    case inherit = "inherit"
    case allRegions = "allRegions"
    case specific = "specific"
  }

  // swiftlint:enable redundant_string_enum_value
  // swiftformat:enable redundantRawValues

  static func decompose(_ scope: FloodScope) -> (mode: Mode, regionName: String?) {
    switch scope {
    case .inherit: (.inherit, nil)
    case .unscoped: (.allRegions, nil)
    case let .named(name): (.specific, name)
    }
  }

  static func recompose(modeRawValue: String, regionName: String?) -> FloodScope {
    switch Mode(rawValue: modeRawValue) ?? .inherit {
    case .inherit: return .inherit
    case .allRegions: return .unscoped
    case .specific:
      guard let name = regionName, !name.isEmpty else { return .inherit }
      return .named(name)
    }
  }
}
