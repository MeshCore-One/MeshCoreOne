import Foundation

public enum SystemPeripheralLinkState: Sendable, Equatable {
  case notConnectedToSystem
  case ownedByThisProcessOrAccessoryDaemon
  case potentiallyHeldByOtherAppHint
}
