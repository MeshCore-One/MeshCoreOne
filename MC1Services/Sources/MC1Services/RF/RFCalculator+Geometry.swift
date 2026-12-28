import CoreLocation
import Foundation
internal import MC1FFIBindings

public extension RFCalculator {
  struct GreatCircleSample: Sendable {
    public let coordinate: CLLocationCoordinate2D
    public let distanceMeters: Double

    public init(coordinate: CLLocationCoordinate2D, distanceMeters: Double) {
      self.coordinate = coordinate
      self.distanceMeters = distanceMeters
    }
  }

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

  static func sampleGreatCircle(
    from: CLLocationCoordinate2D,
    to destination: CLLocationCoordinate2D,
    count: Int
  ) -> [GreatCircleSample] {
    rfSampleGreatCircle(
      lat1: from.latitude,
      lon1: from.longitude,
      lat2: destination.latitude,
      lon2: destination.longitude,
      count: UInt32(clamping: max(0, count))
    ).map { sample in
      GreatCircleSample(
        coordinate: CLLocationCoordinate2D(latitude: sample.latitude, longitude: sample.longitude),
        distanceMeters: sample.distanceMeters
      )
    }
  }
}
