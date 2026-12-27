import Foundation
internal import MC1FFIBindings
import os
import Synchronization

public extension UUID {
  private static let ffiByteCount = 16

  var ffiBytes: Data {
    withUnsafeBytes(of: uuid) { Data($0) }
  }

  init?(ffiBytes: Data) {
    guard ffiBytes.count == Self.ffiByteCount else { return nil }
    var raw: uuid_t = (0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    _ = withUnsafeMutableBytes(of: &raw) { destination in
      ffiBytes.copyBytes(to: destination)
    }
    self.init(uuid: raw)
  }
}

public protocol RustBridgeClock: Sendable {
  func monotonicMilliseconds() -> UInt64
  func unixSeconds() -> UInt32
  func sleep(milliseconds: UInt64) async throws
}

public struct SystemRustBridgeClock: RustBridgeClock, Sendable {
  private static let origin = ContinuousClock.now
  private static let millisecondsPerSecond: UInt64 = 1000
  private static let attosecondsPerMillisecond: Int64 = 1_000_000_000_000_000

  public init() {}

  public func monotonicMilliseconds() -> UInt64 {
    let elapsed = ContinuousClock.now - Self.origin
    let (seconds, attoseconds) = elapsed.components
    guard seconds >= 0 else { return 0 }
    let wholeSecondsMs = UInt64(seconds) * Self.millisecondsPerSecond
    let subsecondMs = UInt64(max(0, attoseconds) / Self.attosecondsPerMillisecond)
    return wholeSecondsMs + subsecondMs
  }

  public func unixSeconds() -> UInt32 {
    let epoch = Int64(Date().timeIntervalSince1970)
    return UInt32(clamping: max(0, epoch))
  }

  public func sleep(milliseconds: UInt64) async throws {
    let clampedMs = Int64(clamping: max(1, milliseconds))
    try await ContinuousClock().sleep(for: .milliseconds(clampedMs))
  }
}

extension EngineConnectionState {
  var generationOrNil: UInt64? {
    switch self {
    case let .disconnected(generation):
      generation
    case let .handshaking(generation):
      generation
    case let .syncing(generation, _):
      generation
    case let .ready(generation, _, _, _):
      generation
    }
  }

  var radioIDOrNil: UUID? {
    switch self {
    case let .syncing(_, radioId), let .ready(_, _, radioId, _):
      UUID(ffiBytes: radioId)
    case .disconnected, .handshaking:
      nil
    }
  }

  var asConnectionPhase: RustRuntimeHost.ConnectionPhase {
    switch self {
    case let .disconnected(generation):
      .disconnected(generation: generation)
    case let .handshaking(generation):
      .handshaking(generation: generation)
    case let .syncing(generation, radioId):
      .syncing(generation: generation, radioID: UUID(ffiBytes: radioId) ?? UUID())
    case let .ready(generation, deviceId, radioId, publicKey):
      .ready(
        generation: generation,
        deviceID: UUID(ffiBytes: deviceId) ?? UUID(),
        radioID: UUID(ffiBytes: radioId) ?? UUID(),
        publicKey: publicKey
      )
    }
  }
}

public enum RustRuntimeError: Error, CustomStringConvertible, Sendable, Equatable {
  case deviceLocked
  case diskFull
  case unsupportedSchemaVersion(found: Int32, maxSupported: Int32)
  case backgroundDrainTimeout(activeReaders: UInt32)
  case closed
  case storageFailed(String)

  public var description: String {
    switch self {
    case .deviceLocked:
      "Device storage is locked."
    case .diskFull:
      "Not enough storage space available."
    case let .unsupportedSchemaVersion(found, maxSupported):
      "Unsupported database schema version \(found) (max supported \(maxSupported))."
    case let .backgroundDrainTimeout(activeReaders):
      "Background work timed out with \(activeReaders) active readers."
    case .closed:
      "Storage runtime is closed."
    case let .storageFailed(detail):
      detail
    }
  }
}

public final class RustRuntimeHost: Sendable {
  public static let rootDirectoryName = "mc1-rust"
  public static let dbSubdirectoryName = "db"
  public static let stagingSubdirectoryName = "staging"
  public static let sqliteFilePrefix = "mc1.sqlite"
  public static let readPoolConcurrency = 2
  public static let serialPoolConcurrency = 1
  public static let rxLogBufferCapacity = 256
  public static let defaultBackgroundCheckpointTimeoutMs: UInt32 = 500

  private static let loggingInitialized: Void = {
    initLogging()
  }()

  public struct Paths: Sendable, Equatable {
    public let rootDirectory: URL
    public let dbDirectory: URL
    public let stagingDirectory: URL

    public init(rootDirectory: URL) {
      self.rootDirectory = rootDirectory
      dbDirectory = rootDirectory.appendingPathComponent(RustRuntimeHost.dbSubdirectoryName, isDirectory: true)
      stagingDirectory = rootDirectory.appendingPathComponent(RustRuntimeHost.stagingSubdirectoryName, isDirectory: true)
    }
  }

  public struct DirtyScope: OptionSet, Sendable, Hashable {
    public let rawValue: UInt8

    public init(rawValue: UInt8) {
      self.rawValue = rawValue
    }

    public static let messages = DirtyScope(rawValue: 1 << 0)
    public static let contacts = DirtyScope(rawValue: 1 << 1)
    public static let channels = DirtyScope(rawValue: 1 << 2)
    public static let rooms = DirtyScope(rawValue: 1 << 3)
    public static let watchlist = DirtyScope(rawValue: 1 << 4)
    public static let devices = DirtyScope(rawValue: 1 << 5)
    public static let rxLog = DirtyScope(rawValue: 1 << 6)
    public static let settings = DirtyScope(rawValue: 1 << 7)
  }

  public struct DirtyScopeEpochs: Sendable, Equatable, Hashable {
    public let messages: UInt64
    public let contacts: UInt64
    public let channels: UInt64
    public let rooms: UInt64
    public let watchlist: UInt64
    public let devices: UInt64
    public let rxLog: UInt64
    public let settings: UInt64

