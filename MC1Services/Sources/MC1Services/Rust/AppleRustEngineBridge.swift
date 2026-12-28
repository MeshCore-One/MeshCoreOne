import Foundation
internal import MC1FFIBindings
import os
import Synchronization

public final class AppleRustEngineBridge: Sendable {
  public enum LinkDropReason: Sendable, Equatable {
    case connectionLost
    case autoReconnecting
    case bondLost
    case peerRemoved
  }

  public enum ConnectError: Error, LocalizedError, Sendable, Equatable {
    case bondLost
    case peerRemoved
    case linkDropped(LinkDropReason)
    case closed
    case runtimeFailed(String)

    public var errorDescription: String? {
      switch self {
      case .bondLost:
        "Bluetooth pairing bond was lost."
      case .peerRemoved:
        "Device pairing was removed."
      case let .linkDropped(reason):
        "Connection dropped during setup (\(String(describing: reason)))."
      case .closed:
        "Engine bridge is closed."
      case let .runtimeFailed(detail):
        detail
      }
    }
  }

  public enum ConnectionEndpoint: Sendable, Equatable {
    case bluetooth(peripheralUUID: UUID, displayName: String?)
    case wifi(host: String, port: UInt16, displayName: String?)

    var ffiConnectionMethod: ConnectionMethodDto {
      switch self {
      case let .bluetooth(peripheralUUID, displayName):
        .bluetooth(displayName: displayName, peripheralUuid: peripheralUUID.ffiBytes)
      case let .wifi(host, port, displayName):
        .wifi(displayName: displayName, host: host, port: port)
      }
    }
  }

  public enum PairingRemovalDisposition: Sendable, Equatable {
    case removed
    case cancelled
    case failed
  }

  private struct WriteKey: Hashable, Sendable {
    let generation: UInt64
    let writeID: UInt64
  }

  private struct SendDirective: Sendable {
    let generation: UInt64
    let writeID: UInt64
    let bytes: Data
  }

  private enum InboundSignal: Sendable {
    case frame(ActiveLink, UInt64, Data)
    case dropped(ActiveLink, UInt64, LinkDropReason)
  }

  private struct DirectiveDispatchState: Sendable {
    var registeringGeneration = false
    var deferred: [TransportDirective] = []
  }

  private struct InFlightWrite: Sendable {
    let key: WriteKey
    let task: Task<WriteOutcome, Never>
  }

  private struct LinkLifecycleState: Sendable {
    var activeLink: ActiveLink?
    var teardownTasks: [UUID: Task<Void, Never>] = [:]
    var pairingRemovalTasks: [UUID: Task<Void, Never>] = [:]
  }

  private let host: RustRuntimeHost
  private let clock: any RustBridgeClock
  private let bleStateMachine: (any BLEStateMachineProtocol)?
  private let pairingRemovalHandler: (@Sendable (UUID, UUID) async -> PairingOutcome)?
  private let warningHandler: (@Sendable (String) -> Void)?
  private let logger = PersistentLogger(subsystem: "com.mc1", category: "AppleRustEngineBridge")

  private let closedFlag = Mutex(false)
  private let linkLifecycle = Mutex(LinkLifecycleState())
  private let directiveDispatchState = Mutex(DirectiveDispatchState())
  private let cancelledWrites = Mutex<Set<WriteKey>>([])
  private let inFlightWrite = Mutex<InFlightWrite?>(nil)
  private let timerTask = Mutex<Task<Void, Never>?>(nil)
  private let dropObserverBox = Mutex<(@Sendable (LinkDropReason, UInt64) throws -> Void)?>(nil)
  private let bleReconnectedBox = Mutex<(@Sendable (BLELifecycleOrigin) -> Void)?>(nil)
  private let bleLifecycleBox = Mutex<(@Sendable (BLELifecycleEvent) -> Void)?>(nil)
  private static let pairingSettledBufferCapacity = 16
  private let pairingSettledHub = StreamBroadcastHub<UUID>(
    bufferingPolicy: .bufferingNewest(AppleRustEngineBridge.pairingSettledBufferCapacity)
  )

  private let outboundContinuation: AsyncStream<SendDirective>.Continuation
  private let inboundContinuation: AsyncStream<InboundSignal>.Continuation
  private let workerTasks = Mutex<(outbound: Task<Void, Never>?, inbound: Task<Void, Never>?)>((nil, nil))
  private let sinkToken = Mutex<RustRuntimeHost.TransportSinkToken?>(nil)

  public init(
    host: RustRuntimeHost,
    clock: (any RustBridgeClock)? = nil,
    bleStateMachine: (any BLEStateMachineProtocol)? = nil,
    pairingService: (any DevicePairingService)? = nil,
    onRemovePairing: (@Sendable (_ radioID: UUID, _ pairingID: UUID) async -> PairingRemovalDisposition)? = nil,
    onWarning: (@Sendable (String) -> Void)? = nil
  ) {
    self.host = host
    self.clock = clock ?? host.clock
    self.bleStateMachine = bleStateMachine
    warningHandler = onWarning

    if let onRemovePairing {
      pairingRemovalHandler = { radioID, pairingID in
        switch await onRemovePairing(radioID, pairingID) {
        case .removed: .removed
        case .cancelled: .cancelled
        case .failed: .failed
        }
      }
    } else if let pairingService {
      nonisolated(unsafe) let mainActorPairingService = pairingService
      pairingRemovalHandler = { _, peripheralID in
        do {
          try await MainActor.run {
            Task { @MainActor in
              try await mainActorPairingService.removeDevice(peripheralID)
            }
          }.value
          return .removed
        } catch DevicePairingError.cancelled {
          return .cancelled
        } catch {
          return .failed
        }
      }
    } else {
      pairingRemovalHandler = nil
    }

    let (outboundStream, outboundCont) = AsyncStream.makeStream(
      of: SendDirective.self,
      bufferingPolicy: .unbounded
    )
    let (inboundStream, inboundCont) = AsyncStream.makeStream(
      of: InboundSignal.self,
      bufferingPolicy: .unbounded
    )
    outboundContinuation = outboundCont
    inboundContinuation = inboundCont

    let outboundWorker = Task { [weak self] in
      for await frame in outboundStream {
        guard let self else { break }
        await runLoopStep(lane: "outbound") {
          await self.dispatchOutboundFrame(frame)
        }
      }
    }
    let inboundWorker = Task { [weak self] in
      for await signal in inboundStream {
        guard let self else { break }
        await runLoopStep(lane: "inbound") {
          await self.dispatchInboundSignal(signal)
        }
      }
    }
    workerTasks.withLock { $0 = (outboundWorker, inboundWorker) }

    let token = host.attachTransportSink { [weak self] directives, deadlineUpdate in
      self?.handleTransportBatch(directives: directives, deadlineUpdate: deadlineUpdate)
    }
    sinkToken.withLock { $0 = token }
  }

