import Foundation
internal import MC1FFIBindings
import Synchronization

private final class FloodRetryBridgeObserver: FfiFloodRetryObserver {
  private let callback: @Sendable () -> Void

  init(callback: @escaping @Sendable () -> Void) {
    self.callback = callback
  }

  func onRetryingViaFlood() {
    callback()
  }
}

private func makeRemoteTarget(
  publicKey: Data,
  priority: MeshRequestPriority
) -> FfiRemoteTarget {
  FfiRemoteTarget(
    publicKey: publicKey,
    isBackground: priority == .background,
    allowFloodFallback: true
  )
}

public actor RemoteNodeService {
  private static let prefixByteCount = 6
  private static let sensorListCommand = "sensor list"
  private static let sensorGetPrefix = "sensor get "
  private static let sensorValuePrefix = "> "
  private static let missingSensorValueResponse = "null"

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  private let auditLogger = CommandAuditLogger()
  private let eventHub = StreamBroadcastHub<RemoteNodeEvent>(bufferingPolicy: .unbounded)
  private var activeKeepAliveSessionID: UUID?

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil
  ) {
    self.host = host
    self.dataStore = dataStore ?? RustDataStore(host: host)
  }

  deinit {
    eventHub.close()
  }

  public nonisolated func events() -> AsyncStream<RemoteNodeEvent> {
    eventHub.makeStream()
  }

  nonisolated func publishSessionState(rawSessionID: Data, isConnected: Bool) {
    guard let sessionID = UUID(ffiBytes: rawSessionID) else { return }
    eventHub.publish(.sessionStateChanged(sessionID: sessionID, isConnected: isConnected))
  }

  public func stopEventMonitoring() async {
    eventHub.close()
  }

  public func hasPassword(forContact contact: ContactDTO) async -> Bool {
    await hasPassword(forNodeKey: contact.publicKey)
  }

  public func hasPassword(forNodeKey publicKey: Data) async -> Bool {
    guard !publicKey.isEmpty else { return false }
    return (try? host.secretStore.hasPassword(forNodeKey: publicKey)) ?? false
  }

  public func retrievePassword(forContact contact: ContactDTO) async -> String? {
    await retrievePassword(forNodeKey: contact.publicKey)
  }

  public func retrievePassword(forNodeKey publicKey: Data) async -> String? {
    guard !publicKey.isEmpty else { return nil }
    if case let .found(secretData) = host.secretStore.loadSecret(publicKey: publicKey) {
      return String(data: secretData, encoding: .utf8)
    }
    return nil
  }

  public func storePassword(_ password: String, forNodeKey publicKey: Data) async throws {
    guard !publicKey.isEmpty else { return }
    switch host.secretStore.saveSecret(publicKey: publicKey, secretUtf8: Data(password.utf8)) {
    case .ok:
      return
    case .deviceLocked:
      throw KeychainError.deviceLocked(.store)
    case let .ioError(message):
      throw RemoteNodeError.sendFailed(message)
    }
  }

  public func deletePassword(forContact contact: ContactDTO) async throws {
    try await deletePassword(forNodeKey: contact.publicKey)
  }

  public func deletePassword(forNodeKey publicKey: Data) async throws {
    guard !publicKey.isEmpty else { return }
    switch host.secretStore.deleteSecret(publicKey: publicKey) {
    case .ok:
      return
    case .deviceLocked:
      throw KeychainError.deviceLocked(.delete)
    case let .ioError(message):
      throw RemoteNodeError.sendFailed(message)
    }
  }

  public func loginContact(
    radioID: UUID,
    contact: ContactDTO,
    password: String? = nil,
    rememberPassword: Bool = false,
    requireAdmin: Bool = false,
    priority: MeshRequestPriority = .interactive,
    useFloodOverride: Bool = false,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> (sessionID: UUID, loginResult: LoginResult) {
    guard contact.radioID == radioID, host.connectionState.radioIDOrNil == radioID else {
      throw RemoteNodeError.notConnected
    }
    guard contact.publicKey.count == ProtocolLimits.publicKeySize else {
      throw RemoteNodeError.loginFailed(
        "Invalid public key length: expected \(ProtocolLimits.publicKeySize) bytes, got \(contact.publicKey.count)"
      )
    }
    guard let role = RemoteNodeRole(contactType: contact.type) else {
      throw RemoteNodeError.invalidResponse
    }
    let outcome = try await performNodeLogin(
      publicKey: contact.publicKey,
      role: role,
      name: contact.displayName,
      password: password,
      rememberPassword: rememberPassword,
      preserveStoredWhenNotRemembered: true,
      requireAdmin: requireAdmin,
      isBackground: priority == .background,
      useFloodOverride: useFloodOverride,
      onRetryingViaFlood: onRetryingViaFlood
    )
    let result = LoginResult(
      success: true,
      isAdmin: outcome.isAdmin,
      aclPermissions: outcome.aclPermissions,
      publicKeyPrefix: Data(contact.publicKey.prefix(Self.prefixByteCount)),
      firmwareLevel: outcome.firmwareLevel
    )
    return (outcome.sessionID, result)
  }

  public func connectSensor(
    radioID: UUID,
    contact: ContactDTO,
    password: String?,
    rememberPassword: Bool = true,
    requireAdmin: Bool = true,
    pathLength: UInt8 = 0,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> RemoteNodeSessionDTO {
    guard contact.radioID == radioID, host.connectionState.radioIDOrNil == radioID else {
      throw RemoteNodeError.notConnected
    }
    let source = Self.makePasswordSource(password: password, requireStoredWhenNil: true)
    let persistence: LoginPasswordPersistence = password != nil
      ? .storeOrDelete(remember: rememberPassword)
      : .preserveStored
    let outcome = try await Self.performLogin(
      host: host,
      target: .sensor(
        contactId: contact.id.ffiBytes,
        password: source,
        passwordPersistence: persistence,
        requireAdmin: requireAdmin,
        useFloodOverride: pathLength == ProtocolLimits.floodPathSentinel
      ),
      onRetryingViaFlood: onRetryingViaFlood
    )
    guard let session = try await dataStore.fetchRemoteNodeSession(id: outcome.sessionID) else {
      throw RemoteNodeError.sessionNotFound
    }
    return session
  }

  public func fetchSensorSettings(sessionID: UUID) async throws -> [SensorSetting] {
    let session = try await requireSensorAdmin(sessionID: sessionID)
    var settings: [SensorSetting] = []
    var keys: Set<String> = []
    var expectedTotal: UInt32?
    var offset: UInt32 = 0
    var visitedOffsets: Set<UInt32> = []

    while visitedOffsets.insert(offset).inserted {
      try Task.checkCancellation()
      let command = offset == 0 ? Self.sensorListCommand : "\(Self.sensorListCommand) \(offset)"
      let rawResponse = try await performRemoteCLI(
        radioID: session.radioID,
        target: .session(sessionId: sessionID.ffiBytes, acceptsAnyResponse: true),
        command: command,
        timeout: nil
      )
      let page: SensorSettingsPage
      do {
        page = try parseSensorSettingsPage(response: rawResponse, offset: offset)
      } catch {
        throw RustErrorBridge.mapRemoteNodeError(error)
      }
      guard expectedTotal == nil || expectedTotal == page.total else {
        throw RemoteNodeError.invalidResponse
      }
      expectedTotal = page.total
      for ffiSetting in page.settings {
        let setting = SensorSetting(ffi: ffiSetting)
        guard keys.insert(setting.key).inserted else {
          throw RemoteNodeError.invalidResponse
        }
        settings.append(setting)
      }
      guard let nextOffset = page.next, nextOffset > offset else {
        break
      }
      offset = nextOffset
    }
    return settings
  }

  public func setSensorSetting(
    sessionID: UUID,
    setting: SensorSetting,
    value: String
  ) async throws -> SensorSetting {
    let command = try setting.command(setting: value)
    let session = try await requireSensorAdmin(sessionID: sessionID)
    let target = FfiCliTarget.session(sessionId: sessionID.ffiBytes, acceptsAnyResponse: true)
    let response: String
    do {
      response = try await performRemoteCLI(
        radioID: session.radioID,
        target: target,
        command: command,
        timeout: nil
      )
    } catch RemoteNodeError.timeout, RemoteNodeError.sessionError {
      throw RemoteNodeError.sensorOutcomeUnknown
    }
    do {
      try validateSensorSettingReply(response: response)
    } catch {
      let mapped = RustErrorBridge.mapRemoteNodeError(error)
      if case RemoteNodeError.sensorSettingRejected = mapped {
        throw RemoteNodeError.sensorSettingRejected
      }
      throw RemoteNodeError.sensorOutcomeUnknown
    }
    do {
      let verified = try await performRemoteCLI(
        radioID: session.radioID,
        target: target,
        command: Self.sensorGetPrefix + setting.key,
        timeout: nil
      )
      guard try Self.parseSensorGetValue(verified) == value else {
        throw RemoteNodeError.sensorOutcomeUnknown
      }
      return SensorSetting(key: setting.key, value: value)
    } catch is CancellationError {
      throw CancellationError()
    } catch RemoteNodeError.cancelled {
      throw RemoteNodeError.cancelled
    } catch {
      throw RemoteNodeError.sensorOutcomeUnknown
    }
  }

  public func rebootSensor(sessionID: UUID) async throws {
    let session = try await requireSensorAdmin(sessionID: sessionID)
    _ = try await performRemoteCLI(
      radioID: session.radioID,
      target: .session(sessionId: sessionID.ffiBytes, acceptsAnyResponse: true),
      command: "reboot",
      timeout: nil
    )
  }

  public func requireSensorAdmin(sessionID: UUID) async throws -> RemoteNodeSessionDTO {
    try Task.checkCancellation()
    let session = try await requireActiveSession(sessionID)
    guard session.role == .sensor else {
      throw RemoteNodeError.sessionNotFound
    }
    try Task.checkCancellation()
    guard session.isConnected else {
      throw RemoteNodeError.notConnected
    }
    guard session.permissionLevel == .admin else {
      throw RemoteNodeError.permissionDenied
    }
    return session
  }

  public func sendCLICommand(
    sessionID: UUID,
    command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout,
    expectedRadioID: UUID? = nil
  ) async throws -> String {
    let session = try await requireActiveSession(sessionID, expectedRadioID: expectedRadioID)
    return try await performRemoteCLI(
      radioID: session.radioID,
      target: .session(sessionId: sessionID.ffiBytes, acceptsAnyResponse: false),
      command: command,
      timeout: timeout
    )
  }

  public func sendRawCLICommand(
    sessionID: UUID,
    command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout,
    expectedRadioID: UUID? = nil
  ) async throws -> String {
    let session = try await requireActiveSession(sessionID, expectedRadioID: expectedRadioID)
    return try await performRemoteCLI(
      radioID: session.radioID,
      target: .session(sessionId: sessionID.ffiBytes, acceptsAnyResponse: true),
      command: command,
      timeout: timeout
    )
  }

  public func sendContactCLICommand(
    contactID: UUID,
    publicKey: Data? = nil,
    command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout
  ) async throws -> String {
    guard let contact = try await dataStore.fetchContact(id: contactID) else {
      throw RemoteNodeError.contactNotFound
    }
    try requireActiveRadio(contact.radioID)
    if let publicKey {
      await auditLogger.logCLICommand(publicKey: publicKey, command: command, target: .contact)
    }
    return try await performRemoteCLI(
      radioID: contact.radioID,
      target: .contact(contactId: contactID.ffiBytes),
      command: command,
      timeout: timeout
    )
  }

  public func requestStatus(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive,
    expectedRadioID: UUID? = nil
  ) async throws -> MC1Services.StatusResponse {
    let session = try await requireActiveSession(sessionID, expectedRadioID: expectedRadioID)
    guard session.role != .sensor else { throw RemoteNodeError.invalidResponse }
    let contactType: ContactType = session.role == .roomServer ? .room : .repeater
    let target = CommandAuditLogger.target(for: session.role)
    await auditLogger.logStatusRequest(target: target, publicKey: session.publicKey)
    try requireActiveRadio(session.radioID)
    let ffiTarget = makeRemoteTarget(publicKey: session.publicKey, priority: priority)
    let ffiResponse = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.requestRemoteStatus(
        target: ffiTarget,
        contactTypeRaw: contactType.rawValue,
        clock: clock,
        cancel: cancel
      )
    }
    let response = MC1Services.StatusResponse(ffi: ffiResponse)
    await auditLogger.logStatusResponse(
      target: target,
      publicKey: session.publicKey,
      batteryMv: UInt16(clamping: response.battery),
      uptimeSec: response.uptime
    )
    return response
  }

  public func requestTelemetry(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive,
    expectedRadioID: UUID? = nil
  ) async throws -> MC1Services.TelemetryResponse {
    let session = try await requireActiveSession(sessionID, expectedRadioID: expectedRadioID)
    let target = CommandAuditLogger.target(for: session.role)
    await auditLogger.logTelemetryRequest(target: target, publicKey: session.publicKey)
    try requireActiveRadio(session.radioID)
    let ffiTarget = makeRemoteTarget(publicKey: session.publicKey, priority: priority)
    let decoded = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.requestRemoteTelemetry(target: ffiTarget, clock: clock, cancel: cancel)
    }
    await auditLogger.logTelemetryResponse(
      target: target,
      publicKey: session.publicKey,
      pointCount: decoded.points.count
    )
    return MC1Services.TelemetryResponse(ffi: decoded.raw)
  }

  public func requestOwnerInfo(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive,
    expectedRadioID: UUID? = nil
  ) async throws -> MC1Services.OwnerInfoResponse {
    let session = try await requireActiveSession(sessionID, expectedRadioID: expectedRadioID)
    guard session.role != .sensor else { throw RemoteNodeError.invalidResponse }
    let ffiTarget = makeRemoteTarget(publicKey: session.publicKey, priority: priority)
    let info = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.requestRemoteOwnerInfo(target: ffiTarget, clock: clock, cancel: cancel)
    }
    return MC1Services.OwnerInfoResponse(ffi: info)
  }

  public func logout(sessionID: UUID) async throws {
    do {
      try await host.dispatch(.logoutRemoteNode(sessionId: sessionID.ffiBytes))
    } catch {
      throw RustErrorBridge.mapRemoteNodeError(error)
    }
    eventHub.publish(.sessionStateChanged(sessionID: sessionID, isConnected: false))
  }

  public func disconnect(sessionID: UUID) async {
    try? await logout(sessionID: sessionID)
  }

  public func removeSession(id: UUID, publicKey _: Data) async throws {
    do {
      try await host.dispatch(.removeRemoteNodeSession(sessionId: id.ffiBytes))
    } catch {
      throw RustErrorBridge.mapRemoteNodeError(error)
    }
  }

  public func startSessionKeepAlive(sessionID: UUID, publicKey _: Data) async {
    guard let session = try? await dataStore.fetchRemoteNodeSession(id: sessionID),
          host.connectionState.radioIDOrNil == session.radioID else {
      return
    }
    activeKeepAliveSessionID = sessionID
    try? await host.dispatch(.setActiveRoomSession(sessionId: sessionID.ffiBytes))
  }

  public func stopSessionKeepAlive(sessionID: UUID) async {
    guard activeKeepAliveSessionID == sessionID else { return }
    activeKeepAliveSessionID = nil
    try? await host.dispatch(.setActiveRoomSession(sessionId: nil))
  }

  public func stopAllKeepAlives() async {
    activeKeepAliveSessionID = nil
    try? await host.dispatch(.setActiveRoomSession(sessionId: nil))
  }

  fileprivate func requireActiveSession(
    _ sessionID: UUID,
    expectedRadioID: UUID? = nil
  ) async throws -> RemoteNodeSessionDTO {
    guard let session = try await dataStore.fetchRemoteNodeSession(id: sessionID) else {
      throw RemoteNodeError.sessionNotFound
    }
    guard host.connectionState.radioIDOrNil == session.radioID,
          expectedRadioID == nil || expectedRadioID == session.radioID else {
      throw RemoteNodeError.notConnected
    }
    return session
  }

  fileprivate func performNodeLogin(
    publicKey: Data,
    role: RemoteNodeRole,
    name: String,
    password: String?,
    rememberPassword: Bool,
    preserveStoredWhenNotRemembered: Bool,
    requireAdmin: Bool,
    isBackground: Bool,
    useFloodOverride: Bool,
    onRetryingViaFlood: (@Sendable () -> Void)?
  ) async throws -> (sessionID: UUID, isAdmin: Bool, aclPermissions: UInt8, firmwareLevel: UInt8?) {
    let source = Self.makePasswordSource(password: password, requireStoredWhenNil: true)
    let persistence: LoginPasswordPersistence = if password == nil {
      .preserveStored
    } else if rememberPassword {
      .storeOrDelete(remember: true)
    } else if preserveStoredWhenNotRemembered {
      .preserveStored
    } else {
      .storeOrDelete(remember: false)
    }
    return try await Self.performLogin(
      host: host,
      target: .node(
        publicKey: publicKey,
        role: role.rawValue,
        name: name,
        password: source,
        passwordPersistence: persistence,
        requireAdmin: requireAdmin,
        isBackground: isBackground,
        useFloodOverride: useFloodOverride
      ),
      onRetryingViaFlood: onRetryingViaFlood
    )
  }

  fileprivate func requestNeighbours(
    sessionID: UUID,
    page: FfiNeighboursPage?,
    orderBy: UInt8,
    pubkeyPrefixLength: UInt8,
    priority: MeshRequestPriority,
    expectedRadioID: UUID? = nil
  ) async throws -> MC1Services.NeighboursResponse {
    let session = try await requireActiveSession(sessionID, expectedRadioID: expectedRadioID)
    let target = makeRemoteTarget(publicKey: session.publicKey, priority: priority)
    let result = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.requestRemoteNeighbours(
        target: target,
        page: page,
        orderBy: orderBy,
        pubkeyPrefixLength: pubkeyPrefixLength,
        clock: clock,
        cancel: cancel
      )
    }
    return MC1Services.NeighboursResponse(ffi: result)
  }

  fileprivate static func performLogin(
    host: RustRuntimeHost,
    target: FfiRemoteLoginTarget,
    onRetryingViaFlood: (@Sendable () -> Void)?
  ) async throws -> (sessionID: UUID, isAdmin: Bool, aclPermissions: UInt8, firmwareLevel: UInt8?) {
    let observer = onRetryingViaFlood.map(FloodRetryBridgeObserver.init)
    let outcome = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.loginRemote(
        target: target,
        onFloodRetry: observer,
        clock: clock,
        cancel: cancel
      )
    }
    guard let sessionID = UUID(ffiBytes: outcome.sessionId) else {
      throw RemoteNodeError.invalidResponse
    }
    return (sessionID, outcome.isAdmin, outcome.aclPermissions, outcome.firmwareLevel)
  }

  fileprivate static func makePasswordSource(
    password: String?,
    requireStoredWhenNil: Bool
  ) -> LoginPasswordSource {
    if let password {
      return .explicit(Data(password.utf8))
    }
    return requireStoredWhenNil ? .storedRequired : .storedOrEmpty
  }

  private func requireActiveRadio(_ radioID: UUID) throws {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw RemoteNodeError.notConnected
    }
  }

  private func performRemoteCLI(
    radioID: UUID,
    target: FfiCliTarget,
    command: String,
    timeout: Duration?
  ) async throws -> String {
    try requireActiveRadio(radioID)
    let timeoutMs = timeout.map(Self.durationToMilliseconds)
    return try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.sendRemoteCli(
        target: target,
        command: command,
        timeoutMs: timeoutMs,
        clock: clock,
        cancel: cancel
      )
    }
  }

  private static func parseSensorGetValue(_ response: String) throws -> String? {
    if response == missingSensorValueResponse {
      return nil
    }
    guard response.hasPrefix(sensorValuePrefix) else {
      throw RemoteNodeError.invalidResponse
    }
    return String(response.dropFirst(sensorValuePrefix.count))
  }

  private static func durationToMilliseconds(_ duration: Duration) -> UInt64 {
    let (seconds, attoseconds) = duration.components
    guard seconds >= 0 else { return 1 }
    let wholeMs = UInt64(seconds) * 1000
    let fracMs = UInt64(max(0, attoseconds) / 1_000_000_000_000_000)
    return max(1, wholeMs + fracMs)
  }
}