    public init(
      messages: UInt64 = 0,
      contacts: UInt64 = 0,
      channels: UInt64 = 0,
      rooms: UInt64 = 0,
      watchlist: UInt64 = 0,
      devices: UInt64 = 0,
      rxLog: UInt64 = 0,
      settings: UInt64 = 0
    ) {
      self.messages = messages
      self.contacts = contacts
      self.channels = channels
      self.rooms = rooms
      self.watchlist = watchlist
      self.devices = devices
      self.rxLog = rxLog
      self.settings = settings
    }

    public func bumping(_ scopesBits: UInt8) -> DirtyScopeEpochs {
      let scopes = DirtyScope(rawValue: scopesBits)
      return DirtyScopeEpochs(
        messages: scopes.contains(.messages) ? messages &+ 1 : messages,
        contacts: scopes.contains(.contacts) ? contacts &+ 1 : contacts,
        channels: scopes.contains(.channels) ? channels &+ 1 : channels,
        rooms: scopes.contains(.rooms) ? rooms &+ 1 : rooms,
        watchlist: scopes.contains(.watchlist) ? watchlist &+ 1 : watchlist,
        devices: scopes.contains(.devices) ? devices &+ 1 : devices,
        rxLog: scopes.contains(.rxLog) ? rxLog &+ 1 : rxLog,
        settings: scopes.contains(.settings) ? settings &+ 1 : settings
      )
    }
  }

  public struct BackgroundCheckpointSummary: Sendable, Equatable {
    public let busy: Int64
    public let logFrames: Int64
    public let checkpointedFrames: Int64

    public init(busy: Int64, logFrames: Int64, checkpointedFrames: Int64) {
      self.busy = busy
      self.logFrames = logFrames
      self.checkpointedFrames = checkpointedFrames
    }
  }

  public struct BackgroundWorkToken: Sendable {
    private let id: UInt64
    let ffiCancelToken: FfiCancelToken
    private let onFinish: @Sendable (UInt64) -> Void

    init(id: UInt64, ffiCancelToken: FfiCancelToken, onFinish: @escaping @Sendable (UInt64) -> Void) {
      self.id = id
      self.ffiCancelToken = ffiCancelToken
      self.onFinish = onFinish
    }

    public var isCancelled: Bool {
      ffiCancelToken.isCancelled()
    }

    public func cancel() {
      ffiCancelToken.cancel()
    }

    public func finish() {
      onFinish(id)
    }
  }

  public enum ConnectionPhase: Sendable, Equatable {
    case disconnected(generation: UInt64?)
    case handshaking(generation: UInt64)
    case syncing(generation: UInt64, radioID: UUID)
    case ready(generation: UInt64, deviceID: UUID, radioID: UUID, publicKey: Data)

    var activeGeneration: UInt64? {
      switch self {
      case .disconnected:
        nil
      case let .handshaking(generation),
           let .syncing(generation, _),
           let .ready(generation, _, _, _):
        generation
      }
    }
  }

  public enum ActiveSyncStage: Sendable, Equatable {
    case idle
    case contactsAndChannels
    case pollingMessages
  }

  public enum WatchlistPhase: Sendable, Equatable {
    case checkingStatus
    case loggingInDirect
    case fetchingStatus
    case fetchingFirmware
    case fetchingTelemetry
  }

  public enum WatchlistPartialMissing: Sendable, Equatable {
    case battery
    case firmware
  }

  public enum WatchlistTargetOutcome: Sendable, Equatable {
    case succeeded
    case partial(WatchlistPartialMissing)
    case failed(RustWatchlistFailure.Kind)
    case cancelled
  }

  public enum WatchlistEvent: Sendable, Equatable {
    case refreshStarted(radioID: UUID, total: Int)
    case phaseChanged(radioID: UUID, contactID: UUID, phase: WatchlistPhase)
    case targetCompleted(radioID: UUID, contactID: UUID, outcome: WatchlistTargetOutcome, completed: Int, total: Int)
    case failuresUpdated(radioID: UUID, failures: [RustWatchlistFailure])
    case refreshFinished(radioID: UUID, cancelled: Bool, completed: Int, total: Int)
  }

  struct TransportSinkToken: Equatable, Sendable {
    let id: UInt64
  }

  typealias TransportBatchHandler = @Sendable ([TransportDirective], FfiDeadlineUpdate) -> Void

  public let paths: Paths
  let runtime: Mc1Runtime
  let secretStore: KeychainFfiSecretStore
  public let clock: any RustBridgeClock

  private let logger = PersistentLogger(subsystem: "com.mc1", category: "RustRuntimeHost")
  /// Cap concurrent reads at 2 lanes so UI queries leave headroom inside mc1-store's 4-slot RO pool.
  private let readExecutor = BoundedDispatchExecutor(
    label: "com.mc1.rust.read",
    maxConcurrency: RustRuntimeHost.readPoolConcurrency,
    qos: .userInitiated
  )
  /// Keep writes and session actions off the reader pool so FfiSecretStore callbacks cannot deadlock.
  private let writeExecutor = BoundedDispatchExecutor(
    label: "com.mc1.rust.write",
    maxConcurrency: RustRuntimeHost.serialPoolConcurrency,
    qos: .userInitiated
  )
  private let backupExecutor = BoundedDispatchExecutor(
    label: "com.mc1.rust.backup",
    maxConcurrency: RustRuntimeHost.serialPoolConcurrency,
    qos: .userInitiated
  )
  private let lifecycleQueue = DispatchQueue(
    label: "com.mc1.rust.lifecycle",
    qos: .userInitiated,
    attributes: .concurrent
  )
  private let protectedDataQueue = DispatchQueue(
    label: "com.mc1.rust.protected-data",
    qos: .userInitiated
  )

  private let transportRelay: TransportRelay
  private let pushEventHub: StreamBroadcastHub<PushEvent>
  private let rxLogHub: StreamBroadcastHub<RxLogEntryDto>
  private let connectionStateHub: ReplayStreamHub<EngineConnectionState>
  private let dirtyEpochHub: ReplayStreamHub<DirtyScopeEpochs>
  private let backgroundRegistry = BackgroundWorkRegistry()
  private let closedFlag = Mutex(false)
  private let traceTagCounter = Mutex<UInt32>(1)

