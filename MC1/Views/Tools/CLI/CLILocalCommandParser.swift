import Foundation
import MC1Services

enum CLILocalParseResult: Equatable {
  case notLocal
  case command(CLILocalCommand)
  case invalid(CLILocalParseError)
}

enum CLILocalParseError: Equatable {
  case badArguments(CLILocalUsage)
  case valueOutOfRange
  case invalidCustomVarToken
}

enum CLILocalUsage: Equatable {
  case get
  case set
  case setRadio
}

enum CLILocalCommandParser {
  static func parse(_ line: String) -> CLILocalParseResult {
    switch CLICommandSupport.parseLocalCommand(line) {
    case .notLocal:
      .notLocal
    case let .command(command):
      .command(mapCommand(command))
    case let .invalid(error):
      .invalid(mapError(error))
    }
  }

  private static func mapCommand(_ command: CLICommandSupport.LocalCommand) -> CLILocalCommand {
    switch command {
    case .clock: .clock
    case .clockSync: .clockSync
    case .ver: .ver
    case .board: .board
    case let .advert(flood): .advert(flood: flood)
    case .reboot: .reboot
    case .powerOff: .powerOff
    case let .getKey(key): .getKey(mapKey(key))
    case let .setName(name): .setName(name)
    case let .setLatitude(latitude): .setLatitude(latitude)
    case let .setLongitude(longitude): .setLongitude(longitude)
    case let .setTxPower(power): .setTxPower(power)
    case let .setRadio(frequencyMHz, bandwidthKHz, spreadingFactor, codingRate):
      .setRadio(
        frequencyMHz: frequencyMHz,
        bandwidthKHz: bandwidthKHz,
        spreadingFactor: spreadingFactor,
        codingRate: codingRate
      )
    case let .setFrequency(frequencyMHz): .setFrequency(frequencyMHz)
    case let .setMultiAcks(value): .setMultiAcks(value)
    case let .setPathHashMode(mode): .setPathHashMode(mode)
    case .getCustomVars: .getCustomVars
    case let .getCustomVar(key): .getCustomVar(key)
    case let .setCustomVar(key, value): .setCustomVar(key: key, value: value)
    }
  }

  private static func mapKey(_ key: CLICommandSupport.LocalKey) -> CLILocalKey {
    switch key {
    case .name: .name
    case .lat: .lat
    case .lon: .lon
    case .tx: .tx
    case .radio: .radio
    case .freq: .freq
    case .publicKey: .publicKey
    case .multiAcks: .multiAcks
    case .pathHashMode: .pathHashMode
    case .bat: .bat
    }
  }

  private static func mapError(_ error: CLICommandSupport.LocalParseError) -> CLILocalParseError {
    switch error {
    case let .badArguments(usage):
      .badArguments(mapUsage(usage))
    case .valueOutOfRange:
      .valueOutOfRange
    case .invalidCustomVarToken:
      .invalidCustomVarToken
    }
  }

  private static func mapUsage(_ usage: CLICommandSupport.LocalUsage) -> CLILocalUsage {
    switch usage {
    case .get: .get
    case .set: .set
    case .setRadio: .setRadio
    }
  }
}