public actor RepeaterAdminService {
  public static let defaultPubkeyPrefixLength: UInt8 = 6

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let remoteNodeService: RemoteNodeService
  public let radioID: UUID

  private var telemetryResponseHandler: (@Sendable (TelemetryResponse) async -> Void)?
  private var statusResponseHandler: (@Sendable (StatusResponse) async -> Void)?
  private var neighboursResponseHandler: (@Sendable (NeighboursResponse) async -> Void)?
  private var cliResponseHandler: (@Sendable (ContactMessage, ContactDTO) async -> Void)?

  public init(
    host: RustRuntimeHost,
    remoteNodeService: RemoteNodeService,
    dataStore: RustDataStore? = nil,
    radioID: UUID
  ) {
    self.host = host
    self.dataStore = dataStore ?? RustDataStore(host: host)
    self.remoteNodeService = remoteNodeService
    self.radioID = radioID
  }

  public func stopEventMonitoring() async {
    clearHandlers()
  }

  public func connectAsAdmin(
    radioID: UUID,
    contact: ContactDTO,
    password: String?,
    rememberPassword: Bool = true,
    pathLength: UInt8 = 0,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> RemoteNodeSessionDTO {
    guard radioID == self.radioID,
          contact.radioID == radioID,
          host.connectionState.radioIDOrNil == radioID else {
      throw RemoteNodeError.notConnected
    }
    let outcome = try await remoteNodeService.performNodeLogin(
      publicKey: contact.publicKey,
      role: .repeater,
      name: contact.displayName,
      password: password,
      rememberPassword: rememberPassword,
      preserveStoredWhenNotRemembered: false,
      requireAdmin: true,
      isBackground: false,
      useFloodOverride: pathLength == ProtocolLimits.floodPathSentinel,
      onRetryingViaFlood: onRetryingViaFlood
    )
    guard let session = try await dataStore.fetchRemoteNodeSession(id: outcome.sessionID) else {
      throw RemoteNodeError.sessionNotFound
    }
    return session
  }

  public func disconnect(sessionID: UUID, publicKey _: Data) async throws {
    try await remoteNodeService.logout(sessionID: sessionID)
  }

  public func requestNeighbors(
    sessionID: UUID,
    count: UInt8 = 20,
    offset: UInt16 = 0,
    orderBy: NeighborSortOrder = .newestFirst,
    pubkeyPrefixLength: UInt8 = defaultPubkeyPrefixLength,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.NeighboursResponse {
    try await fetchNeighbors(
      sessionID: sessionID,
      page: FfiNeighboursPage(count: count, offset: offset),
      orderBy: orderBy,
      pubkeyPrefixLength: pubkeyPrefixLength,
      priority: priority
    )
  }

  public func fetchAllNeighbors(
    sessionID: UUID,
    orderBy: NeighborSortOrder = .newestFirst,
    pubkeyPrefixLength: UInt8 = defaultPubkeyPrefixLength,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.NeighboursResponse {
    try await fetchNeighbors(
      sessionID: sessionID,
      page: nil,
      orderBy: orderBy,
      pubkeyPrefixLength: pubkeyPrefixLength,
      priority: priority
    )
  }

  private func fetchNeighbors(
    sessionID: UUID,
    page: FfiNeighboursPage?,
    orderBy: NeighborSortOrder,
    pubkeyPrefixLength: UInt8,
    priority: MeshRequestPriority
  ) async throws -> MC1Services.NeighboursResponse {
    let response = try await remoteNodeService.requestNeighbours(
      sessionID: sessionID,
      page: page,
      orderBy: orderBy.rawValue,
      pubkeyPrefixLength: pubkeyPrefixLength,
      priority: priority,
      expectedRadioID: radioID
    )
    await neighboursResponseHandler?(response)
    return response
  }

  public func requestStatus(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.StatusResponse {
    let response = try await remoteNodeService.requestStatus(sessionID: sessionID, priority: priority, expectedRadioID: radioID)
    await statusResponseHandler?(response)
    return response
  }

  public func requestTelemetry(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.TelemetryResponse {
    let response = try await remoteNodeService.requestTelemetry(sessionID: sessionID, priority: priority, expectedRadioID: radioID)
    await telemetryResponseHandler?(response)
    return response
  }

  public func requestOwnerInfo(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.OwnerInfoResponse {
    try await remoteNodeService.requestOwnerInfo(sessionID: sessionID, priority: priority, expectedRadioID: radioID)
  }

  public func sendCommand(
    sessionID: UUID,
    command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout
  ) async throws -> String {
    try await remoteNodeService.sendCLICommand(sessionID: sessionID, command: command, timeout: timeout, expectedRadioID: radioID)
  }

  public func sendRawCommand(
    sessionID: UUID,
    command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout
  ) async throws -> String {
    try await remoteNodeService.sendRawCLICommand(sessionID: sessionID, command: command, timeout: timeout, expectedRadioID: radioID)
  }

  public func invokeStatusHandler(_ status: StatusResponse) async {
    await statusResponseHandler?(status)
  }

  public func invokeCLIHandler(_ message: ContactMessage, fromContact contact: ContactDTO) async {
    await cliResponseHandler?(message, contact)
  }

  public func setStatusHandler(_ handler: @escaping @Sendable (StatusResponse) async -> Void) {
    statusResponseHandler = handler
  }

  public func setNeighboursHandler(_ handler: @escaping @Sendable (NeighboursResponse) async -> Void) {
    neighboursResponseHandler = handler
  }

  public func setTelemetryHandler(_ handler: @escaping @Sendable (TelemetryResponse) async -> Void) {
    telemetryResponseHandler = handler
  }

  public func setCLIHandler(_ handler: @escaping @Sendable (ContactMessage, ContactDTO) async -> Void) {
    cliResponseHandler = handler
  }

  public func clearHandlers() {
    telemetryResponseHandler = nil
    statusResponseHandler = nil
    neighboursResponseHandler = nil
    cliResponseHandler = nil
  }

  public func clearStatusHandlers() {
    telemetryResponseHandler = nil
    statusResponseHandler = nil
    neighboursResponseHandler = nil
  }

  func handleInboundCLI(senderPrefix: Data, text: String) async {
    guard let handler = cliResponseHandler,
          let contact = try? await dataStore.fetchContact(radioID: radioID, publicKeyPrefix: senderPrefix),
          contact.type == .repeater else {
      return
    }
    let message = ContactMessage(
      senderPublicKeyPrefix: senderPrefix,
      pathLength: contact.outPathLength,
      textType: MeshTextType.cliData.rawValue,
      senderTimestamp: Date(),
      signature: nil,
      text: text,
      snr: nil
    )
    await handler(message, contact)
  }
}

public actor RoomAdminService {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let remoteNodeService: RemoteNodeService
  public let radioID: UUID

  private var telemetryResponseHandler: (@Sendable (TelemetryResponse) async -> Void)?
  private var statusResponseHandler: (@Sendable (StatusResponse) async -> Void)?
  private var cliResponseHandler: (@Sendable (ContactMessage, ContactDTO) async -> Void)?

  public init(
    host: RustRuntimeHost,
    remoteNodeService: RemoteNodeService,
    dataStore: RustDataStore? = nil,
    radioID: UUID
  ) {
    self.host = host
    self.dataStore = dataStore ?? RustDataStore(host: host)
    self.remoteNodeService = remoteNodeService
    self.radioID = radioID
  }

  public func stopEventMonitoring() async {
    clearHandlers()
  }

  public func requestStatus(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.StatusResponse {
    let response = try await remoteNodeService.requestStatus(sessionID: sessionID, priority: priority, expectedRadioID: radioID)
    await statusResponseHandler?(response)
    return response
  }

  public func requestTelemetry(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.TelemetryResponse {
    let response = try await remoteNodeService.requestTelemetry(sessionID: sessionID, priority: priority, expectedRadioID: radioID)
    await telemetryResponseHandler?(response)
    return response
  }

  public func sendCommand(
    sessionID: UUID,
    command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout
  ) async throws -> String {
    try await remoteNodeService.sendCLICommand(sessionID: sessionID, command: command, timeout: timeout, expectedRadioID: radioID)
  }

  public func sendRawCommand(
    sessionID: UUID,
    command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout
  ) async throws -> String {
    try await remoteNodeService.sendRawCLICommand(sessionID: sessionID, command: command, timeout: timeout, expectedRadioID: radioID)
  }

  public func invokeStatusHandler(_ status: StatusResponse) async {
    await statusResponseHandler?(status)
  }

  public func invokeCLIHandler(_ message: ContactMessage, fromContact contact: ContactDTO) async {
    await cliResponseHandler?(message, contact)
  }

  public func setStatusHandler(_ handler: @escaping @Sendable (StatusResponse) async -> Void) {
    statusResponseHandler = handler
  }

  public func setTelemetryHandler(_ handler: @escaping @Sendable (TelemetryResponse) async -> Void) {
    telemetryResponseHandler = handler
  }

  public func setCLIHandler(_ handler: @escaping @Sendable (ContactMessage, ContactDTO) async -> Void) {
    cliResponseHandler = handler
  }

  public func clearHandlers() {
    telemetryResponseHandler = nil
    statusResponseHandler = nil
    cliResponseHandler = nil
  }

  public func clearStatusHandlers() {
    telemetryResponseHandler = nil
    statusResponseHandler = nil
  }

  func handleInboundCLI(senderPrefix: Data, text: String) async {
    guard let handler = cliResponseHandler,
          let contact = try? await dataStore.fetchContact(radioID: radioID, publicKeyPrefix: senderPrefix),
          contact.type == .room else {
      return
    }
    let message = ContactMessage(
      senderPublicKeyPrefix: senderPrefix,
      pathLength: contact.outPathLength,
      textType: MeshTextType.cliData.rawValue,
      senderTimestamp: Date(),
      signature: nil,
      text: text,
      snr: nil
    )
    await handler(message, contact)
  }
}

public actor RoomServerService {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let radioID: UUID
  private let eventHub = StreamBroadcastHub<RoomServerEvent>(bufferingPolicy: .unbounded)

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    radioID: UUID
  ) {
    self.host = host
    self.dataStore = dataStore ?? RustDataStore(host: host)
    self.radioID = radioID
  }

  deinit {
    eventHub.close()
  }

  public nonisolated func events() -> AsyncStream<RoomServerEvent> {
    eventHub.makeStream()
  }

  nonisolated func publishMessageStatus(rawMessageID: Data, rawStatus: Int64) {
    guard let messageID = UUID(ffiBytes: rawMessageID),
          let status = MessageStatus(rawValue: Int(rawStatus)) else {
      return
    }
    eventHub.publish(.statusUpdated(messageID: messageID, status: status))
  }

  nonisolated func publishConnectionRecovered(rawSessionID: Data) {
    guard let sessionID = UUID(ffiBytes: rawSessionID) else { return }
    eventHub.publish(.connectionRecovered(sessionID: sessionID))
  }

  nonisolated func closeEvents() {
    eventHub.close()
  }

  public func joinRoom(
    radioID: UUID,
    contact: ContactDTO,
    password: String?,
    rememberPassword: Bool = true,
    pathLength: UInt8 = 0,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> RemoteNodeSessionDTO {
    guard radioID == self.radioID,
          contact.radioID == radioID,
          host.connectionState.radioIDOrNil == radioID else {
      throw RoomServerError.notConnected
    }
    let source = RemoteNodeService.makePasswordSource(password: password, requireStoredWhenNil: false)
    let persistence: LoginPasswordPersistence = password != nil
      ? .storeOrDelete(remember: rememberPassword)
      : .preserveStored
    let outcome = try await RemoteNodeService.performLogin(
      host: host,
      target: .joinRoom(
        contactId: contact.id.ffiBytes,
        password: source,
        passwordPersistence: persistence,
        useFloodOverride: pathLength == ProtocolLimits.floodPathSentinel
      ),
      onRetryingViaFlood: onRetryingViaFlood
    )
    guard let session = try await dataStore.fetchRemoteNodeSession(id: outcome.sessionID) else {
      throw RoomServerError.sessionNotFound
    }
    return session
  }

  public func reconnectRoom(
    sessionID: UUID,
    pathLength: UInt8 = 0,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> RemoteNodeSessionDTO {
    _ = try await requireActiveSession(sessionID)
    let outcome = try await RemoteNodeService.performLogin(
      host: host,
      target: .reconnectRoom(
        sessionId: sessionID.ffiBytes,
        useFloodOverride: pathLength == ProtocolLimits.floodPathSentinel
      ),
      onRetryingViaFlood: onRetryingViaFlood
    )
    guard let session = try await dataStore.fetchRemoteNodeSession(id: outcome.sessionID) else {
      throw RoomServerError.sessionNotFound
    }
    return session
  }

  public func leaveRoom(sessionID: UUID, publicKey _: Data) async throws {
    _ = try await requireActiveSession(sessionID)
    let rawID = sessionID.ffiBytes
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.leaveRoom(sessionId: rawID, clock: clock)
      }
    } catch {
      throw RustErrorBridge.mapRemoteNodeError(error)
    }
  }

  public func refreshMessages(for room: RemoteNodeSessionDTO) async throws {
    guard room.radioID == radioID, host.connectionState.radioIDOrNil == radioID else {
      throw RoomServerError.notConnected
    }
    let rawID = room.id.ffiBytes
    try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.refreshRoomMessages(
        sessionId: rawID,
        clock: clock,
        cancel: cancel
      )
    }
  }

  public func postMessage(sessionID: UUID, text: String) async throws -> RoomMessageDTO {
    _ = try await requireActiveSession(sessionID)
    let messageID = UUID()
    let rawSessionID = sessionID.ffiBytes
    let rawMessageID = messageID.ffiBytes
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.sendRoomMessage(
          sessionId: rawSessionID,
          messageId: rawMessageID,
          text: text,
          clock: clock
        )
      }
    } catch {
      throw RustErrorBridge.mapRemoteNodeError(error)
    }
    guard let saved = try await dataStore.fetchRoomMessage(id: messageID) else {
      throw RoomServerError.invalidResponse
    }
    return saved
  }

  public func retryMessage(id: UUID) async throws -> RoomMessageDTO {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw RoomServerError.notConnected
    }
    guard let message = try await dataStore.fetchRoomMessage(id: id) else {
      throw RoomServerError.invalidResponse
    }
    _ = try await requireActiveSession(message.sessionID)
    let rawMessageID = id.ffiBytes
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.retryRoomMessage(messageId: rawMessageID, clock: clock)
      }
    } catch {
      throw RustErrorBridge.mapRemoteNodeError(error)
    }
    guard let updated = try await dataStore.fetchRoomMessage(id: id) else {
      throw RoomServerError.invalidResponse
    }
    return updated
  }

  public func fetchMessages(
    sessionID: UUID,
    limit: Int? = nil,
    offset: Int? = nil
  ) async throws -> [RoomMessageDTO] {
    try await dataStore.fetchRoomMessages(
      radioID: radioID,
      sessionID: sessionID,
      limit: limit,
      offset: offset
    )
  }

  public func markAsRead(sessionID: UUID) async throws {
    try await dataStore.resetRoomUnreadCount(sessionID)
  }

  private func requireActiveSession(_ sessionID: UUID) async throws -> RemoteNodeSessionDTO {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw RoomServerError.notConnected
    }
    guard let session = try await dataStore.fetchRemoteNodeSession(id: sessionID) else {
      throw RoomServerError.sessionNotFound
    }
    guard session.radioID == radioID, host.connectionState.radioIDOrNil == radioID else {
      throw RoomServerError.notConnected
    }
    return session
  }
}

