import MC1Services

enum RadioCLIPassthrough {
  static func shouldSend(_ line: String) -> Bool {
    CLICommandSupport.shouldSendRadioCLI(line, allowUnmappedVerbs: true)
  }
}
