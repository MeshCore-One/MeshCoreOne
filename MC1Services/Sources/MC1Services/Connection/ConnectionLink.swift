import Foundation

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
  var isAwaitingInitialPromotion: Bool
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
    synthetic: Bool = false,
    isAwaitingInitialPromotion: Bool = false
  ) {
    self.rustGeneration = rustGeneration
    self.requestID = requestID
    self.target = target
    self.resource = resource
    self.services = services
    self.device = device
    self.synthetic = synthetic
    self.isAwaitingInitialPromotion = isAwaitingInitialPromotion
  }
}