  private init(
    paths: Paths,
    runtime: Mc1Runtime,
    secretStore: KeychainFfiSecretStore,
    clock: any RustBridgeClock,
    transportRelay: TransportRelay,
    pushEventHub: StreamBroadcastHub<PushEvent>,
    rxLogHub: StreamBroadcastHub<RxLogEntryDto>,
    connectionStateHub: ReplayStreamHub<EngineConnectionState>,
    dirtyEpochHub: ReplayStreamHub<DirtyScopeEpochs>
  ) {
    self.paths = paths
    self.runtime = runtime
    self.secretStore = secretStore
    self.clock = clock
    self.transportRelay = transportRelay
    self.pushEventHub = pushEventHub
    self.rxLogHub = rxLogHub
    self.connectionStateHub = connectionStateHub
    self.dirtyEpochHub = dirtyEpochHub
  }

  deinit {
    shutdown()
  }

  public static func defaultRootDirectory(fileManager: FileManager = .default) throws -> URL {
    let appSupport = try fileManager.url(
      for: .applicationSupportDirectory,
      in: .userDomainMask,
      appropriateFor: nil,
      create: true
    )
    return appSupport.appendingPathComponent(rootDirectoryName, isDirectory: true)
  }

  public static func configureStorageDirectories(
    rootDirectory: URL,
    fileManager: FileManager = .default
  ) throws -> Paths {
    let paths = Paths(rootDirectory: rootDirectory)
    for directory in [paths.rootDirectory, paths.dbDirectory, paths.stagingDirectory] {
      try fileManager.createDirectory(
        at: directory,
        withIntermediateDirectories: true,
        attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication]
      )
      try applyProtectionAndBackupExclusion(to: directory, fileManager: fileManager)
    }

    try protectSQLiteFiles(in: paths.dbDirectory, fileManager: fileManager)
    return paths
  }

  private static func protectSQLiteFiles(
    in dbDirectory: URL,
    fileManager: FileManager
  ) throws {
    let dbEntries = try fileManager.contentsOfDirectory(
      at: dbDirectory,
      includingPropertiesForKeys: nil,
      options: []
    )
    for entry in dbEntries where entry.lastPathComponent.hasPrefix(sqliteFilePrefix) {
      try applyProtectionAndBackupExclusion(to: entry, fileManager: fileManager)
    }
  }

