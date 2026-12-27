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
    case frame(ActiveLink, Data)
    case dropped(ActiveLink, LinkDropReason)
  }

  private struct InFlightWrite: Sendable {
    let key: WriteKey
    let task: Task<WriteOutcome, Never>
  }

  private let host: RustRuntimeHost
  private let clock: any RustBridgeClock
  private let bleStateMachine: (any BLEStateMachineProtocol)?
  private let pairingRemovalHandler: (@Sendable (UUID, UUID) async -> PairingOutcome)?
  private let warningHandler: (@Sendable (String) -> Void)?
  private let logger = PersistentLogger(subsystem: "com.mc1", category: "AppleRustEngineBridge")

  private let closedFlag = Mutex(false)
  private let activeLink = Mutex<ActiveLink?>(nil)
  private let cancelledWrites = Mutex<Set<WriteKey>>([])
  private let inFlightWrite = Mutex<InFlightWrite?>(nil)
  private let timerTask = Mutex<Task<Void, Never>?>(nil)
  private let teardownTasks = Mutex<[UUID: Task<Void, Never>]>([:])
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
      pairingRemovalHandler = { [bleStateMachine] _, peripheralID in
        do {
          try await MainActor.run {
            Task { @MainActor in
              try await mainActorPairingService.removeDevice(peripheralID)
            }
          }.value
          await bleStateMachine?.clearBondVerification(deviceID: peripheralID)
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
    guard let bleAdapter = activeLink.withLock({ $0?.link as? BLEMeshLinkAdapter }) else { return }
    bleAdapter.handleLifecycleEvent(event)
  }

  public func pairingRemovalSettledUpdates() -> AsyncStream<UUID> {
    pairingSettledHub.makeStream()
  }

  public func attachBLE(
    transport: any iOSMeshTransport,
    deviceID: UUID,
    sessionBinding: SessionTransportBinding = SessionTransportBinding(),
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
      sessionBinding: sessionBinding,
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
    sessionBinding: SessionTransportBinding = SessionTransportBinding(),
    displayName: String? = nil,
    utcOffsetSeconds: Int32? = nil,
    forceFullSync: Bool = false,
    onSocketDisconnected: (@Sendable (Error?, CFAbsoluteTime) -> Void)? = nil
  ) async throws -> UInt64 {
    let adapter = WiFiTransportLinkAdapter(
      transport: transport,
      host: host,
      port: port,
      sessionBinding: sessionBinding,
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
    await detachActiveLink(notifyEngine: true)

    let holder = ActiveLink(link: link)
    activeLink.withLock { $0 = holder }
    link.setListener(
      RustMeshLinkListener(
        onReceived: { [inboundContinuation] bytes in
          inboundContinuation.yield(.frame(holder, bytes))
        },
        onDisconnected: { [inboundContinuation] reason in
          if holder.abortIfAttaching(reason: reason) {
            return
          }
          if holder.isAttached {
            inboundContinuation.yield(.dropped(holder, reason))
          }
        }
      )
    )

    do {
      try await link.connect()
      let generation = try await connectTransportGeneration(
        holder: holder,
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
      holder.generationLatch.cancel()
      _ = clearLinkHolder(holder)
      await runUncancelled { [self] in
        if let generation {
          await reportDisconnectedOnce(holder: holder, generation: generation)
        }
        await link.disconnect()
      }
      throw error
    }
  }

  public func notifyExternalLinkDrop(reason: LinkDropReason) {
    guard let holder = activeLink.withLock({ $0 }) else { return }
    if holder.abortIfAttaching(reason: reason) {
      return
    }
    if holder.isAttached {
      inboundContinuation.yield(.dropped(holder, reason))
    }
  }

  public func disconnectRequested(failPendingAcks: Bool = false, closePhysical: Bool = true) async {
    let holder = activeLink.withLock { current -> ActiveLink? in
      let old = current
      current = nil
      return old
    }
    if let bleAdapter = holder?.link as? BLEMeshLinkAdapter {
      bleAdapter.setPreservePhysicalLinkOnDisconnect(!closePhysical)
    }
    holder?.markAborted()
    holder?.link.setListener(nil)
    let generation = holder?.generationOrNil
    holder?.generationLatch.cancel()
    if let holder, let generation {
      _ = holder.markDisconnectedReported()
      clearCancelledWrites(upTo: generation)
    }
    cancelCurrentInFlightWrite()

    await runUncancelled { [self] in
      await invokeRuntimeWriteIgnoringClosed { [self] runtime in
        try runtime.dispatchSessionAction(
          action: .requestDisconnect(failPendingAcks: failPendingAcks),
          clock: currentClock()
        )
      }
      if let holder {
        await holder.link.disconnect()
      }
    }
  }

  public func disconnectGeneration(_ generation: UInt64, closePhysical: Bool = true) async {
    let matchedHolder = activeLink.withLock { current -> ActiveLink? in
      guard let holder = current, holder.generationOrNil == generation else { return nil }
      current = nil
      return holder
    }
    if let matchedHolder {
      if let bleAdapter = matchedHolder.link as? BLEMeshLinkAdapter {
        bleAdapter.setPreservePhysicalLinkOnDisconnect(!closePhysical)
      }
      matchedHolder.markAborted()
      matchedHolder.link.setListener(nil)
      matchedHolder.generationLatch.cancel()
      await runUncancelled { [self] in
        let pendingWrite = inFlightWrite.withLock { current -> InFlightWrite? in
          guard let active = current, active.key.generation == generation else { return nil }
          return active
        }
        if let pendingWrite, !cancelledWrites.withLock({ $0.contains(pendingWrite.key) }) {
          _ = await pendingWrite.task.value
        }
        await reportDisconnectedOnce(holder: matchedHolder, generation: generation)
        await matchedHolder.link.disconnect()
      }
    } else {
      await runUncancelled { [self] in
        await reportTransportDisconnected(generation: generation)
      }
    }
  }

  public func close() {
    guard let holder = beginClose() else { return }
    enqueueTeardown {
      await holder.link.disconnect()
    }
  }

  public func closeAndWait() async {
    let holder = beginClose()
    if let holder {
      await runUncancelled {
        await holder.link.disconnect()
      }
    }
    let pendingTeardowns = teardownTasks.withLock { Array($0.values) }
    for task in pendingTeardowns {
      await task.value
    }
  }

  private func beginClose() -> ActiveLink? {
    let wasOpen = closedFlag.withLock { closed -> Bool in
      guard !closed else { return false }
      closed = true
      return true
    }
    guard wasOpen else { return nil }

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

    let holder = activeLink.withLock { current -> ActiveLink? in
      let old = current
      current = nil
      return old
    }
    holder?.markAborted()
    holder?.generationLatch.cancel()
    holder?.link.setListener(nil)
    return holder
  }

  private func connectTransportGeneration(
    holder: ActiveLink,
    transportID: UUID,
    endpoint: ConnectionEndpoint,
    utcOffsetSeconds: Int32?,
    forceFullSync: Bool
  ) async throws -> UInt64 {
    do {
      return try await host.runWrite { [self] runtime in
        guard activeLink.withLock({ $0 === holder }),
              !isClosed,
              holder.isAttaching,
              holder.link.isBindingActive else {
          throw attachAbortedError(for: holder)
        }
        let generation = try runtime.transportConnected(
          transportId: transportID.ffiBytes,
          connectionMethod: endpoint.ffiConnectionMethod,
          utcOffsetSecs: utcOffsetSeconds,
          forceFullSync: forceFullSync,
          monotonicMs: clock.monotonicMilliseconds(),
          unixSecs: clock.unixSeconds()
        )
        if activeLink.withLock({ $0 === holder }),
           !isClosed,
           holder.link.isBindingActive,
           holder.transitionAttachingToAttached() {
          holder.generationLatch.complete(generation)
          return generation
        }

        holder.markAborted()
        holder.generationLatch.cancel()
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
    let stillActive = activeLink.withLock { $0 === holder } && !isClosed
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
    for directive in directives {
      handleControlDirective(directive)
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
        if let holder = activeLink.withLock({ $0 }) {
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
    enqueueTeardown { [self] in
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

    guard let holder = activeLink.withLock({ $0 }),
          let holderGeneration = await holder.generationLatch.awaitValue(),
          holderGeneration == frame.generation,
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
    case let .frame(holder, bytes):
      guard let generation = await holder.generationLatch.awaitValue() else { return }
      guard activeLink.withLock({ $0 === holder }) else { return }
      await invokeRuntimeWriteIgnoringClosed { [self] runtime in
        try runtime.inboundFrame(generation: generation, bytes: bytes, clock: currentClock())
      }

    case let .dropped(holder, reason):
      let generation = await holder.generationLatch.awaitValue()
      guard clearLinkHolder(holder), let generation else { return }
      let observer = dropObserverBox.withLock { $0 }
      await runUncancelled { [self] in
        do {
          try await host.runWrite { [self] runtime in
            // Deliver the typed drop reason before notifying Rust so generic Disconnected never clobbers it.
            defer {
              if holder.markDisconnectedReported() {
                clearCancelledWrites(upTo: generation)
                invokeIgnoringClosed(runtime) {
                  try $0.transportDisconnected(generation: generation, clock: currentClock())
                }
              }
            }
            try observer?(reason, generation)
          }
        } catch {
          logWarning("Link drop observer failed: \(RustErrorBridge.describeError(error))")
        }
        await holder.link.disconnect()
      }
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

  private func detachActiveLink(notifyEngine: Bool) async {
    guard let holder = activeLink.withLock({ current -> ActiveLink? in
      let old = current
      current = nil
      return old
    }) else {
      return
    }
    holder.markAborted()
    holder.link.setListener(nil)
    let generation = holder.generationOrNil
    holder.generationLatch.cancel()
    if let generation {
      clearCancelledWrites(upTo: generation)
    }
    cancelCurrentInFlightWrite()
    await runUncancelled { [self] in
      await holder.link.disconnect()
      if notifyEngine, let generation {
        await reportDisconnectedOnce(holder: holder, generation: generation)
      }
    }
  }

  private func closeMatchingGenerationAsync(_ generation: UInt64) {
    guard let holder = activeLink.withLock({ $0 }) else { return }
    if let currentGen = holder.generationOrNil {
      let matched = activeLink.withLock { active -> Bool in
        guard active === holder, currentGen == generation else { return false }
        active = nil
        return true
      }
      if matched {
        holder.markAborted()
        holder.link.setListener(nil)
        clearCancelledWrites(upTo: generation)
        enqueueTeardown {
          await holder.link.disconnect()
        }
      }
    } else {
      enqueueTeardown { [self] in
        guard await holder.generationLatch.awaitValue() == generation else { return }
        let matched = activeLink.withLock { active -> Bool in
          guard active === holder else { return false }
          active = nil
          return true
        }
        if matched {
          holder.markAborted()
          holder.link.setListener(nil)
          clearCancelledWrites(upTo: generation)
          await holder.link.disconnect()
        }
      }
    }
  }

  private func clearLinkHolder(_ holder: ActiveLink) -> Bool {
    let cleared = activeLink.withLock { current -> Bool in
      guard current === holder else { return false }
      current = nil
      return true
    }
    if cleared {
      holder.link.setListener(nil)
    }
    return cleared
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

  private func enqueueTeardown(_ operation: @escaping @Sendable () async -> Void) {
    let id = UUID()
    let task = Task { [weak self] in
      await operation()
      _ = self?.teardownTasks.withLock { $0.removeValue(forKey: id) }
    }
    teardownTasks.withLock { $0[id] = task }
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
  func disconnect() async
  func writeFrame(_ bytes: Data) async -> WriteOutcome
  func cancelUnsubmittedWrites() async
}

extension RustMeshLink {
  var isBindingActive: Bool { true }
  func cancelUnsubmittedWrites() async {}
}

final class BLEMeshLinkAdapter: RustMeshLink, Sendable {
  private struct PreservationState: Sendable {
    var attachFailurePreserve: Bool
    var explicitPreserve = false

    var shouldPreservePhysical: Bool {
      attachFailurePreserve || explicitPreserve
    }
  }

  private let transport: any iOSMeshTransport
  private let deviceID: UUID
  let sessionBinding: SessionTransportBinding
  private let boundTransport = Mutex<SessionBoundTransport?>(nil)
  private let listenerBox = Mutex<RustMeshLinkListener?>(nil)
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
    sessionBinding: SessionTransportBinding = SessionTransportBinding(),
    preservePhysicalOnFailure: Bool = false,
    installLifecycleHandler: Bool = true,
    onReconnected: (@Sendable (BLELifecycleOrigin) -> Void)? = nil,
    onLifecycleEvent: (@Sendable (BLELifecycleEvent) -> Void)? = nil
  ) {
    self.transport = transport
    self.deviceID = deviceID
    self.sessionBinding = sessionBinding
    defaultPreservePhysicalOnFailure = preservePhysicalOnFailure
    self.installLifecycleHandler = installLifecycleHandler
    preservation = Mutex(PreservationState(attachFailurePreserve: preservePhysicalOnFailure))
    self.onReconnected = onReconnected
    self.onLifecycleEvent = onLifecycleEvent
  }

  var isBindingActive: Bool {
    sessionBinding.isActive
  }

  func setPreservePhysicalLinkOnDisconnect(_ preserve: Bool) {
    guard preserve else { return }
    preservation.withLock { $0.explicitPreserve = true }
  }

  func clearAttachFailurePreservation() {
    preservation.withLock { state in
      if sessionBinding.isActive {
        state.attachFailurePreserve = false
      }
    }
  }

  var isConnected: Bool {
    get async {
      guard sessionBinding.isActive else { return false }
      return await transport.isConnected
    }
  }

  func setListener(_ listener: RustMeshLinkListener?) {
    listenerBox.withLock { $0 = listener }
  }

  func connect() async throws {
    disconnectedFired.withLock { $0 = false }
    preservation.withLock { $0.attachFailurePreserve = defaultPreservePhysicalOnFailure }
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
    let bound = await transport.makeSessionTransport(deviceID: deviceID, binding: sessionBinding)
    boundTransport.withLock { $0 = bound }
    try await bound.connect()
    await transport.refreshDataStream(sessionBinding: sessionBinding)
    let stream = await bound.receivedData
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
    sessionBinding.revoke()
    boundTransport.withLock { $0 = nil }
    receiveTask.withLock { old in
      old?.cancel()
      old = nil
    }
    let preservePhysical = preservation.withLock { $0.shouldPreservePhysical }
    if !preservePhysical {
      await transport.cancelPendingEstablishment(sessionBinding: sessionBinding)
    }
    await transport.cancelUnsubmittedWrites(sessionBinding: sessionBinding)
    if !preservePhysical {
      await transport.disconnect(sessionBinding: sessionBinding)
    }
  }

  func cancelUnsubmittedWrites() async {
    await transport.cancelUnsubmittedWrites(sessionBinding: sessionBinding)
  }

  func writeFrame(_ bytes: Data) async -> WriteOutcome {
    guard sessionBinding.isActive else {
      return .linkRejectedBeforeSubmit
    }

    let submitted = Mutex(false)
    let activeTransport = boundTransport.withLock { $0 }
      ?? SessionBoundTransport(transport: transport, binding: sessionBinding)
    do {
      if !(transport is iOSBLETransport) {
        guard await activeTransport.isConnected else {
          return .linkRejectedBeforeSubmit
        }
      }
      if await activeTransport.supportsWriteWithoutResponse {
        try await activeTransport.sendWithoutResponse(bytes) {
          submitted.withLock { $0 = true }
        }
      } else {
        try await activeTransport.send(bytes) {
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
      return sessionBinding.isActive ? .cancelledBeforeSubmit : .linkRejectedBeforeSubmit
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
      sessionBinding.revoke()
      let reason: AppleRustEngineBridge.LinkDropReason = switch error {
      case .authenticationFailed?, .pairingFailed?:
        .bondLost
      default:
        .connectionLost
      }
      notifyDropOnce(reason)

    case .remoteLinkLost:
      // Pre-transition timestamp notice; the terminal .autoReconnecting or .disconnected follows immediately.
      sessionBinding.revoke()

    case .autoReconnecting:
      sessionBinding.revoke()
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
  let sessionBinding: SessionTransportBinding
  private let onSocketDisconnected: (@Sendable (Error?, CFAbsoluteTime) -> Void)?
  private let listenerBox = Mutex<RustMeshLinkListener?>(nil)
  private let receiveTask = Mutex<Task<Void, Never>?>(nil)
  private let disconnectedFired = Mutex(false)

  init(
    transport: any WiFiMeshTransport,
    host: String,
    port: UInt16,
    sessionBinding: SessionTransportBinding = SessionTransportBinding(),
    onSocketDisconnected: (@Sendable (Error?, CFAbsoluteTime) -> Void)? = nil
  ) {
    self.transport = transport
    self.host = host
    self.port = port
    self.sessionBinding = sessionBinding
    self.onSocketDisconnected = onSocketDisconnected
  }

  var isBindingActive: Bool {
    sessionBinding.isActive
  }

  var isConnected: Bool {
    get async {
      guard sessionBinding.isActive else { return false }
      return await transport.isConnected
    }
  }

  func setListener(_ listener: RustMeshLinkListener?) {
    listenerBox.withLock { $0 = listener }
  }

  func connect() async throws {
    disconnectedFired.withLock { $0 = false }
    try sessionBinding.beginOperation()
    defer { sessionBinding.endOperation() }
    await transport.setConnectionInfo(host: host, port: port)
    let forwardedDisconnect = onSocketDisconnected
    await transport.setDisconnectionHandler { [weak self] error, eventTime in
      self?.sessionBinding.revoke()
      self?.notifyDropOnce()
      forwardedDisconnect?(error, eventTime)
    }
    try await transport.connect(sessionBinding: sessionBinding)
    try sessionBinding.checkActive()
    let stream = await transport.receivedData(sessionBinding: sessionBinding)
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
    sessionBinding.revoke()
    receiveTask.withLock { old in
      old?.cancel()
      old = nil
    }
    if let concrete = transport as? WiFiTransport {
      await concrete.clearDisconnectionHandler()
    }
    await transport.disconnect(sessionBinding: sessionBinding)
  }

  func writeFrame(_ bytes: Data) async -> WriteOutcome {
    guard (try? encodeOutboundFrame(payload: bytes)) != nil else {
      return .linkRejectedBeforeSubmit
    }
    do {
      try sessionBinding.beginOperation()
    } catch {
      return .linkRejectedBeforeSubmit
    }
    defer { sessionBinding.endOperation() }
    let submitted = Mutex(false)
    do {
      if let concrete = transport as? WiFiTransport {
        try await concrete.send(bytes, sessionBinding: sessionBinding) {
          submitted.withLock { $0 = true }
        }
      } else {
        guard await transport.isConnected else {
          return .linkRejectedBeforeSubmit
        }
        try await transport.send(bytes, sessionBinding: sessionBinding) {
          submitted.withLock { $0 = true }
        }
      }
      return .acked
    } catch is CancellationError {
      if submitted.withLock({ $0 }) {
        return .failedAfterPossibleSubmit
      }
      return sessionBinding.isActive ? .cancelledBeforeSubmit : .linkRejectedBeforeSubmit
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

private final class GenerationLatch: Sendable {
  private enum State {
    case pending([CheckedContinuation<UInt64?, Never>])
    case completed(UInt64)
    case cancelled
  }

  private let state = Mutex<State>(.pending([]))

  var valueOrNil: UInt64? {
    state.withLock { current in
      if case let .completed(generation) = current {
        return generation
      }
      return nil
    }
  }

  func complete(_ generation: UInt64) {
    let waiters = state.withLock { current -> [CheckedContinuation<UInt64?, Never>] in
      guard case let .pending(waiters) = current else { return [] }
      current = .completed(generation)
      return waiters
    }
    for waiter in waiters {
      waiter.resume(returning: generation)
    }
  }

  func cancel() {
    let waiters = state.withLock { current -> [CheckedContinuation<UInt64?, Never>] in
      guard case let .pending(waiters) = current else { return [] }
      current = .cancelled
      return waiters
    }
    for waiter in waiters {
      waiter.resume(returning: nil)
    }
  }

  func awaitValue() async -> UInt64? {
    await withCheckedContinuation { continuation in
      let immediate = state.withLock { current -> (resolved: Bool, value: UInt64?) in
        switch current {
        case var .pending(waiters):
          waiters.append(continuation)
          current = .pending(waiters)
          return (false, nil)
        case let .completed(generation):
          return (true, generation)
        case .cancelled:
          return (true, nil)
        }
      }
      if immediate.resolved {
        continuation.resume(returning: immediate.value)
      }
    }
  }
}

private final class ActiveLink: Sendable {
  private enum Phase: Sendable {
    case attaching
    case attached
    case aborted
  }

  private struct State: Sendable {
    var phase: Phase = .attaching
    var abortedDropReason: AppleRustEngineBridge.LinkDropReason?
    var disconnectedReported = false
  }

  let link: any RustMeshLink
  let generationLatch = GenerationLatch()
  private let state = Mutex(State())

  init(link: any RustMeshLink) {
    self.link = link
  }

  var generationOrNil: UInt64? {
    generationLatch.valueOrNil
  }

  var isAttaching: Bool {
    state.withLock { $0.phase == .attaching }
  }

  var isAttached: Bool {
    state.withLock { $0.phase == .attached }
  }

  var abortedDropReason: AppleRustEngineBridge.LinkDropReason? {
    state.withLock { $0.abortedDropReason }
  }

  func abortIfAttaching(reason: AppleRustEngineBridge.LinkDropReason?) -> Bool {
    state.withLock { current in
      guard current.phase == .attaching else { return false }
      if current.abortedDropReason == nil {
        current.abortedDropReason = reason
      }
      current.phase = .aborted
      return true
    }
  }

  func transitionAttachingToAttached() -> Bool {
    state.withLock { current in
      guard current.phase == .attaching else { return false }
      current.phase = .attached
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
