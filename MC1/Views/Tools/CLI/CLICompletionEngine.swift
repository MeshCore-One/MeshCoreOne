import Foundation
import MC1Services

@Observable
@MainActor
final class CLICompletionEngine {
  private(set) var nodeNames: [String] = []
  private(set) var customVarKeys: [String] = []
  var radioCLIEnabled = false

  func updateNodeNames(_ names: [String]) {
    nodeNames = names
  }

  func updateCustomVarKeys(_ keys: [String]) {
    customVarKeys = keys
  }

  func applying(
    _ suggestion: String,
    to input: String,
    isLocal: Bool,
    remoteTarget: CLIRemoteTarget?
  ) -> String {
    CLICommandSupport.applyCompletion(
      suggestion: suggestion,
      input: input,
      target: Self.completionTarget(isLocal: isLocal, remoteTarget: remoteTarget),
      radioCLIEnabled: radioCLIEnabled
    )
  }

  func completions(
    for input: String,
    isLocal: Bool,
    remoteTarget: CLIRemoteTarget? = nil,
    includeSessionCommands: Bool = true
  ) -> [String] {
    CLICommandSupport.completions(
      input: input,
      target: Self.completionTarget(isLocal: isLocal, remoteTarget: remoteTarget),
      includeSessionCommands: includeSessionCommands,
      radioCLIEnabled: radioCLIEnabled,
      nodeNames: nodeNames,
      customVarKeys: customVarKeys
    )
  }

  private static func completionTarget(
    isLocal: Bool,
    remoteTarget: CLIRemoteTarget?
  ) -> CLICommandSupport.CompletionTarget {
    if isLocal { return .local }
    switch remoteTarget {
    case .repeater: return .remoteRepeater
    case .room: return .remoteRoom
    case .sensor: return .remoteSensor
    case .radio: return .remoteRadio
    case nil: return .remoteUnion
    }
  }
}
