import Foundation
internal import MC1FFIBindings
import Synchronization

public actor RemoteNodeService {
  private static let prefixByteCount = 6

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let remoteNodeFacade: RustRemoteNodeFacade
  public let messageFacade: RustMessageFacade
  private let auditLogger = CommandAuditLogger()
  private let serviceLifetime = ReceiveScope.Lifetime()
  private let operationGate: RadioOperationGate
  private let eventHub = StreamBroadcastHub<RemoteNodeEvent>(bufferingPolicy: .unbounded)
  private var pushEventsTask: Task<Void, Never>?
  private var activeKeepAliveSessionID: UUID?

  init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    remoteNodeFacade: RustRemoteNodeFacade? = nil,
    messageFacade: RustMessageFacade? = nil,
    operationGate: RadioOperationGate
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    self.host = host
    self.dataStore = resolvedStore
    self.remoteNodeFacade = remoteNodeFacade ?? RustRemoteNodeFacade(host: host, dataStore: resolvedStore)
    self.messageFacade = messageFacade ?? RustMessageFacade(host: host, dataStore: resolvedStore)
    self.operationGate = operationGate.with(serviceLifetime: serviceLifetime)

    let pushStream = host.pushEvents()
    let hub = eventHub
    pushEventsTask = Task {
      for await event in pushStream {
        switch event {
        case let .remoteSessionUpdated(rawSessionID, isConnected, _):
          if let sessionID = UUID(ffiBytes: rawSessionID) {
            hub.publish(.sessionStateChanged(sessionID: sessionID, isConnected: isConnected))
          }
        case let .remoteSessionRemoved(rawSessionID):
          if let sessionID = UUID(ffiBytes: rawSessionID) {
            hub.publish(.sessionStateChanged(sessionID: sessionID, isConnected: false))
          }
        default:
          continue
        }
      }
    }
  }

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    remoteNodeFacade: RustRemoteNodeFacade? = nil,
    messageFacade: RustMessageFacade? = nil
  ) {
    self.init(
      host: host,
      dataStore: dataStore,
      remoteNodeFacade: remoteNodeFacade,
      messageFacade: messageFacade,
      operationGate: RadioOperationGate(host: host)
    )
  }

  deinit {
    pushEventsTask?.cancel()
    eventHub.close()
  }

  public nonisolated func events() -> AsyncStream<RemoteNodeEvent> {
    eventHub.makeStream()
  }

  public func stopEventMonitoring() async {
    serviceLifetime.retire()
    pushEventsTask?.cancel()
    pushEventsTask = nil
    eventHub.close()
  }

  public func hasPassword(forContact contact: ContactDTO) async -> Bool {
    await hasPassword(forNodeKey: contact.publicKey)
  }

  public func hasPassword(forNodeKey publicKey: Data) async -> Bool {
    (try? remoteNodeFacade.hasStoredPassword(publicKey: publicKey)) ?? false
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
    guard contact.radioID == radioID else {
      throw RemoteNodeError.notConnected
    }
    try operationGate.requireActive(radioID: radioID, throwing: RemoteNodeError.notConnected)
    guard contact.publicKey.count == ProtocolLimits.publicKeySize else {
      throw RemoteNodeError.loginFailed(
        "Invalid public key length: expected \(ProtocolLimits.publicKeySize) bytes, got \(contact.publicKey.count)"
      )
    }
    guard let role = RemoteNodeRole(contactType: contact.type) else {
      throw RemoteNodeError.invalidResponse
    }
    let outcome = try await remoteNodeFacade.loginNode(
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
    guard contact.radioID == radioID else {
      throw RemoteNodeError.notConnected
    }
    try operationGate.requireActive(radioID: radioID, throwing: RemoteNodeError.notConnected)
    let outcome = try await remoteNodeFacade.connectSensor(
      contactID: contact.id,
      password: password,
      rememberPassword: rememberPassword,
      requireAdmin: requireAdmin,
      useFloodOverride: pathLength == ProtocolLimits.floodPathSentinel,
      onRetryingViaFlood: onRetryingViaFlood
    )
    guard let session = try await dataStore.fetchRemoteNodeSession(id: outcome.sessionID) else {
      throw RemoteNodeError.sessionNotFound
    }
    return session
  }

  public func fetchSensorSettings(sessionID: UUID) async throws -> [SensorSetting] {
    try operationGate.requireActiveBound(throwing: RemoteNodeError.notConnected)
    let session = try await requireSensorAdmin(sessionID: sessionID)
    try operationGate.requireActive(radioID: session.radioID, throwing: RemoteNodeError.notConnected)
    return try await remoteNodeFacade.fetchSensorSettings(sessionID: sessionID)
  }

  public func setSensorSetting(
    sessionID: UUID,
    setting: SensorSetting,
    value: String
  ) async throws -> SensorSetting {
    _ = try setting.command(setting: value)
    try operationGate.requireActiveBound(throwing: RemoteNodeError.notConnected)
    let session = try await requireSensorAdmin(sessionID: sessionID)
    try operationGate.requireActive(radioID: session.radioID, throwing: RemoteNodeError.notConnected)
    return try await remoteNodeFacade.setSensorSetting(
      sessionID: sessionID,
      setting: setting,
      value: value
    )
  }

  public func rebootSensor(sessionID: UUID) async throws {
    try operationGate.requireActiveBound(throwing: RemoteNodeError.notConnected)
    let session = try await requireSensorAdmin(sessionID: sessionID)
    try operationGate.requireActive(radioID: session.radioID, throwing: RemoteNodeError.notConnected)
    try await remoteNodeFacade.rebootSensor(sessionID: sessionID)
  }

  public func requireSensorAdmin(sessionID: UUID) async throws -> RemoteNodeSessionDTO {
    try Task.checkCancellation()
    guard let session = try await dataStore.fetchRemoteNodeSession(id: sessionID),
          session.role == .sensor else {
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
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout
  ) async throws -> String {
    try operationGate.requireActiveBound(throwing: RemoteNodeError.notConnected)
    let session = try await requireSession(sessionID)
    try operationGate.requireActive(radioID: session.radioID, throwing: RemoteNodeError.notConnected)
    return try await remoteNodeFacade.sendRawCLICommand(
      sessionID: sessionID,
      command: command,
      acceptsAnyResponse: false,
      timeout: timeout
    )
  }

  public func sendRawCLICommand(
    sessionID: UUID,
    command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout
  ) async throws -> String {
    try operationGate.requireActiveBound(throwing: RemoteNodeError.notConnected)
    let session = try await requireSession(sessionID)
    try operationGate.requireActive(radioID: session.radioID, throwing: RemoteNodeError.notConnected)
    return try await remoteNodeFacade.sendRawCLICommand(
      sessionID: sessionID,
      command: command,
      acceptsAnyResponse: true,
      timeout: timeout
    )
  }

  public func sendContactCLICommand(
    contactID: UUID,
    publicKey: Data? = nil,
    command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout
  ) async throws -> String {
    try operationGate.requireActiveBound(throwing: RemoteNodeError.notConnected)
    guard let contact = try await dataStore.fetchContact(id: contactID) else {
      throw RemoteNodeError.contactNotFound
    }
    try operationGate.requireActive(radioID: contact.radioID, throwing: RemoteNodeError.notConnected)
    if let publicKey {
      await auditLogger.logCLICommand(publicKey: publicKey, command: command, target: .contact)
    }
    try operationGate.requireActive(radioID: contact.radioID, throwing: RemoteNodeError.notConnected)
    return try await remoteNodeFacade.sendContactCLICommand(
      contactID: contactID,
      command: command,
      timeout: timeout
    )
  }

  public func requestStatus(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.StatusResponse {
    try operationGate.requireActiveBound(throwing: RemoteNodeError.notConnected)
    let session = try await requireSession(sessionID)
    try operationGate.requireActive(radioID: session.radioID, throwing: RemoteNodeError.notConnected)
    guard session.role != .sensor else {
      throw RemoteNodeError.invalidResponse
    }
    let contactType: ContactType = session.role == .roomServer ? .room : .repeater
    let target = CommandAuditLogger.target(for: session.role)
    await auditLogger.logStatusRequest(target: target, publicKey: session.publicKey)
    try operationGate.requireActive(radioID: session.radioID, throwing: RemoteNodeError.notConnected)
    let response = try await remoteNodeFacade.requestStatus(
      publicKey: session.publicKey,
      contactTypeRaw: contactType.rawValue,
      isBackground: priority == .background
    )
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
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.TelemetryResponse {
    try operationGate.requireActiveBound(throwing: RemoteNodeError.notConnected)
    let session = try await requireSession(sessionID)
    try operationGate.requireActive(radioID: session.radioID, throwing: RemoteNodeError.notConnected)
    let target = CommandAuditLogger.target(for: session.role)
    await auditLogger.logTelemetryRequest(target: target, publicKey: session.publicKey)
    try operationGate.requireActive(radioID: session.radioID, throwing: RemoteNodeError.notConnected)
    let decoded = try await remoteNodeFacade.requestTelemetry(
      publicKey: session.publicKey,
      isBackground: priority == .background
    )
    await auditLogger.logTelemetryResponse(
      target: target,
      publicKey: session.publicKey,
      pointCount: decoded.dataPoints.count
    )
    return decoded.response
  }

  public func requestOwnerInfo(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.OwnerInfoResponse {
    try operationGate.requireActiveBound(throwing: RemoteNodeError.notConnected)
    let session = try await requireSession(sessionID)
    try operationGate.requireActive(radioID: session.radioID, throwing: RemoteNodeError.notConnected)
    guard session.role != .sensor else {
      throw RemoteNodeError.invalidResponse
    }
    return try await remoteNodeFacade.requestOwnerInfo(
      publicKey: session.publicKey,
      isBackground: priority == .background
    )
  }

  public func logout(sessionID: UUID) async throws {
    try operationGate.requireActiveBound(throwing: RemoteNodeError.notConnected)
    if let session = try await dataStore.fetchRemoteNodeSession(id: sessionID) {
      try operationGate.requireActive(radioID: session.radioID, throwing: RemoteNodeError.notConnected)
    } else {
      try operationGate.requireActiveBound(throwing: RemoteNodeError.notConnected)
    }
    try await remoteNodeFacade.logout(sessionID: sessionID)
    eventHub.publish(.sessionStateChanged(sessionID: sessionID, isConnected: false))
  }

  public func disconnect(sessionID: UUID) async {
    try? await logout(sessionID: sessionID)
  }

  public func removeSession(id: UUID, publicKey _: Data) async throws {
    try await remoteNodeFacade.removeSession(sessionID: id)
  }

  public func startSessionKeepAlive(sessionID: UUID, publicKey _: Data) async {
    guard let session = try? await dataStore.fetchRemoteNodeSession(id: sessionID),
          operationGate.isActive(for: session.radioID) else {
      return
    }
    activeKeepAliveSessionID = sessionID
    try? await messageFacade.setActiveRoomSession(sessionID: sessionID)
  }

  public func stopSessionKeepAlive(sessionID: UUID) async {
    guard activeKeepAliveSessionID == sessionID else { return }
    activeKeepAliveSessionID = nil
    try? await messageFacade.setActiveRoomSession(sessionID: nil)
  }

  public func stopAllKeepAlives() async {
    activeKeepAliveSessionID = nil
    try? await messageFacade.setActiveRoomSession(sessionID: nil)
  }

  fileprivate func requireSession(_ sessionID: UUID) async throws -> RemoteNodeSessionDTO {
    guard let session = try await dataStore.fetchRemoteNodeSession(id: sessionID) else {
      throw RemoteNodeError.sessionNotFound
    }
    return session
  }
}

private actor RemoteAdminBridge {
  private let dataStore: RustDataStore
  private let remoteNodeService: RemoteNodeService
  private let radioID: UUID
  private let role: RemoteNodeRole
  private let contactType: ContactType
  private let serviceLifetime: ReceiveScope.Lifetime
  private let operationGate: RadioOperationGate

  private var telemetryResponseHandler: (@Sendable (TelemetryResponse) async -> Void)?
  private var statusResponseHandler: (@Sendable (StatusResponse) async -> Void)?
  private var cliResponseHandler: (@Sendable (ContactMessage, ContactDTO) async -> Void)?
  private let pushEventsTask = Mutex<Task<Void, Never>?>(nil)

  init(
    host: RustRuntimeHost,
    remoteNodeService: RemoteNodeService,
    dataStore: RustDataStore,
    radioID: UUID,
    role: RemoteNodeRole,
    contactType: ContactType,
    serviceLifetime: ReceiveScope.Lifetime,
    operationGate: RadioOperationGate
  ) {
    self.dataStore = dataStore
    self.remoteNodeService = remoteNodeService
    self.radioID = radioID
    self.role = role
    self.contactType = contactType
    self.serviceLifetime = serviceLifetime
    self.operationGate = operationGate.with(serviceLifetime: serviceLifetime)

    let pushStream = host.pushEvents()
    let task = Task { [weak self] in
      for await event in pushStream {
        guard let self, !Task.isCancelled else { return }
        if case let .inboundCliResponse(rawRadioID, senderPrefix, text) = event,
           UUID(ffiBytes: rawRadioID) == radioID {
          await self.handleInboundCLI(senderPrefix: senderPrefix, text: text)
        }
      }
    }
    pushEventsTask.withLock { $0 = task }
  }

  deinit {
    pushEventsTask.withLock { $0?.cancel() }
  }

  func stopEventMonitoring() {
    serviceLifetime.retire()
    pushEventsTask.withLock {
      $0?.cancel()
      $0 = nil
    }
    clearHandlers()
  }

  func requireActiveRadio() throws {
    try operationGate.requireActive(radioID: radioID, throwing: RemoteNodeError.notConnected)
  }

  func requestStatus(
    sessionID: UUID,
    priority: MeshRequestPriority
  ) async throws -> MC1Services.StatusResponse {
    try requireActiveRadio()
    let response = try await remoteNodeService.requestStatus(sessionID: sessionID, priority: priority)
    await statusResponseHandler?(response)
    return response
  }

  func requestTelemetry(
    sessionID: UUID,
    priority: MeshRequestPriority
  ) async throws -> MC1Services.TelemetryResponse {
    try requireActiveRadio()
    let response = try await remoteNodeService.requestTelemetry(sessionID: sessionID, priority: priority)
    await telemetryResponseHandler?(response)
    return response
  }

  func sendCommand(
    sessionID: UUID,
    command: String,
    timeout: Duration
  ) async throws -> String {
    try requireActiveRadio()
    return try await remoteNodeService.sendCLICommand(sessionID: sessionID, command: command, timeout: timeout)
  }

  func sendRawCommand(
    sessionID: UUID,
    command: String,
    timeout: Duration
  ) async throws -> String {
    try requireActiveRadio()
    return try await remoteNodeService.sendRawCLICommand(sessionID: sessionID, command: command, timeout: timeout)
  }

  func getConnectedSession(publicKeyPrefix: Data) async throws -> RemoteNodeSessionDTO? {
    guard let session = try await dataStore.fetchRemoteNodeSession(
      radioID: radioID,
      publicKeyPrefix: publicKeyPrefix
    ), session.isConnected, session.role == role else {
      return nil
    }
    return session
  }

  func invokeStatusHandler(_ status: StatusResponse) async {
    await statusResponseHandler?(status)
  }

  func invokeTelemetryHandler(_ response: TelemetryResponse) async {
    await telemetryResponseHandler?(response)
  }

  func invokeCLIHandler(_ message: ContactMessage, fromContact contact: ContactDTO) async {
    await cliResponseHandler?(message, contact)
  }

  func setStatusHandler(_ handler: @escaping @Sendable (StatusResponse) async -> Void) {
    statusResponseHandler = handler
  }

  func setTelemetryHandler(_ handler: @escaping @Sendable (TelemetryResponse) async -> Void) {
    telemetryResponseHandler = handler
  }

  func setCLIHandler(_ handler: @escaping @Sendable (ContactMessage, ContactDTO) async -> Void) {
    cliResponseHandler = handler
  }

  func clearHandlers() {
    telemetryResponseHandler = nil
    statusResponseHandler = nil
    cliResponseHandler = nil
  }

  func clearStatusHandlers() {
    telemetryResponseHandler = nil
    statusResponseHandler = nil
  }

  private func handleInboundCLI(senderPrefix: Data, text: String) async {
    guard let handler = cliResponseHandler,
          let contact = try? await dataStore.fetchContact(radioID: radioID, publicKeyPrefix: senderPrefix),
          contact.type == contactType else {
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

public actor RepeaterAdminService {
  public static let defaultPubkeyPrefixLength: UInt8 = 6

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let remoteNodeService: RemoteNodeService
  public let remoteNodeFacade: RustRemoteNodeFacade
  public let radioID: UUID

  private let bridge: RemoteAdminBridge
  private let serviceLifetime = ReceiveScope.Lifetime()
  private let operationGate: RadioOperationGate
  private var neighboursResponseHandler: (@Sendable (NeighboursResponse) async -> Void)?

  init(
    host: RustRuntimeHost,
    remoteNodeService: RemoteNodeService,
    dataStore: RustDataStore? = nil,
    remoteNodeFacade: RustRemoteNodeFacade? = nil,
    radioID: UUID,
    operationGate: RadioOperationGate
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    let scopedGate = operationGate.with(serviceLifetime: serviceLifetime)
    self.host = host
    self.dataStore = resolvedStore
    self.remoteNodeService = remoteNodeService
    self.remoteNodeFacade = remoteNodeFacade ?? RustRemoteNodeFacade(host: host, dataStore: resolvedStore)
    self.radioID = radioID
    self.operationGate = scopedGate
    bridge = RemoteAdminBridge(
      host: host,
      remoteNodeService: remoteNodeService,
      dataStore: resolvedStore,
      radioID: radioID,
      role: .repeater,
      contactType: .repeater,
      serviceLifetime: serviceLifetime,
      operationGate: scopedGate
    )
  }

  public init(
    host: RustRuntimeHost,
    remoteNodeService: RemoteNodeService,
    dataStore: RustDataStore? = nil,
    remoteNodeFacade: RustRemoteNodeFacade? = nil,
    radioID: UUID
  ) {
    self.init(
      host: host,
      remoteNodeService: remoteNodeService,
      dataStore: dataStore,
      remoteNodeFacade: remoteNodeFacade,
      radioID: radioID,
      operationGate: RadioOperationGate(host: host, boundRadioID: radioID)
    )
  }

  public func stopEventMonitoring() async {
    neighboursResponseHandler = nil
    await bridge.stopEventMonitoring()
  }

  public func connectAsAdmin(
    radioID: UUID,
    contact: ContactDTO,
    password: String?,
    rememberPassword: Bool = true,
    pathLength: UInt8 = 0,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> RemoteNodeSessionDTO {
    guard contact.radioID == radioID else {
      throw RemoteNodeError.notConnected
    }
    try operationGate.requireActive(radioID: radioID, throwing: RemoteNodeError.notConnected)
    let outcome = try await remoteNodeFacade.loginNode(
      publicKey: contact.publicKey,
      role: .repeater,
      name: contact.displayName,
      password: password,
      rememberPassword: rememberPassword,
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
    try operationGate.requireActive(radioID: radioID, throwing: RemoteNodeError.notConnected)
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
    try operationGate.requireActive(radioID: radioID, throwing: RemoteNodeError.notConnected)
    let session = try await remoteNodeService.requireSession(sessionID)
    try operationGate.requireActive(radioID: session.radioID, throwing: RemoteNodeError.notConnected)
    let response = try await remoteNodeFacade.requestNeighbours(
      publicKey: session.publicKey,
      count: count,
      offset: offset,
      orderBy: orderBy.rawValue,
      pubkeyPrefixLength: pubkeyPrefixLength,
      isBackground: priority == .background
    )
    await invokeNeighboursHandler(response)
    return response
  }

  public func fetchAllNeighbors(
    sessionID: UUID,
    orderBy: NeighborSortOrder = .newestFirst,
    pubkeyPrefixLength: UInt8 = defaultPubkeyPrefixLength,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.NeighboursResponse {
    try operationGate.requireActive(radioID: radioID, throwing: RemoteNodeError.notConnected)
    let session = try await remoteNodeService.requireSession(sessionID)
    try operationGate.requireActive(radioID: session.radioID, throwing: RemoteNodeError.notConnected)
    let response = try await remoteNodeFacade.fetchAllNeighbours(
      publicKey: session.publicKey,
      orderBy: orderBy.rawValue,
      pubkeyPrefixLength: pubkeyPrefixLength,
      isBackground: priority == .background
    )
    await invokeNeighboursHandler(response)
    return response
  }

  public func requestStatus(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.StatusResponse {
    try await bridge.requestStatus(sessionID: sessionID, priority: priority)
  }

  public func requestTelemetry(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.TelemetryResponse {
    try await bridge.requestTelemetry(sessionID: sessionID, priority: priority)
  }

  public func requestOwnerInfo(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.OwnerInfoResponse {
    try operationGate.requireActive(radioID: radioID, throwing: RemoteNodeError.notConnected)
    return try await remoteNodeService.requestOwnerInfo(sessionID: sessionID, priority: priority)
  }

  public func sendCommand(
    sessionID: UUID,
    command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout
  ) async throws -> String {
    try await bridge.sendCommand(sessionID: sessionID, command: command, timeout: timeout)
  }

  public func sendRawCommand(
    sessionID: UUID,
    command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout
  ) async throws -> String {
    try await bridge.sendRawCommand(sessionID: sessionID, command: command, timeout: timeout)
  }

  public func getConnectedSession(publicKeyPrefix: Data) async throws -> RemoteNodeSessionDTO? {
    try await bridge.getConnectedSession(publicKeyPrefix: publicKeyPrefix)
  }

  public func invokeStatusHandler(_ status: StatusResponse) async {
    await bridge.invokeStatusHandler(status)
  }

  public func invokeNeighboursHandler(_ response: NeighboursResponse) async {
    await neighboursResponseHandler?(response)
  }

  public func invokeTelemetryHandler(_ response: TelemetryResponse) async {
    await bridge.invokeTelemetryHandler(response)
  }

  public func invokeCLIHandler(_ message: ContactMessage, fromContact contact: ContactDTO) async {
    await bridge.invokeCLIHandler(message, fromContact: contact)
  }

  public func setStatusHandler(_ handler: @escaping @Sendable (StatusResponse) async -> Void) async {
    await bridge.setStatusHandler(handler)
  }

  public func setNeighboursHandler(_ handler: @escaping @Sendable (NeighboursResponse) async -> Void) {
    neighboursResponseHandler = handler
  }

  public func setTelemetryHandler(_ handler: @escaping @Sendable (TelemetryResponse) async -> Void) async {
    await bridge.setTelemetryHandler(handler)
  }

  public func setCLIHandler(_ handler: @escaping @Sendable (ContactMessage, ContactDTO) async -> Void) async {
    await bridge.setCLIHandler(handler)
  }

  public func clearHandlers() async {
    neighboursResponseHandler = nil
    await bridge.clearHandlers()
  }

  public func clearStatusHandlers() async {
    neighboursResponseHandler = nil
    await bridge.clearStatusHandlers()
  }
}

public actor RoomAdminService {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let remoteNodeService: RemoteNodeService
  public let radioID: UUID

  private let bridge: RemoteAdminBridge

  init(
    host: RustRuntimeHost,
    remoteNodeService: RemoteNodeService,
    dataStore: RustDataStore? = nil,
    radioID: UUID,
    operationGate: RadioOperationGate
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    self.host = host
    self.dataStore = resolvedStore
    self.remoteNodeService = remoteNodeService
    self.radioID = radioID
    bridge = RemoteAdminBridge(
      host: host,
      remoteNodeService: remoteNodeService,
      dataStore: resolvedStore,
      radioID: radioID,
      role: .roomServer,
      contactType: .room,
      serviceLifetime: ReceiveScope.Lifetime(),
      operationGate: operationGate
    )
  }

  public init(
    host: RustRuntimeHost,
    remoteNodeService: RemoteNodeService,
    dataStore: RustDataStore? = nil,
    radioID: UUID
  ) {
    self.init(
      host: host,
      remoteNodeService: remoteNodeService,
      dataStore: dataStore,
      radioID: radioID,
      operationGate: RadioOperationGate(host: host, boundRadioID: radioID)
    )
  }

  public func stopEventMonitoring() async {
    await bridge.stopEventMonitoring()
  }

  public func requestStatus(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.StatusResponse {
    try await bridge.requestStatus(sessionID: sessionID, priority: priority)
  }

  public func requestTelemetry(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.TelemetryResponse {
    try await bridge.requestTelemetry(sessionID: sessionID, priority: priority)
  }

  public func sendCommand(
    sessionID: UUID,
    command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout
  ) async throws -> String {
    try await bridge.sendCommand(sessionID: sessionID, command: command, timeout: timeout)
  }

  public func sendRawCommand(
    sessionID: UUID,
    command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout
  ) async throws -> String {
    try await bridge.sendRawCommand(sessionID: sessionID, command: command, timeout: timeout)
  }

  public func getConnectedSession(publicKeyPrefix: Data) async throws -> RemoteNodeSessionDTO? {
    try await bridge.getConnectedSession(publicKeyPrefix: publicKeyPrefix)
  }

  public func invokeStatusHandler(_ status: StatusResponse) async {
    await bridge.invokeStatusHandler(status)
  }

  public func invokeTelemetryHandler(_ response: TelemetryResponse) async {
    await bridge.invokeTelemetryHandler(response)
  }

  public func invokeCLIHandler(_ message: ContactMessage, fromContact contact: ContactDTO) async {
    await bridge.invokeCLIHandler(message, fromContact: contact)
  }

  public func setStatusHandler(_ handler: @escaping @Sendable (StatusResponse) async -> Void) async {
    await bridge.setStatusHandler(handler)
  }

  public func setTelemetryHandler(_ handler: @escaping @Sendable (TelemetryResponse) async -> Void) async {
    await bridge.setTelemetryHandler(handler)
  }

  public func setCLIHandler(_ handler: @escaping @Sendable (ContactMessage, ContactDTO) async -> Void) async {
    await bridge.setCLIHandler(handler)
  }

  public func clearHandlers() async {
    await bridge.clearHandlers()
  }

  public func clearStatusHandlers() async {
    await bridge.clearStatusHandlers()
  }
}

public actor RoomServerService {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let roomServerFacade: RustRoomServerFacade
  public let radioID: UUID
  private let serviceLifetime = ReceiveScope.Lifetime()
  private let operationGate: RadioOperationGate
  private let eventHub = StreamBroadcastHub<RoomServerEvent>(bufferingPolicy: .unbounded)
  private var pushEventsTask: Task<Void, Never>?

  init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    roomServerFacade: RustRoomServerFacade? = nil,
    radioID: UUID,
    operationGate: RadioOperationGate
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    let resolvedRemote = RustRemoteNodeFacade(host: host, dataStore: resolvedStore)
    self.host = host
    self.dataStore = resolvedStore
    self.roomServerFacade = roomServerFacade ?? RustRoomServerFacade(
      host: host,
      dataStore: resolvedStore,
      remoteNodeFacade: resolvedRemote
    )
    self.radioID = radioID
    self.operationGate = operationGate.with(serviceLifetime: serviceLifetime)

    let pushStream = host.pushEvents()
    let hub = eventHub
    pushEventsTask = Task {
      for await event in pushStream {
        switch event {
        case let .roomMessageStatusUpdated(_, rawMessageID, rawStatus):
          if let messageID = UUID(ffiBytes: rawMessageID),
             let status = MessageStatus(rawValue: Int(rawStatus)) {
            hub.publish(.statusUpdated(messageID: messageID, status: status))
          }
        case let .roomConnectionRecovered(rawSessionID):
          if let sessionID = UUID(ffiBytes: rawSessionID) {
            hub.publish(.connectionRecovered(sessionID: sessionID))
          }
        default:
          continue
        }
      }
    }
  }

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    roomServerFacade: RustRoomServerFacade? = nil,
    radioID: UUID
  ) {
    self.init(
      host: host,
      dataStore: dataStore,
      roomServerFacade: roomServerFacade,
      radioID: radioID,
      operationGate: RadioOperationGate(host: host, boundRadioID: radioID)
    )
  }

  deinit {
    pushEventsTask?.cancel()
    eventHub.close()
  }

  public nonisolated func events() -> AsyncStream<RoomServerEvent> {
    eventHub.makeStream()
  }

  public func retire() async {
    serviceLifetime.retire()
    pushEventsTask?.cancel()
    pushEventsTask = nil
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
    guard contact.radioID == radioID else {
      throw RoomServerError.notConnected
    }
    try operationGate.requireActive(radioID: radioID, throwing: RoomServerError.notConnected)
    let outcome = try await roomServerFacade.joinRoom(
      contactID: contact.id,
      password: password,
      rememberPassword: rememberPassword,
      useFloodOverride: pathLength == ProtocolLimits.floodPathSentinel,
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
    try operationGate.requireActive(radioID: radioID, throwing: RoomServerError.notConnected)
    let outcome = try await roomServerFacade.reconnectRoom(
      sessionID: sessionID,
      useFloodOverride: pathLength == ProtocolLimits.floodPathSentinel,
      onRetryingViaFlood: onRetryingViaFlood
    )
    guard let session = try await dataStore.fetchRemoteNodeSession(id: outcome.sessionID) else {
      throw RoomServerError.sessionNotFound
    }
    return session
  }

  public func leaveRoom(sessionID: UUID, publicKey _: Data) async throws {
    try operationGate.requireActive(radioID: radioID, throwing: RoomServerError.notConnected)
    try await roomServerFacade.leaveRoom(sessionID: sessionID)
  }

  public func refreshMessages(for room: RemoteNodeSessionDTO) async throws {
    guard room.radioID == radioID else {
      throw RoomServerError.notConnected
    }
    try operationGate.requireActive(radioID: radioID, throwing: RoomServerError.notConnected)
    try await roomServerFacade.refreshMessages(sessionID: room.id)
  }

  public func postMessage(sessionID: UUID, text: String) async throws -> RoomMessageDTO {
    try operationGate.requireActive(radioID: radioID, throwing: RoomServerError.notConnected)
    let messageID = try await roomServerFacade.postMessage(sessionID: sessionID, text: text)
    guard let saved = try await dataStore.fetchRoomMessage(id: messageID) else {
      throw RoomServerError.invalidResponse
    }
    return saved
  }

  public func retryMessage(id: UUID) async throws -> RoomMessageDTO {
    try operationGate.requireActive(radioID: radioID, throwing: RoomServerError.notConnected)
    try await roomServerFacade.retryMessage(messageID: id)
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
    try await roomServerFacade.fetchMessages(
      radioID: radioID,
      sessionID: sessionID,
      limit: limit,
      offset: offset
    )
  }

  public func markAsRead(sessionID: UUID) async throws {
    try await roomServerFacade.markAsRead(sessionID: sessionID)
  }

  public func getConnectedSession(publicKeyPrefix: Data) async throws -> RemoteNodeSessionDTO? {
    guard let session = try await dataStore.fetchRemoteNodeSession(
      radioID: radioID,
      publicKeyPrefix: publicKeyPrefix
    ), session.isConnected, session.role == .roomServer else {
      return nil
    }
    return session
  }
}

public actor BinaryProtocolService {
  public static let defaultPubkeyPrefixLength: UInt8 = 6

  public let host: RustRuntimeHost
  public let settingsFacade: RustSettingsFacade
  public let remoteNodeFacade: RustRemoteNodeFacade
  private let operationGate: RadioOperationGate

  init(
    host: RustRuntimeHost,
    settingsFacade: RustSettingsFacade? = nil,
    remoteNodeFacade: RustRemoteNodeFacade? = nil,
    operationGate: RadioOperationGate
  ) {
    let store = RustDataStore(host: host)
    self.host = host
    self.settingsFacade = settingsFacade ?? RustSettingsFacade(host: host)
    self.remoteNodeFacade = remoteNodeFacade ?? RustRemoteNodeFacade(host: host, dataStore: store)
    self.operationGate = operationGate
  }

  public init(
    host: RustRuntimeHost,
    settingsFacade: RustSettingsFacade? = nil,
    remoteNodeFacade: RustRemoteNodeFacade? = nil
  ) {
    self.init(
      host: host,
      settingsFacade: settingsFacade,
      remoteNodeFacade: remoteNodeFacade,
      operationGate: RadioOperationGate(host: host)
    )
  }

  public func getSelfTelemetry() async throws -> MC1Services.TelemetryResponse {
    try operationGate.requireActiveBound(throwing: BinaryProtocolError.notConnected)
    do {
      return try await settingsFacade.getSelfTelemetry().response
    } catch {
      throw Self.mapBinaryProtocolError(error)
    }
  }

  public func requestStatus(
    from publicKey: Data,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.StatusResponse {
    try operationGate.requireActiveBound(throwing: BinaryProtocolError.notConnected)
    do {
      return try await remoteNodeFacade.requestStatus(
        publicKey: publicKey,
        isBackground: priority == .background
      )
    } catch {
      throw Self.mapBinaryProtocolError(error)
    }
  }

  public func requestStatus(
    from publicKey: Data,
    type: ContactType,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.StatusResponse {
    try operationGate.requireActiveBound(throwing: BinaryProtocolError.notConnected)
    do {
      return try await remoteNodeFacade.requestStatus(
        publicKey: publicKey,
        contactTypeRaw: type.rawValue,
        isBackground: priority == .background
      )
    } catch {
      throw Self.mapBinaryProtocolError(error)
    }
  }

  public func requestTelemetry(
    from publicKey: Data,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.TelemetryResponse {
    try operationGate.requireActiveBound(throwing: BinaryProtocolError.notConnected)
    do {
      return try await remoteNodeFacade.requestTelemetry(
        publicKey: publicKey,
        isBackground: priority == .background
      ).response
    } catch {
      throw Self.mapBinaryProtocolError(error)
    }
  }

  public func requestNeighbours(
    from publicKey: Data,
    count: UInt8 = 255,
    offset: UInt16 = 0,
    orderBy: UInt8 = 0,
    pubkeyPrefixLength: UInt8 = defaultPubkeyPrefixLength,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.NeighboursResponse {
    try operationGate.requireActiveBound(throwing: BinaryProtocolError.notConnected)
    do {
      return try await remoteNodeFacade.requestNeighbours(
        publicKey: publicKey,
        count: count,
        offset: offset,
        orderBy: orderBy,
        pubkeyPrefixLength: pubkeyPrefixLength,
        isBackground: priority == .background
      )
    } catch {
      throw Self.mapBinaryProtocolError(error)
    }
  }

  public func fetchAllNeighbours(
    from publicKey: Data,
    orderBy: UInt8 = 0,
    pubkeyPrefixLength: UInt8 = defaultPubkeyPrefixLength,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.NeighboursResponse {
    try operationGate.requireActiveBound(throwing: BinaryProtocolError.notConnected)
    do {
      return try await remoteNodeFacade.fetchAllNeighbours(
        publicKey: publicKey,
        orderBy: orderBy,
        pubkeyPrefixLength: pubkeyPrefixLength,
        isBackground: priority == .background
      )
    } catch {
      throw Self.mapBinaryProtocolError(error)
    }
  }

  public func sendTrace(
    tag: UInt32? = nil,
    authCode: UInt32? = nil,
    flags: UInt8 = 0,
    path: Data? = nil
  ) async throws -> MC1Services.MessageSentInfo {
    try operationGate.requireActiveBound(throwing: BinaryProtocolError.notConnected)
    do {
      return try await settingsFacade.sendTrace(
        tag: tag,
        authCode: authCode ?? 0,
        flags: flags,
        path: path ?? Data()
      )
    } catch {
      throw Self.mapBinaryProtocolError(error)
    }
  }

  private static func mapBinaryProtocolError(_ error: any Error) -> any Error {
    if error is CancellationError {
      return CancellationError()
    }
    switch error {
    case let binaryError as BinaryProtocolError:
      return binaryError
    case RemoteNodeError.notConnected, SettingsServiceError.notConnected:
      return BinaryProtocolError.notConnected
    case RemoteNodeError.timeout:
      return BinaryProtocolError.sessionError(.timeout)
    case RemoteNodeError.invalidResponse, SettingsServiceError.invalidResponse:
      return BinaryProtocolError.invalidResponse
    case let RemoteNodeError.sessionError(meshError),
         let SettingsServiceError.sessionError(meshError),
         let meshError as MeshCoreError:
      if case .timeout = meshError {
        return BinaryProtocolError.sessionError(.timeout)
      }
      if case .notConnected = meshError {
        return BinaryProtocolError.notConnected
      }
      return BinaryProtocolError.sessionError(meshError)
    default:
      return BinaryProtocolError.sendFailed
    }
  }
}