  deinit {
    close()
  }

  public var isClosed: Bool {
    closedFlag.withLock { $0 }
  }

  public func setOnLinkDropped(_ observer: (@Sendable (LinkDropReason, UInt64) throws -> Void)?) {
    dropObserverBox.withLock { $0 = observer }
  }

  public func setOnBLEReconnected(_ observer: (@Sendable (BLELifecycleOrigin) -> Void)?) {
    bleReconnectedBox.withLock { $0 = observer }
  }

  public func setOnBLELifecycleEvent(_ observer: (@Sendable (BLELifecycleEvent) -> Void)?) {
    bleLifecycleBox.withLock { $0 = observer }
  }

  public func dispatchBLELifecycleEvent(_ event: BLELifecycleEvent) {
    guard let bleAdapter = linkLifecycle.withLock({ $0.activeLink?.link as? BLEMeshLinkAdapter }) else { return }
    bleAdapter.handleLifecycleEvent(event)
  }

  public func pairingRemovalSettledUpdates() -> AsyncStream<UUID> {
    pairingSettledHub.makeStream()
  }

  public func attachBLE(
    transport: any iOSMeshTransport,
    deviceID: UUID,
    preservePhysicalOnFailure: Bool = false,
    installLifecycleHandler: Bool = true,
    displayName: String? = nil,
    utcOffsetSeconds: Int32? = nil,
    forceFullSync: Bool = false
  ) async throws -> UInt64 {
    let reconnectedHandler = bleReconnectedBox.withLock { $0 }
    let lifecycleHandler = bleLifecycleBox.withLock { $0 }
    let adapter = BLEMeshLinkAdapter(
      transport: transport,
      deviceID: deviceID,
      preservePhysicalOnFailure: preservePhysicalOnFailure,
      installLifecycleHandler: installLifecycleHandler,
      onReconnected: reconnectedHandler,
      onLifecycleEvent: lifecycleHandler
    )
    return try await attachLink(
      adapter,
      transportID: deviceID,
      endpoint: .bluetooth(peripheralUUID: deviceID, displayName: displayName),
      utcOffsetSeconds: utcOffsetSeconds,
      forceFullSync: forceFullSync
    )
  }

  public func attachWiFi(
    transport: any WiFiMeshTransport,
    transportID: UUID,
    host: String,
    port: UInt16,
    displayName: String? = nil,
    utcOffsetSeconds: Int32? = nil,
    forceFullSync: Bool = false,
    onSocketDisconnected: (@Sendable (Error?, CFAbsoluteTime) -> Void)? = nil
  ) async throws -> UInt64 {
    let adapter = WiFiTransportLinkAdapter(
      transport: transport,
      host: host,
      port: port,
      onSocketDisconnected: onSocketDisconnected
    )
    return try await attachLink(
      adapter,
      transportID: transportID,
      endpoint: .wifi(host: host, port: port, displayName: displayName),
      utcOffsetSeconds: utcOffsetSeconds,
      forceFullSync: forceFullSync
    )
  }

  func attachLink(
    _ link: any RustMeshLink,
    transportID: UUID,
    endpoint: ConnectionEndpoint,
    utcOffsetSeconds: Int32? = nil,
    forceFullSync: Bool = false
  ) async throws -> UInt64 {
    if isClosed {
      await link.disconnect()
      throw ConnectError.closed
    }

    let holder = ActiveLink(link: link)
    while true {
      await detachActiveLink(notifyEngine: true)
      await awaitPendingTeardowns()
      if isClosed {
        await link.disconnect()
        throw ConnectError.closed
      }
      try Task.checkCancellation()
      let installed = linkLifecycle.withLock { state -> Bool in
        guard state.activeLink == nil, state.teardownTasks.isEmpty else { return false }
        state.activeLink = holder
        return true
      }
      if installed { break }
    }

    let onDisconnected: @Sendable (LinkDropReason) -> Void = { [inboundContinuation] reason in
      if let generation = holder.handleDisconnect(reason: reason) {
        inboundContinuation.yield(.dropped(holder, generation, reason))
      }
    }
    link.setListener(
      RustMeshLinkListener(
        onReceived: { _ in },
        onDisconnected: onDisconnected
      )
    )

    do {
      try await link.connect()
      let generation = try await connectTransportGeneration(
        holder: holder,
        onDisconnected: onDisconnected,
        transportID: transportID,
        endpoint: endpoint,
        utcOffsetSeconds: utcOffsetSeconds,
        forceFullSync: forceFullSync
      )
      if let bleAdapter = link as? BLEMeshLinkAdapter {
        bleAdapter.clearAttachFailurePreservation()
      }
      pruneCancelledWrites(before: generation)
      return generation
    } catch {
      _ = holder.abortIfAttaching(reason: nil)
      let generation = holder.generationOrNil
      if let detached = detachLink(where: { $0 === holder }, teardown: { [self] holder, _ in
        if let generation { await reportDisconnectedOnce(holder: holder, generation: generation) }
        await link.disconnect()
      }) {
        await detached.task.value
      } else if let generation {
        await runUncancelled { [self] in await reportDisconnectedOnce(holder: holder, generation: generation) }
      }
      throw error
    }
  }

