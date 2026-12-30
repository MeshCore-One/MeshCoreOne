import Foundation
import MC1Services

/// A remote node returned by authentication: either a room chat membership or an admin target.
enum AuthenticatedRemoteNode: Sendable, Equatable, Hashable, Identifiable {
  case room(RoomMembershipDTO)
  case adminTarget(RemoteAdminTargetDTO)

  var id: UUID {
    switch self {
    case let .room(membership): membership.id
    case let .adminTarget(target): target.id
    }
  }

  var radioID: UUID {
    switch self {
    case let .room(membership): membership.radioID
    case let .adminTarget(target): target.radioID
    }
  }

  var publicKey: Data {
    switch self {
    case let .room(membership): membership.publicKey
    case let .adminTarget(target): target.publicKey
    }
  }

  var name: String {
    switch self {
    case let .room(membership): membership.name
    case let .adminTarget(target): target.name
    }
  }

  var role: RemoteNodeRole {
    switch self {
    case .room: .roomServer
    case let .adminTarget(target): target.role
    }
  }

  var isConnected: Bool {
    switch self {
    case let .room(membership): membership.isConnected
    case let .adminTarget(target): target.isConnected
    }
  }

  var permissionLevel: RoomPermissionLevel {
    switch self {
    case let .room(membership): membership.permissionLevel
    case let .adminTarget(target): target.permissionLevel
    }
  }

  var isAdmin: Bool {
    permissionLevel.isAdmin
  }

  var isRoom: Bool {
    role == .roomServer
  }

  var isRepeater: Bool {
    role == .repeater
  }

  var isSensor: Bool {
    role == .sensor
  }
}