  private static func applyProtectionAndBackupExclusion(
    to url: URL,
    fileManager: FileManager
  ) throws {
    try fileManager.setAttributes(
      [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
      ofItemAtPath: url.path
    )
    var resourceValues = URLResourceValues()
    resourceValues.isExcludedFromBackup = true
    var mutableURL = url
    try mutableURL.setResourceValues(resourceValues)
  }

  public static func openDefault(
    isProtectedDataAvailable: Bool,
    clock: any RustBridgeClock = SystemRustBridgeClock(),
    fileManager: FileManager = .default
  ) throws -> RustRuntimeHost {
    let root = try defaultRootDirectory(fileManager: fileManager)
    return try open(
      rootDirectory: root,
      isProtectedDataAvailable: isProtectedDataAvailable,
      clock: clock,
      keychainClient: .live,
      fileManager: fileManager
    )
  }

  public static func open(
    rootDirectory: URL,
    isProtectedDataAvailable: Bool = true,
    clock: any RustBridgeClock = SystemRustBridgeClock(),
    fileManager: FileManager = .default
  ) throws -> RustRuntimeHost {
    try open(
      rootDirectory: rootDirectory,
      isProtectedDataAvailable: isProtectedDataAvailable,
      clock: clock,
      keychainClient: .live,
      fileManager: fileManager
    )
  }

  static func open(
    rootDirectory: URL,
    isProtectedDataAvailable: Bool = true,
    clock: any RustBridgeClock = SystemRustBridgeClock(),
    keychainClient: KeychainService.Client,
    fileManager: FileManager = .default
  ) throws -> RustRuntimeHost {
    _ = loggingInitialized
    let paths = try configureStorageDirectories(rootDirectory: rootDirectory, fileManager: fileManager)
    let transportRelay = TransportRelay()
    let pushEventHub = StreamBroadcastHub<PushEvent>(bufferingPolicy: .unbounded)
    let rxLogHub = StreamBroadcastHub<RxLogEntryDto>(
      bufferingPolicy: .bufferingNewest(rxLogBufferCapacity)
    )
    let connectionStateHub = ReplayStreamHub<EngineConnectionState>(
      initial: .disconnected(generation: nil),
      bufferingPolicy: .unbounded
    )
    let dirtyEpochHub = ReplayStreamHub<DirtyScopeEpochs>(
      initial: DirtyScopeEpochs(),
      bufferingPolicy: .bufferingNewest(1)
    )
    let observer = EventObserver(
      transportRelay: transportRelay,
      pushEventHub: pushEventHub,
      rxLogHub: rxLogHub,
      connectionStateHub: connectionStateHub,
      dirtyEpochHub: dirtyEpochHub
    )
    let secretStore = KeychainFfiSecretStore(client: keychainClient)
    let runtime: Mc1Runtime
    do {
      runtime = try Mc1Runtime.open(
        dbDir: paths.dbDirectory.path,
        stagingDir: paths.stagingDirectory.path,
        observer: observer,
        secretStore: secretStore,
        initialDeviceLocked: !isProtectedDataAvailable
      )
    } catch {
      throw RustErrorBridge.mapRuntimeError(error)
    }
    try? protectSQLiteFiles(in: paths.dbDirectory, fileManager: fileManager)
    return RustRuntimeHost(
      paths: paths,
      runtime: runtime,
      secretStore: secretStore,
      clock: clock,
      transportRelay: transportRelay,
      pushEventHub: pushEventHub,
      rxLogHub: rxLogHub,
      connectionStateHub: connectionStateHub,
      dirtyEpochHub: dirtyEpochHub
    )
  }

  public var isClosed: Bool {
    closedFlag.withLock { $0 }
  }

  public var dirtyEpochs: DirtyScopeEpochs {
    dirtyEpochHub.current
  }

  public var connectionPhase: ConnectionPhase {
    connectionStateHub.current.asConnectionPhase
  }

  var connectionState: EngineConnectionState {
    connectionStateHub.current
  }

  public func dirtyEpochUpdates() -> AsyncStream<DirtyScopeEpochs> {
    dirtyEpochHub.makeStream()
  }

  public func connectionPhaseUpdates() -> AsyncStream<ConnectionPhase> {
    let rawStream = connectionStateHub.makeStream()
    return AsyncStream { continuation in
      let forwardingTask = Task {
        for await state in rawStream {
          continuation.yield(state.asConnectionPhase)
        }
        continuation.finish()
      }
      continuation.onTermination = { _ in
        forwardingTask.cancel()
      }
    }
  }

  func connectionStates() -> AsyncStream<EngineConnectionState> {
    connectionStateHub.makeStream()
  }

  func setConnectionStateObserver(_ observer: (@Sendable (EngineConnectionState) -> Void)?) {
    connectionStateHub.setTransitionObserver(observer)
  }

  func pushEvents() -> AsyncStream<PushEvent> {
    pushEventHub.makeStream()
  }

  func pushEventsWithSyncStage(for radioID: UUID? = nil) -> (ActiveSyncStage, AsyncStream<PushEvent>) {
    pushEventHub.makeStreamWithSyncStage(for: radioID)
  }

  func resetSyncStageAfterCancelledErase(for radioID: UUID) {
    pushEventHub.resetSyncStageIfPolling(for: radioID)
  }

  public func watchlistEvents() -> AsyncStream<WatchlistEvent> {
    let rawStream = pushEventHub.makeStream()
    return AsyncStream { continuation in
      let forwardingTask = Task {
        for await event in rawStream {
          if let mapped = Self.mapWatchlistEvent(event) {
            continuation.yield(mapped)
          }
        }
        continuation.finish()
      }
      continuation.onTermination = { _ in
        forwardingTask.cancel()
      }
    }
  }

  func rxLogEntries() -> AsyncStream<RxLogEntryDto> {
    rxLogHub.makeStream()
  }

  @discardableResult
  func attachTransportSink(_ handler: @escaping TransportBatchHandler) -> TransportSinkToken {
    transportRelay.attach(handler)
  }

  func detachTransportSink(_ token: TransportSinkToken) {
    transportRelay.detach(token)
  }

  public func nextTraceTag() -> UInt32 {
    traceTagCounter.withLock { current in
      let tag = current
      current &+= 1
      if current == 0 {
        current = 1
      }
      return tag
    }
  }

  func currentClock() -> EngineClock {
    EngineClock(monotonic: clock.monotonicMilliseconds(), unix: clock.unixSeconds())
  }

  private static func runWithCancelToken<T>(
    _ token: FfiCancelToken,
    operation: (FfiCancelToken) async throws -> T
  ) async throws -> T {
    if Task.isCancelled {
      token.cancel()
      throw CancellationError()
    }
    do {
      return try await withTaskCancellationHandler {
        if Task.isCancelled {
          token.cancel()
          throw CancellationError()
        }
        return try await operation(token)
      } onCancel: {
        token.cancel()
      }
    } catch FfiError.Cancelled, FfiError.Op(error: .cancelled) {
      throw CancellationError()
    }
  }

  static func withCancelToken<T>(
    _ operation: (FfiCancelToken) async throws -> T
  ) async throws -> T {
    try await runWithCancelToken(FfiCancelToken(), operation: operation)
  }

  func withCancelToken<T>(
    _ operation: (FfiCancelToken) async throws -> T
  ) async throws -> T {
    try await Self.withCancelToken(operation)
  }

  func withBackgroundCancelToken<T>(
    _ operation: (FfiCancelToken) async throws -> T
  ) async throws -> T {
    let work = beginBackgroundWork()
    defer { work.finish() }
    return try await Self.runWithCancelToken(work.ffiCancelToken, operation: operation)
  }

  func runRead<T: Sendable>(
    _ body: @escaping @Sendable (Mc1Runtime) throws -> T
  ) async throws -> T {
    try checkOpen()
    return try await readExecutor.run { [self] in
      try withOpenRuntime(body)
    }
  }

  func runCancellableRead<T: Sendable>(
    _ body: @escaping @Sendable (Mc1Runtime, FfiCancelToken) throws -> T
  ) async throws -> T {
    try await withCancelToken { token in
      try await readExecutor.run { [self] in
        if token.isCancelled() {
          throw CancellationError()
        }
        return try withOpenRuntime { runtime in
          try body(runtime, token)
        }
      }
    }
  }

  func runWrite<T: Sendable>(
    _ body: @escaping @Sendable (Mc1Runtime) throws -> T
  ) async throws -> T {
    try checkOpen()
    return try await writeExecutor.run { [self] in
      try withOpenRuntime(body)
    }
  }

  func runCancellableBackup<T: Sendable>(
    _ body: @escaping @Sendable (Mc1Runtime, FfiCancelToken) throws -> T
  ) async throws -> T {
    try await withBackgroundCancelToken { token in
      try await backupExecutor.run { [self] in
        if token.isCancelled() {
          throw CancellationError()
        }
        return try withOpenRuntime { runtime in
          try body(runtime, token)
        }
      }
    }
  }

  func runAsyncOp<T: Sendable>(
    _ body: @Sendable (Mc1Runtime, EngineClock) async throws -> T
  ) async throws -> T {
    try checkOpen()
    do {
      return try await body(runtime, currentClock())
    } catch FfiError.Closed {
      if isClosed {
        throw CancellationError()
      }
      throw FfiError.Closed
    }
  }

  func runCancellableAsyncOp<T: Sendable>(
    _ body: @Sendable (Mc1Runtime, EngineClock, FfiCancelToken) async throws -> T
  ) async throws -> T {
    try await withCancelToken { token in
      try await runAsyncOp { runtime, engineClock in
        try await body(runtime, engineClock, token)
      }
    }
  }

  func runRemoteAsyncOp<T: Sendable>(
    _ body: @Sendable (Mc1Runtime, EngineClock, FfiCancelToken) async throws -> T
  ) async throws -> T {
    let admittedGeneration = connectionPhase.activeGeneration
    do {
      return try await runCancellableAsyncOp(body)
    } catch {
      let mapped = RustErrorBridge.mapRemoteNodeError(error)
      // EventObserver updates connectionStateHub synchronously before OpFuture delivery,
      // so a changed generation proves disconnect/switchover aborted an admitted op mid-flight.
      if let admittedGeneration,
         case RemoteNodeError.notConnected = mapped,
         connectionPhase.activeGeneration != admittedGeneration {
        throw CancellationError()
      }
      throw mapped
    }
  }

  func applyMutation(_ mutation: FfiStoreMutation) async throws {
    let mono = clock.monotonicMilliseconds()
    let unix = clock.unixSeconds()
    try await runWrite { runtime in
      try runtime.applyMutation(mutation: mutation, monotonicMs: mono, unixSecs: unix)
    }
  }

  func dispatch(_ action: FfiSessionAction) async throws {
    try await runWrite { [self] runtime in
      try runtime.dispatchSessionAction(action: action, clock: currentClock())
    }
  }

  public func handleDeviceLocked() async {
    guard !isClosed else { return }
    let mono = clock.monotonicMilliseconds()
    let unix = clock.unixSeconds()
    await withCheckedContinuation { continuation in
      protectedDataQueue.async { [self] in
        performDeviceLocked(monotonicMs: mono, unixSecs: unix)
        continuation.resume()
      }
    }
  }

  public func enqueueDeviceLockedNotification() {
    guard !isClosed else { return }
    let mono = clock.monotonicMilliseconds()
    let unix = clock.unixSeconds()
    protectedDataQueue.async { [self] in
      performDeviceLocked(monotonicMs: mono, unixSecs: unix)
    }
  }

  public func notifyProtectedDataAvailable() async {
    guard !isClosed else { return }
    await withCheckedContinuation { continuation in
      protectedDataQueue.async { [self] in
        performProtectedDataAvailable()
        continuation.resume()
      }
    }
  }

  public func enqueueProtectedDataAvailableNotification() {
    guard !isClosed else { return }
    protectedDataQueue.async { [self] in
      performProtectedDataAvailable()
    }
  }

  private func performDeviceLocked(monotonicMs: UInt64, unixSecs: UInt32) {
    guard !isClosed else { return }
    do {
      try runtime.handleDeviceLocked(monotonicMs: monotonicMs, unixSecs: unixSecs)
    } catch FfiError.Closed {
    } catch {
      logger.warning("handleDeviceLocked failed: \(RustErrorBridge.describeError(error))")
    }
  }

  private func performProtectedDataAvailable() {
    guard !isClosed else { return }
    runtime.notifyProtectedDataAvailable()
  }

  public func appWillEnterForeground(
    utcOffsetSeconds: Int32? = Int32(TimeZone.current.secondsFromGMT())
  ) async {
    do {
      try await runWrite { [self] runtime in
        try runtime.appWillEnterForeground(utcOffsetSecs: utcOffsetSeconds, clock: currentClock())
      }
    } catch FfiError.Closed, FfiError.DeviceLocked {
    } catch {
      logger.warning("appWillEnterForeground failed: \(RustErrorBridge.describeError(error))")
    }
  }

  public func prepareForBackground(
    timeoutMilliseconds: UInt32 = RustRuntimeHost.defaultBackgroundCheckpointTimeoutMs
  ) async throws -> BackgroundCheckpointSummary {
    do {
      try checkOpen()
      let mono = clock.monotonicMilliseconds()
      let unix = clock.unixSeconds()
      let report = try await runThrowingOnLifecycleQueue { [self] in
        try withOpenRuntime { runtime in
          try runtime.prepareForBackground(
            timeoutMs: timeoutMilliseconds,
            monotonicMs: mono,
            unixSecs: unix
          )
        }
      }
      return BackgroundCheckpointSummary(
        busy: report.busy,
        logFrames: report.logFrames,
        checkpointedFrames: report.checkpointedFrames
      )
    } catch {
      throw RustErrorBridge.mapRuntimeError(error)
    }
  }

  public func beginBackgroundWork() -> BackgroundWorkToken {
    let ffiToken = FfiCancelToken()
    if isClosed {
      ffiToken.cancel()
    }
    let id = backgroundRegistry.register(ffiToken)
    return BackgroundWorkToken(id: id, ffiCancelToken: ffiToken) { [backgroundRegistry] finishedID in
      backgroundRegistry.unregister(finishedID)
    }
  }

  public func cancelBackgroundWork() {
    backgroundRegistry.cancelAll()
    guard !isClosed else { return }
    do {
      try runtime.cancelBackgroundWork()
    } catch FfiError.Closed {
    } catch {
      logger.warning("cancelBackgroundWork failed: \(RustErrorBridge.describeError(error))")
    }
  }

  public func cancelBackgroundWorkAndWait() async {
    backgroundRegistry.cancelAll()
    guard !isClosed else { return }
    await runOnLifecycleQueue { [self] in
      guard !isClosed else { return }
      do {
        try runtime.cancelBackgroundWork()
      } catch FfiError.Closed {
      } catch {
        logger.warning("cancelBackgroundWork failed: \(RustErrorBridge.describeError(error))")
      }
    }
  }

  public static func diagnosticsLogSnapshot() -> [String] {
    MC1FFIBindings.diagnosticsLogSnapshot()
  }

  public func clearDiagnosticsLogRing() {
    guard !isClosed else { return }
    runtime.clearDiagnosticsLogRing()
  }

  public func shutdown() {
    let wasOpen = closedFlag.withLock { closed -> Bool in
      guard !closed else { return false }
      closed = true
      return true
    }
    guard wasOpen else { return }
    backgroundRegistry.cancelAll()
    connectionStateHub.close(finalValue: .disconnected(generation: nil))
    transportRelay.close()
    pushEventHub.close()
    rxLogHub.close()
    dirtyEpochHub.close()
    runtime.shutdown()
  }

  private func checkOpen() throws {
    if isClosed {
      throw FfiError.Closed
    }
  }

  private func withOpenRuntime<T>(_ body: (Mc1Runtime) throws -> T) throws -> T {
    try checkOpen()
    return try body(runtime)
  }

  private func runOnLifecycleQueue(_ work: @escaping @Sendable () -> Void) async {
    await withCheckedContinuation { continuation in
      lifecycleQueue.async {
        work()
        continuation.resume()
      }
    }
  }

  private func runThrowingOnLifecycleQueue<T: Sendable>(
    _ work: @escaping @Sendable () throws -> T
  ) async throws -> T {
    try await withCheckedThrowingContinuation { continuation in
      lifecycleQueue.async {
        do {
          try continuation.resume(returning: work())
        } catch {
          continuation.resume(throwing: error)
        }
      }
    }
  }

  private static func mapWatchlistEvent(_ event: PushEvent) -> WatchlistEvent? {
    switch event {
    case let .watchlistRefreshStarted(rawRadioID, total):
      guard let radioID = UUID(ffiBytes: rawRadioID) else { return nil }
      return .refreshStarted(radioID: radioID, total: Int(total))
    case let .watchlistPhaseChanged(rawRadioID, rawContactID, ffiPhase):
      guard let radioID = UUID(ffiBytes: rawRadioID),
            let contactID = UUID(ffiBytes: rawContactID) else { return nil }
      let phase: WatchlistPhase = switch ffiPhase {
      case .checkingStatus: .checkingStatus
      case .loggingInDirect: .loggingInDirect
      case .fetchingStatus: .fetchingStatus
      case .fetchingFirmware: .fetchingFirmware
      case .fetchingTelemetry: .fetchingTelemetry
      }
      return .phaseChanged(radioID: radioID, contactID: contactID, phase: phase)
    case let .watchlistTargetCompleted(rawRadioID, rawContactID, ffiOutcome, completed, total):
      guard let radioID = UUID(ffiBytes: rawRadioID),
            let contactID = UUID(ffiBytes: rawContactID) else { return nil }
      let outcome: WatchlistTargetOutcome = switch ffiOutcome {
      case .succeeded:
        .succeeded
      case let .partial(missing):
        switch missing {
        case .battery: .partial(.battery)
        case .firmware: .partial(.firmware)
        }
      case let .failed(kind):
        switch kind {
        case .noReply: .failed(.noReply)
        case .deviceLocked: .failed(.deviceLocked)
        case .other: .failed(.other)
        }
      case .cancelled:
        .cancelled
      }
      return .targetCompleted(
        radioID: radioID,
        contactID: contactID,
        outcome: outcome,
        completed: Int(completed),
        total: Int(total)
      )
    case let .watchlistFailuresUpdated(rawRadioID, entries):
      guard let radioID = UUID(ffiBytes: rawRadioID) else { return nil }
      return .failuresUpdated(radioID: radioID, failures: entries.compactMap(RustWatchlistFailure.init(ffi:)))
    case let .watchlistRefreshFinished(rawRadioID, cancelled, completed, total):
      guard let radioID = UUID(ffiBytes: rawRadioID) else { return nil }
      return .refreshFinished(radioID: radioID, cancelled: cancelled, completed: Int(completed), total: Int(total))
    default:
      return nil
    }
  }
}

private final class BoundedDispatchExecutor: Sendable {
  private static let compactionThreshold = 32

