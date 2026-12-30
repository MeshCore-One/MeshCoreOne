import MC1Services
import SwiftUI

struct NeighborSNRChartView: View {
  @Environment(\.appTheme) private var theme
  let name: String
  let neighborPrefix: Data
  let fetchHistory: @Sendable (_ since: Date?) async -> NodeStatusSnapshotHistory

  @State private var allDataPoints: [MetricChartView.DataPoint] = []
  @State private var hasAnyHistory = false
  @State private var loadedRange: HistoryTimeRange?
  @State private var timeRange: HistoryTimeRange = .default

  private var fetchRangeKey: HistoryTimeRange {
    guard let loadedRange else { return timeRange }
    return timeRange.isWider(than: loadedRange) ? timeRange : loadedRange
  }

  private var filteredDataPoints: [MetricChartView.DataPoint] {
    guard let start = timeRange.startDate else { return allDataPoints }
    return allDataPoints.filter { $0.date >= start }
  }

  var body: some View {
    List {
      if hasAnyHistory {
        HistoryTimeRangePicker(selection: $timeRange)
      }

      Section {
        MetricChartView(
          title: name,
          unit: "dB",
          dataPoints: filteredDataPoints,
          accentColor: .blue
        )
      }
      .themedRowBackground(theme)
    }
    .themedCanvas(theme)
    .navigationTitle(name)
    .liquidGlassToolbarBackground()
    .task(id: fetchRangeKey) {
      let targetRange = fetchRangeKey
      let history = await fetchHistory(targetRange.startDate)
      guard !Task.isCancelled else { return }
      hasAnyHistory = history.hasAnyHistory
      loadedRange = targetRange
      allDataPoints = history.snapshots.compactMap { snapshot in
        guard let neighbors = snapshot.neighborSnapshots,
              let match = neighbors.first(where: { $0.publicKeyPrefix == neighborPrefix })
        else { return nil }
        return MetricChartView.DataPoint(id: snapshot.id, date: snapshot.timestamp, value: match.snr)
      }
    }
  }
}
