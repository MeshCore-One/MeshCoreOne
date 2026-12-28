import CoreLocation
@testable import MC1
@testable import MC1Services
import Testing

@Suite("Node location capture")
@MainActor
struct NodeLocationCaptureTests {
  private let publicKey = Data(repeating: 0x42, count: 32)

  private func gpsOnlyResponse(lat: Double, lon: Double, alt: Double = 0) -> TelemetryResponse {
    let point = LPPDataPoint(
      channel: 1,
      type: .gps,
      value: .gps(latitude: lat, longitude: lon, altitude: alt)
    )
    return TelemetryResponse(
      publicKeyPrefix: publicKey.prefix(6),
      tag: nil,
      rawData: Data(),
      dataPoints: [point]
    )
  }

  @Test
  func `A GPS-only response exposes the fix live`() async {
    let viewModel = NodeStatusViewModel()
    viewModel.configureForDirectTelemetry(publicKey: publicKey)

    await viewModel.handleTelemetryResponse(gpsOnlyResponse(lat: 37.7749, lon: -122.4194))

    #expect(viewModel.currentLocationFix?.latitude == 37.7749)
    #expect(viewModel.currentLocationFix?.longitude == -122.4194)
  }

  @Test
  func `A (0,0) response captures no fix`() async {
    let viewModel = NodeStatusViewModel()
    viewModel.configureForDirectTelemetry(publicKey: publicKey)

    await viewModel.handleTelemetryResponse(gpsOnlyResponse(lat: 0, lon: 0))

    #expect(viewModel.currentLocationFix == nil)
  }

  @Test
  func `A plausible altitude is captured alongside the fix`() async {
    let viewModel = NodeStatusViewModel()
    viewModel.configureForDirectTelemetry(publicKey: publicKey)

    await viewModel.handleTelemetryResponse(gpsOnlyResponse(lat: 37.7749, lon: -122.4194, alt: 42))

    #expect(viewModel.currentLocationFix?.altitude == 42)
  }

  @Test
  func `A sea-level altitude is retained, not dropped like null-island`() async {
    let viewModel = NodeStatusViewModel()
    viewModel.configureForDirectTelemetry(publicKey: publicKey)

    await viewModel.handleTelemetryResponse(gpsOnlyResponse(lat: 37.7749, lon: -122.4194, alt: 0))

    #expect(viewModel.currentLocationFix?.altitude == 0)
  }

  @Test
  func `An implausible altitude is dropped but the fix survives`() async {
    let viewModel = NodeStatusViewModel()
    viewModel.configureForDirectTelemetry(publicKey: publicKey)

    await viewModel.handleTelemetryResponse(gpsOnlyResponse(lat: 37.7749, lon: -122.4194, alt: 50000))

    #expect(viewModel.currentLocationFix?.latitude == 37.7749)
    #expect(viewModel.currentLocationFix?.altitude == nil, "Out-of-range altitude is dropped, not the fix")
  }
}