  public func notifyExternalLinkDrop(reason: LinkDropReason) {
    guard let holder = linkLifecycle.withLock({ $0.activeLink }) else { return }
    if let generation = holder.handleDisconnect(reason: reason) {
      inboundContinuation.yield(.dropped(holder, generation, reason))
    }
  }

  public func disconnectRequested(failPendingAcks: Bool = false, closePhysical: Bool = true) async {
    let detached = detachLink { [self] holder, generation in
      (holder.link as? BLEMeshLinkAdapter)?.setPreservePhysicalLinkOnDisconnect(!closePhysical)
      if generation != nil { _ = holder.markDisconnectedReported() }
      await invokeRuntimeWriteIgnoringClosed { [self] runtime in
        try runtime.dispatchSessionAction(action: .requestDisconnect(failPendingAcks: failPendingAcks), clock: currentClock())
      }
      await holder.link.disconnect()
    }
    cancelCurrentInFlightWrite()
    if let detached {
      if let generation = detached.generation { clearCancelledWrites(upTo: generation) }
      await detached.task.value
    } else {
      await runUncancelled { [self] in
        await invokeRuntimeWriteIgnoringClosed { [self] runtime in
          try runtime.dispatchSessionAction(action: .requestDisconnect(failPendingAcks: failPendingAcks), clock: currentClock())
        }
      }
    }
  }

  public func disconnectGeneration(_ generation: UInt64, closePhysical: Bool = true) async {
    if let detached = detachLink(where: { $0.generationOrNil == generation }, teardown: { [self] holder, _ in
      (holder.link as? BLEMeshLinkAdapter)?.setPreservePhysicalLinkOnDisconnect(!closePhysical)
      let pendingWrite = inFlightWrite.withLock { $0?.key.generation == generation ? $0 : nil }
      if let pendingWrite, !cancelledWrites.withLock({ $0.contains(pendingWrite.key) }) {
        _ = await pendingWrite.task.value
      }
      await reportDisconnectedOnce(holder: holder, generation: generation)
      await holder.link.disconnect()
    }) {
      await detached.task.value
    } else {
      await runUncancelled { [self] in await reportTransportDisconnected(generation: generation) }
    }
  }

  public func close() {
    beginClose()
  }

  public func closeAndWait() async {
    beginClose()
    await awaitPendingTeardowns(includePairingRemovals: true)
  }

  private func beginClose() {
    let wasOpen = closedFlag.withLock { closed -> Bool in
      guard !closed else { return false }
      closed = true
      return true
    }
    guard wasOpen else { return }

    if let token = sinkToken.withLock({ let t = $0; $0 = nil; return t }) {
      host.detachTransportSink(token)
    }
    timerTask.withLock { task in
      task?.cancel()
      task = nil
    }
    cancelCurrentInFlightWrite()
    outboundContinuation.finish()
    inboundContinuation.finish()
    let workers = workerTasks.withLock { current in
      let old = current
      current = (nil, nil)
      return old
    }
    workers.outbound?.cancel()
    workers.inbound?.cancel()
    cancelledWrites.withLock { $0.removeAll() }
    pairingSettledHub.close()

    detachLink { holder, _ in await holder.link.disconnect() }
    directiveDispatchState.withLock { state in
      state.registeringGeneration = false
      state.deferred.removeAll()
    }
  }

  private func connectTransportGeneration(
    holder: ActiveLink,
    onDisconnected: @escaping @Sendable (LinkDropReason) -> Void,
    transportID: UUID,
    endpoint: ConnectionEndpoint,
    utcOffsetSeconds: Int32?,
    forceFullSync: Bool
  ) async throws -> UInt64 {
    do {
      return try await host.runWrite { [self] runtime in
        guard linkLifecycle.withLock({ $0.activeLink === holder }),
              !isClosed,
              holder.isAttaching,
              holder.link.isBindingActive else {
          throw attachAbortedError(for: holder)
        }
        directiveDispatchState.withLock { state in
          state.registeringGeneration = true
          state.deferred.removeAll()
        }
        let generation: UInt64
        do {
          generation = try runtime.transportConnected(
            transportId: transportID.ffiBytes,
            connectionMethod: endpoint.ffiConnectionMethod,
            utcOffsetSecs: utcOffsetSeconds,
            forceFullSync: forceFullSync,
            monotonicMs: clock.monotonicMilliseconds(),
            unixSecs: clock.unixSeconds()
          )
        } catch {
          directiveDispatchState.withLock { state in
            state.registeringGeneration = false
            state.deferred.removeAll()
          }
          throw error
        }

        if linkLifecycle.withLock({ $0.activeLink === holder }),
           !isClosed,
           holder.link.isBindingActive,
           holder.transitionAttachingToAttached(generation: generation) {
          holder.link.setListener(
            RustMeshLinkListener(
              onReceived: { [inboundContinuation] bytes in
                inboundContinuation.yield(.frame(holder, generation, bytes))
              },
              onDisconnected: onDisconnected
            )
          )
          holder.link.startReceiving()
          directiveDispatchState.withLock { state in
            let deferred = state.deferred
            state.deferred.removeAll()
            state.registeringGeneration = false
            for directive in deferred {
              handleControlDirective(directive)
            }
          }
          return generation
        }

        directiveDispatchState.withLock { state in
          state.registeringGeneration = false
          state.deferred.removeAll()
        }
        holder.markAborted()
        if holder.markDisconnectedReported() {
          clearCancelledWrites(upTo: generation)
          invokeIgnoringClosed(runtime) {
            try $0.transportDisconnected(generation: generation, clock: currentClock())
          }
        }
        throw attachAbortedError(for: holder)
      }
    } catch let ffiError as FfiError {
      switch ffiError {
      case .Closed:
        throw ConnectError.closed
      case .Cancelled, .Op(error: .cancelled):
        throw CancellationError()
      default:
        throw ConnectError.runtimeFailed(RustErrorBridge.describeFfiError(ffiError))
      }
    }
  }

