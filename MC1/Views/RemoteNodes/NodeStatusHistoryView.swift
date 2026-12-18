import MC1Services
import SwiftUI
import UniformTypeIdentifiers

/// Drill-down view showing historical charts for status metrics (battery, SNR, RSSI, noise floor).
struct NodeStatusHistoryView: View {
  @Environment(\.appTheme) private var theme
  let fetchSnapshots: @Sendable () async -> [NodeStatusSnapshotDTO]
  let ocvArray: [Int]

  @State private var snapshots: [NodeStatusSnapshotDTO] = []
  @State private var timeRange: HistoryTimeRange = .default

  @State private var isLoading = true
  @State private var exportDocument: SignalHistoryDocument?
  @State private var showsExport = false
  @State private var exportError: String?

  private var filteredSnapshots: [NodeStatusSnapshotDTO] {
    guard let start = timeRange.startDate else { return snapshots }
    return snapshots.filter { $0.timestamp >= start }
  }

  var body: some View {
    List {
      HistoryTimeRangePicker(selection: $timeRange)

      RadioMetricCharts(snapshots: filteredSnapshots, ocvArray: ocvArray) { chart in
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
    .toolbar {
      ToolbarItem(placement: .primaryAction) {
        Button(L10n.RemoteNodes.RemoteNodes.History.exportCSV) {
          exportDocument = SignalHistoryDocument(
            data: SignalHistoryCSV.data(for: filteredSnapshots.map {
              .init(timestamp: $0.timestamp, rssi: $0.lastRSSI, snr: $0.lastSNR)
            })
          )
          showsExport = true
        }
        .disabled(isLoading)
      }
    }
    .fileExporter(
      isPresented: $showsExport,
      document: exportDocument,
      contentType: .commaSeparatedText,
      defaultFilename: "signal-history.csv"
    ) { result in
      if case let .failure(error) = result {
        exportError = error.userFacingMessage
      }
    }
    .alert(
      L10n.RemoteNodes.RemoteNodes.History.exportFailed,
      isPresented: Binding(get: { exportError != nil }, set: { if !$0 { exportError = nil } })
    ) {} message: {
      Text(exportError ?? "")
    }
    .task {
      snapshots = await fetchSnapshots()
      isLoading = false
    }
  }
}