  private struct State: Sendable {
    var activeCount = 0
    var pending: [@Sendable () -> Void] = []
    var headIndex = 0
  }

  private let queue: DispatchQueue
  private let maxConcurrency: Int
  private let state = Mutex(State())

  init(label: String, maxConcurrency: Int, qos: DispatchQoS) {
    self.maxConcurrency = max(1, maxConcurrency)
    if self.maxConcurrency > 1 {
      queue = DispatchQueue(label: label, qos: qos, attributes: .concurrent)
    } else {
      queue = DispatchQueue(label: label, qos: qos)
    }
  }

  func run<T: Sendable>(_ work: @escaping @Sendable () throws -> T) async throws -> T {
    try await withCheckedThrowingContinuation { continuation in
      enqueue {
        do {
          try continuation.resume(returning: work())
        } catch {
          continuation.resume(throwing: error)
        }
      }
    }
  }

  private func enqueue(_ job: @escaping @Sendable () -> Void) {
    let shouldSpawnWorker = state.withLock { state -> Bool in
      state.pending.append(job)
      guard state.activeCount < maxConcurrency else { return false }
      state.activeCount += 1
      return true
    }
    if shouldSpawnWorker {
      queue.async { [self] in
        drainLoop()
      }
    }
  }

  private func drainLoop() {
    while true {
      let nextJob = state.withLock { state -> (@Sendable () -> Void)? in
        guard state.headIndex < state.pending.count else {
          state.pending.removeAll(keepingCapacity: true)
          state.headIndex = 0
          state.activeCount -= 1
          return nil
        }
        let job = state.pending[state.headIndex]
        state.headIndex += 1
        if state.headIndex >= Self.compactionThreshold,
           state.headIndex * 2 >= state.pending.count {
          state.pending.removeFirst(state.headIndex)
          state.headIndex = 0
        }
        return job
      }
      guard let nextJob else { return }
      nextJob()
    }
  }
}

private final class BackgroundWorkRegistry: Sendable {
  private struct State: Sendable {
    var nextID: UInt64 = 1
    var tokens: [UInt64: FfiCancelToken] = [:]
  }