  private func attachAbortedError(for holder: ActiveLink) -> any Error {
    let stillActive = linkLifecycle.withLock { $0.activeLink === holder } && !isClosed
    guard stillActive, let dropReason = holder.abortedDropReason else {
      return CancellationError()
    }
    switch dropReason {
    case .bondLost:
      return ConnectError.bondLost
    case .peerRemoved:
      return ConnectError.peerRemoved
    case .connectionLost, .autoReconnecting:
      return ConnectError.linkDropped(dropReason)
    }
  }

  private func handleTransportBatch(
    directives: [TransportDirective],
    deadlineUpdate: FfiDeadlineUpdate
  ) {
    guard !isClosed else { return }
    directiveDispatchState.withLock { state in
      if state.registeringGeneration {
        state.deferred.append(contentsOf: directives)
      } else {
        for directive in directives {
          handleControlDirective(directive)
        }
      }
    }
    switch deadlineUpdate {
    case .unchanged:
      break
    case .cleared:
      rescheduleTimer(deadlineMonotonicMs: nil)
    case let .at(monotonicMs):
      rescheduleTimer(deadlineMonotonicMs: monotonicMs)
    }
  }

  private func handleControlDirective(_ directive: TransportDirective) {
    switch directive {
    case let .sendFrame(generation, writeId, bytes):
      outboundContinuation.yield(
        SendDirective(generation: generation, writeID: writeId, bytes: bytes)
      )

    case let .cancelWrite(generation, writeId):
      let key = WriteKey(generation: generation, writeID: writeId)
      _ = cancelledWrites.withLock { $0.insert(key) }
      if let activeWrite = inFlightWrite.withLock({ $0?.key == key ? $0 : nil }) {
        activeWrite.task.cancel()
        if let holder = linkLifecycle.withLock({ $0.activeLink }) {
          enqueueTeardown {
            await holder.link.cancelUnsubmittedWrites()
          }
        }
      }

    case let .transportClose(generation):
      closeMatchingGenerationAsync(generation)

    case .prepareForBackground:
      if let bleStateMachine {
        enqueueTeardown {
          await bleStateMachine.appDidEnterBackground()
        }
      }

    case let .removePairing(radioId, pairingId):
      handleRemovePairingDirective(radioIDBytes: radioId, pairingIDBytes: pairingId)
    }
  }

  private func handleRemovePairingDirective(radioIDBytes: Data, pairingIDBytes: Data) {
    guard let handler = pairingRemovalHandler else { return }
    enqueuePairingRemoval { [self] in
      guard let radioID = UUID(ffiBytes: radioIDBytes) else { return }
      let outcome: PairingOutcome = if let targetPeripheralID = await resolveBluetoothPeripheralID(
        radioIDBytes: radioIDBytes,
        pairingIDBytes: pairingIDBytes
      ) {
        await handler(radioID, targetPeripheralID)
      } else if let directPairingID = UUID(ffiBytes: pairingIDBytes) {
        await handler(radioID, directPairingID)
      } else {
        .removed
      }
      await invokeRuntimeWriteIgnoringClosed { [self] runtime in
        try runtime.dispatchSessionAction(
          action: .reportPairingRemoved(radioId: radioIDBytes, outcome: outcome),
          clock: currentClock()
        )
      }
      pairingSettledHub.publish(radioID)
    }
  }

  private func resolveBluetoothPeripheralID(
    radioIDBytes: Data,
    pairingIDBytes: Data
  ) async -> UUID? {
    guard let device = try? await host.runRead({ runtime in
      if let direct = try runtime.fetchDevice(query: .byId(id: pairingIDBytes)) {
        return direct
      }
      return try runtime.fetchDevices().first { candidate in
        candidate.radioId == radioIDBytes || candidate.connectionMethods.contains { method in
          if case let .bluetooth(_, peripheralUuid) = method {
            return peripheralUuid == pairingIDBytes
          }
          return false
        }
      }
    }) else {
      return UUID(ffiBytes: pairingIDBytes)
    }

    for method in device.connectionMethods {
      if case let .bluetooth(_, peripheralUuid) = method,
         let uuid = UUID(ffiBytes: peripheralUuid) {
        return uuid
      }
    }
    return UUID(ffiBytes: device.id)
  }

  private func dispatchOutboundFrame(_ frame: SendDirective) async {
    let key = WriteKey(generation: frame.generation, writeID: frame.writeID)
    if cancelledWrites.withLock({ $0.remove(key) != nil }) {
      await reportWriteCompleted(
        generation: frame.generation,
        writeID: frame.writeID,
        outcome: .cancelledBeforeSubmit
      )
      return
    }
    defer {
      _ = cancelledWrites.withLock { $0.remove(key) }
      inFlightWrite.withLock { current in
        if current?.key == key {
          current = nil
        }
      }
    }

    guard let holder = linkLifecycle.withLock({ $0.activeLink }),
          holder.generationOrNil == frame.generation,
          await holder.link.isConnected else {
      await reportWriteCompleted(
        generation: frame.generation,
        writeID: frame.writeID,
        outcome: .linkRejectedBeforeSubmit
      )
      return
    }

    let writeTask = Task<WriteOutcome, Never> {
      await holder.link.writeFrame(frame.bytes)
    }
    inFlightWrite.withLock { $0 = InFlightWrite(key: key, task: writeTask) }
    if cancelledWrites.withLock({ $0.contains(key) }) {
      writeTask.cancel()
      await holder.link.cancelUnsubmittedWrites()
    }
    let outcome = await writeTask.value
    await reportWriteCompleted(
      generation: frame.generation,
      writeID: frame.writeID,
      outcome: outcome
    )
  }

