import Foundation

// MARK: - DebugLogRetention

public enum DebugLogRetention {
  public static let window: TimeInterval = 7 * 24 * 60 * 60
  public static let maxEntries = 50000
  public static let pruneInterval: TimeInterval = 60 * 60
}

// MARK: - Sync Types

public enum SyncPhase: Sendable, Equatable {
  case contacts
  case channels
  case messages
}

public enum SyncDataEvent: Sendable {
  case contactsChanged
  case conversationsChanged
  case directMessageReceived(message: MessageDTO, contact: ContactDTO, scope: ReceiveScope)
  case channelMessageReceived(
    message: MessageDTO, channelID: UUID, scope: ReceiveScope
  )
  case roomMessageReceived(RoomMessageDTO, roomID: UUID?, scope: ReceiveScope)
  case reactionReceived(
    messageID: UUID, summary: String, scope: ReceiveScope? = nil, contact: ContactDTO? = nil
  )
}

// MARK: - Backup Types

public struct ExportResult: Sendable {
  public let data: Data
  public let manifest: BackupManifest

  public init(data: Data, manifest: BackupManifest) {
    self.data = data
    self.manifest = manifest
  }
}

// MARK: - Channel Service Types

public enum ChannelServiceError: Error, Sendable {
  case notConnected
  case channelNotFound
  case channelNotSlotted
  case invalidChannelIndex
  case secretHashingFailed
  case saveFailed(String)
  case sendFailed(String)
  case sessionError(MeshCoreError)
}

extension ChannelServiceError: LocalizedError {
  public var errorDescription: String? {
    switch self {
    case .notConnected: "Not connected to device."
    case .channelNotFound: "Channel not found."
    case .channelNotSlotted: "Channel is not assigned to a radio slot."
    case .invalidChannelIndex: "Invalid channel index."
    case .secretHashingFailed: "Failed to hash channel secret."
    case let .saveFailed(msg): "Failed to save channel: \(msg)"
    case let .sendFailed(msg): "Send failed: \(msg)"
    case let .sessionError(e): e.localizedDescription
    }
  }
}

// MARK: - Contact Service Types

public enum ContactServiceError: Error, Sendable, LocalizedError {
  case notConnected
  case sendFailed
  case invalidResponse
  case syncInterrupted
  case contactNotFound
  case contactTableFull
  case shareContactUnavailable
  case removeFromWatchlistBeforeUnfavorite
  case virtualLocalCliNotAllowed
  case sessionError(MeshCoreError)

  public var errorDescription: String? {
    switch self {
    case .notConnected:
      "Not connected to radio"
    case .sendFailed:
      "Failed to send message"
    case .invalidResponse:
      "Invalid response from device"
    case .syncInterrupted:
      "Sync was interrupted"
    case .contactNotFound:
      "Contact not found on device"
    case .contactTableFull:
      "Device node list is full"
    case .shareContactUnavailable:
      "Unable to share node. The node's advertisement may be missing or too old."
    case .removeFromWatchlistBeforeUnfavorite:
      "Remove from your Watchlist before turning off Favorite."
    case .virtualLocalCliNotAllowed:
      "This action is not allowed on the radio's local CLI contact."
    case let .sessionError(error):
      error.localizedDescription
    }
  }
}

// MARK: - Node Config Types

public enum RadioField: Sendable, Equatable {
  case frequency, bandwidth, spreadingFactor, codingRate, txPower
}

public enum CoordinateField: Sendable, Equatable {
  case positionLatitude, positionLongitude
  case contactLatitude(name: String), contactLongitude(name: String)
}

public enum NodeConfigServiceError: Error, LocalizedError, Sendable {
  case invalidChannelSecret(index: Int, hexLength: Int)
  case invalidContactPublicKey(name: String)
  case invalidPathHashMode(name: String, mode: UInt8)
  case invalidPrivateKey(hexLength: Int)
  case invalidRadioSettings(field: RadioField)
  case noAvailableChannelSlot(name: String)
  case invalidCoordinate(field: CoordinateField)
  case invalidOutPath(name: String)
  case contactCapacityExceeded(needed: Int, available: Int)

  public var errorDescription: String? {
    switch self {
    case let .invalidChannelSecret(index, hexLength):
      "Channel \(index) has invalid secret (\(hexLength) hex chars, expected 32)"
    case let .invalidContactPublicKey(name):
      "Contact \"\(name)\" has an invalid public key"
    case let .invalidPathHashMode(name, mode):
      "Contact \"\(name)\" has unsupported path hash mode \(mode) (expected 0, 1, or 2)"
    case let .invalidPrivateKey(hexLength):
      "Invalid private key (\(hexLength) hex chars, expected \(ProtocolLimits.privateKeySize * 2))"
    case .invalidRadioSettings:
      "Radio parameter is outside the supported range"
    case let .noAvailableChannelSlot(name):
      "No empty channel slot available for \"\(name)\""
    case .invalidCoordinate:
      "Coordinate is invalid or out of range"
    case let .invalidOutPath(name):
      "Contact \"\(name)\" has an invalid routing path"
    case let .contactCapacityExceeded(needed, available):
      "Import needs \(needed) free contact slot(s) but only \(available) remain on the device"
    }
  }
}

public enum ImportStep: Sendable, Equatable {
  case position, otherParameters, privateKey, nodeName
  case radioParameters, txPower
  case channel(name: String)
  case contact(name: String)
}

public struct ImportProgress: Sendable {
  public let step: ImportStep
  public let current: Int
  public let total: Int

  public init(step: ImportStep, current: Int, total: Int) {
    self.step = step
    self.current = current
    self.total = total
  }
}

public struct ImportPreview: Sendable {
  public let channelsOverwriteExisting: Bool

  public init(channelsOverwriteExisting: Bool) {
    self.channelsOverwriteExisting = channelsOverwriteExisting
  }
}

// MARK: - Region Discovery Types

public enum RegionDiscoveryService {
  public enum Outcome: Sendable {
    case sendFailed
    case noRepeatersResponded
    case errorLoadingRepeaters
    case completed(newRegions: [String], allRepeatersTableFull: Bool)
  }
}

// MARK: - Repeater Admin Types

public enum NeighborSortOrder: UInt8, Sendable {
  case newestFirst = 0
  case oldestFirst = 1
  case strongestFirst = 2
  case weakestFirst = 3
}
