import Foundation
internal import MC1FFIBindings

public struct LowBatteryAlertTracker: Sendable, Equatable {
  private var notified: [UUID: Set<Int>] = [:]

  public init() {}

  public mutating func rearmRecovered(percentage: Int, for radioID: UUID) {
    guard let armed = notified[radioID] else { return }
    let result = MC1FFIBindings.evaluateLowBatteryAlerts(
      percentage: UInt8(clamping: max(0, min(100, percentage))),
      alreadyNotified: Data(armed.sorted().map { UInt8(clamping: $0) }),
      policy: MC1FFIBindings.LowBatteryAlertPolicy(threshold: UInt8(LowBatteryAlertPolicy.defaultThreshold))
    )
    let remaining = Set(result.remainingNotified.map(Int.init))
    notified[radioID] = remaining.isEmpty ? nil : remaining
  }

  public func unnotifiedCrossedThresholds(
    percentage: Int,
    for radioID: UUID,
    policy: LowBatteryAlertPolicy
  ) -> [Int] {
    let already = notified[radioID] ?? []
    let result = MC1FFIBindings.evaluateLowBatteryAlerts(
      percentage: UInt8(clamping: max(0, min(100, percentage))),
      alreadyNotified: Data(already.sorted().map { UInt8(clamping: $0) }),
      policy: policy.ffiValue
    )
    return result.newlyCrossed.map(Int.init)
  }

  public mutating func markNotified(_ thresholds: [Int], for radioID: UUID) {
    guard !thresholds.isEmpty else { return }
    var armed = notified[radioID] ?? []
    armed.formUnion(thresholds)
    notified[radioID] = armed
  }

  public mutating func unmarkNotified(_ thresholds: [Int], for radioID: UUID) {
    guard var armed = notified[radioID] else { return }
    armed.subtract(thresholds)
    notified[radioID] = armed.isEmpty ? nil : armed
  }
}
