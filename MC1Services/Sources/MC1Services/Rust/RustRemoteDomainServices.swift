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
) throws -> FfiRemoteTarget {
  let key: PublicKey
  do {
    key = try PublicKey(data: publicKey)
  } catch {
    throw RemoteNodeError.invalidResponse
  }
  return FfiRemoteTarget(
    publicKey: key,
    isBackground: priority == .background,
    allowFloodFallback: true
  )
}

public final class RemoteNodeService: Sendable {
  final class KeepAliveBox: Sendable {
    private let state = Mutex<(id: UUID, generation: UInt64?)?>(nil)

    var currentSessionID: UUID? {
      state.withLock { $0?.id }
    }

    func set(id: UUID, generation: UInt64?) {
      state.withLock { $0 = (id: id, generation: generation) }
    }

    func clearIfMatching(_ sessionID: UUID) -> Bool {
      state.withLock { current in
        guard current?.id == sessionID else { return false }
        current = nil
        return true
      }
    }

    func clearAll() {
      state.withLock { $0 = nil }
    }

    func clearOnDisconnect(generation: UInt64?, currentHostGeneration: UInt64?) {
      state.withLock { current in
        guard let active = current else { return }
        if let generation, let activeGeneration = active.generation, generation != activeGeneration {
          return
        }
        if generation == nil,
           let activeGeneration = active.generation,
           currentHostGeneration == activeGeneration {
          return
        }
        current = nil
      }
    }
  }

  private static let prefixByteCount = 6
  public static let defaultPubkeyPrefixLength: UInt8 = 6

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let radioID: UUID?
  private let auditLogger = CommandAuditLogger()
  private let ownsEventHub: Bool
  private let cancellationToken: CancellationToken?
  let eventHub: StreamBroadcastHub<RemoteNodeEvent>
  let keepAliveBox: KeepAliveBox

