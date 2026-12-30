import MC1Services
import SwiftUI

/// Drill-down view showing historical charts for telemetry metrics grouped by channel and type.
struct TelemetryHistoryView: View {
  @Environment(\.appTheme) private var theme
  let fetchHistory: @Sendable (_ since: Date?) async -> NodeStatusSnapshotHistory
  let ocvArray: [Int]

  @State private var snapshots: [NodeStatusSnapshotDTO] = []
  @State private var hasAnyHistory = false
  @State private var loadedRange: HistoryTimeRange?
  @State private var timeRange: HistoryTimeRange = .default
  @State private var showsLocationMap = false
  @State private var selectedReportID: UUID?

  init(
    fetchHistory: @escaping @Sendable (_ since: Date?) async -> NodeStatusSnapshotHistory,
    ocvArray: [Int]
  ) {
    self.fetchHistory = fetchHistory
    self.ocvArray = ocvArray
  }

  init(
    fetchSnapshots: @escaping @Sendable () async -> [NodeStatusSnapshotDTO],
    ocvArray: [Int]
  ) {
    fetchHistory = { _ in
      let loaded = await fetchSnapshots()
      return NodeStatusSnapshotHistory(snapshots: loaded, hasAnyHistory: !loaded.isEmpty)
    }
    self.ocvArray = ocvArray
  }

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
          L10n.RemoteNodes.RemoteNodes.Status.telemetry,
          systemImage: "chart.line.uptrend.xyaxis",
          description: Text(L10n.RemoteNodes.RemoteNodes.History.noSnapshotsMessage)
        )
      } else {
        let groups = ChannelGroup.groups(from: filtered)
        if groups.count > 1 {
          ForEach(groups) { channelGroup in
            Section {
              ForEach(channelGroup.charts) { chart in
                chartView(for: chart)
              }
            } header: {
              Text(L10n.RemoteNodes.RemoteNodes.Status.channel(channelGroup.channel))
            }
            .themedRowBackground(theme)
          }
        } else if let singleGroup = groups.first {
          ForEach(singleGroup.charts) { chart in
            Section {
              chartView(for: chart)
            }
            .themedRowBackground(theme)
          }
        }

        LocationHistorySection(
          snapshots: filtered,
          showsFullPath: false,
          showsMap: $showsLocationMap,
          pendingMapSelection: $selectedReportID
        )
      }
    }
    .listSectionSpacing(.compact)
    .themedCanvas(theme)
    .chartScrubbingScrollLock()
    .navigationTitle(L10n.RemoteNodes.RemoteNodes.Status.telemetry)
    .liquidGlassToolbarBackground()
    .locationMapDestination(
      isPresented: $showsLocationMap,
      snapshots: filtered,
      initialSelection: selectedReportID
    )
    .task(id: fetchRangeKey) {
      let targetRange = fetchRangeKey
      let history = await fetchHistory(targetRange.startDate)
      guard !Task.isCancelled else { return }
      snapshots = history.snapshots
      hasAnyHistory = history.hasAnyHistory
      loadedRange = targetRange
    }
  }

  private func chartView(for chart: TelemetryChartGroup) -> MetricChartView {
    MetricChartView(
      title: chart.title,
      unit: chart.sensorType.localizedUnitSymbol,
      dataPoints: chart.dataPoints,
      accentColor: chart.sensorType.chartColor,
      yAxisDomain: chart.sensorType == .voltage ? ocvArray.voltageChartDomain(dataPoints: chart.dataPoints) : nil
    )
  }
}