  private let state = Mutex(State())

  func register(_ token: FfiCancelToken) -> UInt64 {
    state.withLock { state in
      let id = state.nextID
      state.nextID &+= 1
      state.tokens[id] = token
      return id
    }
  }

  func unregister(_ id: UInt64) {
    _ = state.withLock { $0.tokens.removeValue(forKey: id) }
  }

  func cancelAll() {
    let active = state.withLock { state -> [FfiCancelToken] in
      let values = Array(state.tokens.values)
      state.tokens.removeAll()
      return values
    }
    for token in active {
      token.cancel()
    }
  }
}

private final class TransportRelay: Sendable {
  private struct BufferedBatch: Sendable {
    let directives: [TransportDirective]
    let deadlineUpdate: FfiDeadlineUpdate
  }

  private struct State: Sendable {
    var nextTokenID: UInt64 = 1
    var activeSink: (token: RustRuntimeHost.TransportSinkToken, handler: RustRuntimeHost.TransportBatchHandler)?
    var pending: [BufferedBatch] = []
    var closed = false
  }

  private let state = Mutex(State())

  func attach(_ handler: @escaping RustRuntimeHost.TransportBatchHandler) -> RustRuntimeHost.TransportSinkToken {
    let (token, buffered) = state.withLock { state -> (RustRuntimeHost.TransportSinkToken, [BufferedBatch]) in
      let token = RustRuntimeHost.TransportSinkToken(id: state.nextTokenID)
      state.nextTokenID &+= 1
      guard !state.closed else { return (token, []) }
      state.activeSink = (token, handler)
      let buffered = state.pending
      state.pending.removeAll()
      return (token, buffered)
    }
    for batch in buffered {
      handler(batch.directives, batch.deadlineUpdate)
    }
    return token
  }