  var currentActiveKeepAliveSessionID: UUID? {
    keepAliveBox.currentSessionID
  }

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    radioID: UUID? = nil
  ) {
    self.host = host
    self.dataStore = dataStore ?? host.dataStore
    self.radioID = radioID
    ownsEventHub = true
    cancellationToken = nil
    eventHub = StreamBroadcastHub<RemoteNodeEvent>(
      bufferingPolicy: .bufferingNewest(RustRuntimeHost.stateStreamBufferCapacity)
    )
    keepAliveBox = KeepAliveBox()
  }

  init(
    host: RustRuntimeHost,
    dataStore: RustDataStore,
    radioID: UUID,
    sharedEventHub: StreamBroadcastHub<RemoteNodeEvent>,
    sharedKeepAliveBox: KeepAliveBox,
    cancellationToken: CancellationToken
  ) {
    self.host = host
    self.dataStore = dataStore
    self.radioID = radioID
    ownsEventHub = false
    self.cancellationToken = cancellationToken
    eventHub = sharedEventHub
    keepAliveBox = sharedKeepAliveBox
  }

  deinit {
    if ownsEventHub {
      eventHub.close()
    }
  }

  public func events() -> AsyncStream<RemoteNodeEvent> {
    eventHub.makeStream(scopedTo: cancellationToken)
  }

  func publishSessionState(rawSessionID: Data, isConnected: Bool) {
    guard let sessionID = UUID(ffiBytes: rawSessionID) else { return }
    eventHub.publish(.sessionStateChanged(sessionID: sessionID, isConnected: isConnected))
  }

  public func stopEventMonitoring() {
    if ownsEventHub {
      eventHub.close()
    }
  }

  public func hasPassword(forContact contact: ContactDTO, scope: RemoteSecretScope) async -> Bool {
    await hasPassword(forNodeKey: contact.publicKey, scope: scope)
  }

  public func hasPassword(forNodeKey publicKey: Data, scope: RemoteSecretScope) async -> Bool {
    guard !publicKey.isEmpty else { return false }
    return (try? host.secretStore.hasPassword(forNodeKey: publicKey, scope: scope.ffiValue)) ?? false
  }

  public func retrievePassword(forContact contact: ContactDTO, scope: RemoteSecretScope) async -> String? {
    await retrievePassword(forNodeKey: contact.publicKey, scope: scope)
  }

  public func retrievePassword(forNodeKey publicKey: Data, scope: RemoteSecretScope) async -> String? {
    guard let key = try? PublicKey(data: publicKey) else { return nil }
    if case let .found(secretData) = host.secretStore.loadSecret(scope: scope.ffiValue, publicKey: key) {
      return String(data: secretData, encoding: .utf8)
    }
    return nil
  }

  public func storePassword(
    _ password: String,
    forNodeKey publicKey: Data,
    scope: RemoteSecretScope
  ) async throws {
    guard !publicKey.isEmpty else { return }
    let key: PublicKey
    do {
      key = try PublicKey(data: publicKey)
    } catch {
      throw RemoteNodeError.sendFailed(error.localizedDescription)
    }
    switch host.secretStore.saveSecret(scope: scope.ffiValue, publicKey: key, secretUtf8: Data(password.utf8)) {
    case .ok:
      return
    case .deviceLocked:
      throw KeychainError.deviceLocked(.store)
    case let .ioError(message):
      throw RemoteNodeError.sendFailed(message)
    }
  }

  public func deletePassword(forContact contact: ContactDTO, scope: RemoteSecretScope) async throws {
    try await deletePassword(forNodeKey: contact.publicKey, scope: scope)
  }

  public func deletePassword(forNodeKey publicKey: Data, scope: RemoteSecretScope) async throws {
    guard !publicKey.isEmpty else { return }
    let key: PublicKey
    do {
      key = try PublicKey(data: publicKey)
    } catch {
      throw RemoteNodeError.sendFailed(error.localizedDescription)
    }
    switch host.secretStore.deleteSecret(scope: scope.ffiValue, publicKey: key) {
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
    guard self.radioID == nil || radioID == self.radioID,
          contact.radioID == radioID,
          host.connectionState.radioIDOrNil == radioID else {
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
    return (outcome.id, result)
  }

  public func connectAsAdmin(
    radioID: UUID,
    contact: ContactDTO,
    role: RemoteNodeRole,
    password: String?,
    rememberPassword: Bool = true,
    pathLength: UInt8 = 0,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> RemoteAdminTargetDTO {
    guard self.radioID == nil || radioID == self.radioID,
          contact.radioID == radioID,
          host.connectionState.radioIDOrNil == radioID else {
      throw RemoteNodeError.notConnected
    }
    let outcome = try await performNodeLogin(
      publicKey: contact.publicKey,
      role: role,
      name: contact.displayName,
      password: password,
      rememberPassword: rememberPassword,
      preserveStoredWhenNotRemembered: false,
      requireAdmin: true,
      isBackground: false,
      useFloodOverride: pathLength == ProtocolLimits.floodPathSentinel,
      onRetryingViaFlood: onRetryingViaFlood
    )
    guard let target = try await dataStore.fetchRemoteAdminTarget(id: outcome.id) else {
      throw RemoteNodeError.sessionNotFound
    }
    return target
  }

  public func connectSensor(
    radioID: UUID,
    contact: ContactDTO,
    password: String?,
    rememberPassword: Bool = true,
    requireAdmin: Bool = true,
    pathLength: UInt8 = 0,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> RemoteAdminTargetDTO {
    guard self.radioID == nil || radioID == self.radioID,
          contact.radioID == radioID,
          host.connectionState.radioIDOrNil == radioID else {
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
    guard let target = try await dataStore.fetchRemoteAdminTarget(id: outcome.id) else {
      throw RemoteNodeError.sessionNotFound
    }
    return target
  }

  public func fetchSensorSettings(sessionID: UUID) async throws -> [SensorSetting] {
    try requireConnectedRadio()
    let settings = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.fetchSensorSettings(
        targetId: sessionID.ffiBytes,
        clock: clock,
        cancel: cancel
      )
    }
    return settings.map(SensorSetting.init(ffi:))
  }

  public func setSensorSetting(
    sessionID: UUID,
    setting: SensorSetting,
    value: String,
    verifyReadback: Bool = true
  ) async throws -> SensorSetting {
    _ = try setting.command(setting: value)
    try requireConnectedRadio()
    let updated = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.setSensorSetting(
        targetId: sessionID.ffiBytes,
        key: setting.key,
        value: value,
        verifyReadback: verifyReadback,
        clock: clock,
        cancel: cancel
      )
    }
    return SensorSetting(ffi: updated)
  }

  public func rebootSensor(sessionID: UUID) async throws {
    _ = try await requireSensorAdmin(sessionID: sessionID)
    try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.rebootRemoteNode(
        targetId: sessionID.ffiBytes,
        clock: clock,
        cancel: cancel
      )
    }
  }

  public func requireSensorAdmin(sessionID: UUID) async throws -> RemoteAdminTargetDTO {
    try Task.checkCancellation()
    let activeRadioID = try requireConnectedRadio()
    guard let target = try await dataStore.fetchRemoteAdminTarget(id: sessionID) else {
      throw RemoteNodeError.sessionNotFound
    }
    guard activeRadioID == target.radioID else {
      throw RemoteNodeError.notConnected
    }
    guard target.role == .sensor else {
      throw RemoteNodeError.sessionNotFound
    }
    try Task.checkCancellation()
    guard target.isConnected else {
      throw RemoteNodeError.notConnected
    }
    guard target.permissionLevel == .admin else {
      throw RemoteNodeError.permissionDenied
    }
    return target
  }

  // MARK: - Typed Remote Settings & CLI Operations

  public static var settingsLimits: RemoteNodeSettingsLimits {
    RemoteNodeSettingsLimits(ffi: MC1FFIBindings.remoteNodeSettingsLimits())
  }

  public static func displayOwnerInfo(fromWire wire: String) -> String {
    MC1FFIBindings.displayOwnerInfo(wire: wire)
  }

  public static func wireOwnerInfo(fromDisplay display: String) -> String {
    MC1FFIBindings.wireOwnerInfo(display: display)
  }

  public static func validateBehaviorFields(
    advertIntervalMinutes: Int?,
    floodIntervalHours: Int?,
    floodMaxHops: Int?
  ) -> RemoteBehaviorValidation {
    RemoteBehaviorValidation(
      ffi: MC1FFIBindings.validateRemoteBehaviorFields(
        advertIntervalMinutes: advertIntervalMinutes.map { Int32(clamping: $0) },
        floodIntervalHours: floodIntervalHours.map { Int32(clamping: $0) },
        floodMaxHops: floodMaxHops.map { Int32(clamping: $0) }
      )
    )
  }

  public static func validateIdentityFields(
    name: String?,
    latitude: Double?,
    longitude: Double?
  ) -> RemoteIdentityValidation {
    RemoteIdentityValidation(
      ffi: MC1FFIBindings.validateRemoteIdentityFields(
        name: name,
        latitude: latitude,
        longitude: longitude
      )
    )
  }

  public func fetchRemoteRegions(sessionID: UUID) async throws -> [RemoteRegionEntry] {
    try requireConnectedRadio()
    let entries = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.fetchRemoteRegions(
        targetId: sessionID.ffiBytes,
        clock: clock,
        cancel: cancel
      )
    }
    return entries.map(RemoteRegionEntry.init(ffi:))
  }

  public func fetchRemoteRegionDefaultScope(sessionID: UUID) async throws -> RemoteDefaultScope {
    try requireConnectedRadio()
    let scope = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.fetchRemoteRegionDefaultScope(
        targetId: sessionID.ffiBytes,
        clock: clock,
        cancel: cancel
      )
    }
    return RemoteDefaultScope(ffi: scope)
  }

  public func setRemoteRegionFlood(
    sessionID: UUID,
    name: String,
    allowFlood: Bool,
    saveToFlash: Bool = false
  ) async throws -> RemoteRegionMutationOutcome {
    try requireConnectedRadio()
    let outcome = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.setRemoteRegionFlood(
        targetId: sessionID.ffiBytes,
        name: name,
        allowFlood: allowFlood,
        saveToFlash: saveToFlash,
        clock: clock,
        cancel: cancel
      )
    }
    return RemoteRegionMutationOutcome(ffi: outcome)
  }

  public func setRemoteRegionDefaultScope(
    sessionID: UUID,
    name: String?
  ) async throws -> RemoteDefaultScope {
    try requireConnectedRadio()
    let scope = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.setRemoteRegionDefaultScope(
        targetId: sessionID.ffiBytes,
        name: name,
        clock: clock,
        cancel: cancel
      )
    }
    return RemoteDefaultScope(ffi: scope)
  }

  public func putRemoteRegion(
    sessionID: UUID,
    name: String,
    parentName: String?,
    saveToFlash: Bool = false
  ) async throws -> RemoteRegionMutationOutcome {
    try requireConnectedRadio()
    let outcome = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.putRemoteRegion(
        targetId: sessionID.ffiBytes,
        name: name,
        parentName: parentName,
        saveToFlash: saveToFlash,
        clock: clock,
        cancel: cancel
      )
    }
    return RemoteRegionMutationOutcome(ffi: outcome)
  }

  public func removeRemoteRegion(
    sessionID: UUID,
    name: String,
    clearDefaultScope: Bool,
    saveToFlash: Bool = false
  ) async throws -> RemoteRegionRemoveOutcome {
    try requireConnectedRadio()
    let outcome = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.removeRemoteRegion(
        targetId: sessionID.ffiBytes,
        name: name,
        clearDefaultScope: clearDefaultScope,
        saveToFlash: saveToFlash,
        clock: clock,
        cancel: cancel
      )
    }
    return RemoteRegionRemoveOutcome(ffi: outcome)
  }

  public func saveRemoteRegions(sessionID: UUID) async throws -> RemoteRegionMutationOutcome {
    try requireConnectedRadio()
    let outcome = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.saveRemoteRegions(
        targetId: sessionID.ffiBytes,
        clock: clock,
        cancel: cancel
      )
    }
    return RemoteRegionMutationOutcome(ffi: outcome)
  }

  public func getRoomGuestPassword(sessionID: UUID) async throws -> String {
    try requireConnectedRadio()
    let secret = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.getRoomGuestPassword(
        targetId: sessionID.ffiBytes,
        clock: clock,
        cancel: cancel
      )
    }
    return String(decoding: secret, as: UTF8.self)
  }

  public func setRoomGuestPassword(sessionID: UUID, password: String) async throws {
    try requireConnectedRadio()
    let secret = Data(password.utf8)
    try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.setRoomGuestPassword(
        targetId: sessionID.ffiBytes,
        password: secret,
        clock: clock,
        cancel: cancel
      )
    }
  }

  public func getRoomAllowReadOnly(sessionID: UUID) async throws -> Bool {
    try requireConnectedRadio()
    return try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.getRoomAllowReadOnly(
        targetId: sessionID.ffiBytes,
        clock: clock,
        cancel: cancel
      )
    }
  }

  public func setRoomAllowReadOnly(sessionID: UUID, allow: Bool) async throws {
    try requireConnectedRadio()
    try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.setRoomAllowReadOnly(
        targetId: sessionID.ffiBytes,
        allow: allow,
        clock: clock,
        cancel: cancel
      )
    }
  }

  public func changeRemoteAdminPassword(sessionID: UUID, newPassword: String) async throws {
    try requireConnectedRadio()
    let secret = Data(newPassword.utf8)
    try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.changeRemoteAdminPassword(
        targetId: sessionID.ffiBytes,
        newPassword: secret,
        clock: clock,
        cancel: cancel
      )
    }
  }

  public func fetchRemoteClock(sessionID: UUID) async throws -> RemoteClockReading {
    try requireConnectedRadio()
    let reading = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.fetchRemoteClock(
        targetId: sessionID.ffiBytes,
        clock: clock,
        cancel: cancel
      )
    }
    return RemoteClockReading(ffi: reading)
  }

  public func syncRemoteClock(sessionID: UUID) async throws -> RemoteClockSyncOutcome {
    try requireConnectedRadio()
    let outcome = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.syncRemoteClock(
        targetId: sessionID.ffiBytes,
        clock: clock,
        cancel: cancel
      )
    }
    return RemoteClockSyncOutcome(ffi: outcome)
  }

  public func forceRemoteAdvert(sessionID: UUID) async throws -> RemoteAdvertOutcome {
    try requireConnectedRadio()
    let outcome = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.forceRemoteAdvert(
        targetId: sessionID.ffiBytes,
        clock: clock,
        cancel: cancel
      )
    }
    return RemoteAdvertOutcome(ffi: outcome)
  }

  public func rebootRemoteNode(sessionID: UUID) async throws {
    try requireConnectedRadio()
    try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.rebootRemoteNode(
        targetId: sessionID.ffiBytes,
        clock: clock,
        cancel: cancel
      )
    }
  }

  public func powerOffRemoteNode(sessionID: UUID) async throws {
    try requireConnectedRadio()
    try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.powerOffRemoteNode(
        targetId: sessionID.ffiBytes,
        clock: clock,
        cancel: cancel
      )
    }
  }

  public func sendCLICommand(
    sessionID: UUID,
    command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout
  ) async throws -> String {
    try requireConnectedRadio()
    return try await performRemoteCLI(
      target: .remoteAdminTarget(targetId: sessionID.ffiBytes, acceptsAnyResponse: false),
      command: command,
      timeout: timeout
    )
  }

  public func sendRawCLICommand(
    sessionID: UUID,
    command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout
  ) async throws -> String {
    try requireConnectedRadio()
    return try await performRemoteCLI(
      target: .remoteAdminTarget(targetId: sessionID.ffiBytes, acceptsAnyResponse: true),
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
    try requireConnectedRadio()
    if let publicKey {
      auditLogger.logCLICommand(publicKey: publicKey, command: command, target: .contact)
    }
    return try await performRemoteCLI(
      target: .contact(contactId: contactID.ffiBytes),
      command: command,
      timeout: timeout
    )
  }

  public func requestNeighbors(
    sessionID: UUID,
    count: UInt8 = 20,
    offset: UInt16 = 0,
    orderBy: NeighborSortOrder = .newestFirst,
    pubkeyPrefixLength: UInt8 = RemoteNodeService.defaultPubkeyPrefixLength,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.NeighboursResponse {
    try await requestNeighbours(
      sessionID: sessionID,
      page: FfiNeighboursPage(count: count, offset: offset),
      orderBy: orderBy.rawValue,
      pubkeyPrefixLength: pubkeyPrefixLength,
      priority: priority
    )
  }

  public func fetchAllNeighbors(
    sessionID: UUID,
    orderBy: NeighborSortOrder = .newestFirst,
    pubkeyPrefixLength: UInt8 = RemoteNodeService.defaultPubkeyPrefixLength,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.NeighboursResponse {
    try await requestNeighbours(
      sessionID: sessionID,
      page: nil,
      orderBy: orderBy.rawValue,
      pubkeyPrefixLength: pubkeyPrefixLength,
      priority: priority
    )
  }

  public func requestStatus(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.StatusResponse {
    let session = try await requireActiveSession(sessionID)
    guard session.role != .sensor else { throw RemoteNodeError.invalidResponse }
    let contactType: ContactType = session.role == .roomServer ? .room : .repeater
    let target = CommandAuditLogger.target(for: session.role)
    auditLogger.logStatusRequest(target: target, publicKey: session.publicKey)
    let ffiTarget = try makeRemoteTarget(publicKey: session.publicKey, priority: priority)
    let ffiResponse = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.requestRemoteStatus(
        target: ffiTarget,
        contactTypeRaw: contactType.rawValue,
        clock: clock,
        cancel: cancel
      )
    }
    let response = MC1Services.StatusResponse(ffi: ffiResponse)
    auditLogger.logStatusResponse(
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
    let session = try await requireActiveSession(sessionID)
    let target = CommandAuditLogger.target(for: session.role)
    auditLogger.logTelemetryRequest(target: target, publicKey: session.publicKey)
    let ffiTarget = try makeRemoteTarget(publicKey: session.publicKey, priority: priority)
    let decoded = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.requestRemoteTelemetry(target: ffiTarget, clock: clock, cancel: cancel)
    }
    auditLogger.logTelemetryResponse(
      target: target,
      publicKey: session.publicKey,
      pointCount: decoded.points.count
    )
    return MC1Services.TelemetryResponse(ffi: decoded)
  }

  public func requestOwnerInfo(
    sessionID: UUID,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.OwnerInfoResponse {
    let session = try await requireActiveSession(sessionID)
    guard session.role != .sensor else { throw RemoteNodeError.invalidResponse }
    let ffiTarget = try makeRemoteTarget(publicKey: session.publicKey, priority: priority)
    let info = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.requestRemoteOwnerInfo(target: ffiTarget, clock: clock, cancel: cancel)
    }
    return MC1Services.OwnerInfoResponse(ffi: info)
  }

  public func logout(sessionID: UUID) async throws {
    do {
      try await host.dispatch(.logoutRemoteNode(targetId: sessionID.ffiBytes))
    } catch {
      throw RustErrorBridge.mapRemoteNodeError(error)
    }
    _ = keepAliveBox.clearIfMatching(sessionID)
    eventHub.publish(.sessionStateChanged(sessionID: sessionID, isConnected: false))
  }

  public func disconnect(sessionID: UUID) async {
    try? await logout(sessionID: sessionID)
  }

  public func removeSession(id: UUID) async throws {
    do {
      try await host.dispatch(.removeRemoteAdminTarget(targetId: id.ffiBytes))
    } catch {
      throw RustErrorBridge.mapRemoteNodeError(error)
    }
  }

  public func startSessionKeepAlive(sessionID: UUID) async {
    guard let session = try? await dataStore.fetchRoomMembership(id: sessionID),
          host.connectionState.radioIDOrNil == session.radioID else {
      return
    }
    keepAliveBox.set(id: sessionID, generation: host.connectionState.generationOrNil)
    try? await host.dispatch(.setActiveRoomMembership(roomMembershipId: sessionID.ffiBytes))
  }

  public func stopSessionKeepAlive(sessionID: UUID) async {
    guard keepAliveBox.clearIfMatching(sessionID) else { return }
    try? await host.dispatch(.setActiveRoomMembership(roomMembershipId: nil))
  }

  public func stopAllKeepAlives() async {
    keepAliveBox.clearAll()
    try? await host.dispatch(.setActiveRoomMembership(roomMembershipId: nil))
  }

  func clearActiveKeepAliveOnDisconnect(generation: UInt64?) {
    keepAliveBox.clearOnDisconnect(
      generation: generation,
      currentHostGeneration: host.connectionState.generationOrNil
    )
  }

  func clearActiveKeepAlive(matchingRawID rawID: Data) {
    guard let sessionID = UUID(ffiBytes: rawID) else { return }
    _ = keepAliveBox.clearIfMatching(sessionID)
  }

  fileprivate struct ActiveRemoteSession: Sendable {
    let radioID: UUID
    let publicKey: Data
    let role: RemoteNodeRole
  }

  private func requireActiveSession(_ sessionID: UUID) async throws -> ActiveRemoteSession {
    let activeRadioID = try requireConnectedRadio()
    let session: ActiveRemoteSession
    if let target = try await dataStore.fetchRemoteAdminTarget(id: sessionID) {
      session = ActiveRemoteSession(
        radioID: target.radioID,
        publicKey: target.publicKey,
        role: target.role
      )
    } else if let membership = try await dataStore.fetchRoomMembership(id: sessionID) {
      session = ActiveRemoteSession(
        radioID: membership.radioID,
        publicKey: membership.publicKey,
        role: .roomServer
      )
    } else {
      throw RemoteNodeError.sessionNotFound
    }
    guard activeRadioID == session.radioID else {
      throw RemoteNodeError.notConnected
    }
    return session
  }

  fileprivate struct PerformedLoginOutcome: Sendable {
    let id: UUID
    let scope: SecretScope
    let isAdmin: Bool
    let aclPermissions: UInt8
    let firmwareLevel: UInt8?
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
  ) async throws -> PerformedLoginOutcome {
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
    let key: PublicKey
    do {
      key = try PublicKey(data: publicKey)
    } catch {
      throw RemoteNodeError.loginFailed(error.localizedDescription)
    }
    return try await Self.performLogin(
      host: host,
      target: .node(
        publicKey: key,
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

  private func requestNeighbours(
    sessionID: UUID,
    page: FfiNeighboursPage?,
    orderBy: UInt8,
    pubkeyPrefixLength: UInt8,
    priority: MeshRequestPriority
  ) async throws -> MC1Services.NeighboursResponse {
    let session = try await requireActiveSession(sessionID)
    let target = try makeRemoteTarget(publicKey: session.publicKey, priority: priority)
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
  ) async throws -> PerformedLoginOutcome {
    let observer = onRetryingViaFlood.map(FloodRetryBridgeObserver.init)
    let outcome = try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.loginRemote(
        target: target,
        onFloodRetry: observer,
        clock: clock,
        cancel: cancel
      )
    }
    guard let id = UUID(ffiBytes: outcome.id) else {
      throw RemoteNodeError.invalidResponse
    }
    return PerformedLoginOutcome(
      id: id,
      scope: outcome.scope,
      isAdmin: outcome.isAdmin,
      aclPermissions: outcome.aclPermissions,
      firmwareLevel: outcome.firmwareLevel
    )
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

  @discardableResult
  private func requireConnectedRadio() throws -> UUID {
    guard let activeRadioID = host.connectionState.radioIDOrNil,
          radioID == nil || radioID == activeRadioID else {
      throw RemoteNodeError.notConnected
    }
    return activeRadioID
  }

  private func performRemoteCLI(
    target: FfiCliTarget,
    command: String,
    timeout: Duration?
  ) async throws -> String {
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

  private static func durationToMilliseconds(_ duration: Duration) -> UInt64 {
    let (seconds, attoseconds) = duration.components
    guard seconds >= 0 else { return 1 }
    let wholeMs = UInt64(seconds) * 1000
    let fracMs = UInt64(max(0, attoseconds) / 1_000_000_000_000_000)
    return max(1, wholeMs + fracMs)
  }
}

public final class RoomServerService: Sendable {
  private static let eventBufferCapacity = 128

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let radioID: UUID?
  private let ownsEventHub: Bool
  private let cancellationToken: CancellationToken?
  let eventHub: StreamBroadcastHub<RoomServerEvent>

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    radioID: UUID? = nil
  ) {
    self.host = host
    self.dataStore = dataStore ?? host.dataStore
    self.radioID = radioID
    ownsEventHub = true
    cancellationToken = nil
    eventHub = StreamBroadcastHub<RoomServerEvent>(
      bufferingPolicy: .bufferingNewest(RoomServerService.eventBufferCapacity)
    )
  }

  init(
    host: RustRuntimeHost,
    dataStore: RustDataStore,
    radioID: UUID,
    sharedEventHub: StreamBroadcastHub<RoomServerEvent>,
    cancellationToken: CancellationToken
  ) {
    self.host = host
    self.dataStore = dataStore
    self.radioID = radioID
    ownsEventHub = false
    self.cancellationToken = cancellationToken
    eventHub = sharedEventHub
  }

  deinit {
    if ownsEventHub {
      eventHub.close()
    }
  }

  public func events() -> AsyncStream<RoomServerEvent> {
    eventHub.makeStream(scopedTo: cancellationToken)
  }

  func publishMessageStatus(rawMessageID: Data, status ffiStatus: MC1FFIBindings.RoomMessageStatus) {
    guard let messageID = UUID(ffiBytes: rawMessageID) else {
      return
    }
    eventHub.publish(.statusUpdated(messageID: messageID, status: RoomMessageStatus(ffi: ffiStatus)))
  }

  func publishConnectionRecovered(rawSessionID: Data) {
    guard let sessionID = UUID(ffiBytes: rawSessionID) else { return }
    eventHub.publish(.connectionRecovered(sessionID: sessionID))
  }

  func closeEvents() {
    if ownsEventHub {
      eventHub.close()
    }
  }

  public func joinRoom(
    radioID: UUID,
    contact: ContactDTO,
    password: String?,
    rememberPassword: Bool = true,
    pathLength: UInt8 = 0,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> RoomMembershipDTO {
    guard self.radioID == nil || radioID == self.radioID,
          contact.radioID == radioID,
          host.connectionState.radioIDOrNil == radioID else {
      throw RemoteNodeError.notConnected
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
    guard let membership = try await dataStore.fetchRoomMembership(id: outcome.id) else {
      throw RemoteNodeError.sessionNotFound
    }
    return membership
  }

  public func reconnectRoom(
    sessionID: UUID,
    pathLength: UInt8 = 0,
    onRetryingViaFlood: (@Sendable () -> Void)? = nil
  ) async throws -> RoomMembershipDTO {
    try requireConnectedRadio()
    let outcome = try await RemoteNodeService.performLogin(
      host: host,
      target: .reconnectRoom(
        roomMembershipId: sessionID.ffiBytes,
        useFloodOverride: pathLength == ProtocolLimits.floodPathSentinel
      ),
      onRetryingViaFlood: onRetryingViaFlood
    )
    guard let membership = try await dataStore.fetchRoomMembership(id: outcome.id) else {
      throw RemoteNodeError.sessionNotFound
    }
    return membership
  }

  public func leaveRoom(sessionID: UUID) async throws {
    try requireConnectedRadio()
    let rawID = sessionID.ffiBytes
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.leaveRoom(roomMembershipId: rawID, clock: clock)
      }
    } catch {
      throw RustErrorBridge.mapRemoteNodeError(error)
    }
  }

  public func refreshMessages(for room: RoomMembershipDTO) async throws {
    guard radioID == nil || room.radioID == radioID,
          host.connectionState.radioIDOrNil == room.radioID else {
      throw RemoteNodeError.notConnected
    }
    let rawID = room.id.ffiBytes
    try await host.runRemoteAsyncOp { runtime, clock, cancel in
      try await runtime.refreshRoomMessages(
        roomMembershipId: rawID,
        clock: clock,
        cancel: cancel
      )
    }
  }

  public func postMessage(sessionID: UUID, text: String) async throws -> RoomMessageDTO {
    guard let activeRadioID = host.connectionState.radioIDOrNil,
          radioID == nil || radioID == activeRadioID else {
      throw RemoteNodeError.notConnected
    }
    let messageID = UUID()
    let rawRoomMembershipID = sessionID.ffiBytes
    let rawMessageID = messageID.ffiBytes
    do {
      let record = try await host.runAsyncOp { runtime, clock in
        try await runtime.postRoomMessageReturning(
          roomMembershipId: rawRoomMembershipID,
          messageId: rawMessageID,
          text: text,
          clock: clock
        )
      }
      return try RoomMessageDTO(ffi: record)
    } catch {
      throw RustErrorBridge.mapRemoteNodeError(error)
    }
  }

  public func clearConversation(radioID: UUID, sessionID: UUID) async throws {
    try await dataStore.clearRoomConversation(radioID: radioID, sessionID: sessionID)
  }

  public func clearConversation(sessionID: UUID) async throws {
    if let targetRadioID = radioID ?? host.connectionState.radioIDOrNil {
      try await dataStore.clearRoomConversation(radioID: targetRadioID, sessionID: sessionID)
    } else {
      try await dataStore.clearRoomConversation(sessionID: sessionID)
    }
  }

  public func retryMessage(id: UUID) async throws -> RoomMessageDTO {
    try requireConnectedRadio()
    let rawMessageID = id.ffiBytes
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.retryRoomMessage(messageId: rawMessageID, clock: clock)
      }
    } catch {
      throw RustErrorBridge.mapRemoteNodeError(error)
    }
    guard let updated = try await dataStore.fetchRoomMessage(id: id) else {
      throw RemoteNodeError.invalidResponse
    }
    return updated
  }

  public func fetchMessages(
    sessionID: UUID,
    limit: Int? = nil,
    offset: Int? = nil
  ) async throws -> [RoomMessageDTO] {
    guard let targetRadioID = radioID ?? host.connectionState.radioIDOrNil else {
      throw RemoteNodeError.notConnected
    }
    return try await fetchMessages(
      radioID: targetRadioID,
      sessionID: sessionID,
      limit: limit,
      offset: offset
    )
  }

  public func fetchMessagePage(
    radioID targetRadioID: UUID,
    sessionID: UUID,
    direction: MessagePageDirection = .before,
    cursor: RoomMessagePageCursor? = nil,
    offset: Int = 0,
    limit: Int
  ) async throws -> RoomMessageWindowPage {
    try await dataStore.fetchRoomMessageWindowPage(
      radioID: targetRadioID,
      roomMembershipID: sessionID,
      direction: direction,
      cursor: cursor,
      offset: offset,
      limit: limit
    )
  }

  public func fetchMessages(
    radioID targetRadioID: UUID,
    sessionID: UUID,
    limit: Int? = nil,
    offset: Int? = nil
  ) async throws -> [RoomMessageDTO] {
    try await dataStore.fetchRoomMessages(
      radioID: targetRadioID,
      roomMembershipID: sessionID,
      limit: limit,
      offset: offset
    )
  }

  public func markAsRead(sessionID: UUID) async throws {
    try await dataStore.resetRoomUnreadCount(sessionID)
  }

  private func requireConnectedRadio() throws {
    guard let activeRadioID = host.connectionState.radioIDOrNil,
          radioID == nil || radioID == activeRadioID else {
      throw RemoteNodeError.notConnected
    }
  }
}

public final class BinaryProtocolService: Sendable {
  public let host: RustRuntimeHost
  public let radioID: UUID?

  public init(host: RustRuntimeHost, radioID: UUID? = nil) {
    self.host = host
    self.radioID = radioID
  }

  @discardableResult
  private func requireActiveRadio() throws -> UUID {
    guard let activeRadioID = host.connectionState.radioIDOrNil,
          radioID == nil || radioID == activeRadioID else {
      throw MeshCoreError.notConnected
    }
    return radioID ?? activeRadioID
  }

  public func getSelfTelemetry() async throws -> MC1Services.TelemetryResponse {
    try requireActiveRadio()
    do {
      let decoded = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.getSelfTelemetry(clock: clock, cancel: cancel)
      }
      return MC1Services.TelemetryResponse(ffi: decoded)
    } catch {
      throw RustErrorBridge.mapMeshCoreError(error)
    }
  }

  public func requestTelemetry(
    from publicKey: Data,
    priority: MeshRequestPriority = .interactive
  ) async throws -> MC1Services.TelemetryResponse {
    try requireActiveRadio()
    let target: FfiRemoteTarget
    do {
      target = try makeRemoteTarget(publicKey: publicKey, priority: priority)
    } catch {
      throw MeshCoreError.invalidInput("Invalid public key length: \(publicKey.count)")
    }
    do {
      let decoded = try await host.runRemoteAsyncOp { runtime, clock, cancel in
        try await runtime.requestRemoteTelemetry(
          target: target,
          clock: clock,
          cancel: cancel
        )
      }
      return MC1Services.TelemetryResponse(ffi: decoded)
    } catch {
      throw RustErrorBridge.mapMeshCoreError(error)
    }
  }

  public func sendTrace(
    tag: UInt32? = nil,
    authCode: UInt32 = 0,
    hashWidth: TraceHashWidth = .oneByte,
    path: Data = Data()
  ) async throws -> MC1Services.MessageSentInfo {
    _ = try requireActiveRadio()
    let resolvedTag = tag ?? host.nextTraceTag()
    let ffiHashWidth = hashWidth.ffiValue
    do {
      let info = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.sendTrace(
          tag: resolvedTag,
          authCode: authCode,
          hashWidth: ffiHashWidth,
          path: path,
          clock: clock,
          cancel: cancel
        )
      }
      return MC1Services.MessageSentInfo(ffi: info)
    } catch {
      throw RustErrorBridge.mapMeshCoreError(error)
    }
  }

  public func executeTrace(
    tag: UInt32? = nil,
    authCode: UInt32 = 0,
    hashWidth: TraceHashWidth = .oneByte,
    path: Data = Data(),
    mode: MC1Services.TraceExecutionMode
  ) async throws -> MC1Services.TraceExecutionResult {
    let activeRadioID = try requireActiveRadio()
    let resolvedTag = tag ?? host.nextTraceTag()
    let ffiRadioID = RadioId(activeRadioID)
    let ffiMode = mode.ffiValue
    let ffiHashWidth = hashWidth.ffiValue
    do {
      let output = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.executeTrace(
          radioId: ffiRadioID,
          tag: resolvedTag,
          hashWidth: ffiHashWidth,
          path: path,
          mode: ffiMode,
          clock: clock,
          authCode: authCode,
          cancel: cancel
        )
      }
      return MC1Services.TraceExecutionResult(ffi: output)
    } catch {
      throw RustErrorBridge.mapMeshCoreError(error)
    }
  }
}
