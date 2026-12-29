import ActivityKit
import SwiftUI
import WidgetKit

struct LockScreenView: View {
  let context: ActivityViewContext<MeshStatusAttributes>

  var body: some View {
    HStack(alignment: .firstTextBaseline, spacing: LiveActivityLayout.identitySpacing) {
      antenna
      VStack(alignment: .leading, spacing: LiveActivityLayout.rowSpacing) {
        Text(context.attributes.deviceName)
          .bold()
          .lineLimit(1)
          .truncationMode(.tail)
        if context.state.showsBattery {
          BatteryLabel(percent: context.state.batteryPercent)
        }
      }
      // minWidth lets the name truncate before the metric column.
      .frame(minWidth: 0, alignment: .leading)

      Spacer(minLength: LiveActivityLayout.identitySpacing)

      VStack(alignment: .trailing, spacing: LiveActivityLayout.rowSpacing) {
        primaryMetric
        secondaryMetric
      }
      .layoutPriority(1)
    }
    .padding()
    .accessibilityElement(children: .combine)
    .widgetURL(context.state.widgetURL)
  }

  private var antenna: some View {
    Image(systemName: context.state.antennaIconName)
      .foregroundStyle(context.state.isConnected ? .green : .orange)
      .accessibilityHidden(true)
  }

  @ViewBuilder
  private var primaryMetric: some View {
    switch context.state.primaryMetric {
    case let .unread(count):
      UnreadCountLabel(count: count, style: .lockScreen)
    case let .failedSend(failed):
      FailedSendLabel(summary: failed, style: .lockScreen)
    case .packetRate:
      PacketRateLabel(rate: context.displayedPacketRate, style: .lockScreen)
    case .disconnected:
      Text("Disconnected")
        .foregroundStyle(.orange)
    }
  }

  @ViewBuilder
  private var secondaryMetric: some View {
    switch context.state.secondaryMetric {
    case let .failedSend(failed):
      FailedSendLabel(summary: failed, style: .secondary)
    case .packetRate:
      PacketRateLabel(rate: context.displayedPacketRate, style: .secondary)
    case nil:
      EmptyView()
    }
  }
}

// MARK: - Subviews

enum LiveActivityLayout {
  /// Shared antenna-to-name gap, so the expanded battery starts under the name.
  static let identitySpacing: CGFloat = 8
  static let rowSpacing: CGFloat = 2
  static let symbolSpacing: CGFloat = 2
  static let rateUnitSpacing: CGFloat = 4
}

enum PacketRateStyle {
  case lockScreen
  case expanded
  /// Drawn smaller than the unread label, on the row beneath it.
  case secondary

  var numberFont: Font {
    switch self {
    case .lockScreen: .caption
    case .expanded: .title3.bold()
    case .secondary: .caption2
    }
  }

  var unitFont: Font {
    switch self {
    case .lockScreen, .expanded: .caption
    case .secondary: .caption2
    }
  }

  var unitSpacing: CGFloat {
    switch self {
    case .lockScreen, .expanded: LiveActivityLayout.rateUnitSpacing
    case .secondary: LiveActivityLayout.symbolSpacing
    }
  }
}

struct PacketRateLabel: View {
  let rate: Int?
  let style: PacketRateStyle

  var body: some View {
    HStack(alignment: .firstTextBaseline, spacing: style.unitSpacing) {
      HStack(alignment: .firstTextBaseline, spacing: LiveActivityLayout.symbolSpacing) {
        Image(systemName: "arrow.down")
          .font(style.unitFont)
          .accessibilityHidden(true)
        Text(rate.map(String.init) ?? "—")
          .font(style.numberFont)
          .monospacedDigit()
          .liveActivityInPlaceUpdate(rate: rate)
      }
      Text("packets/min")
        .font(style.unitFont)
        .foregroundStyle(.secondary)
        .lineLimit(1)
        .accessibilityHidden(true)
    }
    .foregroundStyle(style == .secondary ? .secondary : .primary)
    .animation(nil, value: rate)
    .accessibilityElement(children: .combine)
    .accessibilityLabel(rate.map { Text("\($0) packets per minute") } ?? Text("Packet rate paused while locked"))
  }
}

