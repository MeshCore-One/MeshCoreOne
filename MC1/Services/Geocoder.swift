import CoreLocation
import Foundation

/// Reverse-geocoder protocol used by `RegionResolver`. Returns a `Sendable`
/// `GeocodeResult` so test doubles don't need to construct `CLPlacemark` (which
/// has no usable initializer outside CoreLocation).
protocol Geocoder: Sendable {
  func reverseGeocode(_ location: CLLocation, preferredLocale: Locale?) async throws -> GeocodeResult?
  func cancelGeocode()
}

struct GeocodeResult: Equatable {
  let countryCode: String?
  let administrativeArea: String?
  let subAdministrativeArea: String?
}

/// Retains one `CLGeocoder` instance so `cancelGeocode()` cancels in-flight work.
final class AppleGeocoder: Geocoder, @unchecked Sendable {
  private let geocoder = CLGeocoder()

  init() {}

  func reverseGeocode(_ location: CLLocation, preferredLocale: Locale?) async throws -> GeocodeResult? {
    let placemarks = try await geocoder.reverseGeocodeLocation(location, preferredLocale: preferredLocale)
    guard let placemark = placemarks.first else { return nil }
    return GeocodeResult(
      countryCode: placemark.isoCountryCode,
      administrativeArea: placemark.administrativeArea,
      subAdministrativeArea: placemark.subAdministrativeArea
    )
  }

  func cancelGeocode() {
    geocoder.cancelGeocode()
  }
}
