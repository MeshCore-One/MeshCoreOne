import Foundation
internal import MC1FFIBindings

public struct LowBatteryAlertPolicy: Sendable, Equatable {
  public static let criticalFloor = 5
  public static let maximumThreshold = 30
  public static let thresholdStep = 5
  public static let defaultThreshold = 20
  public static let rearmHysteresis = 5
  public static let allowedThresholds: [Int] = Array(
    stride(from: criticalFloor, through: maximumThreshold, by: thresholdStep)
  )

  public let threshold: Int

  public init(threshold: Int) {
    self.threshold = Self.normalizedThreshold(threshold)
  }

  var ffiValue: MC1FFIBindings.LowBatteryAlertPolicy {
    MC1FFIBindings.LowBatteryAlertPolicy(threshold: UInt8(clamping: threshold))
  }

  public var thresholds: [Int] {
    MC1FFIBindings.lowBatteryPolicyThresholds(policy: ffiValue).map(Int.init)
  }

  public static func normalizedThreshold(_ value: Int) -> Int {
    Int(MC1FFIBindings.normalizeLowBatteryThreshold(value: Int32(clamping: value)))
  }

  public static func current(defaults: UserDefaults = .standard) -> LowBatteryAlertPolicy {
    let stored = defaults.object(forKey: AppStorageKey.lowBatteryThreshold.rawValue) as? Int
    return LowBatteryAlertPolicy(threshold: stored ?? defaultThreshold)
  }
}
