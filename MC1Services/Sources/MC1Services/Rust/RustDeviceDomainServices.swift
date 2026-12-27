import Foundation
internal import MC1FFIBindings
import Synchronization

public actor SettingsService {
  public enum RadioWiFiStatus: Sendable, Equatable {
    case unavailable
    case supported(enabled: Bool, networkName: String?, associated: Bool, ipAddress: String?)
  }

  private static let gpsCustomVarKey = "gps"
  private static let gpsEnabledValue = "1"
  private static let hzPerKHz: UInt32 = 1000
  private static let kHzPerMHz = 1000.0

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public nonisolated let radioID: UUID
  private let lifetime: ServiceLifetime

  private let eventHub = StreamBroadcastHub<SettingsEvent>(bufferingPolicy: .unbounded)

  public init(
    host: RustRuntimeHost,
    radioID: UUID,
    dataStore: RustDataStore? = nil,
    lifetime: ServiceLifetime = ServiceLifetime()
  ) {
    self.host = host
    self.radioID = radioID
    self.dataStore = dataStore ?? RustDataStore(host: host)
    self.lifetime = lifetime
  }

  deinit {
    eventHub.close()
  }

  public func events() -> AsyncStream<SettingsEvent> {
    eventHub.makeStream()
  }

  nonisolated func closeEvents() {
    eventHub.close()
  }

  public func getBattery() async throws -> MC1Services.BatteryInfo {
    let ffi = try await runSettingsOp { runtime, clock in
      try await runtime.getBattery(clock: clock)
    }
    return MC1Services.BatteryInfo(ffi: ffi)
  }

  public func queryDevice() async throws -> MC1Services.DeviceCapabilities {
    let ffi = try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.queryDevice(clock: clock, cancel: cancel)
    }
    return MC1Services.DeviceCapabilities(ffi: ffi)
  }

  public func getSelfInfo() async throws -> MC1Services.SelfInfo {
    let ffi = try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.refreshDeviceInfo(clock: clock, cancel: cancel)
    }
    return MC1Services.SelfInfo(ffi: ffi)
  }

  public func refreshDeviceInfo() async throws {
    let info = try await getSelfInfo()
    eventHub.publish(.deviceObserved(info))
  }

  public func getTime() async throws -> Date {
    let seconds = try await runSettingsOp { runtime, clock in
      try await runtime.getTime(clock: clock)
    }
    return Date(timeIntervalSince1970: TimeInterval(seconds))
  }

  public func setTime(_ date: Date = .now) async throws {
    let unixSecs = UInt32(clamping: max(0, Int64(date.timeIntervalSince1970)))
    try await applyRadioWrite(.setTime(unixSecs: unixSecs))
  }

  public func getCustomVars() async throws -> [String: String] {
    try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.getCustomVars(clock: clock, cancel: cancel)
    }
  }

  public func setCustomVar(key: String, value: String) async throws {
    try await applyRadioWrite(.setCustomVar(key: key, value: value))
  }

  public func getStatsRadio() async throws -> MC1Services.RadioStats {
    let ffi = try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.getStatsRadio(clock: clock, cancel: cancel)
    }
    return MC1Services.RadioStats(ffi: ffi)
  }

  public func getDefaultFloodScope() async throws -> String? {
    try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.getDefaultFloodScope(clock: clock, cancel: cancel)
    }
  }

  @discardableResult
  public func setDefaultFloodScopeVerified(name: String?) async throws -> String? {
    let updated = try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.setDefaultFloodScope(name: name, clock: clock, cancel: cancel)
    }
    eventHub.publish(.defaultFloodScopeUpdated(updated))
    return updated
  }

  @discardableResult
  public func setPathHashModeVerified(_ mode: UInt8) async throws -> UInt8 {
    let updated = try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.setPathHashMode(mode: mode, clock: clock, cancel: cancel)
    }
    eventHub.publish(.pathHashModeUpdated(updated))
    return updated
  }

  public func getAutoAddConfig() async throws -> MC1Services.AutoAddConfig {
    let config = try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.getAutoAddConfig(clock: clock, cancel: cancel)
    }
    return MC1Services.AutoAddConfig(ffi: config)
  }

  public func refreshAutoAddConfig() async throws {
    let config = try await getAutoAddConfig()
    eventHub.publish(.autoAddConfigUpdated(config))
  }

  @discardableResult
  public func setAutoAddConfigVerified(
    _ config: MC1Services.AutoAddConfig
  ) async throws -> MC1Services.AutoAddConfig {
    let ffiConfig = config.ffiValue
    let updated = try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.setAutoAddConfig(config: ffiConfig, clock: clock, cancel: cancel)
    }
    let result = MC1Services.AutoAddConfig(ffi: updated)
    eventHub.publish(.autoAddConfigUpdated(result))
    return result
  }

  public func getDeviceGPSState() async throws -> DeviceGPSState {
    let vars = try await getCustomVars()
    guard let gpsValue = vars[Self.gpsCustomVarKey] else {
      return DeviceGPSState(isSupported: false, isEnabled: false)
    }
    let trimmed = gpsValue.trimmingCharacters(in: .whitespacesAndNewlines)
    return DeviceGPSState(isSupported: true, isEnabled: trimmed == Self.gpsEnabledValue)
  }

  @discardableResult
  public func setDeviceGPSEnabledVerified(_ enabled: Bool) async throws -> DeviceGPSState {
    let state = try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.setDeviceGpsEnabled(enabled: enabled, clock: clock, cancel: cancel)
    }
    return DeviceGPSState(isSupported: state.isSupported, isEnabled: state.isEnabled)
  }

  @discardableResult
  public func applyRadioPresetVerified(_ preset: RadioPreset) async throws -> MC1Services.SelfInfo {
    let isCatalogPreset = RadioPresets.all.contains { $0.id == preset.id }
      || RadioPresets.repeatPresets.contains { $0.id == preset.id }
    if isCatalogPreset {
      try await applyRadioWrite(.applyRadioPreset(presetId: preset.id))
    } else {
      let current = try await requireCurrentDevice()
      let clientRepeat: Bool? = current.supportsClientRepeat ? (preset.repeatSectionHeader != nil) : nil
      try await applyRadioWrite(
        .setRadioParams(
          frequencyKhz: preset.frequencyKHz,
          bandwidthHz: preset.bandwidthHz,
          spreadingFactor: preset.spreadingFactor,
          codingRate: preset.codingRate,
          clientRepeat: clientRepeat,
          appliedRadioPresetId: preset.id,
          preserveLiveRepeat: false
        )
      )
      if let pathHashSize = preset.pathHashSize,
         (1...3).contains(pathHashSize),
         current.supportsPathHashMode {
        _ = try await setPathHashModeVerified(UInt8(pathHashSize - 1))
      }
    }
    let device = try await requireCurrentDevice()
    eventHub.publish(
      .radioUpdated(
        SettingsEvent.RadioChange(
          frequencyKHz: device.frequency,
          bandwidthHz: device.bandwidth,
          spreadingFactor: device.spreadingFactor,
          codingRate: device.codingRate,
          catalogStamp: .set(preset.id)
        )
      )
    )
    eventHub.publish(.clientRepeatUpdated(device.clientRepeat))
    return Self.makeSelfInfo(from: device)
  }

  public func applyRadioPreset(_ preset: RadioPreset) async throws {
    _ = try await applyRadioPresetVerified(preset)
  }

  @discardableResult
  public func setRadioParamsVerified(
    frequencyKHz: UInt32,
    bandwidthKHz: UInt32,
    spreadingFactor: UInt8,
    codingRate: UInt8,
    clientRepeat: Bool? = nil,
    appliedRadioPresetID: String? = nil,
    preserveLiveRepeat: Bool = false
  ) async throws -> MC1Services.SelfInfo {
    try await applyRadioWrite(
      .setRadioParams(
        frequencyKhz: frequencyKHz,
        bandwidthHz: bandwidthKHz,
        spreadingFactor: spreadingFactor,
        codingRate: codingRate,
        clientRepeat: clientRepeat,
        appliedRadioPresetId: appliedRadioPresetID,
        preserveLiveRepeat: preserveLiveRepeat
      )
    )
    let device = try await requireCurrentDevice()
    let stamp: SettingsEvent.CatalogStamp = if let appliedRadioPresetID {
      .set(appliedRadioPresetID)
    } else {
      .reconcile
    }
    eventHub.publish(
      .radioUpdated(
        SettingsEvent.RadioChange(
          frequencyKHz: device.frequency,
          bandwidthHz: device.bandwidth,
          spreadingFactor: device.spreadingFactor,
          codingRate: device.codingRate,
          catalogStamp: stamp
        )
      )
    )
    if clientRepeat != nil {
      eventHub.publish(.clientRepeatUpdated(device.clientRepeat))
    }
    return Self.makeSelfInfo(from: device)
  }

  @discardableResult
  public func setRadioFrequencyVerified(
    frequencyKHz: UInt32,
    clientRepeat: Bool? = nil
  ) async throws -> MC1Services.SelfInfo {
    try await applyRadioWrite(
      .setRadioFrequency(frequencyKhz: frequencyKHz, clientRepeat: clientRepeat)
    )
    let device = try await requireCurrentDevice()
    eventHub.publish(
      .radioUpdated(
        SettingsEvent.RadioChange(
          frequencyKHz: device.frequency,
          bandwidthHz: device.bandwidth,
          spreadingFactor: device.spreadingFactor,
          codingRate: device.codingRate,
          catalogStamp: .reconcile
        )
      )
    )
    if clientRepeat != nil {
      eventHub.publish(.clientRepeatUpdated(device.clientRepeat))
    }
    return Self.makeSelfInfo(from: device)
  }

  @discardableResult
  public func setTxPowerVerified(_ power: Int8) async throws -> MC1Services.SelfInfo {
    try await applyRadioWrite(.setTxPower(power: power))
    let info = try await getSelfInfo()
    guard info.txPower == power else {
      throw SettingsServiceError.verificationFailed(expected: "\(power)", actual: "\(info.txPower)")
    }
    eventHub.publish(.txPowerUpdated(info.txPower))
    return info
  }

  @discardableResult
  public func setNodeNameVerified(_ name: String) async throws -> MC1Services.SelfInfo {
    try await applyRadioWrite(.setNodeName(name: name))
    let device = try await requireCurrentDevice()
    eventHub.publish(.nameUpdated(device.nodeName))
    return Self.makeSelfInfo(from: device)
  }

  @discardableResult
  public func setLocationVerified(latitude: Double, longitude: Double) async throws -> MC1Services.SelfInfo {
    try await applyLocationWrite(.setLocation(latitude: latitude, longitude: longitude, manual: false))
  }

  @discardableResult
  public func setManualLocationVerified(latitude: Double, longitude: Double) async throws -> MC1Services.SelfInfo {
    try await applyLocationWrite(.setLocation(latitude: latitude, longitude: longitude, manual: true))
  }

  @discardableResult
  public func setLatitudeVerified(_ latitude: Double) async throws -> MC1Services.SelfInfo {
    try await applyLocationWrite(.setLatitude(latitude: latitude))
  }

  @discardableResult
  public func setLongitudeVerified(_ longitude: Double) async throws -> MC1Services.SelfInfo {
    try await applyLocationWrite(.setLongitude(longitude: longitude))
  }

  private func applyLocationWrite(_ write: FfiRadioWrite) async throws -> MC1Services.SelfInfo {
    try await applyRadioWrite(write)
    let device = try await requireCurrentDevice()
    eventHub.publish(.coordinatesUpdated(latitude: device.latitude, longitude: device.longitude))
    return Self.makeSelfInfo(from: device)
  }

  @discardableResult
  public func setOtherParamsVerified(
    autoAddContacts: Bool,
    telemetryModes: TelemetryModes,
    advertLocationPolicy: AdvertLocationPolicy,
    multiAcks: UInt8
  ) async throws -> MC1Services.SelfInfo {
    let intent = MC1Services.OtherParamsIntent(
      manualAddContacts: !autoAddContacts,
      telemetryModeBase: telemetryModes.base,
      telemetryModeLocation: telemetryModes.location,
      telemetryModeEnvironment: telemetryModes.environment,
      advertisementLocationPolicy: advertLocationPolicy.rawValue,
      multiAcks: multiAcks
    )
    let normalized = intent.normalized()
    try await applyRadioWrite(.applyOtherParams(intent: normalized.ffiValue))
    let device = try await requireCurrentDevice()
    eventHub.publish(.otherParamsUpdated(normalized))
    return Self.makeSelfInfo(from: device)
  }

  @discardableResult
  public func setOtherParamsVerified(
    autoAddContacts: Bool,
    telemetryModes: TelemetryModes,
    shareLocationPublicly: Bool,
    multiAcks: UInt8
  ) async throws -> MC1Services.SelfInfo {
    let policy: AdvertLocationPolicy = shareLocationPublicly ? .share : .none
    return try await setOtherParamsVerified(
      autoAddContacts: autoAddContacts,
      telemetryModes: telemetryModes,
      advertLocationPolicy: policy,
      multiAcks: multiAcks
    )
  }

  public func setOtherParamsVerified(
    autoAddContacts: Bool? = nil,
    telemetryModeBase: UInt8? = nil,
    telemetryModeLocation: UInt8? = nil,
    telemetryModeEnvironment: UInt8? = nil,
    advertLocationPolicy: AdvertLocationPolicy? = nil,
    advertLocationPolicyRaw: UInt8? = nil,
    multiAcks: UInt8? = nil
  ) async throws {
    let resolvedPolicy = advertLocationPolicyRaw ?? advertLocationPolicy?.rawValue
    let intent = MC1Services.OtherParamsIntent(
      manualAddContacts: autoAddContacts.map { !$0 },
      telemetryModeBase: telemetryModeBase,
      telemetryModeLocation: telemetryModeLocation,
      telemetryModeEnvironment: telemetryModeEnvironment,
      advertisementLocationPolicy: resolvedPolicy,
      multiAcks: multiAcks
    )
    let normalized = intent.normalized()
    try await applyRadioWrite(.applyOtherParams(intent: normalized.ffiValue))
    eventHub.publish(.otherParamsUpdated(normalized))
  }

  public func setBlePin(_ pin: UInt32) async throws {
    try await applyRadioWrite(.setDevicePin(pin: pin))
  }

  public func runCliCommand(_ command: String) async throws -> String {
    try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.runRadioCliCommand(command: command, clock: clock, cancel: cancel)
    }
  }

  public func powerOff() async throws {
    try await applyRadioWrite(.powerOff)
  }

  public func reboot() async throws {
    try await applyRadioWrite(.reboot)
  }

  // MARK: - Radio WiFi

  public func readRadioWiFiStatus() async throws -> RadioWiFiStatus {
    let status = try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.readRadioWifiStatus(clock: clock, cancel: cancel)
    }
    switch status {
    case .unavailable:
      return .unavailable
    case let .supported(enabled, networkName, associated, ipAddress):
      return .supported(
        enabled: enabled,
        networkName: networkName,
        associated: associated,
        ipAddress: ipAddress
      )
    }
  }

  public func readRadioWiFiCredentials() async throws -> RustRadioWiFiCredentials {
    let credentials = try await runSettingsOp { runtime, clock in
      try await runtime.readRadioWifiCredentials(clock: clock)
    }
    return RustRadioWiFiCredentials(ffi: credentials)
  }

  public func setRadioWiFiEnabled(_ enabled: Bool) async throws {
    try await applyRadioWrite(.setWiFiEnabled(enabled: enabled))
  }

  public func saveRadioWiFiCredentials(ssid: String?, password: String?) async throws {
    let encodedPassword = password.map { Data($0.utf8) }
    try await applyRadioWrite(.saveWiFiCredentials(ssid: ssid, password: encodedPassword))
  }

  public func clearRadioWiFi() async throws {
    try await applyRadioWrite(.clearWiFi)
  }

  public func importIdentityKey(_ privateKey64: Data) async throws {
    guard lifetime.isActive, host.connectionState.radioIDOrNil == radioID else {
      throw SettingsServiceError.notConnected
    }
    do {
      try await host.runWrite { [host] runtime in
        try runtime.importIdentityKey(privateKey64: privateKey64, clock: host.currentClock())
      }
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  private func runSettingsOp<T: Sendable>(
    _ body: @Sendable (Mc1Runtime, EngineClock) async throws -> T
  ) async throws -> T {
    guard lifetime.isActive, host.connectionState.radioIDOrNil == radioID else {
      throw SettingsServiceError.notConnected
    }
    do {
      return try await host.runAsyncOp(body)
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  private func runCancellableSettingsOp<T: Sendable>(
    _ body: @Sendable (Mc1Runtime, EngineClock, FfiCancelToken) async throws -> T
  ) async throws -> T {
    guard lifetime.isActive, host.connectionState.radioIDOrNil == radioID else {
      throw SettingsServiceError.notConnected
    }
    do {
      return try await host.runCancellableAsyncOp(body)
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  private func applyRadioWrite(_ write: FfiRadioWrite) async throws {
    try await runSettingsOp { runtime, clock in
      try await runtime.applyRadioWrite(write: write, clock: clock)
    }
  }

  private func requireCurrentDevice() async throws -> DeviceDTO {
    guard lifetime.isActive, let device = try await dataStore.fetchDevice(radioID: radioID) else {
      throw SettingsServiceError.notConnected
    }
    return device
  }

  private static func makeSelfInfo(from device: DeviceDTO) -> MC1Services.SelfInfo {
    MC1Services.SelfInfo(
      advertisementType: ContactType.chat.rawValue,
      txPower: device.txPower,
      maxTxPower: device.maxTxPower,
      publicKey: device.publicKey,
      latitude: device.latitude,
      longitude: device.longitude,
      multiAcks: device.multiAcks,
      advertisementLocationPolicy: device.advertLocationPolicy,
      telemetryModeEnvironment: device.telemetryModeEnv,
      telemetryModeLocation: device.telemetryModeLoc,
      telemetryModeBase: device.telemetryModeBase,
      manualAddContacts: device.manualAddContacts,
      radioFrequency: Double(device.frequency) / kHzPerMHz,
      radioBandwidth: Double(device.bandwidth) / Double(hzPerKHz),
      radioSpreadingFactor: device.spreadingFactor,
      radioCodingRate: device.codingRate,
      name: device.nodeName
    )
  }
}

private final class ConfigImportProgressBridgeObserver: FfiConfigImportProgressObserver {
  private let callback: @Sendable (ImportProgress) -> Void

  init(callback: @escaping @Sendable (ImportProgress) -> Void) {
    self.callback = callback
  }

  func onProgress(step: ConfigImportStep, current: UInt32, total: UInt32) {
    callback(
      ImportProgress(
        step: ImportStep(ffi: step),
        current: Int(current),
        total: Int(total)
      )
    )
  }
}

public actor NodeConfigService {
  private static let kHzPerMHz = 1000.0

  public let host: RustRuntimeHost
  private let lifetime: ServiceLifetime

  public init(host: RustRuntimeHost, lifetime: ServiceLifetime = ServiceLifetime()) {
    self.host = host
    self.lifetime = lifetime
  }

  public func exportConfig(sections: ConfigSections) async throws -> MeshCoreNodeConfig {
    try lifetime.checkActive()
    let ffiSections = sections.ffiValue
    let json: String
    do {
      json = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.exportNodeConfig(
          sections: ffiSections,
          clock: clock,
          cancel: cancel
        )
      }
    } catch {
      throw RustErrorBridge.mapNodeConfigError(error)
    }
    return try JSONDecoder().decode(MeshCoreNodeConfig.self, from: Data(json.utf8))
  }

  public func previewImport(
    _ config: MeshCoreNodeConfig,
    sections: ConfigSections
  ) async throws -> ImportPreview {
    try lifetime.checkActive()
    let json = try Self.encodeNodeConfig(config)
    let ffiSections = sections.ffiValue
    do {
      let overwritesExisting = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.previewNodeConfigImport(
          nodeConfigJson: json,
          sections: ffiSections,
          clock: clock,
          cancel: cancel
        )
      }
      return ImportPreview(channelsOverwriteExisting: overwritesExisting)
    } catch {
      throw RustErrorBridge.mapNodeConfigError(error)
    }
  }

  public func importConfig(
    _ config: MeshCoreNodeConfig,
    sections: ConfigSections,
    radioID: UUID,
    onProgress: (@Sendable (ImportProgress) -> Void)? = nil
  ) async throws {
    try lifetime.checkActive()
    guard host.connectionState.radioIDOrNil == radioID else {
      throw SettingsServiceError.notConnected
    }
    let json = try Self.encodeNodeConfig(config)
    let ffiSections = sections.ffiValue
    let observer = onProgress.map(ConfigImportProgressBridgeObserver.init)
    do {
      try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.importNodeConfig(
          nodeConfigJson: json,
          sections: ffiSections,
          progress: observer,
          clock: clock,
          cancel: cancel
        )
      }
    } catch {
      throw RustErrorBridge.mapNodeConfigError(error)
    }
  }

  public static func buildRadioSettings(from info: SelfInfo) -> MeshCoreNodeConfig.RadioSettings {
    MeshCoreNodeConfig.RadioSettings(
      frequency: UInt32((info.radioFrequency * kHzPerMHz).rounded()),
      bandwidth: UInt32((info.radioBandwidth * kHzPerMHz).rounded()),
      spreadingFactor: info.radioSpreadingFactor,
      codingRate: info.radioCodingRate,
      txPower: info.txPower
    )
  }

  private static func encodeNodeConfig(_ config: MeshCoreNodeConfig) throws -> String {
    let encoder = JSONEncoder()
    encoder.outputFormatting = .sortedKeys
    let data = try encoder.encode(config)
    return String(decoding: data, as: UTF8.self)
  }
}

public actor AdvertisementService {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  private let notificationService: NotificationService?
  private var monitoredRadioID: UUID?
  private let eventHub = StreamBroadcastHub<AdvertisementEvent>(bufferingPolicy: .unbounded)

  public init(
    host: RustRuntimeHost,
    radioID: UUID? = nil,
    dataStore: RustDataStore? = nil,
    notificationService: NotificationService? = nil
  ) {
    self.host = host
    monitoredRadioID = radioID
    self.dataStore = dataStore ?? RustDataStore(host: host)
    self.notificationService = notificationService
  }

  deinit {
    eventHub.close()
  }

  public nonisolated func events() -> AsyncStream<AdvertisementEvent> {
    eventHub.makeStream()
  }

  public func startEventMonitoring(radioID: UUID) {
    monitoredRadioID = radioID
  }

  public func stopEventMonitoring() async {
    eventHub.close()
  }

  public func handleReturnToForeground() async {
    await host.appWillEnterForeground()
  }

  public func sendSelfAdvertisement(flood: Bool) async throws {
    if let monitoredRadioID, host.connectionState.radioIDOrNil != monitoredRadioID {
      throw AdvertisementError.notConnected
    }
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.applyRadioWrite(write: .sendAdvertisement(flood: flood), clock: clock)
      }
    } catch {
      throw RustErrorBridge.mapAdvertisementError(error)
    }
  }

  func handlePushEvent(_ event: PushEvent) async {
    switch event {
    case let .contactAdvertisementApplied(rawRadioID, publicKey):
      guard matchesMonitoredRadio(rawRadioID),
            let radioID = UUID(ffiBytes: rawRadioID) else { return }
      let contact = try? await dataStore.fetchContact(radioID: radioID, publicKey: publicKey)
      eventHub.publish(.contactUpdated(contact: contact, scope: nil))

    case let .newContactDiscovered(rawRadioID, rawContactID, _, name, contactTypeRaw, _):
      guard matchesMonitoredRadio(rawRadioID),
            let contactID = UUID(ffiBytes: rawContactID),
            let contactType = ContactType(rawValue: contactTypeRaw) else { return }
      eventHub.publish(.newContactDiscovered(name: name, contactID: contactID, contactType: contactType))
      eventHub.publish(.contactUpdated(contact: nil, scope: nil))

    case let .orphanDirectMessagesAdopted(rawRadioID, adopted):
      guard matchesMonitoredRadio(rawRadioID) else { return }
      let contactIDs = adopted.compactMap { UUID(ffiBytes: $0.contactId) }
      if !contactIDs.isEmpty {
        eventHub.publish(.orphanDirectMessagesAdopted(contactIDs: contactIDs))
        eventHub.publish(.conversationsChanged)
      }

    case let .nodeStorageFullChanged(rawRadioID, isFull):
      guard matchesMonitoredRadio(rawRadioID) else { return }
      eventHub.publish(.nodeStorageFullChanged(isFull: isFull))

    case let .contactsDeleted(rawRadioID, rawContactIDs, _):
      guard matchesMonitoredRadio(rawRadioID) else { return }
      let contactIDs = rawContactIDs.compactMap(UUID.init(ffiBytes:))
      if !contactIDs.isEmpty {
        await notificationService?.removeDeliveredNotifications(forContactIDs: Set(contactIDs))
        eventHub.publish(.contactDeletedCleanup(contactIDs: contactIDs))
        eventHub.publish(.contactUpdated(contact: nil, scope: nil))
      }

    case let .meshTraceData(ffiTraceInfo):
      guard let radioID = resolvedTraceRadioID() else { return }
      eventHub.publish(.traceResponse(traceInfo: MC1Services.TraceInfo(ffi: ffiTraceInfo), radioID: radioID))

    case let .traceSnrObserved(tag, localSnr, remoteSnr, rawRadioID):
      guard matchesMonitoredRadio(rawRadioID),
            let radioID = UUID(ffiBytes: rawRadioID) else { return }
      eventHub.publish(
        .traceSnrObserved(
          tag: tag,
          localSnr: localSnr,
          remoteSnr: remoteSnr,
          radioID: radioID
        )
      )

    default:
      break
    }
  }

  private func matchesMonitoredRadio(_ rawRadioID: Data) -> Bool {
    guard let monitoredRadioID else { return true }
    return UUID(ffiBytes: rawRadioID) == monitoredRadioID
  }

  private func resolvedTraceRadioID() -> UUID? {
    if let monitoredRadioID {
      return monitoredRadioID
    }
    switch host.connectionPhase {
    case let .syncing(_, radioID), let .ready(_, _, radioID, _):
      return radioID
    case .disconnected, .handshaking:
      return nil
    }
  }
}

