import Foundation

// MARK: - DTOs

/// Sendable snapshot of SavedTracePath for cross-actor transfers
public struct SavedTracePathDTO: Sendable, Identifiable, Equatable, Hashable {
  public let id: UUID
  public var radioID: UUID
  public let name: String
  public let pathBytes: Data
  public let hashWidth: TraceHashWidth
  public let isAutoReturn: Bool
  public let createdDate: Date
  public let runs: [TracePathRunDTO]

  public var hashSize: Int {
    hashWidth.byteCount
  }

  public init(
    id: UUID,
    radioID: UUID,
    name: String,
    pathBytes: Data,
    hashWidth: TraceHashWidth = .oneByte,
    isAutoReturn: Bool = false,
    createdDate: Date,
    runs: [TracePathRunDTO]
  ) {
    self.id = id
    self.radioID = radioID
    self.name = name
    self.pathBytes = pathBytes
    self.hashWidth = hashWidth
    self.isAutoReturn = isAutoReturn
    self.createdDate = createdDate
    self.runs = runs
  }

  public var runCount: Int {
    runs.count
  }

  public var lastRunDate: Date? {
    runs.max(by: { $0.date < $1.date })?.date
  }

  public var averageRoundTripMs: Int? {
    let successful = runs.filter(\.success)
    guard !successful.isEmpty else { return nil }
    let total = successful.reduce(0) { $0 + $1.roundTripMs }
    return total / successful.count
  }

  public var successRate: Int {
    guard !runs.isEmpty else { return 100 }
    let successful = runs.count(where: { $0.success })
    return (successful * 100) / runs.count
  }

  /// Recent RTT values for sparkline (most recent 10)
  public var recentRTTs: [Int] {
    runs.filter(\.success)
      .sorted { $0.date > $1.date }
      .prefix(10)
      .reversed()
      .map(\.roundTripMs)
  }

  /// The path as array of hash bytes
  public var pathHashBytes: [UInt8] {
    Array(pathBytes)
  }
}

/// Sendable snapshot of TracePathRun
public struct TracePathRunDTO: Sendable, Identifiable, Equatable, Hashable, Codable {
  public let id: UUID
  public let date: Date
  public let success: Bool
  public let roundTripMs: Int
  public let hopsSNR: [Double]

  public init(id: UUID, date: Date, success: Bool, roundTripMs: Int, hopsSNR: [Double]) {
    self.id = id
    self.date = date
    self.success = success
    self.roundTripMs = roundTripMs
    self.hopsSNR = hopsSNR
  }
}
