import Foundation

public enum PairingState: String, Codable, Sendable, Equatable, Hashable {
  case paired
  case ghost
  case importedUnpaired
}
