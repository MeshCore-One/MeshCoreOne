import Foundation
import MC1Services

struct ChannelGroup: Identifiable {
  let channel: Int
  let charts: [TelemetryChartGroup]
  var id: Int {
    channel
  }

  /// Builds channel groups from telemetry entries in the given snapshots,
  /// grouping by channel and sensor type, sorted by chart priority then alphabetically.
  static func groups(from snapshots: [NodeStatusSnapshotDTO]) -> [ChannelGroup] {
    var channelTypeGroups: [Int: [TelemetryChartGroup.Key: TelemetryChartGroup]] = [:]

    for snapshot in snapshots {
      guard let entries = snapshot.telemetryEntries, !entries.isEmpty else { continue }
      for entry in entries {
        let sensorType = entry.sensorType
        let isMcu = sensorType == .temperature && entry.isMcuTemperature
        let key = TelemetryChartGroup.Key(
          channel: entry.channel,
          sensorType: sensorType,
          isMcuTemperature: isMcu
        )
        let point = MetricChartView.DataPoint(
          id: snapshot.id,
          date: snapshot.timestamp,
          value: sensorType.convertedValue(entry.value)
        )
        let title = isMcu
          ? L10n.RemoteNodes.RemoteNodes.Status.Sensor.mcuTemperature
          : sensorType.localizedName

        channelTypeGroups[entry.channel, default: [:]][key, default: TelemetryChartGroup(
          key: key,
          title: title,
          sensorType: sensorType,
          isMcuTemperature: isMcu,
          dataPoints: []
        )].dataPoints.append(point)
      }
    }

    return channelTypeGroups.keys.sorted().map { channel in
      let charts = channelTypeGroups[channel]!.values.sorted { lhs, rhs in
        let lhsPriority = lhs.sensorType.chartSortPriority
        let rhsPriority = rhs.sensorType.chartSortPriority
        if lhsPriority != rhsPriority { return lhsPriority < rhsPriority }
        return lhs.title.localizedStandardCompare(rhs.title) == .orderedAscending
      }
      return ChannelGroup(channel: channel, charts: charts)
    }
  }
}

struct TelemetryChartGroup: Identifiable {
  struct Key: Hashable {
    let channel: Int
    let sensorType: LPPSensorType
    let isMcuTemperature: Bool
  }

  let key: Key
  let title: String
  let sensorType: LPPSensorType
  let isMcuTemperature: Bool
  var dataPoints: [MetricChartView.DataPoint]
  var id: Key {
    key
  }
}
