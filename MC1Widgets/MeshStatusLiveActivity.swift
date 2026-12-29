import ActivityKit
import SwiftUI
import WidgetKit

struct MeshStatusLiveActivity: Widget {
  var body: some WidgetConfiguration {
    ActivityConfiguration(for: MeshStatusAttributes.self) { context in
      LockScreenView(context: context)
        .activityBackgroundTint(Color(red: 51 / 255, green: 102 / 255, blue: 136 / 255).opacity(0.4)) // slate blue (#336688)
    } dynamicIsland: { context in
      let rate = context.displayedPacketRate
      return DynamicIsland {
        DynamicIslandExpandedRegion(.leading) {
          HStack(spacing: LiveActivityLayout.identitySpacing) {
            Image(systemName: context.state.antennaIconName)
              .foregroundStyle(context.state.isConnected ? .green : .orange)
              .accessibilityHidden(true)
            Text(context.attributes.deviceName)
              .bold()
              .lineLimit(1)
              .truncationMode(.tail)
          }
          .font(.headline)
          .accessibilityElement(children: .combine)
        }
        DynamicIslandExpandedRegion(.trailing) {
          switch context.state.primaryMetric {
          case let .unread(count):
            UnreadCountLabel(count: count, style: .expanded)
          case let .failedSend(failed):
            FailedSendLabel(summary: failed, style: .expanded)
          case .packetRate:
            PacketRateLabel(rate: rate, style: .expanded)
          case .disconnected:
            Text("Disconnected")
              .font(.caption)
              .foregroundStyle(.orange)
          }
        }
        DynamicIslandExpandedRegion(.bottom) {
          if context.state.showsBattery || context.state.secondaryMetric != nil {
            ExpandedDetailRow(context: context, rate: rate)
          }
        }
      } compactLeading: {
        if #available(iOS 27, *) {
          AdaptiveConnectionMark(
            systemName: context.state.antennaIconName,
            isConnected: context.state.isConnected,
            unreadCount: context.state.unreadCount
          )
        } else {
          ConnectionMark(
            systemName: context.state.antennaIconName,
            isConnected: context.state.isConnected
          )
        }
      } compactTrailing: {
        if context.state.isConnected {
          if #available(iOS 27, *) {
            AdaptiveCompactMetric(
              rate: rate,
              unreadCount: context.state.unreadCount,
              failedSends: context.state.showsFailedSend ? context.state.failedSends : nil
            )
          } else if context.state.showsUnread {
            CompactUnreadCount(count: context.state.unreadCount, presentation: .compact)
          } else if context.state.showsFailedSend, let failed = context.state.failedSends {
            CompactFailedSend(summary: failed, presentation: .compact)
          } else {
            CompactLabeledRate(rate: rate)
          }
        } else {
          Text("—")
        }
      } minimal: {
        if context.state.showsUnread {
          CompactUnreadCount(count: context.state.unreadCount, presentation: .minimal)
        } else if context.state.showsFailedSend, let failed = context.state.failedSends {
          CompactFailedSend(summary: failed, presentation: .iconOnly)
        } else if context.state.isConnected {
          CompactDigitRate(rate: rate)
        } else {
          ConnectionMark(
            systemName: context.state.antennaIconName,
            isConnected: false
          )
        }
      }
      .widgetURL(context.state.widgetURL)
    }
  }
}

/// Battery under the radio name, and the packet rate once unread takes the top row.
private struct ExpandedDetailRow: View {
  let context: ActivityViewContext<MeshStatusAttributes>
  let rate: Int?

  var body: some View {
    HStack(alignment: .firstTextBaseline, spacing: LiveActivityLayout.identitySpacing) {
      if context.state.showsBattery {
        // Reserves the antenna width so the battery starts under the name.
        Image(systemName: context.state.antennaIconName)
          .font(.headline)
          .hidden()
          .accessibilityHidden(true)
        BatteryLabel(percent: context.state.batteryPercent)
      }
      Spacer(minLength: 0)
      switch context.state.secondaryMetric {
      case let .failedSend(failed):
        FailedSendLabel(summary: failed, style: .secondary)
          .layoutPriority(1)
      case .packetRate:
        PacketRateLabel(rate: rate, style: .secondary)
          .layoutPriority(1)
      case nil:
        EmptyView()
      }
    }
    .frame(maxWidth: .infinity, alignment: .leading)
  }
}

/// Limited-width compact views are laid out in a 28pt circle.
private enum CompactIslandMetrics {
  static let limitedSymbolWidth: CGFloat = 22
  static let limitedSymbolHeight: CGFloat = 14
  /// Three semibold digits at this size stay inside the 28pt limited-width circle.
  static let limitedRatePointSize: CGFloat = 13
  static let limitedRateMinimumScale: CGFloat = 0.7
}

