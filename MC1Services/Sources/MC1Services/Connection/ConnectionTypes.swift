import Foundation

public enum ConnectionRemovalResult: Sendable {
  case removed(ConnectionLossReceipt)
  case cancelled
  case superseded
}

public enum TransportType: Hashable, Sendable {
  case bluetooth
  case wifi
}

public struct ConnectionLossReceipt: Sendable {
  public let id = UUID()
  public let requestID: UUID
  public let retiredGeneration: UUID?
}

@MainActor
struct ConnectionRetirement {
  let worker: Task<Void, Never>
  let receipt: ConnectionLossReceipt

  var value: Void {
    get async { await worker.value }
  }
}

public struct ConnectionRequestFailure: LocalizedError {
  public let requestID: UUID
  public let underlying: any Error
  public var errorDescription: String? {
    underlying.localizedDescription
  }
}

@MainActor
public enum ConnectionResult {
  case operational(ConnectionSnapshot)
  case handoff(requestID: UUID)
  case superseded
  case cancelled
}

@MainActor
public struct ConnectionSnapshot {
  public let generation: UUID
  public let requestID: UUID
  public let device: DeviceDTO
  public let services: ServiceContainer
  public let transportType: TransportType
}

public struct RemoveUnfavoritedResult: Sendable {
  public let removed: Int
  public let total: Int
  public let deferredCount: Int

  public init(removed: Int, total: Int, deferredCount: Int = 0) {
    self.removed = removed
    self.total = total
    self.deferredCount = deferredCount
  }
}

public struct ConnectionActivity: Sendable, Equatable {
  public enum Phase: Sendable, Equatable {
    case connecting
    case reconnecting
    case waitingToReconnect
    case connected
    case syncing
    case ready
  }

  public let requestID: UUID
  public let targetName: String?
  public let phase: Phase
}

@MainActor
final class ConnectionAttempt {
  let target: ConnectionRequest.Target
  var identity: ConnectionDeviceIdentity
  private(set) var isActive = true
  var resource: ConnectionResource?
  var preparedServices: ServiceContainer?
  weak var publishedLink: ConnectionLink?
  var preservePhysicalOnDrop = false

  init(target: ConnectionRequest.Target) {
    self.target = target
    identity = ConnectionDeviceIdentity(
      bluetoothPeripheralID: target.deviceID,
      wifiMethod: target.transportType == .wifi ? target.method : nil
    )
  }

  func revoke() {
    isActive = false
    resource?.revoke()
  }
}

public enum DisconnectReason: String, Sendable {
  case userInitiated = "user initiated disconnect"
  case statusMenuDisconnectTap = "status menu disconnect tapped"
  case switchingDevice = "switching to new device"
  case factoryReset = "device factory reset"
  case wifiAddressChange = "WiFi address changed"
  case resyncFailed = "resync failed after 3 attempts"
  case forgetDevice = "user forgot device"
  case deviceRemovedFromSettings = "device removed from iOS Settings"
  case pairingFailed = "device pairing failed"
  case wifiReconnectPrep = "preparing for WiFi reconnect"
  case bluetoothConnectPrep = "preparing for Bluetooth reconnect"
  case powerOff = "device power off"
  case identityImportFailed = "identity import failed"
}

public struct ConnectionRemovalContext: Sendable {
  let identity: ConnectionDeviceIdentity
  let radioID: UUID?
  let bluetoothPeripheralID: UUID?
  let requestID: UUID?
  let generation: UUID?

  init(
    radioID: UUID? = nil,
    bluetoothPeripheralID: UUID? = nil,
    device: DeviceDTO?,
    requestID: UUID?,
    generation: UUID?
  ) {
    let resolvedRadioID = radioID ?? device?.radioID
    let resolvedBluetoothID = bluetoothPeripheralID ?? device?.bluetoothPeripheralID
    self.radioID = resolvedRadioID
    self.bluetoothPeripheralID = resolvedBluetoothID
    identity = device.map {
      ConnectionDeviceIdentity(
        bluetoothPeripheralID: resolvedBluetoothID,
        publicKey: $0.publicKey,
        radioID: $0.radioID,
        wifiMethod: $0.wifiConnectionMethod
      )
    } ?? ConnectionDeviceIdentity(
      bluetoothPeripheralID: resolvedBluetoothID,
      radioID: resolvedRadioID
    )
    self.requestID = requestID
    self.generation = generation
  }

