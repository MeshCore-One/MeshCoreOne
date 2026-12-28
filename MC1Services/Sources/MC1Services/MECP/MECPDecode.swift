internal import MC1FFIBindings

public enum MECPDecode {
  static let etaCode = "R03"
  private static let wirePrefix = "MECP/"

  public static func decode(_ input: String) -> MECPMessage? {
    guard input.utf8.starts(with: wirePrefix.utf8) else { return nil }
    return decodeMecpMessage(text: input).map(MECPMessage.init(ffi:))
  }

  static func matchesEnvelope(_ input: String) -> Bool {
    guard input.utf8.starts(with: wirePrefix.utf8) else { return false }
    return matchesMecpEnvelope(text: input)
  }
}
