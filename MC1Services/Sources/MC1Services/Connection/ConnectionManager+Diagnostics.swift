import Foundation

extension ConnectionManager {
  func lifecycleContext(
    request: ConnectionRequest?, attempt: ConnectionAttempt?, link: ConnectionLink?, resource: ConnectionResource? = nil
  ) -> String {
    let resource = resource ?? link?.resource ?? attempt?.resource
    let attempt = attempt.flatMap { candidate in
      resource == nil || candidate.resource === resource || candidate.publishedLink?.resource === resource
        ? candidate : nil
    }
    let active = resource?.isActive ?? attempt?.isActive
    let requestID = request?.id ?? link?.requestID
    let origin = link != nil && attempt != nil ? request?.physicalOrigin : nil
    let cycle = activeBLERecovery.flatMap { $0.requestID == requestID ? $0 : nil }
    let deviceID = link?.device.radioID ?? attempt?.identity.bluetoothPeripheralID ?? origin?.deviceID ?? request?.target.deviceID
    let target = link?.target ?? attempt?.target ?? request?.target
    let transport = target == .disconnected ? nil : target?.transportType
    return "request=\(requestID?.uuidString ?? "none"), "
      + "attempt=\(attempt.map { String(describing: ObjectIdentifier($0)) } ?? "none"), "
      + "link=\(link?.generation.uuidString ?? "none"), "
      + "resource=\(resource.map { String(describing: ObjectIdentifier($0)) } ?? "none"), "
      + "resourceActive=\(active.map { String($0) } ?? "none"), "
      + "rustGen=\(resource.map { String($0.rustGeneration) } ?? "none"), "
      + "transport=\(transport.map { String(describing: $0) } ?? "none"), "
      + "device=\(deviceID.map { String($0.uuidString.prefix(8)) } ?? "none"), "
      + "physicalGeneration=\(origin.map { String($0.generation) } ?? "none"), "
      + "physicalEventTime=\(origin.map { String($0.eventTime) } ?? "none"), "
      + "reconnectCycle=\(cycle?.id.uuidString ?? "none"), "
      + "reconnectGeneration=\(cycle.map { String($0.generation) } ?? "none")"
  }

  func logLifecycle(_ event: String, context: String, reason: String? = nil) {
    let resource = installedLink?.resource ?? desiredRequest?.attempt?.resource
    logger.info(
      "[ConnectionLifecycle] event=\(event), \(context), "
        + "currentRequest=\(desiredRequest?.id.uuidString ?? "none"), "
        + "currentLink=\(installedLink?.generation.uuidString ?? "none"), "
        + "currentResource=\(resource.map { String(describing: ObjectIdentifier($0)) } ?? "none"), "
        + "state=\(String(describing: connectionState))"
        + (reason.map { ", reason=\($0)" } ?? "")
    )
  }
}
