import Foundation

/// Facts acquired about a radio independently of the address used to reach it.
struct ConnectionDeviceIdentity: Sendable, Equatable {
  var deviceID: UUID?
  var publicKey: Data?
  var radioID: UUID?
  var wifiMethod: ConnectionMethod?

  init(
    deviceID: UUID? = nil,
    publicKey: Data? = nil,
    radioID: UUID? = nil,
    wifiMethod: ConnectionMethod? = nil
  ) {
    self.deviceID = deviceID
    self.publicKey = publicKey
    self.radioID = radioID
    self.wifiMethod = wifiMethod
  }

  init(_ device: DeviceDTO) {
    deviceID = device.id
    publicKey = device.publicKey
    radioID = device.radioID
    wifiMethod = device.wifiConnectionMethod
  }

  func matches(_ other: Self) -> Bool {
    if let radioID, radioID == other.radioID { return true }
    if let publicKey, !publicKey.isEmpty, publicKey == other.publicKey { return true }
    if let deviceID, deviceID == other.deviceID { return true }
    if Self.matchesWiFiEndpoint(wifiMethod, other.wifiMethod) { return true }
    return false
  }

  func matches(target: ConnectionRequest.Target) -> Bool {
    if let targetDeviceID = target.deviceID, deviceID == targetDeviceID { return true }
    return Self.matchesWiFiEndpoint(wifiMethod, target.method)
  }

  static func matchesWiFiEndpoint(_ lhs: ConnectionMethod?, _ rhs: ConnectionMethod?) -> Bool {
    guard case let (.wifi(lhsHost, lhsPort, _)?, .wifi(rhsHost, rhsPort, _)?) = (lhs, rhs) else {
      return false
    }
    return lhsHost == rhsHost && lhsPort == rhsPort
  }
}