  private func dispatchInboundSignal(_ signal: InboundSignal) async {
    switch signal {
    case let .frame(holder, generation, bytes):
      guard linkLifecycle.withLock({ $0.activeLink === holder }) else { return }
      await invokeRuntimeWriteIgnoringClosed { [self] runtime in
        try runtime.inboundFrame(generation: generation, bytes: bytes, clock: currentClock())
      }

    case let .dropped(holder, generation, reason):
      let observer = dropObserverBox.withLock { $0 }
      guard let detached = detachLink(where: { $0 === holder }, teardown: { [self] holder, _ in
        do {
          try await host.runWrite { [self] runtime in
            // Deliver the typed drop reason before notifying Rust so generic Disconnected never clobbers it.
            defer {
              if holder.markDisconnectedReported() {
                clearCancelledWrites(upTo: generation)
                invokeIgnoringClosed(runtime) { try $0.transportDisconnected(generation: generation, clock: currentClock()) }
              }
            }
            try observer?(reason, generation)
          }
        } catch {
          logWarning("Link drop observer failed: \(RustErrorBridge.describeError(error))")
        }
        await holder.link.disconnect()
      }) else { return }
      await detached.task.value
    }
  }

  private func rescheduleTimer(deadlineMonotonicMs: UInt64?) {
    timerTask.withLock { current in
      current?.cancel()
      guard !isClosed, let targetMs = deadlineMonotonicMs else {
        current = nil
        return
      }
      current = Task { [weak self] in
        guard let self else { return }
        do {
          while true {
            try Task.checkCancellation()
            let now = clock.monotonicMilliseconds()
            if now >= targetMs {
              break
            }
            try await clock.sleep(milliseconds: targetMs - now)
          }
          try Task.checkCancellation()
          await invokeRuntimeWriteIgnoringClosed { runtime in
            try runtime.tick(clock: self.currentClock())
          }
        } catch is CancellationError {
        } catch {
          logWarning("Deadline timer failed: \(RustErrorBridge.describeError(error))")
        }
      }
    }
  }

  @discardableResult
  private func detachLink(
    where predicate: (ActiveLink) -> Bool = { _ in true },
    teardown: @escaping @Sendable (ActiveLink, UInt64?) async -> Void
  ) -> (holder: ActiveLink, generation: UInt64?, task: Task<Void, Never>)? {
    let detached = linkLifecycle.withLock { state -> (ActiveLink, UInt64?, Task<Void, Never>)? in
      guard let holder = state.activeLink, predicate(holder) else { return nil }
      state.activeLink = nil
      let generation = holder.generationOrNil
      holder.markAborted()
      let task = registerTeardownTask(in: &state) { await teardown(holder, generation) }
      return (holder, generation, task)
    }
    detached?.0.link.setListener(nil)
    return detached
  }

  private func detachActiveLink(notifyEngine: Bool) async {
    guard let detached = detachLink(teardown: { [self] holder, generation in
      await holder.link.disconnect()
      if notifyEngine, let generation { await reportDisconnectedOnce(holder: holder, generation: generation) }
    }) else { return }
    if let generation = detached.generation { clearCancelledWrites(upTo: generation) }
    cancelCurrentInFlightWrite()
    await detached.task.value
  }

  private func closeMatchingGenerationAsync(_ generation: UInt64) {
    guard detachLink(where: { $0.generationOrNil == generation }, teardown: { holder, _ in
      await holder.link.disconnect()
    }) != nil else { return }
    clearCancelledWrites(upTo: generation)
  }

  private func cancelCurrentInFlightWrite() {
    if let active = inFlightWrite.withLock({ $0 }) {
      active.task.cancel()
    }
  }

  private func pruneCancelledWrites(before generation: UInt64) {
    cancelledWrites.withLock { writes in
      writes = writes.filter { $0.generation >= generation }
    }
  }

  private func clearCancelledWrites(upTo generation: UInt64) {
    cancelledWrites.withLock { writes in
      writes = writes.filter { $0.generation > generation }
    }
  }

  private func currentClock() -> EngineClock {
    host.currentClock()
  }

  private func reportWriteCompleted(
    generation: UInt64,
    writeID: UInt64,
    outcome: WriteOutcome
  ) async {
    await invokeRuntimeWriteIgnoringClosed { [self] runtime in
      try runtime.writeCompleted(
        generation: generation,
        writeId: writeID,
        outcome: outcome,
        clock: currentClock()
      )
    }
  }

  private func reportDisconnectedOnce(holder: ActiveLink, generation: UInt64) async {
    guard holder.markDisconnectedReported() else { return }
    clearCancelledWrites(upTo: generation)
    await reportTransportDisconnected(generation: generation)
  }

  private func reportTransportDisconnected(generation: UInt64) async {
    await invokeRuntimeWriteIgnoringClosed { [self] runtime in
      try runtime.transportDisconnected(generation: generation, clock: currentClock())
    }
  }

