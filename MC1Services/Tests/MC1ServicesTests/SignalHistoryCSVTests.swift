import Foundation
@testable import MC1Services
import Testing

@Suite("Signal history CSV")
struct SignalHistoryCSVTests {
  private func text(_ samples: [SignalHistoryCSV.Sample]) -> String {
    String(decoding: SignalHistoryCSV.data(for: samples), as: UTF8.self)
  }

  @Test func `empty history has header`() {
    #expect(text([]) == "timestamp,rssi_dbm,snr_db\r\n")
  }

  @Test func `missing values stay empty and real zero is preserved`() {
    let missing = SignalHistoryCSV.Sample(timestamp: .init(timeIntervalSince1970: 0), rssi: nil, snr: nil)
    let zero = SignalHistoryCSV.Sample(timestamp: .init(timeIntervalSince1970: 1), rssi: 0, snr: 0)
    #expect(text([zero, missing]) == "timestamp,rssi_dbm,snr_db\r\n1970-01-01T00:00:00.000Z,,\r\n1970-01-01T00:00:01.000Z,0,0.0\r\n")
  }

  @Test func `individual missing values and non finite SNR`() {
    let date = Date(timeIntervalSince1970: 0)
    #expect(text([.init(timestamp: date, rssi: nil, snr: -1.25)]).hasSuffix(",,-1.25\r\n"))
    #expect(text([.init(timestamp: date, rssi: -80, snr: nil)]).hasSuffix(",-80,\r\n"))
    for snr in [Double.nan, .infinity, -.infinity] {
      #expect(text([.init(timestamp: date, rssi: -80, snr: snr)]).hasSuffix(",-80,\r\n"))
    }
  }

  @Test func `equal timestamps preserve input order`() {
    let date = Date(timeIntervalSince1970: 0)
    let csv = text([.init(timestamp: date, rssi: -90, snr: nil), .init(timestamp: date, rssi: -80, snr: nil)])
    #expect(csv == "timestamp,rssi_dbm,snr_db\r\n1970-01-01T00:00:00.000Z,-90,\r\n1970-01-01T00:00:00.000Z,-80,\r\n")
  }

  @Test func `saved CSV has exact UTC bytes`() throws {
    let sample = SignalHistoryCSV.Sample(
      timestamp: Date(timeIntervalSince1970: 1_700_000_000.125), rssi: -99, snr: -1.25
    )
    let data = SignalHistoryCSV.data(for: [sample])
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".csv")
    defer { try? FileManager.default.removeItem(at: url) }
    try data.write(to: url)
    let saved = try Data(contentsOf: url)
    #expect(saved == data)
    #expect(String(decoding: saved, as: UTF8.self) == "timestamp,rssi_dbm,snr_db\r\n2023-11-14T22:13:20.125Z,-99,-1.25\r\n")
  }
}