public actor RxLogService {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  private var monitoredRadioID: UUID?
  private let regionUpdateHub = StreamBroadcastHub<[UUID]>(bufferingPolicy: .unbounded)

  public init(
    host: RustRuntimeHost,
    radioID: UUID? = nil,
    dataStore: RustDataStore? = nil
  ) {
    self.host = host
    monitoredRadioID = radioID
    self.dataStore = dataStore ?? RustDataStore(host: host)
  }

  deinit {
    regionUpdateHub.close()
  }

  public nonisolated func entryStream() -> AsyncStream<RxLogEntryDTO> {
    let rawStream = host.rxLogEntries()
    return AsyncStream(bufferingPolicy: .bufferingNewest(RustRuntimeHost.rxLogBufferCapacity)) { continuation in
      let task = Task {
        for await raw in rawStream {
          continuation.yield(RxLogEntryDTO(ffi: raw))
        }
        continuation.finish()
      }
      continuation.onTermination = { _ in
        task.cancel()
      }
    }
  }

  public nonisolated func regionUpdateEvents() -> AsyncStream<[UUID]> {
    regionUpdateHub.makeStream()
  }

  nonisolated func publishRegionUpdates(rawIDs: [Data]) {
    let ids = rawIDs.compactMap(UUID.init(ffiBytes:))
    if !ids.isEmpty {
      regionUpdateHub.publish(ids)
    }
  }

  public func startEventMonitoring(radioID: UUID) {
    monitoredRadioID = radioID
  }

  public func stopEventMonitoring() async {
    regionUpdateHub.close()
  }

  public func loadExistingEntries() async -> [RxLogEntryDTO] {
    guard let radioID = resolvedRadioID() else { return [] }
    return await (try? dataStore.fetchRxLogEntries(radioID: radioID)) ?? []
  }

  public func clearEntries() async {
    guard let radioID = resolvedRadioID() else { return }
    try? await dataStore.clearRxLogEntries(radioID: radioID)
  }

  private func resolvedRadioID() -> UUID? {
    if let monitoredRadioID {
      return monitoredRadioID
    }
    switch host.connectionPhase {
    case let .syncing(_, radioID), let .ready(_, _, radioID, _):
      return radioID
    case .disconnected, .handshaking:
      return nil
    }
  }
}