  private func invokeRuntimeWriteIgnoringClosed(
    _ body: @escaping @Sendable (Mc1Runtime) throws -> Void
  ) async {
    do {
      try await host.runWrite { [self] runtime in
        invokeIgnoringClosed(runtime, body)
      }
    } catch FfiError.Closed, FfiError.DeviceLocked, FfiError.InvalidState {
    } catch is CancellationError {
    } catch {
      logWarning("Bridge write step failed: \(RustErrorBridge.describeError(error))")
    }
  }

  private func invokeIgnoringClosed(_ runtime: Mc1Runtime, _ body: (Mc1Runtime) throws -> Void) {
    do {
      try body(runtime)
    } catch FfiError.Closed, FfiError.DeviceLocked, FfiError.InvalidState {
    } catch {
      logWarning("Transient Rust runtime error in bridge: \(RustErrorBridge.describeError(error))")
    }
  }

  private func runLoopStep(lane: String, _ step: () async throws -> Void) async {
    do {
      try await step()
    } catch is CancellationError {
    } catch {
      logWarning("AppleRustEngineBridge \(lane) step failed: \(RustErrorBridge.describeError(error))")
    }
  }

  @discardableResult
  private func registerTeardownTask(
    in state: inout LinkLifecycleState,
    _ operation: @escaping @Sendable () async -> Void
  ) -> Task<Void, Never> {
    let id = UUID()
    let task = Task { [weak self] in
      await operation()
      _ = self?.linkLifecycle.withLock { $0.teardownTasks.removeValue(forKey: id) }
    }
    state.teardownTasks[id] = task
    return task
  }

  private func enqueueTeardown(_ operation: @escaping @Sendable () async -> Void) {
    linkLifecycle.withLock { state in
      _ = registerTeardownTask(in: &state, operation)
    }
  }

  private func enqueuePairingRemoval(_ operation: @escaping @Sendable () async -> Void) {
    let id = UUID()
    linkLifecycle.withLock { state in
      state.pairingRemovalTasks[id] = Task { [weak self] in
        await operation()
        _ = self?.linkLifecycle.withLock { $0.pairingRemovalTasks.removeValue(forKey: id) }
      }
    }
  }

  private func awaitPendingTeardowns(includePairingRemovals: Bool = false) async {
    while true {
      let pending = linkLifecycle.withLock { state in
        if includePairingRemovals {
          Array(state.teardownTasks.values) + Array(state.pairingRemovalTasks.values)
        } else {
          Array(state.teardownTasks.values)
        }
      }
      guard !pending.isEmpty else { return }
      for task in pending {
        await task.value
      }
    }
  }

  private func runUncancelled(_ operation: @escaping @Sendable () async -> Void) async {
    await Task {
      await operation()
    }.value
  }

  private func logWarning(_ message: String) {
    if let warningHandler {
      warningHandler(message)
    } else {
      logger.warning("\(message)")
    }
  }
}

struct RustMeshLinkListener: Sendable {
  let onReceived: @Sendable (Data) -> Void
  let onDisconnected: @Sendable (AppleRustEngineBridge.LinkDropReason) -> Void
}

protocol RustMeshLink: AnyObject, Sendable {
  var isBindingActive: Bool { get }
  var isConnected: Bool { get async }
  func setListener(_ listener: RustMeshLinkListener?)
  func connect() async throws
  func startReceiving()
  func disconnect() async
  func writeFrame(_ bytes: Data) async -> WriteOutcome
  func cancelUnsubmittedWrites() async
}

extension RustMeshLink {
  var isBindingActive: Bool { true }
  func startReceiving() {}
  func cancelUnsubmittedWrites() async {}
}

final class BLEMeshLinkAdapter: RustMeshLink, Sendable {
  private struct PreservationState: Sendable {
    var attachFailurePreserve: Bool
    var explicitPreserve = false
    var didAttemptConnect = false
    var disconnected = false

    var shouldPreservePhysical: Bool {
      attachFailurePreserve || explicitPreserve
    }
  }

  private let transport: any iOSMeshTransport
  private let deviceID: UUID
  private let active = Mutex(true)
  private let listenerBox = Mutex<RustMeshLinkListener?>(nil)
  private let pendingStream = Mutex<AsyncStream<Data>?>(nil)
  private let receiveTask = Mutex<Task<Void, Never>?>(nil)
  private let disconnectedFired = Mutex(false)
  private let preservation: Mutex<PreservationState>
  private let defaultPreservePhysicalOnFailure: Bool
  private let installLifecycleHandler: Bool
  private let onReconnected: (@Sendable (BLELifecycleOrigin) -> Void)?
  private let onLifecycleEvent: (@Sendable (BLELifecycleEvent) -> Void)?

  init(
    transport: any iOSMeshTransport,
    deviceID: UUID,
    preservePhysicalOnFailure: Bool = false,
    installLifecycleHandler: Bool = true,
    onReconnected: (@Sendable (BLELifecycleOrigin) -> Void)? = nil,
    onLifecycleEvent: (@Sendable (BLELifecycleEvent) -> Void)? = nil
  ) {
    self.transport = transport
    self.deviceID = deviceID
    defaultPreservePhysicalOnFailure = preservePhysicalOnFailure
    self.installLifecycleHandler = installLifecycleHandler
    preservation = Mutex(PreservationState(attachFailurePreserve: preservePhysicalOnFailure))
    self.onReconnected = onReconnected
    self.onLifecycleEvent = onLifecycleEvent
  }

  var isBindingActive: Bool {
    active.withLock { $0 }
  }

  func setPreservePhysicalLinkOnDisconnect(_ preserve: Bool) {
    guard preserve else { return }
    preservation.withLock { $0.explicitPreserve = true }
  }

  func clearAttachFailurePreservation() {
    preservation.withLock { state in
      if isBindingActive {
        state.attachFailurePreserve = false
      }
    }
  }

