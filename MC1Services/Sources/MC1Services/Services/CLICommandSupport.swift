import Foundation
internal import MC1FFIBindings

public enum CLICommandSupport {
  public enum CompletionTarget: Sendable, Equatable, Hashable {
    case local
    case remoteRepeater
    case remoteRoom
    case remoteSensor
    case remoteRadio
    case remoteUnion

    var ffiValue: CliCompletionTarget {
      switch self {
      case .local: .local
      case .remoteRepeater: .remoteRepeater
      case .remoteRoom: .remoteRoom
      case .remoteSensor: .remoteSensor
      case .remoteRadio: .remoteRadio
      case .remoteUnion: .remoteUnion
      }
    }
  }

  public enum LocalKey: Sendable, Equatable, Hashable {
    case name
    case lat
    case lon
    case tx
    case radio
    case freq
    case publicKey
    case multiAcks
    case pathHashMode
    case bat

    init(ffi: CliLocalKey) {
      switch ffi {
      case .name: self = .name
      case .lat: self = .lat
      case .lon: self = .lon
      case .tx: self = .tx
      case .radio: self = .radio
      case .freq: self = .freq
      case .publicKey: self = .publicKey
      case .multiAcks: self = .multiAcks
      case .pathHashMode: self = .pathHashMode
      case .bat: self = .bat
      }
    }
  }

  public enum LocalCommand: Sendable, Equatable, Hashable {
    case clock
    case clockSync
    case ver
    case board
    case advert(flood: Bool)
    case reboot
    case powerOff
    case getKey(LocalKey)
    case setName(String)
    case setLatitude(Double)
    case setLongitude(Double)
    case setTxPower(Int8)
    case setRadio(frequencyMHz: Double, bandwidthKHz: Double, spreadingFactor: UInt8, codingRate: UInt8)
    case setFrequency(Double)
    case setMultiAcks(UInt8)
    case setPathHashMode(RoutingHashWidth)
    case getCustomVars
    case getCustomVar(String)
    case setCustomVar(key: String, value: String)

    public var requiresConfirmation: Bool {
      switch self {
      case .reboot, .powerOff, .setRadio, .setFrequency:
        true
      default:
        false
      }
    }

    public var displayName: String {
      switch self {
      case .reboot: "reboot"
      case .powerOff: "poweroff"
      case .setRadio: "set radio"
      case .setFrequency: "set freq"
      default: ""
      }
    }

    init(ffi: CliLocalCommand) {
      switch ffi {
      case .clock: self = .clock
      case .clockSync: self = .clockSync
      case .ver: self = .ver
      case .board: self = .board
      case let .advert(flood): self = .advert(flood: flood)
      case .reboot: self = .reboot
      case .powerOff: self = .powerOff
      case let .getKey(key): self = .getKey(LocalKey(ffi: key))
      case let .setName(name): self = .setName(name)
      case let .setLatitude(latitude): self = .setLatitude(latitude)
      case let .setLongitude(longitude): self = .setLongitude(longitude)
      case let .setTxPower(power): self = .setTxPower(power)
      case let .setRadio(frequencyMhz, bandwidthKhz, spreadingFactor, codingRate):
        self = .setRadio(
          frequencyMHz: frequencyMhz,
          bandwidthKHz: bandwidthKhz,
          spreadingFactor: spreadingFactor,
          codingRate: codingRate
        )
      case let .setFrequency(frequencyMhz): self = .setFrequency(frequencyMhz)
      case let .setMultiAcks(value): self = .setMultiAcks(value)
      case let .setPathHashMode(width): self = .setPathHashMode(RoutingHashWidth(ffi: width))
      case .getCustomVars: self = .getCustomVars
      case let .getCustomVar(key): self = .getCustomVar(key)
      case let .setCustomVar(key, value): self = .setCustomVar(key: key, value: value)
      }
    }
  }

  public enum LocalUsage: Sendable, Equatable, Hashable {
    case get
    case set
    case setRadio

    init(ffi: CliLocalUsage) {
      switch ffi {
      case .get: self = .get
      case .set: self = .set
      case .setRadio: self = .setRadio
      }
    }
  }

  public enum LocalParseError: Sendable, Equatable, Hashable {
    case badArguments(LocalUsage)
    case valueOutOfRange
    case invalidCustomVarToken

    init(ffi: CliLocalParseError) {
      switch ffi {
      case let .badArguments(usage): self = .badArguments(LocalUsage(ffi: usage))
      case .valueOutOfRange: self = .valueOutOfRange
      case .invalidCustomVarToken: self = .invalidCustomVarToken
      }
    }
  }

  public enum LocalParseResult: Sendable, Equatable, Hashable {
    case notLocal
    case command(LocalCommand)
    case invalid(LocalParseError)

    init(ffi: CliLocalParseResult) {
      switch ffi {
      case .notLocal: self = .notLocal
      case let .command(command): self = .command(LocalCommand(ffi: command))
      case let .invalid(error): self = .invalid(LocalParseError(ffi: error))
      }
    }
  }

  public static func parseLocalCommand(_ line: String) -> LocalParseResult {
    LocalParseResult(ffi: parseCliLocalCommand(line: line))
  }

  public static func shouldSendRadioCLI(_ line: String, allowUnmappedVerbs: Bool = true) -> Bool {
    cliShouldSendRadioCli(line: line, allowUnmappedVerbs: allowUnmappedVerbs)
  }

  public static func completions(
    input: String,
    target: CompletionTarget,
    includeSessionCommands: Bool,
    radioCLIEnabled: Bool,
    nodeNames: [String],
    customVarKeys: [String]
  ) -> [String] {
    cliCompletions(
      input: input,
      target: target.ffiValue,
      includeSessionCommands: includeSessionCommands,
      radioCliEnabled: radioCLIEnabled,
      nodeNames: nodeNames,
      customVarKeys: customVarKeys
    )
  }

  public static func applyCompletion(
    suggestion: String,
    input: String,
    target: CompletionTarget,
    radioCLIEnabled: Bool
  ) -> String {
    cliApplyCompletion(
      suggestion: suggestion,
      input: input,
      target: target.ffiValue,
      radioCliEnabled: radioCLIEnabled
    )
  }
}
