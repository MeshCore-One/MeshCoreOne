import Foundation

extension ConnectionManager {
  @discardableResult
  func beginOwnedRetirement(
    previousRequest: ConnectionRequest?,
    phase: DeviceConnectionState,
    closePhysical: Bool,
    retainMembership: Bool,
    closeUnboundPhysical: Bool = false
  ) -> ConnectionRetirement {
    let predecessor = retirementTask
    let oldLink = installedLink
    let receipt = ConnectionLossReceipt(requestID: desiredRequest?.id ?? UUID(), retiredGeneration: oldLink?.generation)
    currentLossReceipt = receipt
    let candidate = previousRequest?.attempt?.resource
    let candidateServices = previousRequest?.attempt?.preparedServices
    let oldContext = oldLink.map { link in
      let request = previousRequest?.id == link.requestID ? previousRequest : nil
      return lifecycleContext(request: request, attempt: request?.attempt, link: link)
    }
    let candidateContext = candidate.map {
      lifecycleContext(request: previousRequest, attempt: previousRequest?.attempt, link: nil, resource: $0)
    }
    let retirementReason = closePhysical ? "closePhysical" : "preservePhysical"
    if let oldContext { logLifecycle("dispose", context: oldContext, reason: retirementReason) }
    if let candidateContext, candidate !== oldLink?.resource {
      logLifecycle("candidateDispose", context: candidateContext, reason: retirementReason)
    }
    let closeUnboundBLE = closePhysical && oldLink == nil && candidate == nil
      && (closeUnboundPhysical || previousRequest?.handedOff == true)
      && connectionTeardownCount == 0
    let wasSimulator = oldLink?.target == .simulator
    oldLink?.resource.revoke()
    candidate?.revoke()
    previousRequest?.binding?.revoke()
    let workers = retiringWorkers
    retiringWorkers.removeAll()
    if !retainMembership {
      membershipBatch = nil
    } else if let oldLink {
      let retained = membershipBatch?.radioID == oldLink.device.radioID ? membershipBatch?.sessionIDs ?? [] : []
      membershipBatch = MembershipBatch(id: UUID(), radioID: oldLink.device.radioID, sessionIDs: retained)
    }
    detachPublication(phase: phase)
    beginConnectionTeardown()
    let worker = Task { @MainActor in
      defer { self.endConnectionTeardown() }
      await predecessor?.value
      #if DEBUG
        await self.testConnectionTeardownHandler?()
      #endif
      if wasSimulator {
        await self.simulatorMode.disconnect()
      }
      if let oldLink {
        await oldLink.resource.retire(closePhysical: closePhysical)
        await oldLink.services.tearDown()
      }
      if let candidateServices, candidateServices !== oldLink?.services {
        if let candidate, candidate !== oldLink?.resource {
          await candidate.retire(closePhysical: closePhysical)
        }
        await candidateServices.tearDown()
      } else if let candidate, candidate !== oldLink?.resource {
        await candidate.retire(closePhysical: closePhysical)
      } else if oldLink == nil, closeUnboundPhysical {
        await self.engineBridge?.disconnectRequested(closePhysical: closePhysical)
      }
      for worker in workers {
        await worker.value
      }
      if closeUnboundBLE { await self.transport.disconnect() }
      if let oldContext { self.logLifecycle("retired", context: oldContext, reason: retirementReason) }
      if let candidateContext, candidate !== oldLink?.resource {
        self.logLifecycle("candidateRetired", context: candidateContext, reason: retirementReason)
      }
    }
    retirementTask = worker
    return ConnectionRetirement(worker: worker, receipt: receipt)
  }

  func retireFailedAttempt(_ request: ConnectionRequest, attempt: ConnectionAttempt, closePhysical: Bool) async {
    defer {
      if request.attempt === attempt { request.attempt = nil }
    }
    if owns(request),
       let published = attempt.publishedLink,
       installedLink === published,
       published.requestID == request.id {
      if request.committedGeneration == published.generation {
        request.committedGeneration = nil
      }
      let barrier = beginOwnedRetirement(
        previousRequest: request,
        phase: .connecting,
        closePhysical: closePhysical,
        retainMembership: true
      )
      await barrier.value
      return
    }
    let resource = attempt.resource
    let prepared = attempt.preparedServices
    let context = lifecycleContext(request: request, attempt: attempt, link: nil, resource: resource)
    let retirementReason = closePhysical ? "closePhysical" : "preservePhysical"
    logLifecycle("candidateDispose", context: context, reason: retirementReason)
    attempt.binding.revoke()
    #if DEBUG
      await testCandidateRetirementHandler?(attempt.binding)
    #endif
    await resource?.retire(closePhysical: closePhysical)
    await prepared?.tearDown()
    logLifecycle("candidateRetired", context: context, reason: retirementReason)
  }

  func beginConnectionTeardown() {
    connectionTeardownCount += 1
  }

  func endConnectionTeardown() {
    connectionTeardownCount -= 1
  }
}