  var isConnected: Bool {
    get async {
      guard isBindingActive else { return false }
      return await transport.isConnected
    }
  }

  func setListener(_ listener: RustMeshLinkListener?) {
    listenerBox.withLock { $0 = listener }
  }

  func connect() async throws {
    disconnectedFired.withLock { $0 = false }
    let canConnect = preservation.withLock { state -> Bool in
      guard !state.disconnected else { return false }
      state.attachFailurePreserve = defaultPreservePhysicalOnFailure
      state.didAttemptConnect = true
      return true
    }
    guard canConnect, isBindingActive else { throw CancellationError() }
    if installLifecycleHandler {
      let expectedDeviceID = deviceID
      let forwardedReconnected = onReconnected
      let forwardedLifecycle = onLifecycleEvent
      await transport.setLifecycleHandler { [weak self] event in
        if let self {
          self.handleLifecycleEvent(event)
        } else if case let .reconnected(origin) = event, origin.deviceID == expectedDeviceID {
          forwardedReconnected?(origin)
        }
        forwardedLifecycle?(event)
      }
    }
    guard isBindingActive else { throw CancellationError() }
    await transport.setDeviceID(deviceID)
    try await transport.connect()
    guard isBindingActive else { throw CancellationError() }
    await transport.refreshDataStream()
    guard isBindingActive else { throw CancellationError() }
    let stream = await transport.receivedData
    pendingStream.withLock { $0 = stream }
  }

  func startReceiving() {
    guard isBindingActive,
          let stream = pendingStream.withLock({ let current = $0; $0 = nil; return current }) else {
      return
    }
    let reader = Task { [weak self] in
      for await data in stream {
        guard !Task.isCancelled else { break }
        self?.listenerBox.withLock { $0 }?.onReceived(data)
      }
    }
    receiveTask.withLock { old in
      old?.cancel()
      old = reader
    }
  }

  func disconnect() async {
    active.withLock { $0 = false }
    pendingStream.withLock { $0 = nil }
    receiveTask.withLock { old in
      old?.cancel()
      old = nil
    }
    let action = preservation.withLock { state -> (shouldDisconnect: Bool, preservePhysical: Bool) in
      guard !state.disconnected else { return (false, true) }
      state.disconnected = true
      guard state.didAttemptConnect else { return (false, true) }
      return (true, state.shouldPreservePhysical)
    }
    guard action.shouldDisconnect else { return }
    if !action.preservePhysical {
      await transport.cancelPendingEstablishment()
    }
    await transport.cancelUnsubmittedWrites()
    if !action.preservePhysical {
      await transport.disconnect()
    }
  }

  func cancelUnsubmittedWrites() async {
    await transport.cancelUnsubmittedWrites()
  }

  func writeFrame(_ bytes: Data) async -> WriteOutcome {
    guard isBindingActive else {
      return .linkRejectedBeforeSubmit
    }

    let submitted = Mutex(false)
    do {
      if !(transport is BLEStateMachine) {
        guard await transport.isConnected else {
          return .linkRejectedBeforeSubmit
        }
      }
      if await transport.supportsWriteWithoutResponse {
        try await transport.sendWithoutResponse(bytes) {
          submitted.withLock { $0 = true }
        }
      } else {
        try await transport.send(bytes) {
          submitted.withLock { $0 = true }
        }
      }
      return .acked
    } catch MeshTransportError.cancelledBeforeSubmission {
      return .cancelledBeforeSubmit
    } catch is CancellationError {
      if submitted.withLock({ $0 }) {
        return .failedAfterPossibleSubmit
      }
      return isBindingActive ? .cancelledBeforeSubmit : .linkRejectedBeforeSubmit
    } catch let bleError as BLEError {
      if submitted.withLock({ $0 }) {
        return .failedAfterPossibleSubmit
      }
      switch bleError {
      case .notConnected, .characteristicNotFound, .bluetoothPoweredOff,
           .bluetoothUnavailable, .bluetoothUnauthorized, .deviceNotFound, .dataTooLarge:
        return .linkRejectedBeforeSubmit
      default:
        return .failedAfterPossibleSubmit
      }
    } catch {
      return submitted.withLock { $0 } ? .failedAfterPossibleSubmit : .linkRejectedBeforeSubmit
    }
  }

  func handleLifecycleEvent(_ event: BLELifecycleEvent) {
    guard event.origin.deviceID == deviceID else { return }
    switch event {
    case let .disconnected(_, error):
      active.withLock { $0 = false }
      let reason: AppleRustEngineBridge.LinkDropReason = switch error {
      case .authenticationFailed?, .pairingFailed?:
        .bondLost
      default:
        .connectionLost
      }
      notifyDropOnce(reason)

    case .remoteLinkLost:
      active.withLock { $0 = false }

    case .autoReconnecting:
      active.withLock { $0 = false }
      preservation.withLock { $0.explicitPreserve = true }
      notifyDropOnce(.autoReconnecting)

    case let .reconnected(origin):
      onReconnected?(origin)
    }
  }

  private func notifyDropOnce(_ reason: AppleRustEngineBridge.LinkDropReason) {
    let shouldNotify = disconnectedFired.withLock { fired -> Bool in
      guard !fired else { return false }
      fired = true
      return true
    }
    if shouldNotify {
      listenerBox.withLock { $0 }?.onDisconnected(reason)
    }
  }
}

final class WiFiTransportLinkAdapter: RustMeshLink, Sendable {
  private let transport: any WiFiMeshTransport
  private let host: String
  private let port: UInt16
  private let active = Mutex(true)
  private let onSocketDisconnected: (@Sendable (Error?, CFAbsoluteTime) -> Void)?
  private let listenerBox = Mutex<RustMeshLinkListener?>(nil)
  private let pendingStream = Mutex<AsyncStream<Data>?>(nil)
  private let receiveTask = Mutex<Task<Void, Never>?>(nil)
  private let disconnectedFired = Mutex(false)

