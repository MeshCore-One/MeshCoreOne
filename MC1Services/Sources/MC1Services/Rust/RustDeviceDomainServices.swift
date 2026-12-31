import Foundation
internal import MC1FFIBindings
import Synchronization

public actor SettingsService {
  public enum RadioWiFiStatus: Sendable, Equatable {
    case unavailable
    case supported(enabled: Bool, networkName: String?, associated: Bool, ipAddress: String?)
  }

  private static let eventBufferCapacity = 64

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public nonisolated let radioID: UUID?
  private let cancellationToken: CancellationToken
  private let ownsEventHub: Bool

  let eventHub: StreamBroadcastHub<SettingsEvent>

  public init(
    host: RustRuntimeHost,
    radioID: UUID? = nil,
    dataStore: RustDataStore? = nil,
    cancellationToken: CancellationToken = CancellationToken()
  ) {
    self.host = host
    self.radioID = radioID
    self.dataStore = dataStore ?? host.dataStore
    self.cancellationToken = cancellationToken
    ownsEventHub = true
    eventHub = StreamBroadcastHub<SettingsEvent>(
      bufferingPolicy: .bufferingNewest(SettingsService.eventBufferCapacity)
    )
  }

  init(
    host: RustRuntimeHost,
    radioID: UUID,
    dataStore: RustDataStore,
    cancellationToken: CancellationToken,
    sharedEventHub: StreamBroadcastHub<SettingsEvent>
  ) {
    self.host = host
    self.radioID = radioID
    self.dataStore = dataStore
    self.cancellationToken = cancellationToken
    ownsEventHub = false
    eventHub = sharedEventHub
  }

  deinit {
    if ownsEventHub {
      eventHub.close()
    }
  }

  public func events() -> AsyncStream<SettingsEvent> {
    eventHub.makeStream(scopedTo: ownsEventHub ? nil : cancellationToken)
  }

  nonisolated func closeEvents() {
    if ownsEventHub {
      eventHub.close()
    }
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
  public func setPathHashModeVerified(_ width: RoutingHashWidth) async throws -> RoutingHashWidth {
    let ffiWidth = width.ffiValue
    let updated = try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.setPathHashMode(width: ffiWidth, clock: clock, cancel: cancel)
    }
    let result = RoutingHashWidth(ffi: updated)
    eventHub.publish(.pathHashModeUpdated(result.pathHashMode))
    return result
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
    let state = try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.getDeviceGpsState(clock: clock, cancel: cancel)
    }
    return DeviceGPSState(isSupported: state.isSupported, isEnabled: state.isEnabled)
  }

  @discardableResult
  public func repairTelemetryBaseGrants() async throws -> [UUID] {
    let updatedIDs = try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.repairTelemetryBaseGrants(clock: clock, cancel: cancel)
    }
    return updatedIDs.compactMap(UUID.init(ffiBytes:))
  }

  @discardableResult
  public func setDeviceGPSEnabledVerified(_ enabled: Bool) async throws -> DeviceGPSState {
    let state = try await runCancellableSettingsOp { runtime, clock, cancel in
      try await runtime.setDeviceGpsEnabled(enabled: enabled, clock: clock, cancel: cancel)
    }
    return DeviceGPSState(isSupported: state.isSupported, isEnabled: state.isEnabled)
  }

  public func applyRadioPresetVerified(_ preset: RadioPreset) async throws {
    let isCatalogPreset = RadioPresets.all.contains { $0.id == preset.id }
      || RadioPresets.repeatPresets.contains { $0.id == preset.id }
    if isCatalogPreset {
      try await applyRadioWrite(.applyRadioPreset(presetId: preset.id))
    } else {
      let current = try await requireCurrentDevice()
      let clientRepeat: Bool? = current.supportsClientRepeat ? preset.isRepeatPreset : nil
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
         let width = RoutingHashWidth(rawValue: UInt8(clamping: pathHashSize)),
         current.supportsPathHashMode {
        _ = try await setPathHashModeVerified(width)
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
  }

  public func applyRadioPreset(_ preset: RadioPreset) async throws {
    try await applyRadioPresetVerified(preset)
  }

  public func setRadioParamsVerified(
    frequencyKHz: UInt32,
    bandwidthHz: UInt32,
    spreadingFactor: UInt8,
    codingRate: UInt8,
    clientRepeat: Bool? = nil,
    appliedRadioPresetID: String? = nil,
    preserveLiveRepeat: Bool = false
  ) async throws {
    try await applyRadioWrite(
      .setRadioParams(
        frequencyKhz: frequencyKHz,
        bandwidthHz: bandwidthHz,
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
  }

  public func setRadioFrequencyVerified(
    frequencyKHz: UInt32,
    clientRepeat: Bool? = nil
  ) async throws {
    try await applyRadioWrite(
      .setRadioParams(
        frequencyKhz: frequencyKHz,
        bandwidthHz: nil,
        spreadingFactor: nil,
        codingRate: nil,
        clientRepeat: clientRepeat,
        appliedRadioPresetId: nil,
        preserveLiveRepeat: false
      )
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
  public func setNodeNameVerified(_ name: String) async throws -> String {
    try await applyRadioWrite(.setNodeName(name: name))
    let device = try await requireCurrentDevice()
    eventHub.publish(.nameUpdated(device.nodeName))
    return device.nodeName
  }

  public func setLocationVerified(latitude: Double, longitude: Double) async throws {
    try await applyLocationWrite(.setLocation(latitude: latitude, longitude: longitude, manual: false))
  }

  public func setManualLocationVerified(latitude: Double, longitude: Double) async throws {
    try await applyLocationWrite(.setLocation(latitude: latitude, longitude: longitude, manual: true))
  }

  public func setLatitudeVerified(_ latitude: Double) async throws {
    try await applyLocationWrite(.setLocation(latitude: latitude, longitude: nil, manual: true))
  }

  public func setLongitudeVerified(_ longitude: Double) async throws {
    try await applyLocationWrite(.setLocation(latitude: nil, longitude: longitude, manual: true))
  }

  private func applyLocationWrite(_ write: FfiRadioWrite) async throws {
    try await applyRadioWrite(write)
    let device = try await requireCurrentDevice()
    eventHub.publish(.coordinatesUpdated(latitude: device.latitude, longitude: device.longitude))
  }

  public func setOtherParamsVerified(
    autoAddContacts: Bool,
    telemetryModes: TelemetryModes,
    advertLocationPolicy: AdvertLocationPolicy,
    multiAcks: UInt8
  ) async throws {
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
    _ = try await requireCurrentDevice()
    eventHub.publish(.otherParamsUpdated(normalized))
  }

  public func setOtherParamsVerified(
    autoAddContacts: Bool,
    telemetryModes: TelemetryModes,
    shareLocationPublicly: Bool,
    multiAcks: UInt8
  ) async throws {
    let policy: AdvertLocationPolicy = shareLocationPublicly ? .share : .none
    try await setOtherParamsVerified(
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

  public enum RadioWiFiCredentialsError: Sendable, Equatable {
    case emptySSID
    case ssidTooLong
    case passwordTooLong
    case unsupportedCharacter
  }

  public static func validateRadioWiFiCredentials(
    ssid: String,
    password: String
  ) -> RadioWiFiCredentialsError? {
    guard let error = MC1FFIBindings.validateWifiCredentials(ssid: ssid, password: password) else {
      return nil
    }
    switch error {
    case .emptySsid:
      return .emptySSID
    case .ssidTooLong:
      return .ssidTooLong
    case .passwordTooLong:
      return .passwordTooLong
    case .unsupportedCharacter:
      return .unsupportedCharacter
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

  public nonisolated var isRadioWiFiRebootPending: Bool {
    guard let targetRadioID = radioID ?? host.connectionState.radioIDOrNil else { return false }
    return host.isRadioWiFiRebootPending(radioID: targetRadioID)
  }

  public nonisolated func isRadioWiFiRebootPending(radioID targetRadioID: UUID) -> Bool {
    host.isRadioWiFiRebootPending(radioID: targetRadioID)
  }

  public nonisolated func radioWiFiRebootPendingUpdates() -> (Bool, AsyncStream<Bool>) {
    guard let targetRadioID = radioID ?? host.connectionState.radioIDOrNil else {
      return (false, AsyncStream { $0.finish() })
    }
    return radioWiFiRebootPendingUpdates(radioID: targetRadioID)
  }

  public nonisolated func radioWiFiRebootPendingUpdates(radioID targetRadioID: UUID) -> (Bool, AsyncStream<Bool>) {
    let (snapshot, stream) = host.radioWiFiRebootPendingUpdates()
    let initial = snapshot.contains(targetRadioID)
    let filtered = AsyncStream<Bool> { continuation in
      let task = Task {
        var last = initial
        for await pending in stream {
          let next = pending.contains(targetRadioID)
          if next != last {
            last = next
            continuation.yield(next)
          }
        }
        continuation.finish()
      }
      continuation.onTermination = { _ in task.cancel() }
    }
    return (initial, filtered)
  }

  public func clearRadioWiFi() async throws {
    try await applyRadioWrite(.clearWiFi)
  }

  public func importIdentityKey(_ privateKey64: Data) async throws {
    _ = try requireActiveRadioID()
    do {
      try await host.runWrite { [host] runtime in
        try runtime.importIdentityKey(privateKey64: privateKey64, clock: host.currentClock())
      }
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  private func requireActiveRadioID() throws -> UUID {
    guard cancellationToken.isActive, let activeRadioID = host.connectionState.radioIDOrNil else {
      throw SettingsServiceError.notConnected
    }
    if let radioID, radioID != activeRadioID {
      throw SettingsServiceError.notConnected
    }
    return activeRadioID
  }

  private func runSettingsOp<T: Sendable>(
    _ body: @Sendable (Mc1Runtime, EngineClock) async throws -> T
  ) async throws -> T {
    _ = try requireActiveRadioID()
    do {
      return try await host.runAsyncOp(body)
    } catch {
      throw RustErrorBridge.mapSettingsError(error)
    }
  }

  private func runCancellableSettingsOp<T: Sendable>(
    _ body: @Sendable (Mc1Runtime, EngineClock, FfiCancelToken) async throws -> T
  ) async throws -> T {
    _ = try requireActiveRadioID()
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
    let targetRadioID = try requireActiveRadioID()
    guard let device = try await dataStore.fetchDevice(radioID: targetRadioID) else {
      throw SettingsServiceError.notConnected
    }
    return device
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
  private let cancellationToken: CancellationToken

  public init(host: RustRuntimeHost, cancellationToken: CancellationToken = CancellationToken()) {
    self.host = host
    self.cancellationToken = cancellationToken
  }

  public func exportConfig(sections: ConfigSections) async throws -> MeshCoreNodeConfig {
    try cancellationToken.checkActive()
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
    try cancellationToken.checkActive()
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
    try cancellationToken.checkActive()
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
  struct ScopedEvent: Sendable {
    let radioID: UUID
    let event: AdvertisementEvent
  }

  private struct NotificationRegistration {
    let token: UUID
    let radioID: UUID
    weak var service: NotificationService?
  }

  final class NotificationRegistry: @unchecked Sendable {
    private let state = Mutex<[UUID: NotificationRegistration]>([:])

    func register(_ service: NotificationService, forRadioID radioID: UUID, token: UUID) {
      state.withLock {
        $0[radioID] = NotificationRegistration(token: token, radioID: radioID, service: service)
      }
    }

    func unregister(forRadioID radioID: UUID, token: UUID) {
      state.withLock {
        if $0[radioID]?.token == token {
          $0.removeValue(forKey: radioID)
        }
      }
    }

    func service(forRadioID radioID: UUID) -> NotificationService? {
      state.withLock { $0[radioID]?.service }
    }
  }

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  private let notificationService: NotificationService?
  private let ownsEventHub: Bool
  private let cancellationToken: CancellationToken?
  private let registrationToken = UUID()
  private let monitoredRadioIDBox: Mutex<UUID?>
  let eventHub: StreamBroadcastHub<ScopedEvent>
  let notificationRegistry: NotificationRegistry

  public init(
    host: RustRuntimeHost,
    radioID: UUID? = nil,
    dataStore: RustDataStore? = nil,
    notificationService: NotificationService? = nil
  ) {
    self.host = host
    monitoredRadioIDBox = Mutex(radioID)
    self.dataStore = dataStore ?? host.dataStore
    self.notificationService = notificationService
    ownsEventHub = true
    cancellationToken = nil
    eventHub = StreamBroadcastHub<ScopedEvent>(
      bufferingPolicy: .bufferingNewest(RustRuntimeHost.pushEventBufferCapacity)
    )
    notificationRegistry = NotificationRegistry()
  }

  init(
    host: RustRuntimeHost,
    radioID: UUID,
    dataStore: RustDataStore,
    notificationService: NotificationService?,
    sharedEventHub: StreamBroadcastHub<ScopedEvent>,
    sharedNotificationRegistry: NotificationRegistry,
    cancellationToken: CancellationToken
  ) {
    self.host = host
    monitoredRadioIDBox = Mutex(radioID)
    self.dataStore = dataStore
    self.notificationService = notificationService
    ownsEventHub = false
    self.cancellationToken = cancellationToken
    eventHub = sharedEventHub
    notificationRegistry = sharedNotificationRegistry
  }

  deinit {
    if ownsEventHub {
      eventHub.close()
    }
  }

  public nonisolated func events() -> AsyncStream<AdvertisementEvent> {
    events(radioID: monitoredRadioIDBox.withLock { $0 })
  }

  public nonisolated func events(radioID targetRadioID: UUID?) -> AsyncStream<AdvertisementEvent> {
    let scopedStream = eventHub.makeStream(scopedTo: cancellationToken)
    return AsyncStream(bufferingPolicy: .bufferingNewest(RustRuntimeHost.pushEventBufferCapacity)) { continuation in
      let task = Task {
        for await item in scopedStream {
          if let targetRadioID, item.radioID != targetRadioID { continue }
          continuation.yield(item.event)
        }
        continuation.finish()
      }
      continuation.onTermination = { _ in
        task.cancel()
      }
    }
  }

  public func startEventMonitoring(radioID: UUID) async {
    monitoredRadioIDBox.withLock { $0 = radioID }
    if !ownsEventHub, let notificationService {
      notificationRegistry.register(
        notificationService,
        forRadioID: radioID,
        token: registrationToken
      )
    }
  }

  public func stopEventMonitoring() async {
    if !ownsEventHub {
      if let radioID = monitoredRadioIDBox.withLock({ $0 }) {
        notificationRegistry.unregister(forRadioID: radioID, token: registrationToken)
      }
      return
    }
    eventHub.close()
  }

  public func sendSelfAdvertisement(flood: Bool) async throws {
    if let monitoredRadioID = monitoredRadioIDBox.withLock({ $0 }),
       host.connectionState.radioIDOrNil != monitoredRadioID {
      throw MeshCoreError.notConnected
    }
    do {
      try await host.runAsyncOp { runtime, clock in
        try await runtime.applyRadioWrite(write: .sendAdvertisement(flood: flood), clock: clock)
      }
    } catch {
      throw RustErrorBridge.mapMeshCoreError(error)
    }
  }

  func handlePushEvent(_ event: PushEvent) async {
    switch event {
    case let .contactAdvertisementApplied(radioID, publicKey):
      guard matchesMonitoredRadio(radioID) else { return }
      let contact = try? await dataStore.fetchContact(radioID: radioID.uuid, publicKey: publicKey.data)
      eventHub.publish(ScopedEvent(radioID: radioID.uuid, event: .contactUpdated(contact: contact, scope: nil)))

    case let .newContactDiscovered(radioID, rawContactID, _, name, contactTypeRaw, _):
      guard matchesMonitoredRadio(radioID),
            let contactID = UUID(ffiBytes: rawContactID),
            let contactType = ContactType(rawValue: contactTypeRaw) else { return }
      eventHub.publish(
        ScopedEvent(
          radioID: radioID.uuid,
          event: .newContactDiscovered(name: name, contactID: contactID, contactType: contactType)
        )
      )
      eventHub.publish(ScopedEvent(radioID: radioID.uuid, event: .contactUpdated(contact: nil, scope: nil)))

    case let .orphanDirectMessagesAdopted(radioID, adopted):
      guard matchesMonitoredRadio(radioID) else { return }
      let contactIDs = adopted.compactMap { UUID(ffiBytes: $0.contactId) }
      if !contactIDs.isEmpty {
        eventHub.publish(
          ScopedEvent(radioID: radioID.uuid, event: .orphanDirectMessagesAdopted(contactIDs: contactIDs))
        )
        eventHub.publish(ScopedEvent(radioID: radioID.uuid, event: .conversationsChanged))
      }

    case let .nodeStorageFullChanged(radioID, isFull):
      guard matchesMonitoredRadio(radioID) else { return }
      eventHub.publish(ScopedEvent(radioID: radioID.uuid, event: .nodeStorageFullChanged(isFull: isFull)))

    case let .contactsDeleted(radioID, rawContactIDs, _):
      guard matchesMonitoredRadio(radioID) else { return }
      let contactIDs = rawContactIDs.compactMap(UUID.init(ffiBytes:))
      if !contactIDs.isEmpty {
        let cleaner = notificationService ?? notificationRegistry.service(forRadioID: radioID.uuid)
        await cleaner?.removeDeliveredNotifications(forContactIDs: Set(contactIDs))
        eventHub.publish(
          ScopedEvent(radioID: radioID.uuid, event: .contactDeletedCleanup(contactIDs: contactIDs))
        )
        eventHub.publish(ScopedEvent(radioID: radioID.uuid, event: .contactUpdated(contact: nil, scope: nil)))
      }

    default:
      break
    }
  }

  private func matchesMonitoredRadio(_ radioID: RadioId) -> Bool {
    guard let monitoredRadioID = monitoredRadioIDBox.withLock({ $0 }) else { return true }
    return radioID.uuid == monitoredRadioID
  }
}

public final class RxLogService: Sendable {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  private let monitoredRadioID: Mutex<UUID?>
  private let ownsRegionUpdateHub: Bool
  private let cancellationToken: CancellationToken?
  let regionUpdateHub: StreamBroadcastHub<[UUID]>

  public init(
    host: RustRuntimeHost,
    radioID: UUID? = nil,
    dataStore: RustDataStore? = nil
  ) {
    self.host = host
    monitoredRadioID = Mutex(radioID)
    self.dataStore = dataStore ?? host.dataStore
    ownsRegionUpdateHub = true
    cancellationToken = nil
    regionUpdateHub = StreamBroadcastHub<[UUID]>(
      bufferingPolicy: .bufferingNewest(RustRuntimeHost.rxLogBufferCapacity)
    )
  }

  init(
    host: RustRuntimeHost,
    radioID: UUID,
    dataStore: RustDataStore,
    sharedRegionUpdateHub: StreamBroadcastHub<[UUID]>,
    cancellationToken: CancellationToken
  ) {
    self.host = host
    monitoredRadioID = Mutex(radioID)
    self.dataStore = dataStore
    ownsRegionUpdateHub = false
    self.cancellationToken = cancellationToken
    regionUpdateHub = sharedRegionUpdateHub
  }

  deinit {
    if ownsRegionUpdateHub {
      regionUpdateHub.close()
    }
  }

  public func entryStream() -> AsyncStream<RxLogEntryDTO> {
    let rawStream = host.rxLogEntries()
    return AsyncStream(bufferingPolicy: .bufferingNewest(RustRuntimeHost.rxLogBufferCapacity)) { continuation in
      let task = Task {
        for await raw in rawStream {
          if let entry = try? RxLogEntryDTO(ffi: raw) {
            continuation.yield(entry)
          }
        }
        continuation.finish()
      }
      continuation.onTermination = { _ in
        task.cancel()
      }
    }
  }

  public func pulseStream() -> AsyncStream<RxPacketPulse> {
    host.rxPacketPulses()
  }

  public func regionUpdateEvents() -> AsyncStream<[UUID]> {
    regionUpdateHub.makeStream(scopedTo: cancellationToken)
  }

  func publishRegionUpdates(rawIDs: [Data]) {
    let ids = rawIDs.compactMap(UUID.init(ffiBytes:))
    if !ids.isEmpty {
      regionUpdateHub.publish(ids)
    }
  }

  public func startEventMonitoring(radioID: UUID) {
    monitoredRadioID.withLock { $0 = radioID }
  }

  public func stopEventMonitoring() {
    if ownsRegionUpdateHub {
      regionUpdateHub.close()
    }
  }

  public func loadExistingEntries() async -> [RxLogEntryDTO] {
    guard let radioID = resolvedRadioID() else { return [] }
    return await loadExistingEntries(radioID: radioID)
  }

  public func loadExistingEntries(radioID: UUID) async -> [RxLogEntryDTO] {
    await (try? dataStore.fetchRxLogEntries(radioID: radioID)) ?? []
  }

  public func clearEntries() async {
    guard let radioID = resolvedRadioID() else { return }
    await clearEntries(radioID: radioID)
  }

  public func clearEntries(radioID: UUID) async {
    try? await dataStore.clearRxLogEntries(radioID: radioID)
  }

  private func resolvedRadioID() -> UUID? {
    monitoredRadioID.withLock { $0 } ?? host.connectionPhase.radioID
  }
}

public final class HeardRepeatsService: Sendable {
  private let ownsEventHub: Bool
  private let cancellationToken: CancellationToken?
  let eventHub: StreamBroadcastHub<HeardRepeatEvent>

  public init() {
    ownsEventHub = true
    cancellationToken = nil
    eventHub = StreamBroadcastHub<HeardRepeatEvent>(
      bufferingPolicy: .bufferingNewest(RustRuntimeHost.pushEventBufferCapacity)
    )
  }

  init(
    sharedEventHub: StreamBroadcastHub<HeardRepeatEvent>,
    cancellationToken: CancellationToken
  ) {
    ownsEventHub = false
    self.cancellationToken = cancellationToken
    eventHub = sharedEventHub
  }

  deinit {
    if ownsEventHub {
      eventHub.close()
    }
  }

  public func events() -> AsyncStream<HeardRepeatEvent> {
    eventHub.makeStream(scopedTo: cancellationToken)
  }

  func publish(rawMessageID: Data, count: Int64) {
    guard let messageID = UUID(ffiBytes: rawMessageID) else { return }
    eventHub.publish(HeardRepeatEvent(messageID: messageID, count: Int(clamping: count)))
  }

  public func stopEventMonitoring() {
    if ownsEventHub {
      eventHub.close()
    }
  }
}

struct SyncStageState: Sendable, Equatable {
  var stage: RustRuntimeHost.ActiveSyncStage = .idle
  var radioID: UUID?
  var lastSyncSucceeded = true

  func stage(for targetRadioID: UUID?) -> RustRuntimeHost.ActiveSyncStage {
    if let targetRadioID, let radioID, radioID != targetRadioID {
      return .idle
    }
    return stage
  }

  mutating func apply(_ event: PushEvent, activeRadioID: UUID?) -> Bool {
    let previousStage = stage
    let previousRadioID = radioID
    switch event {
    case let .connectionStateChanged(connectionState):
      switch connectionState {
      case let .ready(_, eventRadioID, _, _, _):
        if radioID == nil || radioID == eventRadioID.uuid {
          stage = .idle
          radioID = nil
        }
      case .disconnected:
        lastSyncSucceeded = false
        stage = .idle
        radioID = nil
      case .handshaking:
        stage = .idle
        radioID = nil
      case .syncing:
        break
      }

    case .syncActivityStarted:
      lastSyncSucceeded = true
      stage = .contactsAndChannels
      radioID = activeRadioID

    case .syncActivityEnded:
      if stage == .contactsAndChannels {
        stage = .pollingMessages
      }

    case let .syncCompleted(eventRadioID, result):
      if radioID == nil || radioID == eventRadioID.uuid {
        lastSyncSucceeded = result.contacts != .failed
          && result.channels != .failed
          && result.messages != .failed
        stage = .idle
        radioID = nil
      }

    case let .syncExhausted(eventRadioID, _), let .radioEraseDeferred(eventRadioID):
      if radioID == nil || radioID == eventRadioID.uuid {
        lastSyncSucceeded = false
        stage = .idle
        radioID = nil
      }

    default:
      break
    }
    return stage != previousStage || radioID != previousRadioID
  }

  mutating func resetIfCancelledErase(for targetRadioID: UUID, isConnectionSyncing: Bool) -> Bool {
    guard radioID == nil || radioID == targetRadioID else { return false }
    let shouldReset = switch stage {
    case .idle:
      false
    case .pollingMessages:
      true
    case .contactsAndChannels:
      !isConnectionSyncing
    }
    guard shouldReset else { return false }
    lastSyncSucceeded = false
    stage = .idle
    radioID = nil
    return true
  }
}

public actor SyncCoordinator {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let radioID: UUID
  private let notificationService: NotificationService?
  private let cancellationToken: CancellationToken

  public nonisolated let initialSyncStage: RustRuntimeHost.ActiveSyncStage

  private let dataEventHub = StreamBroadcastHub<SyncDataEvent>(
    bufferingPolicy: .bufferingNewest(RustRuntimeHost.pushEventBufferCapacity)
  )
  private let scopeBox: Mutex<ReceiveScope>
  private let pushEventsTask = Mutex<Task<Void, Never>?>(nil)
  private let syncStageTask = Mutex<Task<Void, Never>?>(nil)
  private let invalidationTask = Mutex<Task<Void, Never>?>(nil)

  private var onSyncStarted: (@Sendable () async -> Void)?
  private var onSyncEnded: (@Sendable (_ succeeded: Bool) async -> Void)?
  private var onSyncPhaseChanged: (@Sendable @MainActor (_ phase: SyncPhase?) -> Void)?
  private var reportedStage: RustRuntimeHost.ActiveSyncStage
  private var reportedActivityStarted = false

  private nonisolated var isActive: Bool {
    cancellationToken.isActive
  }

  init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    radioID: UUID,
    notificationService: NotificationService? = nil,
    receiveScope: ReceiveScope? = nil,
    cancellationToken: CancellationToken = CancellationToken(),
    autoMonitorPushEvents: Bool = true
  ) {
    let resolvedStore = dataStore ?? host.dataStore
    let resolvedScope = receiveScope ?? ReceiveScope(
      radioID: radioID,
      link: CancellationToken(),
      partition: cancellationToken
    )
    let (initialState, stageStream) = host.syncStageUpdates()
    let resolvedStage = initialState.stage(for: radioID)
    let pushStream = autoMonitorPushEvents ? host.pushEvents() : nil
    let invalidationStream = host.invalidationUpdates(scopedTo: cancellationToken)
    self.host = host
    self.dataStore = resolvedStore
    self.radioID = radioID
    self.notificationService = notificationService
    self.cancellationToken = cancellationToken
    initialSyncStage = resolvedStage
    reportedStage = resolvedStage
    scopeBox = Mutex(resolvedScope)

    let stageTask = Task { [weak self] in
      for await state in stageStream {
        guard let self, !Task.isCancelled, self.isActive else { return }
        await self.applyStageTransition(
          to: state.stage(for: self.radioID),
          succeeded: state.lastSyncSucceeded
        )
      }
    }
    syncStageTask.withLock { $0 = stageTask }

    if let pushStream {
      let pushTask = Task { [weak self] in
        for await event in pushStream {
          guard let self, !Task.isCancelled, self.isActive else { return }
          await self.handlePushEvent(event)
        }
      }
      pushEventsTask.withLock { $0 = pushTask }
    }

    let scopedInvalidationTask = Task { [weak self] in
      for await batch in invalidationStream {
        guard let self, !Task.isCancelled, self.isActive else { return }
        let scopes = batch.dirtyScopes(for: self.radioID)
        let changedConversations = batch.changedConversations(for: self.radioID)
        guard !scopes.isEmpty || !changedConversations.isEmpty || batch.changedConversationsOverflowed else {
          continue
        }
        if scopes.contains(.contacts) {
          self.dataEventHub.publish(.contactsChanged)
        }
        let conversationsDirty = scopes.contains(.messages)
          || scopes.contains(.channels)
          || scopes.contains(.rooms)
          || !changedConversations.isEmpty
          || batch.changedConversationsOverflowed
        if conversationsDirty {
          self.dataEventHub.publish(.conversationsChanged)
        }
      }
    }
    invalidationTask.withLock { $0 = scopedInvalidationTask }
  }

  public init(
    host: RustRuntimeHost,
    dataStore: RustDataStore? = nil,
    radioID: UUID,
    notificationService: NotificationService? = nil,
    receiveScope: ReceiveScope? = nil
  ) {
    self.init(
      host: host,
      dataStore: dataStore,
      radioID: radioID,
      notificationService: notificationService,
      receiveScope: receiveScope,
      cancellationToken: CancellationToken()
    )
  }

  deinit {
    cancellationToken.cancel()
    pushEventsTask.withLock { $0?.cancel() }
    syncStageTask.withLock { $0?.cancel() }
    invalidationTask.withLock { $0?.cancel() }
    scopeBox.withLock { $0.retireLink() }
    dataEventHub.close()
  }

  public nonisolated func dataEvents() -> AsyncStream<SyncDataEvent> {
    dataEventHub.makeStream()
  }

  public nonisolated func invalidationUpdates() -> AsyncStream<RustRuntimeHost.InvalidationBatch> {
    let targetRadioID = radioID
    let upstream = host.invalidationUpdates(scopedTo: cancellationToken)
    return AsyncStream(bufferingPolicy: .bufferingNewest(RustRuntimeHost.pushEventBufferCapacity)) { continuation in
      let task = Task {
        for await batch in upstream {
          let hasRelevantInvalidation = !batch.dirtyScopes(for: targetRadioID).isEmpty
            || !batch.changedConversations(for: targetRadioID).isEmpty
            || batch.changedConversationsOverflowed
          guard hasRelevantInvalidation else { continue }
          continuation.yield(batch)
        }
        continuation.finish()
      }
      continuation.onTermination = { _ in
        task.cancel()
      }
    }
  }

  public nonisolated func notifyContactsChanged() {
    guard isActive else { return }
    dataEventHub.publish(.contactsChanged)
  }

  public nonisolated func notifyConversationsChanged(scope: ReceiveScope? = nil) {
    guard isActive else { return }
    if let scope, !scope.isCurrent { return }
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
    cancellationToken.cancel()
    let pushTask = pushEventsTask.withLock { task -> Task<Void, Never>? in
      let current = task
      current?.cancel()
      task = nil
      return current
    }
    let stageTask = syncStageTask.withLock { task -> Task<Void, Never>? in
      let current = task
      current?.cancel()
      task = nil
      return current
    }
    let scopedTask = invalidationTask.withLock { task -> Task<Void, Never>? in
      let current = task
      current?.cancel()
      task = nil
      return current
    }
    scopeBox.withLock { $0.retireLink() }
    dataEventHub.close()
    await pushTask?.value
    await stageTask?.value
    await scopedTask?.value
    reportedStage = .idle
    reportedActivityStarted = false
    if let notificationService {
      await MainActor.run {
        notificationService.isSuppressingNotifications = false
      }
    }
  }

  func resetAfterCancelledErase() async {
    guard isActive else { return }
    guard host.resetSyncStageAfterCancelledErase(for: radioID) else { return }
    await applyStageTransition(to: .idle, succeeded: false)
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
    switch reportedStage {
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
      link: CancellationToken(),
      partition: cancellationToken
    )
  }

  private func matchesRadio(_ eventRadioID: RadioId) -> UUID? {
    let parsed = eventRadioID.uuid
    return parsed == radioID ? parsed : nil
  }

  func handlePushEvent(_ event: PushEvent) async {
    guard isActive else { return }
    switch event {
    case let .syncCompleted(eventRadioID, result):
      guard let matchedRadioID = matchesRadio(eventRadioID) else { return }
      if result.contacts != .failed {
        notifyContactsChanged()
      }
      if result.channels != .failed || result.messages != .failed {
        notifyConversationsChanged(scope: currentScope(for: matchedRadioID))
      }

    case .syncActivityEnded:
      notifyContactsChanged()
      notifyConversationsChanged()

    case let .channelSlotOccupantsChanged(eventRadioID, changedSlots):
      guard let matchedRadioID = matchesRadio(eventRadioID), !changedSlots.isEmpty else { return }
      notifyConversationsChanged(scope: currentScope(for: matchedRadioID))

    case let .contactsDeleted(eventRadioID, rawContactIDs, clearStorageFull):
      guard !clearStorageFull,
            let matchedRadioID = matchesRadio(eventRadioID),
            !rawContactIDs.isEmpty else { return }
      notifyConversationsChanged(scope: currentScope(for: matchedRadioID))

    case .roomMembershipUpdated, .remoteAdminTargetUpdated,
         .roomMembershipRemoved, .remoteAdminTargetRemoved:
      notifyConversationsChanged()

    case let .inboundMessageCommitted(eventRadioID, rawMessageID, rawContactID, rawChannelID, suppressNotification):
      await handleInboundMessageCommitted(
        radioID: eventRadioID,
        rawMessageID: rawMessageID,
        rawContactID: rawContactID,
        rawChannelID: rawChannelID,
        suppressNotification: suppressNotification
      )

    case let .roomMessageCommitted(eventRadioID, rawRoomMembershipID, rawMessageID, isFromSelf):
      await handleRoomMessageCommitted(
        radioID: eventRadioID,
        rawSessionID: rawRoomMembershipID,
        rawMessageID: rawMessageID,
        isFromSelf: isFromSelf
      )

    case let .reactionCommitted(eventRadioID, rawMessageID, summary, rawContactID, _):
      await handleReactionCommitted(
        radioID: eventRadioID,
        rawMessageID: rawMessageID,
        summary: summary,
        rawContactID: rawContactID
      )

    case let .reactionStatusResolved(eventRadioID, _, _, _, _, _, _),
         let .reactionDeleted(eventRadioID, _, _, _, _, _):
      guard let matchedRadioID = matchesRadio(eventRadioID) else { return }
      notifyConversationsChanged(scope: currentScope(for: matchedRadioID))

    case let .newContactDiscovered(eventRadioID, rawContactID, _, name, contactTypeRaw, suppressNotification):
      guard matchesRadio(eventRadioID) != nil,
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

    case let .orphanDirectMessagesAdopted(eventRadioID, adopted):
      await handleOrphanDirectMessagesAdopted(radioID: eventRadioID, adopted: adopted)

    default:
      break
    }
  }

  private func applyStageTransition(
    to nextStage: RustRuntimeHost.ActiveSyncStage,
    succeeded: Bool
  ) async {
    guard isActive else { return }
    let previousStage = reportedStage
    guard nextStage != previousStage else { return }
    reportedStage = nextStage

    switch nextStage {
    case .contactsAndChannels:
      if let notificationService {
        await MainActor.run {
          notificationService.isSuppressingNotifications = true
        }
      }
      if previousStage == .pollingMessages {
        await onSyncPhaseChanged?(nil)
      }
      if let onSyncStarted {
        reportedActivityStarted = true
        await onSyncStarted()
      } else {
        reportedActivityStarted = false
      }

    case .pollingMessages:
      reportedActivityStarted = false
      if previousStage == .idle, let notificationService {
        await MainActor.run {
          notificationService.isSuppressingNotifications = true
        }
      }
      if previousStage == .contactsAndChannels {
        await onSyncEnded?(succeeded)
      }
      await onSyncPhaseChanged?(.messages)

    case .idle:
      reportedActivityStarted = false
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
  }

  private func handleInboundMessageCommitted(
    radioID: RadioId,
    rawMessageID: Data,
    rawContactID: Data?,
    rawChannelID: Data?,
    suppressNotification: Bool
  ) async {
    guard isActive,
          let eventRadioID = matchesRadio(radioID),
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
          messageContent: message.content,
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
    } else if let rawChannelID, let channelID = UUID(ffiBytes: rawChannelID) {
      let channel = try? await dataStore.fetchChannel(id: channelID)
      guard isActive, scope.isCurrent else { return }
      if !suppressNotification, let channel, let notificationService {
        await notificationService.postChannelMessageNotification(
          channelName: channel.name,
          channelID: channelID,
          radioID: eventRadioID,
          canReply: channel.slotIndex != nil,
          senderName: Self.notificationSenderName(for: message),
          messageText: message.text,
          messageContent: message.content,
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
        .channelMessageReceived(message: message, channelID: channelID, scope: scope)
      )
      notifyConversationsChanged(scope: scope)
    }
  }

  private func handleRoomMessageCommitted(
    radioID: RadioId,
    rawSessionID: Data,
    rawMessageID: Data,
    isFromSelf: Bool
  ) async {
    guard isActive,
          let eventRadioID = matchesRadio(radioID),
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
    let room = try? await dataStore.fetchRoomMembership(id: sessionID)
    guard isActive, scope.isCurrent else { return }
    if !isFromSelf, let room, let notificationService {
      await notificationService.postRoomMessageNotification(
        roomName: room.name,
        sessionID: roomMessage.roomMembershipID,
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
      .roomMessageReceived(roomMessage, roomID: room?.id, scope: scope)
    )
    notifyConversationsChanged(scope: scope)
  }

  private func handleReactionCommitted(
    radioID: RadioId,
    rawMessageID: Data,
    summary: String,
    rawContactID: Data?
  ) async {
    guard isActive,
          let eventRadioID = matchesRadio(radioID),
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
    radioID: RadioId,
    adopted: [AdoptedContactMessages]
  ) async {
    guard isActive, let eventRadioID = matchesRadio(radioID), let notificationService else { return }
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
        messageContent: message.content,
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
