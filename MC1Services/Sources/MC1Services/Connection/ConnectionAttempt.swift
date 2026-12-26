@MainActor
final class ConnectionAttempt {
  let target: ConnectionRequest.Target
  var identity: ConnectionDeviceIdentity
  let binding = SessionTransportBinding()
  var resource: ConnectionResource?
  var preparedServices: ServiceContainer?
  weak var publishedLink: ConnectionLink?
  var preservePhysicalOnDrop = false

  init(target: ConnectionRequest.Target) {
    self.target = target
    identity = ConnectionDeviceIdentity(
      deviceID: target.deviceID,
      wifiMethod: target.transportType == .wifi ? target.method : nil
    )
  }
}
