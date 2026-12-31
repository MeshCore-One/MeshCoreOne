import MC1Services
import SwiftUI

extension BatteryInfo {
  var isBatteryPresent: Bool {
    level > 0
  }

  var voltage: Double {
    Double(level) / 1000.0
  }

  var percentage: Int {
    BatteryCodec.linearPercent(millivolts: Int(level))
  }

  func percentage(using ocvArray: [Int]) -> Int {
    BatteryCodec.estimatePercent(millivolts: Int(level), ocvArray: ocvArray)
  }

  var iconName: String {
    Self.iconName(forPercent: percentage)
  }

  func iconName(using ocvArray: [Int]) -> String {
    Self.iconName(forPercent: percentage(using: ocvArray))
  }

  var levelColor: Color {
    Self.levelColor(forPercent: percentage)
  }

  func levelColor(using ocvArray: [Int]) -> Color {
    Self.levelColor(forPercent: percentage(using: ocvArray))
  }

  private static func iconName(forPercent percent: Int) -> String {
    switch percent {
    case 88...100: "battery.100"
    case 63..<88: "battery.75"
    case 38..<63: "battery.50"
    case 13..<38: "battery.25"
    default: "battery.0"
    }
  }

  private static func levelColor(forPercent percent: Int) -> Color {
    switch BatteryCodec.tier(forPercent: percent) {
    case .full, .medium: .primary
    case .low: .orange
    case .critical: .red
    }
  }
}