public actor BinaryProtocolService {
  public let host: RustRuntimeHost
  public let radioID: UUID?

  public init(host: RustRuntimeHost, radioID: UUID? = nil) {
    self.host = host
    self.radioID = radioID
  }

  private func requireActiveRadio() throws {
    guard let activeRadioID = host.connectionState.radioIDOrNil,
          radioID == nil || radioID == activeRadioID else {
      throw BinaryProtocolError.notConnected
    }
  }

  public func getSelfTelemetry() async throws -> MC1Services.TelemetryResponse {
    try requireActiveRadio()
    do {
      let decoded = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.getSelfTelemetry(clock: clock, cancel: cancel)
      }
      return MC1Services.TelemetryResponse(ffi: decoded.raw)
    } catch {
      throw RustErrorBridge.mapBinaryProtocolError(error)
    }
  }

  public func requestTelemetry(
    from publicKey: Data,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.TelemetryResponse {
    try requireActiveRadio()
    let target = makeRemoteTarget(publicKey: publicKey, priority: priority)
    do {
      let decoded = try await host.runRemoteAsyncOp { runtime, clock, cancel in
        try await runtime.requestRemoteTelemetry(
          target: target,
          clock: clock,
          cancel: cancel
        )
      }
      return MC1Services.TelemetryResponse(ffi: decoded.raw)
    } catch {
      throw RustErrorBridge.mapBinaryProtocolError(error)
    }
  }

  public func sendTrace(
    tag: UInt32? = nil,
    authCode: UInt32? = nil,
    flags: UInt8 = 0,
    path: Data? = nil
  ) async throws -> MC1Services.MessageSentInfo {
    try requireActiveRadio()
    let resolvedTag = tag ?? host.nextTraceTag()
    let resolvedAuth = authCode ?? 0
    let resolvedPath = path ?? Data()
    do {
      let sent = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.sendTrace(
          tag: resolvedTag,
          authCode: resolvedAuth,
          flags: flags,
          path: resolvedPath,
          clock: clock,
          cancel: cancel
        )
      }
      return MC1Services.MessageSentInfo(ffi: sent)
    } catch {
      throw RustErrorBridge.mapBinaryProtocolError(error)
    }
  }
}
