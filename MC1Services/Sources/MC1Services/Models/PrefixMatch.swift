import Foundation

public enum PrefixMatch: Sendable, Equatable {
  case none
  case unique(ContactDTO)
  case ambiguous
}