  init(
    radioID: UUID? = nil,
    bluetoothPeripheralID: UUID? = nil,
    identity: ConnectionDeviceIdentity,
    requestID: UUID?,
    generation: UUID?
  ) {
    self.radioID = radioID ?? identity.radioID
    self.bluetoothPeripheralID = bluetoothPeripheralID ?? identity.bluetoothPeripheralID
    self.identity = identity
    self.requestID = requestID
    self.generation = generation
  }
}

public enum DeviceConnectionState: Sendable {
  case disconnected
  case connecting
  case connected
  case syncing
  case ready

  public var isOperational: Bool {
    self == .syncing || self == .ready
  }

  public var isConnected: Bool {
    switch self {
    case .connected, .syncing, .ready: true
    case .disconnected, .connecting: false
    }
  }

  public var canDrainSendQueue: Bool {
    self == .ready
  }
}

struct ConnectionDeviceIdentity: Sendable, Equatable {
  var bluetoothPeripheralID: UUID?
  var publicKey: Data?
  var radioID: UUID?
  var wifiMethod: ConnectionMethod?

  init(
    bluetoothPeripheralID: UUID? = nil,
    publicKey: Data? = nil,
    radioID: UUID? = nil,
    wifiMethod: ConnectionMethod? = nil
  ) {
    self.bluetoothPeripheralID = bluetoothPeripheralID
    self.publicKey = publicKey
    self.radioID = radioID
    self.wifiMethod = wifiMethod
  }

  init(_ device: DeviceDTO) {
    bluetoothPeripheralID = device.bluetoothPeripheralID
    publicKey = device.publicKey
    radioID = device.radioID
    wifiMethod = device.wifiConnectionMethod
  }

  func matches(_ other: Self) -> Bool {
    if let radioID, radioID == other.radioID { return true }
    if let publicKey, !publicKey.isEmpty, publicKey == other.publicKey { return true }
    if let bluetoothPeripheralID, bluetoothPeripheralID == other.bluetoothPeripheralID { return true }
    if Self.matchesWiFiEndpoint(wifiMethod, other.wifiMethod) { return true }
    return false
  }

  func matches(target: ConnectionRequest.Target) -> Bool {
    if let targetDeviceID = target.deviceID, bluetoothPeripheralID == targetDeviceID { return true }
    return Self.matchesWiFiEndpoint(wifiMethod, target.method)
  }

  static func matchesWiFiEndpoint(_ lhs: ConnectionMethod?, _ rhs: ConnectionMethod?) -> Bool {
    guard case let (.wifi(lhsHost, lhsPort, _)?, .wifi(rhsHost, rhsPort, _)?) = (lhs, rhs) else {
      return false
    }
    return lhsHost == rhsHost && lhsPort == rhsPort
  }
}

@MainActor
final class ConnectionLink {
  let generation = UUID()
  let rustGeneration: UInt64
  let requestID: UUID
  let target: ConnectionRequest.Target
  let resource: ConnectionResource
  let services: ServiceContainer
  var device: DeviceDTO
  let synthetic: Bool
  var didCompleteSync = false
  var pendingCleanRecipientData: Bool?

  var snapshot: ConnectionSnapshot {
    ConnectionSnapshot(
      generation: generation,
      requestID: requestID,
      device: device,
      services: services,
      transportType: target.transportType
    )
  }

  init(
    rustGeneration: UInt64 = 0,
    requestID: UUID,
    target: ConnectionRequest.Target,
    resource: ConnectionResource,
    services: ServiceContainer,
    device: DeviceDTO,
    synthetic: Bool = false
  ) {
    self.rustGeneration = rustGeneration
    self.requestID = requestID
    self.target = target
    self.resource = resource
    self.services = services
    self.device = device
    self.synthetic = synthetic
  }
}
