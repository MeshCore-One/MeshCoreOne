import CoreLocation
import MapKit
@testable import MC1
import Testing

struct CoordinateBoundingRegionTests {
  @Test
  func `toMLNCoordinateBounds clamps latitudes at plus or minus 90 degrees`() {
    let nearNorthPole = MKCoordinateRegion(
      center: CLLocationCoordinate2D(latitude: 89.99, longitude: 10),
      span: MKCoordinateSpan(latitudeDelta: 1.0, longitudeDelta: 1.0)
    )
    let northBounds = nearNorthPole.toMLNCoordinateBounds()
    #expect(northBounds.ne.latitude == 90)
    #expect(northBounds.sw.latitude >= -90 && northBounds.sw.latitude <= 90)

    let nearSouthPole = MKCoordinateRegion(
      center: CLLocationCoordinate2D(latitude: -89.99, longitude: -10),
      span: MKCoordinateSpan(latitudeDelta: 1.0, longitudeDelta: 1.0)
    )
    let southBounds = nearSouthPole.toMLNCoordinateBounds()
    #expect(southBounds.sw.latitude == -90)
    #expect(southBounds.ne.latitude >= -90 && southBounds.ne.latitude <= 90)
  }

  @Test(arguments: [
    MKCoordinateRegion(
      center: CLLocationCoordinate2D(latitude: 37.0, longitude: -122.0),
      span: MKCoordinateSpan(latitudeDelta: .nan, longitudeDelta: 1.0)
    ),
    MKCoordinateRegion(
      center: CLLocationCoordinate2D(latitude: 37.0, longitude: -122.0),
      span: MKCoordinateSpan(latitudeDelta: 1.0, longitudeDelta: .infinity)
    ),
    MKCoordinateRegion(
      center: CLLocationCoordinate2D(latitude: .nan, longitude: -122.0),
      span: MKCoordinateSpan(latitudeDelta: 1.0, longitudeDelta: 1.0)
    ),
    MKCoordinateRegion(
      center: CLLocationCoordinate2D(latitude: 37.0, longitude: -.infinity),
      span: MKCoordinateSpan(latitudeDelta: 1.0, longitudeDelta: 1.0)
    ),
  ])
  func `MapLibreSafeBounds returns nil for non-finite region coordinates or spans`(region: MKCoordinateRegion) {
    #expect(MC1MapView.MapLibreSafeBounds.clamp(region: region) == nil)
  }

  @Test
  func `MapLibreSafeBounds clamps near-pole corners to plus or minus 90 degrees`() {
    let north = MKCoordinateRegion(
      center: CLLocationCoordinate2D(latitude: 89.5, longitude: 10.0),
      span: MKCoordinateSpan(latitudeDelta: 4.0, longitudeDelta: 2.0)
    )
    let clampedNorth = MC1MapView.MapLibreSafeBounds.clamp(region: north)
    #expect(clampedNorth?.ne.latitude == 90.0)
    #expect(clampedNorth?.sw.latitude == 87.5)

    let south = MKCoordinateRegion(
      center: CLLocationCoordinate2D(latitude: -89.5, longitude: -10.0),
      span: MKCoordinateSpan(latitudeDelta: 4.0, longitudeDelta: 2.0)
    )
    let clampedSouth = MC1MapView.MapLibreSafeBounds.clamp(region: south)
    #expect(clampedSouth?.sw.latitude == -90.0)
    #expect(clampedSouth?.ne.latitude == -87.5)
  }
}