  func detach(_ token: RustRuntimeHost.TransportSinkToken) {
    state.withLock { state in
      if state.activeSink?.token == token {
        state.activeSink = nil
      }
    }
  }

  func dispatch(directives: [TransportDirective], deadlineUpdate: FfiDeadlineUpdate) {
    if directives.isEmpty, case .unchanged = deadlineUpdate {
      return
    }
    let handler = state.withLock { state -> RustRuntimeHost.TransportBatchHandler? in
      guard !state.closed else { return nil }
      if let active = state.activeSink {
        return active.handler
      }
      state.pending.append(BufferedBatch(directives: directives, deadlineUpdate: deadlineUpdate))
      return nil
    }
    handler?(directives, deadlineUpdate)
  }

  func close() {
    state.withLock { state in
      state.closed = true
      state.activeSink = nil
      state.pending.removeAll()
    }
  }
}

final class StreamBroadcastHub<Element: Sendable>: Sendable {
  private struct State: Sendable {
    var nextID: UInt64 = 1
    var continuations: [UInt64: AsyncStream<Element>.Continuation] = [:]
    var activeSyncStage: RustRuntimeHost.ActiveSyncStage = .idle
    var activeSyncRadioID: UUID?
    var closed = false
  }

  private let bufferingPolicy: AsyncStream<Element>.Continuation.BufferingPolicy
  private let state = Mutex(State())

  init(bufferingPolicy: AsyncStream<Element>.Continuation.BufferingPolicy) {
    self.bufferingPolicy = bufferingPolicy
  }

  deinit {
    close()
  }

  func makeStream() -> AsyncStream<Element> {
    AsyncStream(Element.self, bufferingPolicy: bufferingPolicy) { continuation in
      let registeredID = state.withLock { current -> UInt64? in
        guard !current.closed else { return nil }
        let id = current.nextID
        current.nextID &+= 1
        current.continuations[id] = continuation
        return id
      }
      guard let registeredID else {
        continuation.finish()
        return
      }
      continuation.onTermination = { [weak self] _ in
        _ = self?.state.withLock { $0.continuations.removeValue(forKey: registeredID) }
      }
    }
  }

  func makeStreamWithSyncStage(for radioID: UUID? = nil) -> (RustRuntimeHost.ActiveSyncStage, AsyncStream<Element>) {
    let (stream, continuation) = AsyncStream.makeStream(of: Element.self, bufferingPolicy: bufferingPolicy)
    let (initialStage, registeredID) = state.withLock { current -> (RustRuntimeHost.ActiveSyncStage, UInt64?) in
      guard !current.closed else { return (.idle, nil) }
      let stage: RustRuntimeHost.ActiveSyncStage = if let radioID,
                                                      let syncRadioID = current.activeSyncRadioID,
                                                      syncRadioID != radioID {
        .idle
      } else {
        current.activeSyncStage
      }
      let id = current.nextID
      current.nextID &+= 1
      current.continuations[id] = continuation
      return (stage, id)
    }
    guard let registeredID else {
      continuation.finish()
      return (initialStage, stream)
    }
    continuation.onTermination = { [weak self] _ in
      _ = self?.state.withLock { $0.continuations.removeValue(forKey: registeredID) }
    }
    return (initialStage, stream)
  }

  func snapshotTargets(advancingSyncEvents events: [PushEvent], initialRadioID: UUID?) -> [UInt64] {
    state.withLock { current in
      guard !current.closed else { return [] }
      var activeRadioID = initialRadioID
      for event in events {
        switch event {
        case let .connectionStateChanged(connectionState):
          activeRadioID = connectionState.radioIDOrNil
          switch connectionState {
          case .ready, .disconnected, .handshaking:
            current.activeSyncStage = .idle
            current.activeSyncRadioID = nil
          case .syncing:
            break
          }
        case .syncActivityStarted:
          current.activeSyncStage = .contactsAndChannels
          current.activeSyncRadioID = activeRadioID
        case .syncActivityEnded:
          if current.activeSyncStage == .contactsAndChannels {
            current.activeSyncStage = .pollingMessages
          }
        case .syncCompleted, .syncExhausted, .radioEraseDeferred:
          current.activeSyncStage = .idle
          current.activeSyncRadioID = nil
        default:
          break
        }
      }
      return current.continuations.isEmpty ? [] : Array(current.continuations.keys)
    }
  }

  func resetSyncStageIfPolling(for radioID: UUID) {
    state.withLock { current in
      guard !current.closed,
            current.activeSyncStage == .pollingMessages,
            current.activeSyncRadioID == nil || current.activeSyncRadioID == radioID else { return }
      current.activeSyncStage = .idle
      current.activeSyncRadioID = nil
    }
  }

  func publish(_ elements: [Element], to targetIDs: [UInt64]) {
    guard !targetIDs.isEmpty, !elements.isEmpty else { return }
    let continuations = state.withLock { current -> [AsyncStream<Element>.Continuation] in
      guard !current.closed else { return [] }
      return targetIDs.compactMap { current.continuations[$0] }
    }
    for continuation in continuations {
      for element in elements {
        continuation.yield(element)
      }
    }
  }

