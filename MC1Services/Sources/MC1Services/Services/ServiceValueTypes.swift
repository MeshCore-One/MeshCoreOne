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

public enum SyncCoordinatorError: Error, LocalizedError, Sendable {
  case notConnected
  case syncFailed(String)
  case alreadySyncing

  public var errorDescription: String? {
    switch self {
    case .notConnected:
      "Not connected to device."
    case let .syncFailed(msg):
      "Sync failed: \(msg)"
    case .alreadySyncing:
      "A sync is already in progress."
    }
  }
}

public enum SyncDataEvent: Sendable {
  case contactsChanged
  case conversationsChanged
  case directMessageReceived(message: MessageDTO, contact: ContactDTO, scope: ReceiveScope)
  case channelMessageReceived(
    message: MessageDTO, channelIndex: UInt8, scope: ReceiveScope
  )
  case roomMessageReceived(RoomMessageDTO, roomID: UUID?, scope: ReceiveScope)
  case reactionReceived(
    messageID: UUID, summary: String, scope: ReceiveScope? = nil, contact: ContactDTO? = nil
  )
}

// MARK: - Advertisement Types

public enum AdvertisementError: Error, Sendable {
  case notConnected
  case sendFailed
  case invalidResponse
  case sessionError(MeshCoreError)
}

extension AdvertisementError: LocalizedError {
  public var errorDescription: String? {
    switch self {
    case .notConnected: "Not connected to device."
    case .sendFailed: "Failed to send advertisement."
    case .invalidResponse: "Invalid response from device."
    case let .sessionError(e): e.localizedDescription
    }
  }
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

// MARK: - Binary Protocol Errors

public enum BinaryProtocolError: Error, Sendable {
  case notConnected
  case sendFailed
  case timeout
  case invalidResponse
  case sessionError(MeshCoreError)
}

extension BinaryProtocolError: LocalizedError {
  public var errorDescription: String? {
    switch self {
    case .notConnected: "Not connected to device."
    case .sendFailed: "Failed to send request."
    case .timeout: "Request timed out."
    case .invalidResponse: "Invalid response from device."
    case let .sessionError(e): e.localizedDescription
    }
  }
}

// MARK: - Channel Service Types

public enum ChannelServiceError: Error, Sendable {
  case notConnected
  case channelNotFound
  case invalidChannelIndex
  case secretHashingFailed
  case saveFailed(String)
  case sendFailed(String)
  case sessionError(MeshCoreError)
  case syncAlreadyInProgress
  case circuitBreakerOpen(consecutiveFailures: Int)
}

extension ChannelServiceError: LocalizedError {
  public var errorDescription: String? {
    switch self {
    case .notConnected: "Not connected to device."
    case .channelNotFound: "Channel not found."
    case .invalidChannelIndex: "Invalid channel index."
    case .secretHashingFailed: "Failed to hash channel secret."
    case let .saveFailed(msg): "Failed to save channel: \(msg)"
    case let .sendFailed(msg): "Send failed: \(msg)"
    case let .sessionError(e): e.localizedDescription
    case .syncAlreadyInProgress: "Channel sync is already in progress."
    case let .circuitBreakerOpen(n): "Channel sync suspended after \(n) consecutive failures."
    }
  }
}

// MARK: - Chat Send Queue Types

public enum ChatSendQueueServiceError: Error, Sendable, LocalizedError {
  case persistFailed(underlying: Error)
  case notConnected

  public var errorDescription: String? {
    switch self {
    case let .persistFailed(underlying):
      "Failed to queue message for sending: \(underlying.localizedDescription)"
    case .notConnected:
      "Not connected to device."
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
    case let .sessionError(error):
      error.localizedDescription
    }
  }
}

public struct ContactSyncResult: Sendable {
  public let contactsReceived: Int
  public let lastSyncTimestamp: UInt32
  public let isIncremental: Bool

  public init(contactsReceived: Int, lastSyncTimestamp: UInt32, isIncremental: Bool) {
    self.contactsReceived = contactsReceived
    self.lastSyncTimestamp = lastSyncTimestamp
    self.isIncremental = isIncremental
  }
}

// MARK: - Message Polling Types

public enum MessagePollingError: Error, Sendable {
  case notConnected
  case pollingFailed
  case sessionError(MeshCoreError)
}

extension MessagePollingError: LocalizedError {
  public var errorDescription: String? {
    switch self {
    case .notConnected: "Not connected to device."
    case .pollingFailed: "Message polling failed."
    case let .sessionError(e): e.localizedDescription
    }
  }
}

enum MeshTextType: UInt8 {
  case plain = 0x00
  case cliData = 0x01
  case signedPlain = 0x02
  case cliCommand = 0x03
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

  public static func discover(
    settingsFacade: RustSettingsFacade,
    knownRegions: [String]
  ) async -> Outcome {
    await settingsFacade.discoverRegions(knownRegions: knownRegions)
  }
}

// MARK: - Repeater Admin Types

public enum NeighborSortOrder: UInt8, Sendable {
  case newestFirst = 0
  case oldestFirst = 1
  case strongestFirst = 2
  case weakestFirst = 3
}

// MARK: - Room Server Errors

public enum RoomServerError: Error, Sendable {
  case notConnected
  case sessionNotFound
  case sendFailed(String)
  case permissionDenied
  case invalidResponse
  case sessionError(MeshCoreError)
}

extension RoomServerError: LocalizedError {
  public var errorDescription: String? {
    switch self {
    case .notConnected: "Not connected to device."
    case .sessionNotFound: "Room session not found."
    case let .sendFailed(msg): "Send failed: \(msg)"
    case .permissionDenied: "Permission denied."
    case .invalidResponse: "Invalid response from device."
    case let .sessionError(e): e.localizedDescription
    }
  }
}
