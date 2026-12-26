import Foundation

/// Sendable DTO for cross-actor transfer of DebugLogEntry data.
public struct DebugLogEntryDTO: Sendable, Identifiable, Equatable, Hashable {
  public let id: UUID
  public let timestamp: Date
  public let level: DebugLogLevel
  public let subsystem: String
  public let category: String
  public let message: String

  public init(
    id: UUID = UUID(),
    timestamp: Date = Date(),
    level: DebugLogLevel,
    subsystem: String,
    category: String,
    message: String
  ) {
    self.id = id
    self.timestamp = timestamp
    self.level = level
    self.subsystem = subsystem
    self.category = category
    // Truncate message to prevent memory issues
    self.message = String(message.prefix(4000))
  }
}