public actor HeardRepeatsService {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  private let eventHub = StreamBroadcastHub<HeardRepeatEvent>(bufferingPolicy: .unbounded)

  public init(
    host: RustRuntimeHost,
    radioID _: UUID? = nil,
    dataStore: RustDataStore? = nil
  ) {
    self.host = host
    self.dataStore = dataStore ?? RustDataStore(host: host)
  }

  deinit {
    eventHub.close()
  }

  public nonisolated func events() -> AsyncStream<HeardRepeatEvent> {
    eventHub.makeStream()
  }

  nonisolated func publish(rawMessageID: Data, count: Int64) {
    guard let messageID = UUID(ffiBytes: rawMessageID) else { return }
    eventHub.publish(HeardRepeatEvent(messageID: messageID, count: Int(clamping: count)))
  }

  public func stopEventMonitoring() {
    eventHub.close()
  }
}

public actor SyncCoordinator {
  private struct NotifiedEpochs {
    var contacts: UInt64
    var messages: UInt64
    var channels: UInt64
    var rooms: UInt64
  }

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let radioID: UUID?
  private let notificationService: NotificationService?
  private let containerLifetime: ReceiveScope.Lifetime?

  public nonisolated let initialSyncStage: RustRuntimeHost.ActiveSyncStage

  private let dataEventHub = StreamBroadcastHub<SyncDataEvent>(bufferingPolicy: .unbounded)
  private let scopeBox: Mutex<ReceiveScope>
  private let lastNotifiedEpochs: Mutex<NotifiedEpochs>
  private let isRetired = Mutex(false)
  private let pushEventsTask = Mutex<Task<Void, Never>?>(nil)
  private let dirtyEpochsTask = Mutex<Task<Void, Never>?>(nil)

  private var onSyncStarted: (@Sendable () async -> Void)?
  private var onSyncEnded: (@Sendable (_ succeeded: Bool) async -> Void)?
  private var onSyncPhaseChanged: (@Sendable @MainActor (_ phase: SyncPhase?) -> Void)?
  private var activeSyncStage: RustRuntimeHost.ActiveSyncStage
  private var reportedActivityStarted = false
  private var lastSyncSucceeded = true

  private nonisolated var isActive: Bool {
    !isRetired.withLock { $0 } && (containerLifetime?.isCurrent ?? true)
  }

  init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    radioID: UUID? = nil,
    notificationService: NotificationService? = nil,
    receiveScope: ReceiveScope? = nil,
    containerLifetime: ReceiveScope.Lifetime?,
    initialSyncStage suppliedStage: RustRuntimeHost.ActiveSyncStage? = nil,
    autoMonitorPushEvents: Bool = true
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    let fallbackRadioID = radioID ?? UUID()
    let resolvedScope = receiveScope ?? ReceiveScope(
      radioID: fallbackRadioID,
      link: ReceiveScope.Lifetime(),
      partition: containerLifetime ?? ReceiveScope.Lifetime()
    )
    let resolvedStage: RustRuntimeHost.ActiveSyncStage
    let pushStream: AsyncStream<PushEvent>?
    if autoMonitorPushEvents {
      let pair = host.pushEventsWithSyncStage(for: radioID)
      resolvedStage = pair.0
      pushStream = pair.1
    } else {
      resolvedStage = suppliedStage ?? .idle
      pushStream = nil
    }
    let epochStream = host.dirtyEpochUpdates()
    let initialEpochs = host.dirtyEpochs
    lastNotifiedEpochs = Mutex(
      NotifiedEpochs(
        contacts: initialEpochs.contacts,
        messages: initialEpochs.messages,
        channels: initialEpochs.channels,
        rooms: initialEpochs.rooms
      )
    )
    self.host = host
    self.dataStore = resolvedStore
    self.radioID = radioID
    self.notificationService = notificationService
    self.containerLifetime = containerLifetime
    initialSyncStage = resolvedStage
    activeSyncStage = resolvedStage
    scopeBox = Mutex(resolvedScope)

    if let pushStream {
      let pushTask = Task { [weak self] in
        for await event in pushStream {
          guard let self, !Task.isCancelled, self.isActive else { return }
          await self.handlePushEvent(event)
        }
      }
      pushEventsTask.withLock { $0 = pushTask }
    }

    let epochTask = Task { [weak self] in
      for await current in epochStream {
        guard let self, !Task.isCancelled, self.isActive else { return }
        let (contactsBumped, conversationsBumped) = self.lastNotifiedEpochs.withLock { previous in
          let contactsChanged = current.contacts > previous.contacts
          let conversationsChanged = current.messages > previous.messages
            || current.channels > previous.channels
            || current.rooms > previous.rooms
          previous.contacts = max(previous.contacts, current.contacts)
          previous.messages = max(previous.messages, current.messages)
          previous.channels = max(previous.channels, current.channels)
          previous.rooms = max(previous.rooms, current.rooms)
          return (contactsChanged, conversationsChanged)
        }
        if contactsBumped {
          self.dataEventHub.publish(.contactsChanged)
        }
        if conversationsBumped {
          self.dataEventHub.publish(.conversationsChanged)
        }
      }
    }
    dirtyEpochsTask.withLock { $0 = epochTask }
  }

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    radioID: UUID? = nil,
    notificationService: NotificationService? = nil,
    receiveScope: ReceiveScope? = nil
  ) {
    self.init(
      host: host,
      dataStore: dataStore,
      radioID: radioID,
      notificationService: notificationService,
      receiveScope: receiveScope,
      containerLifetime: nil
    )
  }

  deinit {
    isRetired.withLock { $0 = true }
    pushEventsTask.withLock { $0?.cancel() }
    dirtyEpochsTask.withLock { $0?.cancel() }
    scopeBox.withLock { $0.retireLink() }
    dataEventHub.close()
  }

  public nonisolated func dataEvents() -> AsyncStream<SyncDataEvent> {
    dataEventHub.makeStream()
  }

  public nonisolated func notifyContactsChanged() {
    guard isActive else { return }
    let current = host.dirtyEpochs
    lastNotifiedEpochs.withLock { previous in
      previous.contacts = max(previous.contacts, current.contacts)
    }
    dataEventHub.publish(.contactsChanged)
  }

  public nonisolated func notifyConversationsChanged(scope: ReceiveScope? = nil) {
    guard isActive else { return }
    if let scope, !scope.isCurrent { return }
    let current = host.dirtyEpochs
    lastNotifiedEpochs.withLock { previous in
      previous.messages = max(previous.messages, current.messages)
      previous.channels = max(previous.channels, current.channels)
      previous.rooms = max(previous.rooms, current.rooms)
    }
    dataEventHub.publish(.conversationsChanged)
  }

  public func setReceiveScope(_ scope: ReceiveScope) {
    scopeBox.withLock { current in
      if current != scope {
        current.retireLink()
      }
      current = scope
    }
  }

  public func retire() async {
    isRetired.withLock { $0 = true }
    let pushTask = pushEventsTask.withLock { task -> Task<Void, Never>? in
      let current = task
      current?.cancel()
      task = nil
      return current
    }
    let epochTask = dirtyEpochsTask.withLock { task -> Task<Void, Never>? in
      let current = task
      current?.cancel()
      task = nil
      return current
    }
    scopeBox.withLock { $0.retireLink() }
    dataEventHub.close()
    await pushTask?.value
    await epochTask?.value
    activeSyncStage = .idle
    reportedActivityStarted = false
    if let notificationService {
      await MainActor.run {
        notificationService.isSuppressingNotifications = false
      }
    }
  }

  func resetAfterCancelledErase() async {
    guard isActive else { return }
    let shouldReset = switch activeSyncStage {
    case .idle:
      false
    case .pollingMessages:
      true
    case .contactsAndChannels:
      if case .syncing = host.connectionState {
        false
      } else {
        true
      }
    }
    guard shouldReset else { return }
    lastSyncSucceeded = false
    await finishSyncRun()
  }

  public func setSyncActivityCallbacks(
    onStarted: @escaping @Sendable () async -> Void,
    onEnded: @escaping @Sendable (_ succeeded: Bool) async -> Void,
    onPhaseChanged: @escaping @Sendable @MainActor (_ phase: SyncPhase?) -> Void
  ) async {
    guard isActive else { return }
    onSyncStarted = onStarted
    onSyncEnded = onEnded
    onSyncPhaseChanged = onPhaseChanged
    switch activeSyncStage {
    case .idle:
      break
    case .contactsAndChannels:
      if !reportedActivityStarted {
        reportedActivityStarted = true
        await onStarted()
      }
    case .pollingMessages:
      await onPhaseChanged(.messages)
    }
  }

  private func currentScope(for eventRadioID: UUID) -> ReceiveScope {
    let current = scopeBox.withLock { $0 }
    if current.radioID == eventRadioID {
      return current
    }
    return ReceiveScope(
      radioID: eventRadioID,
      link: ReceiveScope.Lifetime(),
      partition: containerLifetime ?? ReceiveScope.Lifetime()
    )
  }

  private func matchesRadio(_ rawRadioID: Data) -> UUID? {
    guard let parsed = UUID(ffiBytes: rawRadioID) else { return nil }
    if let radioID, radioID != parsed {
      return nil
    }
    return parsed
  }

  func handlePushEvent(_ event: PushEvent) async {
    guard isActive else { return }
    switch event {
    case .syncActivityStarted:
      if let radioID, let hostRadioID = host.connectionState.radioIDOrNil, hostRadioID != radioID {
        return
      }
      await handleSyncActivityStarted()

    case let .syncCompleted(rawRadioID, result):
      guard let eventRadioID = matchesRadio(rawRadioID) else { return }
      lastSyncSucceeded = result.contacts != .failed
        && result.channels != .failed
        && result.messages != .failed
      await finishSyncRun()
      if result.contacts != .failed {
        notifyContactsChanged()
      }
      if result.channels != .failed || result.messages != .failed {
        notifyConversationsChanged(scope: currentScope(for: eventRadioID))
      }

    case let .syncExhausted(rawRadioID, _), let .radioEraseDeferred(rawRadioID):
      guard matchesRadio(rawRadioID) != nil else { return }
      lastSyncSucceeded = false
      await finishSyncRun()

    case .syncActivityEnded:
      await handleSyncActivityEnded()
      notifyContactsChanged()
      notifyConversationsChanged()

    case let .channelSlotOccupantsChanged(rawRadioID, changedSlots):
      guard let eventRadioID = matchesRadio(rawRadioID), !changedSlots.isEmpty else { return }
      notifyConversationsChanged(scope: currentScope(for: eventRadioID))

    case let .contactsDeleted(rawRadioID, rawContactIDs, clearStorageFull):
      guard !clearStorageFull,
            let eventRadioID = matchesRadio(rawRadioID),
            !rawContactIDs.isEmpty else { return }
      notifyConversationsChanged(scope: currentScope(for: eventRadioID))

    case .remoteSessionUpdated, .remoteSessionRemoved:
      notifyConversationsChanged()

    case let .connectionStateChanged(state):
      switch state {
      case .disconnected:
        lastSyncSucceeded = false
        await finishSyncRun()
      case let .ready(_, _, rawRadioID, _):
        guard matchesRadio(rawRadioID) != nil else { return }
        await finishSyncRun()
      case .handshaking, .syncing:
        break
      }

    case let .inboundMessageCommitted(rawRadioID, rawMessageID, rawContactID, channelIndex, suppressNotification):
      await handleInboundMessageCommitted(
        rawRadioID: rawRadioID,
        rawMessageID: rawMessageID,
        rawContactID: rawContactID,
        channelIndex: channelIndex,
        suppressNotification: suppressNotification
      )

    case let .roomMessageCommitted(rawRadioID, rawSessionID, rawMessageID, isFromSelf):
      await handleRoomMessageCommitted(
        rawRadioID: rawRadioID,
        rawSessionID: rawSessionID,
        rawMessageID: rawMessageID,
        isFromSelf: isFromSelf
      )

    case let .reactionCommitted(rawRadioID, rawMessageID, summary, rawContactID, _):
      await handleReactionCommitted(
        rawRadioID: rawRadioID,
        rawMessageID: rawMessageID,
        summary: summary,
        rawContactID: rawContactID
      )

    case let .newContactDiscovered(rawRadioID, rawContactID, _, name, contactTypeRaw, suppressNotification):
      guard matchesRadio(rawRadioID) != nil,
            !suppressNotification,
            let notificationService,
            let contactID = UUID(ffiBytes: rawContactID),
            let contactType = ContactType(rawValue: contactTypeRaw) else {
        return
      }
      await notificationService.postNewContactNotification(
        contactName: name,
        contactID: contactID,
        contactType: contactType
      )

    case let .orphanDirectMessagesAdopted(rawRadioID, adopted):
      await handleOrphanDirectMessagesAdopted(rawRadioID: rawRadioID, adopted: adopted)

    default:
      break
    }
  }

  private func handleSyncActivityStarted() async {
    lastSyncSucceeded = true
    guard activeSyncStage != .contactsAndChannels else { return }
    let wasPollingMessages = activeSyncStage == .pollingMessages
    activeSyncStage = .contactsAndChannels
    if let notificationService {
      await MainActor.run {
        notificationService.isSuppressingNotifications = true
      }
    }
    if wasPollingMessages {
      await onSyncPhaseChanged?(nil)
    }
    if let onSyncStarted {
      reportedActivityStarted = true
      await onSyncStarted()
    } else {
      reportedActivityStarted = false
    }
  }

  private func handleSyncActivityEnded() async {
    guard activeSyncStage == .contactsAndChannels else { return }
    activeSyncStage = .pollingMessages
    reportedActivityStarted = false
    await onSyncEnded?(lastSyncSucceeded)
    await onSyncPhaseChanged?(.messages)
  }

  private func finishSyncRun() async {
    let previousStage = activeSyncStage
    guard previousStage != .idle else { return }
    activeSyncStage = .idle
    reportedActivityStarted = false
    let succeeded = lastSyncSucceeded
    if let notificationService {
      await MainActor.run {
        notificationService.isSuppressingNotifications = false
        notificationService.scheduleBadgeUpdate()
      }
    }
    switch previousStage {
    case .idle:
      break
    case .contactsAndChannels:
      await onSyncEnded?(succeeded)
    case .pollingMessages:
      await onSyncPhaseChanged?(nil)
    }
  }

  private func handleInboundMessageCommitted(
    rawRadioID: Data,
    rawMessageID: Data,
    rawContactID: Data?,
    channelIndex: UInt8?,
    suppressNotification: Bool
  ) async {
    guard isActive,
          let eventRadioID = matchesRadio(rawRadioID),
          let messageID = UUID(ffiBytes: rawMessageID) else {
      return
    }
    let scope = currentScope(for: eventRadioID)
    guard scope.isCurrent,
          let message = try? await dataStore.fetchMessage(id: messageID),
          isActive, scope.isCurrent else {
      return
    }

    if let rawContactID,
       let contactID = UUID(ffiBytes: rawContactID),
       let contact = try? await dataStore.fetchContact(id: contactID),
       isActive, scope.isCurrent {
      if !suppressNotification, !contact.isBlocked, let notificationService {
        await notificationService.postDirectMessageNotification(
          from: contact.displayName,
          contactID: contact.id,
          messageText: message.text,
          messageID: message.id,
          isMuted: contact.isMuted,
          scope: scope
        )
        await MainActor.run {
          notificationService.scheduleBadgeUpdate()
        }
      }
      dataEventHub.publish(.directMessageReceived(message: message, contact: contact, scope: scope))
      notifyConversationsChanged(scope: scope)
    } else if let channelIndex {
      let channel = try? await dataStore.fetchChannel(radioID: eventRadioID, index: channelIndex)
      guard isActive, scope.isCurrent else { return }
      if !suppressNotification, let channel, let notificationService {
        await notificationService.postChannelMessageNotification(
          channelName: channel.name,
          channelIndex: channelIndex,
          radioID: eventRadioID,
          senderName: Self.notificationSenderName(for: message),
          messageText: message.text,
          messageID: message.id,
          notificationLevel: channel.notificationLevel,
          hasSelfMention: message.containsSelfMention,
          scope: scope
        )
        await MainActor.run {
          notificationService.scheduleBadgeUpdate()
        }
      }
      dataEventHub.publish(
        .channelMessageReceived(message: message, channelIndex: channelIndex, scope: scope)
      )
      notifyConversationsChanged(scope: scope)
    }
  }

  private func handleRoomMessageCommitted(
    rawRadioID: Data,
    rawSessionID: Data,
    rawMessageID: Data,
    isFromSelf: Bool
  ) async {
    guard isActive,
          let eventRadioID = matchesRadio(rawRadioID),
          let sessionID = UUID(ffiBytes: rawSessionID),
          let messageID = UUID(ffiBytes: rawMessageID) else {
      return
    }
    let scope = currentScope(for: eventRadioID)
    guard scope.isCurrent,
          let roomMessage = try? await dataStore.fetchRoomMessage(id: messageID),
          isActive, scope.isCurrent else {
      return
    }
    let room = try? await dataStore.fetchRemoteNodeSession(id: sessionID)
    guard isActive, scope.isCurrent else { return }
    if !isFromSelf, let room, let notificationService {
      await notificationService.postRoomMessageNotification(
        roomName: room.name,
        sessionID: roomMessage.sessionID,
        senderName: roomMessage.authorName,
        messageText: roomMessage.text,
        messageID: roomMessage.id,
        notificationLevel: room.notificationLevel,
        scope: scope
      )
      await MainActor.run {
        notificationService.scheduleBadgeUpdate()
      }
    }
    dataEventHub.publish(
      .roomMessageReceived(roomMessage, roomID: room?.textRulesID, scope: scope)
    )
    notifyConversationsChanged(scope: scope)
  }

  private func handleReactionCommitted(
    rawRadioID: Data,
    rawMessageID: Data,
    summary: String,
    rawContactID: Data?
  ) async {
    guard isActive,
          let eventRadioID = matchesRadio(rawRadioID),
          let messageID = UUID(ffiBytes: rawMessageID) else {
      return
    }
    let scope = currentScope(for: eventRadioID)
    guard scope.isCurrent else { return }
    let contact: ContactDTO? = if let rawContactID, let contactID = UUID(ffiBytes: rawContactID) {
      try? await dataStore.fetchContact(id: contactID)
    } else {
      nil
    }
    guard isActive, scope.isCurrent else { return }
    dataEventHub.publish(
      .reactionReceived(messageID: messageID, summary: summary, scope: scope, contact: contact)
    )
  }

  private func handleOrphanDirectMessagesAdopted(
    rawRadioID: Data,
    adopted: [AdoptedContactMessages]
  ) async {
    guard isActive, let eventRadioID = matchesRadio(rawRadioID), let notificationService else { return }
    let scope = currentScope(for: eventRadioID)
    for entry in adopted {
      guard isActive, scope.isCurrent,
            let contactID = UUID(ffiBytes: entry.contactId),
            let rawMessageID = entry.newestUnreadMessageId,
            let messageID = UUID(ffiBytes: rawMessageID),
            let contact = try? await dataStore.fetchContact(id: contactID),
            isActive, scope.isCurrent,
            !contact.isBlocked,
            let message = try? await dataStore.fetchMessage(id: messageID),
            isActive, scope.isCurrent else {
        continue
      }
      await notificationService.postDirectMessageNotification(
        from: contact.displayName,
        contactID: contactID,
        messageText: message.text,
        messageID: message.id,
        isMuted: contact.isMuted
      )
    }
    guard isActive, scope.isCurrent else { return }
    await MainActor.run {
      notificationService.scheduleBadgeUpdate()
    }
  }

  private static func notificationSenderName(for messageDTO: MessageDTO) -> String? {
    guard messageDTO.isDatagramMeshSeq, let raw = messageDTO.senderNodeName else {
      return messageDTO.senderNodeName
    }
    let cleaned = MeshSeqTextCleaner.cleanName(raw)
    return cleaned.isEmpty ? nil : cleaned
  }
}