private struct ConnectionMark: View {
  let systemName: String
  let isConnected: Bool
  var limitedWidth = false

  var body: some View {
    symbol
      .foregroundStyle(isConnected ? .green : .orange)
  }

  @ViewBuilder
  private var symbol: some View {
    if limitedWidth {
      Image(systemName: systemName)
        .resizable()
        .scaledToFit()
        .frame(
          width: CompactIslandMetrics.limitedSymbolWidth,
          height: CompactIslandMetrics.limitedSymbolHeight
        )
    } else {
      Image(systemName: systemName)
    }
  }
}

@available(iOS 27, *)
private struct AdaptiveConnectionMark: View {
  @Environment(\.isDynamicIslandLimitedInWidth) private var isDynamicIslandLimitedInWidth
  let systemName: String
  let isConnected: Bool
  let unreadCount: Int

  var body: some View {
    if isDynamicIslandLimitedInWidth, isConnected, unreadCount > 0 {
      // Keep the trailing circle free for all three digits.
      Image(systemName: "envelope.badge")
        .resizable()
        .scaledToFit()
        .frame(
          width: CompactIslandMetrics.limitedSymbolWidth,
          height: CompactIslandMetrics.limitedSymbolHeight
        )
        .foregroundStyle(.green)
        .accessibilityHidden(true)
    } else {
      ConnectionMark(
        systemName: systemName,
        isConnected: isConnected,
        limitedWidth: isDynamicIslandLimitedInWidth
      )
    }
  }
}

private struct CompactLabeledRate: View {
  let rate: Int?

  var body: some View {
    Text(rate.map { "↓\($0)/m" } ?? "—")
      .monospacedDigit()
      .liveActivityInPlaceUpdate(rate: rate)
      .accessibilityLabel(rate.map { Text("\($0) packets per minute") } ?? Text("Packet rate paused while locked"))
  }
}

private struct CompactDigitRate: View {
  let rate: Int?

  var body: some View {
    Text(rate.map(String.init) ?? "—")
      .font(.system(size: CompactIslandMetrics.limitedRatePointSize, weight: .semibold))
      .monospacedDigit()
      .lineLimit(1)
      .minimumScaleFactor(CompactIslandMetrics.limitedRateMinimumScale)
      .liveActivityInPlaceUpdate(rate: rate)
      .accessibilityLabel(rate.map { Text("\($0) packets per minute") } ?? Text("Packet rate paused while locked"))
  }
}

private struct CompactFailedSend: View {
  enum Presentation {
    case compact
    case iconOnly
  }

  let summary: FailedSendSummary
  let presentation: Presentation

  var body: some View {
    content
      .contentTransition(.identity)
      .animation(nil, value: summary)
      .transition(.identity)
      .accessibilityElement(children: .ignore)
      .accessibilityLabel(FailedSendLabel.accessibilityLabel(for: summary))
  }

  @ViewBuilder
  private var content: some View {
    switch presentation {
    case .compact:
      HStack(spacing: LiveActivityLayout.symbolSpacing) {
        Image(systemName: "exclamationmark.circle.fill")
          .imageScale(.small)
          .foregroundStyle(.red)
          .accessibilityHidden(true)
        Text("\(summary.count)")
          .monospacedDigit()
          .lineLimit(1)
          .minimumScaleFactor(CompactIslandMetrics.limitedRateMinimumScale)
      }
      .foregroundStyle(.primary)
    case .iconOnly:
      Image(systemName: "exclamationmark.circle.fill")
        .foregroundStyle(.red)
    }
  }
}

@available(iOS 27, *)
private struct AdaptiveCompactMetric: View {
  @Environment(\.isDynamicIslandLimitedInWidth) private var isDynamicIslandLimitedInWidth
  let rate: Int?
  let unreadCount: Int
  let failedSends: FailedSendSummary?

  var body: some View {
    if unreadCount > 0 {
      CompactUnreadCount(
        count: unreadCount,
        presentation: isDynamicIslandLimitedInWidth ? .limitedCompact : .compact
      )
    } else if let failedSends, failedSends.count > 0 {
      CompactFailedSend(
        summary: failedSends,
        presentation: isDynamicIslandLimitedInWidth ? .iconOnly : .compact
      )
    } else if isDynamicIslandLimitedInWidth {
      CompactDigitRate(rate: rate)
        .transition(.identity)
    } else {
      CompactLabeledRate(rate: rate)
        .transition(.identity)
    }
  }
}
