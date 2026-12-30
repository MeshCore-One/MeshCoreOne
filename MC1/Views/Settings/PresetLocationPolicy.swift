import CoreLocation
import MC1Services

enum PresetLocationPolicy {
  enum ResolveKind: Equatable {
    case appear
    case userInitiated
  }

  enum UseMyLocationAction: Equatable {
    case resolve
    case waitForAuthorization
    case openSettings
  }

  enum AfterAuthorizationWait: Equatable {
    case resolve
    case openSettings
    case none
  }

  static func isIncomplete(_ selection: PresetLocation?) -> Bool {
    guard let selection else { return true }
    return RegionalAreas.showsSubdivisionPicker(for: selection.countryCode)
      && selection.administrativeAreaCode == nil
  }

  static func shouldExpandOnRadio(authorized: Bool, selection: PresetLocation?) -> Bool {
    !authorized && isIncomplete(selection)
  }

  static func shouldResolveOnAppear(
    authorized: Bool,
    source: PresetLocation.Source?
  ) -> Bool {
    authorized && source != .manual
  }

  static func shouldCommitAppearResult(currentSource: PresetLocation.Source?) -> Bool {
    currentSource != .manual
  }

  static func committedSelection(
    current: PresetLocation?,
    result: PresetLocation?,
    kind: ResolveKind
  ) -> PresetLocation? {
    guard let result else { return current }
    switch kind {
    case .appear:
      return shouldCommitAppearResult(currentSource: current?.source) ? result : current
    case .userInitiated:
      return result
    }
  }

  static func useMyLocationAction(status: CLAuthorizationStatus) -> UseMyLocationAction {
    switch status {
    case .authorizedWhenInUse, .authorizedAlways:
      .resolve
    case .notDetermined:
      .waitForAuthorization
    case .denied, .restricted:
      .openSettings
    @unknown default:
      .openSettings
    }
  }

  static func actionAfterAuthorizationWait(
    status: CLAuthorizationStatus
  ) -> AfterAuthorizationWait {
    switch status {
    case .authorizedWhenInUse, .authorizedAlways:
      .resolve
    case .denied, .restricted:
      .openSettings
    case .notDetermined:
      .none
    @unknown default:
      .openSettings
    }
  }

  static func shouldPresentLookupMiss(
    kind: ResolveKind,
    requestInProgress: Bool
  ) -> Bool {
    kind == .userInitiated && !requestInProgress
  }
}
