import CoreLocation
import Foundation
internal import MC1FFIBindings

public extension RFCalculator {
  static func distance(from: CLLocationCoordinate2D, to destination: CLLocationCoordinate2D) -> Double {
    rfDistanceMeters(
      lat1: from.latitude,
      lon1: from.longitude,
      lat2: destination.latitude,
      lon2: destination.longitude
    )
  }

  static func interpolateCoordinate(
    from: CLLocationCoordinate2D,
    to destination: CLLocationCoordinate2D,
    fraction: Double
  ) -> CLLocationCoordinate2D? {
    guard let coordinate = rfInterpolateCoordinate(
      lat1: from.latitude,
      lon1: from.longitude,
      lat2: destination.latitude,
      lon2: destination.longitude,
      fraction: fraction
    ) else {
      return nil
    }
    return CLLocationCoordinate2D(latitude: coordinate.latitude, longitude: coordinate.longitude)
  }
}
