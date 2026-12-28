import Foundation
@testable import MC1Services
import Testing

@Suite("Rust LPP Telemetry Mapping")
struct LPPDecoderTests {
  @Test(.timeLimit(.minutes(1)))
  func `BinaryProtocolService maps multi-channel voltage, temperature, GPS, and polyline frames via Rust`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    let radioID = UUID()
    let radioKey = Data(repeating: 0x55, count: TestMeshLink.publicKeyLength)
    _ = try await fixture.seedBackup(
      devices: [TestRustRuntime.SeedDevice(radioID: radioID, publicKey: radioKey, nodeName: "SensorNode")]
    )

    func int24BE(_ value: Int32) -> [UInt8] {
      let bits = UInt32(bitPattern: value) & 0x00FF_FFFF
      return [
        UInt8((bits >> 16) & 0xFF),
        UInt8((bits >> 8) & 0xFF),
        UInt8(bits & 0xFF),
      ]
    }
    let lppPayload = Data(
      [
        0x01, LPPSensorType.voltage.rawValue, 0x01, 0x86,
        0x02, 0xF0, 0x0A, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x02, 0x11, 0x22,
        0x03, LPPSensorType.temperature.rawValue, 0x00, 0xFF,
        0x04, LPPSensorType.gps.rawValue,
      ]
        + int24BE(377_749)
        + int24BE(-1_224_194)
        + int24BE(4200)
        + [0x00, 0x00, 0x00]
    )
    let responseFrame = Data([0x8B, 0x00]) + radioKey.prefix(6) + lppPayload

    let link = TestMeshLink(publicKey: radioKey, nodeName: "SensorNode")
    link.setCommandInterceptor { command, _ in
      if command == 0x27 {
        return [responseFrame]
      }
      return nil
    }
    try await fixture.connectLink(link, transportID: radioID)

    let binary = BinaryProtocolService(host: fixture.host, radioID: radioID)
    let telemetry = try await binary.getSelfTelemetry()

    #expect(telemetry.publicKeyPrefix == radioKey.prefix(6))
    #expect(telemetry.rawData == lppPayload)
    #expect(telemetry.dataPoints == [
      LPPDataPoint(channel: 1, type: .voltage, value: .float(3.9)),
      LPPDataPoint(channel: 3, type: .temperature, value: .float(25.5)),
      LPPDataPoint(
        channel: 4,
        type: .gps,
        value: .gps(latitude: 37.7749, longitude: -122.4194, altitude: 42.0)
      ),
    ])
  }
}
