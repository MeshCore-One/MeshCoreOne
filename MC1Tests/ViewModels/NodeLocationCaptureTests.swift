import CoreLocation
@testable import MC1
@testable import MC1Services
import Testing

@Suite("Node location capture")
@MainActor
struct NodeLocationCaptureTests {
  private let publicKey = Data(repeating: 0x42, count: 32)

  /// Builds a raw LPP frame carrying one GPS point on a non-zero channel, and
  /// confirms it decodes as expected before feeding it to the view model, so the
  /// fixture is validated by the real decoder rather than trusted blindly.
  private func gpsOnlyResponse(lat: Double, lon: Double, alt: Double = 0) -> TelemetryResponse {
    func int24BE(_ scaled: Int32) -> [UInt8] {
      [UInt8((scaled >> 16) & 0xFF), UInt8((scaled >> 8) & 0xFF), UInt8(scaled & 0xFF)]
    }
    var bytes: [UInt8] = [0x01, LPPSensorType.gps.rawValue]
    bytes += int24BE(Int32((lat * 10000).rounded()))
    bytes += int24BE(Int32((lon * 10000).rounded()))
    // Altitude on the wire is 0.01 m fixed point; the decoder returns meters.
    bytes += int24BE(Int32((alt * 100).rounded()))
    let raw = Data(bytes)
    let decoded = LPPDecoder.decode(raw)
    #expect(decoded.contains { if case .gps = $0.value { true } else { false } })
    return TelemetryResponse(publicKeyPrefix: publicKey.prefix(6), tag: nil, rawData: raw)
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
