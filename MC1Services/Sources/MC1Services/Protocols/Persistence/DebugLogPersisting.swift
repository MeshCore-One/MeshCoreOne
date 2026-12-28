import Foundation

public protocol DebugLogPersisting: Sendable {
  func saveDebugLogEntries(_ dtos: [DebugLogEntryDTO]) async throws
  func pruneDebugLogEntries(olderThan cutoff: Date, keepCount: Int) async throws
  func clearDebugLogEntries() async throws
}
