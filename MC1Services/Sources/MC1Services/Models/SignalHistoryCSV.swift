import Foundation

/// A local export of existing status samples, without node identity or location data.
public enum SignalHistoryCSV {
  public struct Sample: Sendable {
    public let timestamp: Date
    public let rssi: Int16?
    public let snr: Double?

    public init(timestamp: Date, rssi: Int16?, snr: Double?) {
      self.timestamp = timestamp
      self.rssi = rssi
      self.snr = snr
    }
  }

  public static func data(for samples: [Sample]) -> Data {
    let formatter = ISO8601DateFormatter()
    formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    formatter.timeZone = TimeZone(secondsFromGMT: 0)
    let rows = samples.enumerated().sorted {
      if $0.element.timestamp != $1.element.timestamp {
        return $0.element.timestamp < $1.element.timestamp
      }
      return $0.offset < $1.offset
    }.map { _, sample in
      let rssi = sample.rssi.map { String($0) } ?? ""
      let snr = sample.snr.flatMap { $0.isFinite ? String($0) : nil } ?? ""
      return "\(formatter.string(from: sample.timestamp)),\(rssi),\(snr)"
    }
    return Data((["timestamp,rssi_dbm,snr_db"] + rows).joined(separator: "\r\n").appending("\r\n").utf8)
  }
}