  @discardableResult
  func publish(_ element: Element) -> Bool {
    let continuations = state.withLock { current -> [AsyncStream<Element>.Continuation] in
      guard !current.closed, !current.continuations.isEmpty else { return [] }
      return Array(current.continuations.values)
    }
    var didDropOldest = false
    for continuation in continuations {
      if case .dropped = continuation.yield(element) {
        didDropOldest = true
      }
    }
    return didDropOldest
  }

  func close() {
    let active = state.withLock { current -> [AsyncStream<Element>.Continuation] in
      guard !current.closed else { return [] }
      current.closed = true
      current.activeSyncStage = .idle
      current.activeSyncRadioID = nil
      let all = Array(current.continuations.values)
      current.continuations.removeAll()
      return all
    }
    for continuation in active {
      continuation.finish()
    }
  }
}

final class ReplayStreamHub<Element: Sendable>: Sendable {
  private struct State: Sendable {
    var current: Element
    var nextID: UInt64 = 1
    var continuations: [UInt64: AsyncStream<Element>.Continuation] = [:]
    var transitionObserver: (@Sendable (Element) -> Void)?
    var closed = false
  }

  private let bufferingPolicy: AsyncStream<Element>.Continuation.BufferingPolicy
  private let state: Mutex<State>

  init(initial: Element, bufferingPolicy: AsyncStream<Element>.Continuation.BufferingPolicy) {
    self.bufferingPolicy = bufferingPolicy
    state = Mutex(State(current: initial))
  }

  deinit {
    close()
  }

  var current: Element {
    state.withLock { $0.current }
  }

  func setTransitionObserver(_ observer: (@Sendable (Element) -> Void)?) {
    state.withLock { $0.transitionObserver = observer }
  }

  func makeStream() -> AsyncStream<Element> {
    AsyncStream(Element.self, bufferingPolicy: bufferingPolicy) { continuation in
      let registeredID = state.withLock { current -> UInt64? in
        continuation.yield(current.current)
        guard !current.closed else { return nil }
        let id = current.nextID
        current.nextID &+= 1
        current.continuations[id] = continuation
        return id
      }
      guard let registeredID else {
        continuation.finish()
        return
      }
      continuation.onTermination = { [weak self] _ in
        _ = self?.state.withLock { $0.continuations.removeValue(forKey: registeredID) }
      }
    }
  }

  func update(_ newValue: Element) {
    let (continuations, observer) = state.withLock { current -> ([AsyncStream<Element>.Continuation], (@Sendable (Element) -> Void)?) in
      guard !current.closed else { return ([], nil) }
      current.current = newValue
      return (Array(current.continuations.values), current.transitionObserver)
    }
    observer?(newValue)
    for continuation in continuations {
      continuation.yield(newValue)
    }
  }

  func mutate(_ transform: (Element) -> Element?) {
    let snapshot = state.withLock { current -> (Element, [AsyncStream<Element>.Continuation])? in
      guard !current.closed, let next = transform(current.current) else { return nil }
      current.current = next
      return (next, Array(current.continuations.values))
    }
    guard let (next, continuations) = snapshot else { return }
    for continuation in continuations {
      continuation.yield(next)
    }
  }

  func close(finalValue: Element? = nil) {
    let active = state.withLock { current -> [AsyncStream<Element>.Continuation] in
      guard !current.closed else { return [] }
      current.closed = true
      if let finalValue {
        current.current = finalValue
      }
      current.transitionObserver = nil
      let all = Array(current.continuations.values)
      current.continuations.removeAll()
      return all
    }
    for continuation in active {
      if let finalValue {
        continuation.yield(finalValue)
      }
      continuation.finish()
    }
  }
}

private final class EventObserver: Mc1EventObserver, Sendable {
  private let transportRelay: TransportRelay
  private let pushEventHub: StreamBroadcastHub<PushEvent>
  private let rxLogHub: StreamBroadcastHub<RxLogEntryDto>
  private let connectionStateHub: ReplayStreamHub<EngineConnectionState>
  private let dirtyEpochHub: ReplayStreamHub<RustRuntimeHost.DirtyScopeEpochs>

  init(
    transportRelay: TransportRelay,
    pushEventHub: StreamBroadcastHub<PushEvent>,
    rxLogHub: StreamBroadcastHub<RxLogEntryDto>,
    connectionStateHub: ReplayStreamHub<EngineConnectionState>,
    dirtyEpochHub: ReplayStreamHub<RustRuntimeHost.DirtyScopeEpochs>
  ) {
    self.transportRelay = transportRelay
    self.pushEventHub = pushEventHub
    self.rxLogHub = rxLogHub
    self.connectionStateHub = connectionStateHub
    self.dirtyEpochHub = dirtyEpochHub
  }

  func onEvents(batch: FfiEventBatch) {
    transportRelay.dispatch(directives: batch.transportControl, deadlineUpdate: batch.deadlineUpdate)
    // Snapshot PushEvent subscribers before publishing connection-state or dirty-epoch transitions
    // so waiters woken by a transition never receive events from that same FfiEventBatch.
    let pushTargets = pushEventHub.snapshotTargets(
      advancingSyncEvents: batch.events,
      initialRadioID: connectionStateHub.current.radioIDOrNil
    )
    var dirtyBits = batch.dirtyScopesBits
    var nonRxEvents: [PushEvent] = []
    nonRxEvents.reserveCapacity(batch.events.count)
    var stateTransitions: [EngineConnectionState] = []

    for event in batch.events {
      if case let .connectionStateChanged(state) = event {
        stateTransitions.append(state)
      }
      if case let .rxLogEntryRecorded(entry) = event {
        if rxLogHub.publish(entry) {
          dirtyBits |= RustRuntimeHost.DirtyScope.rxLog.rawValue
        }
      } else {
        nonRxEvents.append(event)
      }
    }

    for state in stateTransitions {
      connectionStateHub.update(state)
    }
    if dirtyBits != 0 {
      dirtyEpochHub.mutate { current in
        let next = current.bumping(dirtyBits)
        return next != current ? next : nil
      }
    }
    if !nonRxEvents.isEmpty {
      pushEventHub.publish(nonRxEvents, to: pushTargets)
    }
  }
}