enum UnreadLabelStyle {
  case lockScreen
  case expanded

  var font: Font {
    switch self {
    case .lockScreen: .body
    case .expanded: .headline
    }
  }
}

struct UnreadCountLabel: View {
  let count: Int
  let style: UnreadLabelStyle

  var body: some View {
    HStack(spacing: LiveActivityLayout.symbolSpacing) {
      Image(systemName: "envelope.badge")
        .imageScale(.small)
        .accessibilityHidden(true)
      Text("\(count) unread")
        .contentTransition(.numericText())
    }
    .font(style.font)
    .fontWeight(.regular)
    .foregroundStyle(.primary)
    .accessibilityElement(children: .combine)
    .accessibilityLabel(Text("\(count) unread messages"))
  }
}

enum FailedSendLabelStyle {
  case lockScreen
  case expanded
  case secondary

  var font: Font {
    switch self {
    case .lockScreen: .body
    case .expanded: .headline
    case .secondary: .caption
    }
  }
}

struct FailedSendLabel: View {
  let summary: FailedSendSummary
  let style: FailedSendLabelStyle

  var body: some View {
    HStack(spacing: LiveActivityLayout.symbolSpacing) {
      Image(systemName: "exclamationmark.circle.fill")
        .imageScale(.small)
        .foregroundStyle(.red)
        .accessibilityHidden(true)
      Text("\(summary.count) failed")
        .contentTransition(.numericText())
      if summary.repeatsHeard > 0 {
        Image(systemName: "repeat")
          .imageScale(.small)
          .accessibilityHidden(true)
        Text("\(summary.repeatsHeard)")
          .monospacedDigit()
      }
    }
    .font(style.font)
    .fontWeight(.regular)
    .foregroundStyle(style == .secondary ? .secondary : .primary)
    .accessibilityElement(children: .combine)
    .accessibilityLabel(Self.accessibilityLabel(for: summary))
  }

  static func accessibilityLabel(for summary: FailedSendSummary) -> String {
    let failedText = String(localized: "\(summary.count) failed messages")
    guard summary.repeatsHeard > 0 else { return failedText }
    let repeatsText = String(localized: "\(summary.repeatsHeard) repeats heard")
    return String(localized: "\(failedText), \(repeatsText)")
  }
}

struct BatteryLabel: View {
  let percent: Int?

  var body: some View {
    if let percent {
      HStack(spacing: LiveActivityLayout.symbolSpacing) {
        Image(systemName: batteryIconName(for: percent))
          .accessibilityHidden(true)
        Text("\(percent)%")
          .monospacedDigit()
      }
      .font(.caption)
      .foregroundStyle(.primary)
      .accessibilityLabel(Text("Battery \(percent) percent"))
    }
  }

  private func batteryIconName(for percent: Int) -> String {
    switch percent {
    case 88...100: "battery.100"
    case 63..<88: "battery.75"
    case 38..<63: "battery.50"
    case 13..<38: "battery.25"
    default: "battery.0"
    }
  }
}

extension View {
  /// Holds the rate glyphs in place. Live Activity text transitions animate them on each update.
  func liveActivityInPlaceUpdate(rate: Int?) -> some View {
    contentTransition(.identity)
      .animation(nil, value: rate)
      .transition(.identity)
  }
}

extension ActivityViewContext where Attributes == MeshStatusAttributes {
  /// `nil` keeps the rate paused while locked; stale active rates fall back to 0.
  var displayedPacketRate: Int? {
    guard let rate = state.packetsPerMinute else { return nil }
    return isStale ? 0 : rate
  }
}
