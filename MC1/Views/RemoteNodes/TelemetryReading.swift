import Foundation
import MC1Services

/// A telemetry response accepted for one public key, with channel 0 removed.
struct TelemetryReading {
  private static let publicKeyPrefixSize = 6
  private static let ignoredChannel: UInt8 = 0

  let dataPoints: [LPPDataPoint]
  let entries: [TelemetrySnapshotEntry]
  let location: NodeLocationFix?

  static func accepted(from response: TelemetryResponse, expectedPublicKey: Data) -> TelemetryReading? {
    guard response.publicKeyPrefix == expectedPublicKey.prefix(publicKeyPrefixSize) else { return nil }
    let dataPoints = response.dataPoints.filter { $0.channel != ignoredChannel }
    var temperatureCountByChannel: [UInt8: Int] = [:]
    let entries: [TelemetrySnapshotEntry] = dataPoints.compactMap { point in
      let numericValue: Double? = switch point.value {
      case let .float(value):
        value
      case let .integer(value):
        Double(value)
      default:
        nil
      }
      guard let numericValue else { return nil }
      let isMcuTemperature: Bool
      if point.type == .temperature {
        let seen = temperatureCountByChannel[point.channel, default: 0]
        temperatureCountByChannel[point.channel] = seen + 1
        isMcuTemperature = seen > 0
      } else {
        isMcuTemperature = false
      }
      return TelemetrySnapshotEntry(
        channel: Int(point.channel),
        sensorType: point.type,
        value: numericValue,
        isMcuTemperature: isMcuTemperature
      )
    }
    return TelemetryReading(
      dataPoints: dataPoints,
      entries: entries,
      location: NodeLocationFix.primaryFix(from: dataPoints)
    )
  }
}
