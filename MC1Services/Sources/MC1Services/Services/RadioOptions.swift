import Foundation
internal import MC1FFIBindings

public enum RadioOptions {
  public static let bandwidthsHz: [UInt32] = MC1FFIBindings.standardLoraBandwidthsHz()

  public static let bandwidthsKHz: [Double] = bandwidthsHz.map { Double($0) / 1000.0 }

  public static let spreadingFactors: ClosedRange<Int> = 5...12

  public static let codingRates: ClosedRange<Int> = 5...8

  public static func formatBandwidth(_ hz: UInt32) -> String {
    MC1FFIBindings.formatLoraBandwidthKhz(hz: hz)
  }

  public static func nearestBandwidth(to hz: UInt32) -> UInt32 {
    MC1FFIBindings.nearestLoraBandwidthHz(hz: hz)
  }
}
