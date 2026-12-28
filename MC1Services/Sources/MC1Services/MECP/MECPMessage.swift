internal import MC1FFIBindings

public struct MECPMessage: Sendable, Equatable {
  public enum Severity: Int, Sendable, Equatable {
    case mayday = 0
    case urgent = 1
    case safety = 2
    case routine = 3

    init(ffi: MC1FFIBindings.MecpSeverity) {
      switch ffi {
      case .mayday: self = .mayday
      case .urgent: self = .urgent
      case .safety: self = .safety
      case .routine: self = .routine
      }
    }
  }

  public static let maxUTF8Bytes = 200

  public let severity: Severity
  public let codes: [String]
  public let freetext: String?
  public let personCount: Int?
  public let timestampHHMM: String?
  public let eta: Int?
  public let displayTail: String?

  init(ffi: MC1FFIBindings.MecpMessage) {
    severity = Severity(ffi: ffi.severity)
    codes = ffi.codes
    freetext = ffi.freetext
    personCount = ffi.personCount.map(Int.init)
    timestampHHMM = ffi.timestampHhmm
    eta = ffi.etaMinutes.map(Int.init)
    displayTail = ffi.displayTail
  }

  public static func == (lhs: Self, rhs: Self) -> Bool {
    lhs.severity == rhs.severity && lhs.codes == rhs.codes && lhs.freetext == rhs.freetext
  }
}