  init(
    transport: any WiFiMeshTransport,
    host: String,
    port: UInt16,
    onSocketDisconnected: (@Sendable (Error?, CFAbsoluteTime) -> Void)? = nil
  ) {
    self.transport = transport
    self.host = host
    self.port = port
    self.onSocketDisconnected = onSocketDisconnected
  }

  var isBindingActive: Bool {
    active.withLock { $0 }
  }

  var isConnected: Bool {
    get async {
      guard isBindingActive else { return false }
      return await transport.isConnected
    }
  }

  func setListener(_ listener: RustMeshLinkListener?) {
    listenerBox.withLock { $0 = listener }
  }

  func connect() async throws {
    disconnectedFired.withLock { $0 = false }
    guard isBindingActive else { throw CancellationError() }
    await transport.setConnectionInfo(host: host, port: port)
    let forwardedDisconnect = onSocketDisconnected
    await transport.setDisconnectionHandler { [weak self] error, eventTime in
      self?.active.withLock { $0 = false }
      self?.notifyDropOnce()
      forwardedDisconnect?(error, eventTime)
    }
    try await transport.connect()
    guard isBindingActive else { throw CancellationError() }
    let stream = await transport.receivedData
    pendingStream.withLock { $0 = stream }
  }

  func startReceiving() {
    guard isBindingActive,
          let stream = pendingStream.withLock({ let current = $0; $0 = nil; return current }) else {
      return
    }
    let reader = Task { [weak self] in
      for await frame in stream {
        guard !Task.isCancelled else { break }
        self?.listenerBox.withLock { $0 }?.onReceived(frame)
      }
    }
    receiveTask.withLock { old in
      old?.cancel()
      old = reader
    }
  }

  func disconnect() async {
    active.withLock { $0 = false }
    pendingStream.withLock { $0 = nil }
    receiveTask.withLock { old in
      old?.cancel()
      old = nil
    }
    if let concrete = transport as? WiFiTransport {
      await concrete.clearDisconnectionHandler()
    }
    await transport.disconnect()
  }

  func writeFrame(_ bytes: Data) async -> WriteOutcome {
    guard isBindingActive, (try? encodeOutboundFrame(payload: bytes)) != nil else {
      return .linkRejectedBeforeSubmit
    }
    let submitted = Mutex(false)
    do {
      if let concrete = transport as? WiFiTransport {
        try await concrete.send(bytes) {
          submitted.withLock { $0 = true }
        }
      } else {
        guard await transport.isConnected else {
          return .linkRejectedBeforeSubmit
        }
        try await transport.send(bytes) {
          submitted.withLock { $0 = true }
        }
      }
      return .acked
    } catch is CancellationError {
      if submitted.withLock({ $0 }) {
        return .failedAfterPossibleSubmit
      }
      return isBindingActive ? .cancelledBeforeSubmit : .linkRejectedBeforeSubmit
    } catch {
      return submitted.withLock { $0 } ? .failedAfterPossibleSubmit : .linkRejectedBeforeSubmit
    }
  }

  private func notifyDropOnce() {
    let shouldNotify = disconnectedFired.withLock { fired -> Bool in
      guard !fired else { return false }
      fired = true
      return true
    }
    if shouldNotify {
      listenerBox.withLock { $0 }?.onDisconnected(.connectionLost)
    }
  }
}

private final class ActiveLink: Sendable {
  private enum Phase: Sendable {
    case attaching
    case attached(UInt64)
    case aborted
  }

  private struct State: Sendable {
    var phase: Phase = .attaching
    var abortedDropReason: AppleRustEngineBridge.LinkDropReason?
    var disconnectedReported = false
  }

  let link: any RustMeshLink
  private let state = Mutex(State())

  init(link: any RustMeshLink) {
    self.link = link
  }

  var generationOrNil: UInt64? {
    state.withLock { current in
      if case let .attached(generation) = current.phase {
        return generation
      }
      return nil
    }
  }

  var isAttaching: Bool {
    state.withLock { current in
      if case .attaching = current.phase {
        return true
      }
      return false
    }
  }

  var abortedDropReason: AppleRustEngineBridge.LinkDropReason? {
    state.withLock { $0.abortedDropReason }
  }

  func handleDisconnect(reason: AppleRustEngineBridge.LinkDropReason) -> UInt64? {
    state.withLock { current in
      switch current.phase {
      case .attaching:
        if current.abortedDropReason == nil {
          current.abortedDropReason = reason
        }
        current.phase = .aborted
        return nil
      case let .attached(generation):
        return generation
      case .aborted:
        return nil
      }
    }
  }

  func abortIfAttaching(reason: AppleRustEngineBridge.LinkDropReason?) -> Bool {
    state.withLock { current in
      guard case .attaching = current.phase else { return false }
      if current.abortedDropReason == nil {
        current.abortedDropReason = reason
      }
      current.phase = .aborted
      return true
    }
  }

  func transitionAttachingToAttached(generation: UInt64) -> Bool {
    state.withLock { current in
      guard case .attaching = current.phase else { return false }
      current.phase = .attached(generation)
      return true
    }
  }

  func markAborted() {
    state.withLock { $0.phase = .aborted }
  }

  func markDisconnectedReported() -> Bool {
    state.withLock { current in
      guard !current.disconnectedReported else { return false }
      current.disconnectedReported = true
      return true
    }
  }
}

public extension ConnectionManager {
  static let bleCentralRestorationIdentifier = "com.pocketmesh.ble.central"

  func activateForBluetoothRestoration() async {
    await wireTransportHandlers()
    await stateMachine.activate()
    await activate()
  }
}
