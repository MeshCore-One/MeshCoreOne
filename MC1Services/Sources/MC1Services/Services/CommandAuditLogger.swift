import Foundation

/// Dedicated logger for command audit trails.
/// Logs all repeater and room commands with consistent formatting.
actor CommandAuditLogger {
  // MARK: - Types

  /// Direction of the command
  enum Direction: String {
    case out = "->"
    case `in` = "<-"
  }

  /// Target type (repeater, room, or a chat contact's radio)
  enum Target: String {
    case repeater = "REPEATER"
    case room = "ROOM"
    case contact = "CONTACT"
    case sensor = "SENSOR"
  }

  static func target(for role: RemoteNodeRole) -> Target {
    switch role {
    case .repeater: .repeater
    case .roomServer: .room
    case .sensor: .sensor
    }
  }

  // MARK: - Properties

  private let logger = PersistentLogger(subsystem: "com.mc1", category: "CommandAudit")
  private let prefix = "[CMD]"

  // MARK: - Initialization

  init() {}

  func logStatusRequest(target: Target, publicKey: Data) {
    let keyHex = LogRedaction.publicKeyHex(publicKey)
    logger.info("\(prefix) \(Direction.out.rawValue) \(target.rawValue) STATUS_REQ to=\(keyHex)")
  }

  func logStatusResponse(target: Target, publicKey: Data, batteryMv: UInt16?, uptimeSec: UInt32?) {
    let keyHex = LogRedaction.publicKeyHex(publicKey)
    let battery = batteryMv.map { "\($0)mV" } ?? "n/a"
    let uptime = uptimeSec.map { "\($0)s" } ?? "n/a"
    logger.info("\(prefix) \(Direction.in.rawValue) \(target.rawValue) STATUS from=\(keyHex) battery=\(battery) uptime=\(uptime)")
  }

  func logTelemetryRequest(target: Target, publicKey: Data) {
    let keyHex = LogRedaction.publicKeyHex(publicKey)
    logger.info("\(prefix) \(Direction.out.rawValue) \(target.rawValue) TELEM_REQ to=\(keyHex)")
  }

  func logTelemetryResponse(target: Target, publicKey: Data, pointCount: Int) {
    let keyHex = LogRedaction.publicKeyHex(publicKey)
    logger.info("\(prefix) \(Direction.in.rawValue) \(target.rawValue) TELEM from=\(keyHex) points=\(pointCount)")
  }

  func logCLICommand(publicKey: Data, command: String, target: Target) {
    let keyHex = LogRedaction.publicKeyHex(publicKey)
    let redactedCmd = LogRedaction.cliCommand(command)
    logger.info("\(prefix) \(Direction.out.rawValue) \(target.rawValue) CLI to=\(keyHex) cmd=\"\(redactedCmd)\"")
  }
}
