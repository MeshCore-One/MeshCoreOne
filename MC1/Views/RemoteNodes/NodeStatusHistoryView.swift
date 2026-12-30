import MC1Services
import SwiftUI

/// Drill-down view showing historical charts for status metrics (battery, SNR, RSSI, noise floor).
struct NodeStatusHistoryView: View {
  @Environment(\.appTheme) private var theme
  let fetchHistory: @Sendable (_ since: Date?) async -> NodeStatusSnapshotHistory
  let ocvArray: [Int]

  @State private var snapshots: [NodeStatusSnapshotDTO] = []
  @State private var hasAnyHistory = false
  @State private var loadedRange: HistoryTimeRange?
  @State private var timeRange: HistoryTimeRange = .default

  private var fetchRangeKey: HistoryTimeRange {
    guard let loadedRange else { return timeRange }
    return timeRange.isWider(than: loadedRange) ? timeRange : loadedRange
  }

  private var filteredSnapshots: [NodeStatusSnapshotDTO] {
    guard let start = timeRange.startDate else { return snapshots }
    return snapshots.filter { $0.timestamp >= start }
  }

  var body: some View {
    let filtered = filteredSnapshots
    List {
      if hasAnyHistory {
        HistoryTimeRangePicker(selection: $timeRange)
      }

      if !hasAnyHistory || filtered.isEmpty {
        ContentUnavailableView(
          L10n.RemoteNodes.RemoteNodes.History.title,
          systemImage: "chart.line.uptrend.xyaxis",
          description: Text(L10n.RemoteNodes.RemoteNodes.History.noSnapshotsMessage)
        )
      } else {
        RadioMetricCharts(snapshots: filtered, ocvArray: ocvArray) { chart in
          Section {
            chart
          }
          .themedRowBackground(theme)
        } packetSection: { group in
          Section(L10n.RemoteNodes.RemoteNodes.History.packets) {
            group
          }
          .themedRowBackground(theme)
        }
      }

      Section {} footer: {
        Text(L10n.RemoteNodes.RemoteNodes.History.retentionNotice)
      }
      .themedRowBackground(theme)
    }
    .listSectionSpacing(.compact)
    .themedCanvas(theme)
    .chartScrubbingScrollLock()
    .navigationTitle(L10n.RemoteNodes.RemoteNodes.History.title)
    .liquidGlassToolbarBackground()
    .task(id: fetchRangeKey) {
      let targetRange = fetchRangeKey
      let history = await fetchHistory(targetRange.startDate)
      guard !Task.isCancelled else { return }
      snapshots = history.snapshots
      hasAnyHistory = history.hasAnyHistory
      loadedRange = targetRange
    }
  }
}
