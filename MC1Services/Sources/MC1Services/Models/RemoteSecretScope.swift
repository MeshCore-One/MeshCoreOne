import Foundation

public enum RemoteSecretScope: Sendable, Equatable, Hashable, CaseIterable {
  case roomMember
  case remoteAdmin
}
