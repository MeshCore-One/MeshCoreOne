import Foundation
internal import MC1FFIBindings
import Synchronization

final class RadioCLIPrefixScope: Sendable {
  private struct State {
    var nextOrdinal = 0
    var reserved: Set<Data> = []
    var unprefixedReplyIsUncertain = false
  }

  private static let pipeByte: UInt8 = 0x7C
  private static let alphabet = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".utf8)
  private static let capacity = alphabet.count * alphabet.count
  private let state = Mutex(State())

  func allocate() throws -> String {
    try state.withLock { current in
      while current.nextOrdinal < Self.capacity {
        let ordinal = current.nextOrdinal
        current.nextOrdinal += 1
        let bytes = [
          Self.alphabet[ordinal / Self.alphabet.count],
          Self.alphabet[ordinal % Self.alphabet.count],
          Self.pipeByte
        ]
        let prefix = String(decoding: bytes, as: UTF8.self)
        if current.reserved.insert(Data(bytes)).inserted {
          return prefix
        }
      }
      throw SettingsServiceError.sessionError(.invalidInput("CLI request correlation is exhausted"))
    }
  }

  func reserve(_ prefix: String) throws {
    try state.withLock { current in
      guard current.reserved.insert(Data(prefix.utf8)).inserted else {
        throw SettingsServiceError.sessionError(.invalidInput("CLI request prefix was already used"))
      }
    }
  }

  func requireUnprefixedReplyAuthority() throws {
    try state.withLock { current in
      guard !current.unprefixedReplyIsUncertain else {
        throw SettingsServiceError.sessionError(.invalidInput("CLI reply provenance requires a new connection"))
      }
    }
  }

  func noteUnprefixedReplyUncertainty() {
    state.withLock { $0.unprefixedReplyIsUncertain = true }
  }
}

public actor SettingsService {
  private static let gpsCustomVarKey = "gps"
  private static let gpsEnabledValue = "1"
  private static let gpsDisabledValue = "0"
  private static let barePromptMarker = ">"
  private static let unknownGetPrefix = "??:"
  private static let unknownConfigPrefix = "unknown config:"
  private static let unknownCommandText = "unknown command"
  private static let hzPerKHz: UInt32 = 1000
  private static let kHzPerMHz = 1000.0
  private static let coordinateScale = 1_000_000.0
  private static let coordinateScaleTolerance: Int32 = 2

  private enum RadioCLISyntax {
    static let nullByte: UInt8 = 0
    static let spaceByte: UInt8 = 0x20
    static let pipeByte: UInt8 = 0x7C
    static let prefixMarkerOffset = 2
    static let prefixByteCount = 3
    static let minimumPrefixedByteCount = 5
    static let minUTF8Bytes = 2
    static let maxUTF8Bytes = 175
    static let wifiKeyPrefix = "wifi."
    static let wifiSetterPrefix = "set wifi."
  }

  private enum RadioWiFiWorkResult: Sendable {
    case raw(RadioWiFiCommandResult)
    case credentials(RadioWiFiMutationReceipt)
    case reboot
  }

  public nonisolated let radioWiFiBinding: RadioWiFiBinding
  public nonisolated var radioWiFiContextID: UUID {
    radioWiFiBinding.contextID
  }

  public nonisolated var radioWiFiState: RadioWiFiState {
    radioWiFiBinding.state
  }

  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let settingsFacade: RustSettingsFacade
  public let radioID: UUID

  private let eventHub = StreamBroadcastHub<SettingsEvent>(bufferingPolicy: .unbounded)
  private let cliCorrelationScope: RadioCLIPrefixScope
  private let coordinateSerializer = RequestResponseSerializer()
  private let serviceLifetime = ReceiveScope.Lifetime()
  private let operationGate: RadioOperationGate
  private var isRetired = false
  private var radioWiFiOperationsRetired = false
  private var radioWiFiEditorID: UUID?
  private var radioWiFiEditorRead: (id: UUID, revision: UInt64)?
  private var radioWiFiWorkers: [UUID: Task<RadioWiFiWorkResult, any Error>] = [:]

  init(
    host: RustRuntimeHost,
    radioID: UUID,
    radioWiFiState: RadioWiFiState,
    radioCLICorrelationScope: RadioCLIPrefixScope?,
    dataStore: RustDataStore? = nil,
    settingsFacade: RustSettingsFacade? = nil,
    operationGate: RadioOperationGate? = nil
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    let baseGate = operationGate ?? RadioOperationGate(host: host, boundRadioID: radioID)
    self.host = host
    self.radioID = radioID
    radioWiFiBinding = RadioWiFiBinding(state: radioWiFiState)
    cliCorrelationScope = radioCLICorrelationScope ?? RadioCLIPrefixScope()
    self.operationGate = baseGate.with(serviceLifetime: serviceLifetime)
    self.dataStore = resolvedStore
    self.settingsFacade = settingsFacade ?? RustSettingsFacade(host: host)
  }

  public init(
    host: RustRuntimeHost,
    radioID: UUID,
    radioWiFiState: RadioWiFiState,
    dataStore: RustDataStore? = nil,
    settingsFacade: RustSettingsFacade? = nil
  ) {
    self.init(
      host: host,
      radioID: radioID,
      radioWiFiState: radioWiFiState,
      radioCLICorrelationScope: nil,
      dataStore: dataStore,
      settingsFacade: settingsFacade
    )
  }

  public init(
    host: RustRuntimeHost,
    radioID: UUID,
    dataStore: RustDataStore? = nil,
    settingsFacade: RustSettingsFacade? = nil
  ) {
    self.init(
      host: host,
      radioID: radioID,
      radioWiFiState: RadioWiFiState(radioID: radioID),
      dataStore: dataStore,
      settingsFacade: settingsFacade
    )
  }

  deinit {
    eventHub.close()
  }

  public func events() -> AsyncStream<SettingsEvent> {
    eventHub.makeStream()
  }

  public var radioWiFiRebootPending: Bool {
    get async {
      await radioWiFiState.rebootPending
    }
  }

  public func retireRadioWiFiOperations() async {
    radioWiFiOperationsRetired = true
    radioWiFiEditorID = nil
    radioWiFiEditorRead = nil
    let workers = Array(radioWiFiWorkers.values)
    for worker in workers {
      _ = try? await worker.value
    }
  }

  public func retire() {
    isRetired = true
    radioWiFiOperationsRetired = true
    serviceLifetime.retire()
    eventHub.close()
  }

  private func checkNotRetired() throws {
    guard !isRetired else {
      throw SettingsServiceError.notConnected
    }
    try operationGate.requireActive(radioID: radioID, throwing: SettingsServiceError.notConnected)
  }

  public func getBattery() async throws -> MC1Services.BatteryInfo {
    try checkNotRetired()
    return try await settingsFacade.getBattery()
  }

  public func queryDevice() async throws -> MC1Services.DeviceCapabilities {
    try checkNotRetired()
    return try await settingsFacade.queryDevice()
  }

  public func getSelfInfo() async throws -> MC1Services.SelfInfo {
    try checkNotRetired()
    return try await settingsFacade.refreshDeviceInfo()
  }

  public func refreshDeviceInfo() async throws {
    try checkNotRetired()
    let info = try await settingsFacade.refreshDeviceInfo()
    try checkNotRetired()
    eventHub.publish(.deviceObserved(info))
  }

  public func getTime() async throws -> Date {
    try checkNotRetired()
    return try await settingsFacade.getTime()
  }

  public func setTime(_ date: Date = .now) async throws {
    try checkNotRetired()
    try await settingsFacade.setTime(date)
  }

  public func getCustomVars() async throws -> [String: String] {
    try checkNotRetired()
    return try await settingsFacade.getCustomVars()
  }

  public func setCustomVar(key: String, value: String) async throws {
    try checkNotRetired()
    try await settingsFacade.setCustomVar(key: key, value: value)
  }

  public func getStatsRadio() async throws -> MC1Services.RadioStats {
    try checkNotRetired()
    return try await settingsFacade.getStatsRadio()
  }

  public func getDefaultFloodScope() async throws -> String? {
    try checkNotRetired()
    return try await settingsFacade.getDefaultFloodScope()
  }

  @discardableResult
  public func setDefaultFloodScopeVerified(name: String?) async throws -> String? {
    try checkNotRetired()
    let updated = try await settingsFacade.setDefaultFloodScopeVerified(name)
    try checkNotRetired()
    eventHub.publish(.defaultFloodScopeUpdated(updated))
    return updated
  }

  @discardableResult
  public func setPathHashModeVerified(_ mode: UInt8) async throws -> UInt8 {
    try checkNotRetired()
    let updated = try await settingsFacade.setPathHashModeVerified(mode)
    try checkNotRetired()
    eventHub.publish(.pathHashModeUpdated(updated))
    return updated
  }

  public func getAutoAddConfig() async throws -> MC1Services.AutoAddConfig {
    try checkNotRetired()
    return try await settingsFacade.getAutoAddConfig()
  }

  public func refreshAutoAddConfig() async throws {
    let config = try await getAutoAddConfig()
    try checkNotRetired()
    eventHub.publish(.autoAddConfigUpdated(config))
  }

  @discardableResult
  public func setAutoAddConfigVerified(
    _ config: MC1Services.AutoAddConfig
  ) async throws -> MC1Services.AutoAddConfig {
    try checkNotRetired()
    let updated = try await settingsFacade.setAutoAddConfigVerified(config)
    try checkNotRetired()
    eventHub.publish(.autoAddConfigUpdated(updated))
    return updated
  }

  public func getDeviceGPSState() async throws -> DeviceGPSState {
    try checkNotRetired()
    let vars = try await getCustomVars()
    guard let gpsValue = vars[Self.gpsCustomVarKey] else {
      return DeviceGPSState(isSupported: false, isEnabled: false)
    }
    let trimmed = gpsValue.trimmingCharacters(in: .whitespacesAndNewlines)
    return DeviceGPSState(isSupported: true, isEnabled: trimmed == Self.gpsEnabledValue)
  }

  @discardableResult
  public func setDeviceGPSEnabledVerified(_ enabled: Bool) async throws -> DeviceGPSState {
    try checkNotRetired()
    try await setCustomVar(
      key: Self.gpsCustomVarKey,
      value: enabled ? Self.gpsEnabledValue : Self.gpsDisabledValue
    )
    let state = try await getDeviceGPSState()
    guard state.isSupported else {
      throw SettingsServiceError.deviceGPSVerificationFailed(
        expectedEnabled: enabled,
        actualEnabled: false
      )
    }
    guard state.isEnabled == enabled else {
      throw SettingsServiceError.deviceGPSVerificationFailed(
        expectedEnabled: enabled,
        actualEnabled: state.isEnabled
      )
    }
    try await refreshDeviceInfo()
    return state
  }

  @discardableResult
  public func applyRadioPresetVerified(_ preset: RadioPreset) async throws -> MC1Services.SelfInfo {
    try checkNotRetired()
    let isCatalogPreset = RadioPresets.all.contains { $0.id == preset.id }
      || RadioPresets.repeatPresets.contains { $0.id == preset.id }
    if isCatalogPreset {
      try await settingsFacade.applyRadioPresetVerified(presetID: preset.id)
    } else {
      let current = try await requireCurrentDevice()
      let clientRepeat: Bool? = current.supportsClientRepeat ? (preset.repeatSectionHeader != nil) : nil
      try await settingsFacade.setRadioParamsVerified(
        frequencyKHz: preset.frequencyKHz,
        bandwidthHz: preset.bandwidthHz,
        spreadingFactor: preset.spreadingFactor,
        codingRate: preset.codingRate,
        clientRepeat: clientRepeat,
        appliedRadioPresetID: preset.id,
        preserveLiveRepeat: false
      )
      if let pathHashSize = preset.pathHashSize,
         (1...3).contains(pathHashSize),
         current.supportsPathHashMode {
        _ = try await settingsFacade.setPathHashModeVerified(UInt8(pathHashSize - 1))
      }
    }
    try checkNotRetired()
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
    try checkNotRetired()
    try await settingsFacade.setRadioParamsVerified(
      frequencyKHz: frequencyKHz,
      bandwidthHz: bandwidthKHz,
      spreadingFactor: spreadingFactor,
      codingRate: codingRate,
      clientRepeat: clientRepeat,
      appliedRadioPresetID: appliedRadioPresetID,
      preserveLiveRepeat: preserveLiveRepeat
    )
    try checkNotRetired()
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
    try checkNotRetired()
    try await settingsFacade.setRadioFrequencyVerified(
      frequencyKHz: frequencyKHz,
      clientRepeat: clientRepeat
    )
    try checkNotRetired()
    let device = try await requireCurrentDevice()
    try checkNotRetired()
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
    try checkNotRetired()
    try await settingsFacade.setTxPowerVerified(power)
    try checkNotRetired()
    let info = try await settingsFacade.refreshDeviceInfo()
    try checkNotRetired()
    guard info.txPower == power else {
      throw SettingsServiceError.verificationFailed(expected: "\(power)", actual: "\(info.txPower)")
    }
    eventHub.publish(.txPowerUpdated(info.txPower))
    return info
  }

  @discardableResult
  public func setNodeNameVerified(_ name: String) async throws -> MC1Services.SelfInfo {
    try checkNotRetired()
    try await settingsFacade.setNodeNameVerified(name)
    try checkNotRetired()
    let device = try await requireCurrentDevice()
    try checkNotRetired()
    eventHub.publish(.nameUpdated(device.nodeName))
    return Self.makeSelfInfo(from: device)
  }

  @discardableResult
  public func setLocationVerified(latitude: Double, longitude: Double) async throws -> MC1Services.SelfInfo {
    try await coordinateSerializer.withSerialization { [self] in
      try await setLocationVerifiedOwned(latitude: latitude, longitude: longitude)
    }
  }

  @discardableResult
  public func setManualLocationVerified(latitude: Double, longitude: Double) async throws -> MC1Services.SelfInfo {
    try await coordinateSerializer.withSerialization { [self] in
      try await disableSupportedGPS()
      return try await setLocationVerifiedOwned(latitude: latitude, longitude: longitude)
    }
  }

  @discardableResult
  public func setLatitudeVerified(_ latitude: Double) async throws -> MC1Services.SelfInfo {
    try await coordinateSerializer.withSerialization { [self] in
      try await disableSupportedGPS()
      let current = try await getSelfInfo()
      return try await setLocationVerifiedOwned(latitude: latitude, longitude: current.longitude)
    }
  }

  @discardableResult
  public func setLongitudeVerified(_ longitude: Double) async throws -> MC1Services.SelfInfo {
    try await coordinateSerializer.withSerialization { [self] in
      try await disableSupportedGPS()
      let current = try await getSelfInfo()
      return try await setLocationVerifiedOwned(latitude: current.latitude, longitude: longitude)
    }
  }

  private func disableSupportedGPS() async throws {
    let gpsState = try await getDeviceGPSState()
    if gpsState.isSupported, gpsState.isEnabled {
      _ = try await setDeviceGPSEnabledVerified(false)
    }
  }

  private func setLocationVerifiedOwned(latitude: Double, longitude: Double) async throws -> MC1Services.SelfInfo {
    try checkNotRetired()
    let scaledLatSent = Int32(latitude * Self.coordinateScale)
    let scaledLonSent = Int32(longitude * Self.coordinateScale)
    try await settingsFacade.setLocationVerified(latitude: latitude, longitude: longitude)
    try checkNotRetired()
    let selfInfo = try await getSelfInfo()
    try checkNotRetired()
    let scaledLatReceived = Int32(selfInfo.latitude * Self.coordinateScale)
    let scaledLonReceived = Int32(selfInfo.longitude * Self.coordinateScale)
    guard abs(scaledLatSent - scaledLatReceived) <= Self.coordinateScaleTolerance,
          abs(scaledLonSent - scaledLonReceived) <= Self.coordinateScaleTolerance else {
      let expectedLat = Double(scaledLatSent) / Self.coordinateScale
      let expectedLon = Double(scaledLonSent) / Self.coordinateScale
      throw SettingsServiceError.verificationFailed(
        expected: "(\(expectedLat), \(expectedLon))",
        actual: "(\(selfInfo.latitude), \(selfInfo.longitude))"
      )
    }
    eventHub.publish(.coordinatesUpdated(latitude: latitude, longitude: longitude))
    return selfInfo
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
    try checkNotRetired()
    try await settingsFacade.setOtherParamsVerified(normalized)
    try checkNotRetired()
    let device = try await requireCurrentDevice()
    try checkNotRetired()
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
    try checkNotRetired()
    try await settingsFacade.setOtherParamsVerified(normalized)
    try checkNotRetired()
    eventHub.publish(.otherParamsUpdated(normalized))
  }

  public func setBlePin(_ pin: UInt32) async throws {
    try checkNotRetired()
    try await settingsFacade.setBlePin(pin)
  }

  public func runCliCommand(_ command: String, expectedContextID: UUID? = nil) async throws -> String {
    let binding = radioWiFiBinding
    guard !radioWiFiOperationsRetired,
          expectedContextID == nil || expectedContextID == binding.contextID else {
      throw CancellationError()
    }
    try checkNotRetired()
    var effectiveBytes = command.utf8.drop { $0 == RadioCLISyntax.spaceByte }
    var replyPrefix: String?
    if effectiveBytes.count >= RadioCLISyntax.minimumPrefixedByteCount,
       effectiveBytes[effectiveBytes.index(effectiveBytes.startIndex, offsetBy: RadioCLISyntax.prefixMarkerOffset)]
       == RadioCLISyntax.pipeByte {
      replyPrefix = String(decoding: effectiveBytes.prefix(RadioCLISyntax.prefixByteCount), as: UTF8.self)
      effectiveBytes = effectiveBytes.dropFirst(RadioCLISyntax.prefixByteCount)
    }
    if String(decoding: effectiveBytes, as: UTF8.self).hasPrefix(RadioCLISyntax.wifiSetterPrefix) {
      return try await sendTrackedRadioWiFiCommand(
        command,
        expectedContextID: binding.contextID,
        replyPrefix: replyPrefix
      ).reply
    }
    return try await sendVerbatimRadioCLI(command, replyPrefix: replyPrefix)
  }

  public func getRadioCLIValue(_ key: String) async throws -> String? {
    try checkNotRetired()
    let reply = try await sendCorrelatedRadioCLI("get \(key)")
    switch RadioCLIReply(text: reply) {
    case let .value(value):
      return value
    case .unknownCommand:
      return nil
    case let .error(text):
      throw SettingsServiceError.radioCLIRejected(text)
    case let .other(text) where text == Self.barePromptMarker:
      return ""
    case let .other(text) where Self.isUnknownRadioCLIReply(text):
      return nil
    case .ok, .other:
      throw SettingsServiceError.invalidResponse
    }
  }

  public func setRadioCLIValue(_ key: String, to value: String?) async throws {
    try checkNotRetired()
    let command = if let value {
      "set \(key) \(value)"
    } else {
      "set \(key)"
    }
    let reply: String = if key.hasPrefix(RadioCLISyntax.wifiKeyPrefix) {
      try await sendTrackedRadioWiFiCommand(command, correlated: true).reply
    } else {
      try await sendCorrelatedRadioCLI(command)
    }
    try Self.validateRadioCLIWrite(reply)
  }

  public func powerOff() async throws {
    try checkNotRetired()
    try await settingsFacade.powerOff()
  }

  public func reboot() async throws {
    try await performReboot(expectedContextID: nil, expectedRevision: nil)
  }

  public func reboot(expectedContextID: UUID, expectedRevision: UInt64) async throws {
    try await performReboot(expectedContextID: expectedContextID, expectedRevision: expectedRevision)
  }

  // MARK: - Radio WiFi

  public func probeRadioWiFiSettings(
    expectedContextID: UUID? = nil
  ) async throws -> RadioWiFiSnapshot.Capability {
    let binding = radioWiFiBinding
    guard expectedContextID == nil || expectedContextID == binding.contextID,
          !radioWiFiOperationsRetired,
          let revision = await binding.state.stableRevision(),
          await radioWiFiReadIsCurrent(revision: revision) else {
      return .busy
    }
    let value = try await getRadioCLIValue(RadioCLIKey.wifiEnabled)
    guard await radioWiFiReadIsCurrent(revision: revision) else {
      return .busy
    }
    guard let value else {
      return .unavailable
    }
    let enabled: Bool
    switch value.trimmingCharacters(in: .whitespacesAndNewlines) {
    case RadioWiFiSnapshot.enabledValue:
      enabled = true
    case RadioWiFiSnapshot.disabledValue:
      enabled = false
    default:
      throw SettingsServiceError.invalidResponse
    }
    return .supported(
      RadioWiFiSnapshot.Probe(
        enabled: enabled,
        contextID: binding.contextID,
        revision: revision
      )
    )
  }

  public func readRadioWiFiObservation(
    probe: RadioWiFiSnapshot.Probe
  ) async -> RadioWiFiReadResult? {
    let binding = radioWiFiBinding
    guard probe.contextID == binding.contextID,
          await radioWiFiReadIsCurrent(revision: probe.revision) else {
      return nil
    }
    var networkName: String?
    var networkNameWasRead = false
    var associated: Bool?
    var ipAddress: String?
    var ipAddressWasRead = false
    var failure: (any Error)?
    do {
      guard let ssid = try await getRadioCLIValue(RadioCLIKey.wifiSSID) else {
        throw SettingsServiceError.invalidResponse
      }
      guard await radioWiFiReadIsCurrent(revision: probe.revision) else {
        return nil
      }
      networkName = Self.radioWiFiNetworkName(ssid)
      networkNameWasRead = true
      guard let status = try await getRadioCLIValue(RadioCLIKey.wifiStatus) else {
        throw SettingsServiceError.invalidResponse
      }
      guard await radioWiFiReadIsCurrent(revision: probe.revision) else {
        return nil
      }
      associated = status.trimmingCharacters(in: .whitespacesAndNewlines) == RadioWiFiSnapshot.connectedStatus
      guard let ip = try await getRadioCLIValue(RadioCLIKey.wifiIP) else {
        throw SettingsServiceError.invalidResponse
      }
      guard await radioWiFiReadIsCurrent(revision: probe.revision) else {
        return nil
      }
      ipAddress = ip.isEmpty || ip == RadioCLIReply.notConnected ? nil : ip
      ipAddressWasRead = true
    } catch {
      guard await radioWiFiReadIsCurrent(revision: probe.revision) else {
        return nil
      }
      failure = error
    }
    return RadioWiFiReadResult(
      contextID: binding.contextID,
      radioID: binding.state.radioID,
      revision: probe.revision,
      enabled: probe.enabled,
      networkName: networkName,
      networkNameWasRead: networkNameWasRead,
      associated: associated,
      ipAddress: ipAddress,
      ipAddressWasRead: ipAddressWasRead,
      error: failure
    )
  }

  public func readRadioWiFiCredentials(
    editorID: UUID,
    expectedContextID: UUID? = nil
  ) async throws -> RadioWiFiCredentialBaseline? {
    try Task.checkCancellation()
    let binding = radioWiFiBinding
    guard !radioWiFiOperationsRetired,
          expectedContextID == nil || expectedContextID == binding.contextID else {
      return nil
    }
    radioWiFiEditorID = editorID
    radioWiFiEditorRead = nil
    guard let revision = await binding.state.stableRevision(),
          await radioWiFiReadIsCurrent(revision: revision),
          radioWiFiEditorID == editorID else {
      return nil
    }
    try Task.checkCancellation()
    let ssid = try await getRadioCLIValue(RadioCLIKey.wifiSSID)
    try Task.checkCancellation()
    guard radioWiFiEditorID == editorID,
          await radioWiFiReadIsCurrent(revision: revision) else {
      return nil
    }
    let password = try await getRadioCLIValue(RadioCLIKey.wifiPassword)
    try Task.checkCancellation()
    guard radioWiFiEditorID == editorID,
          await radioWiFiReadIsCurrent(revision: revision) else {
      return nil
    }
    guard let ssid, let password else {
      throw SettingsServiceError.invalidResponse
    }
    let readID = UUID()
    radioWiFiEditorRead = (id: readID, revision: revision)
    return RadioWiFiCredentialBaseline(
      contextID: binding.contextID,
      radioID: binding.state.radioID,
      editorID: editorID,
      revision: revision,
      ssid: Self.radioWiFiNetworkName(ssid) ?? "",
      password: password,
      readID: readID
    )
  }

  public func closeRadioWiFiEditor(editorID: UUID) {
    if radioWiFiEditorID == editorID {
      radioWiFiEditorID = nil
      radioWiFiEditorRead = nil
    }
  }

  public func saveRadioWiFiCredentials(
    ssid: String,
    password: String,
    baseline: RadioWiFiCredentialBaseline,
    editorID: UUID,
    ownerIsCurrent: @escaping @MainActor @Sendable () -> Bool
  ) async throws -> RadioWiFiMutationReceipt {
    try Task.checkCancellation()
    let binding = radioWiFiBinding
    guard !radioWiFiOperationsRetired,
          baseline.contextID == binding.contextID,
          baseline.radioID == binding.state.radioID,
          baseline.editorID == editorID,
          radioWiFiEditorRead?.id == baseline.readID,
          radioWiFiEditorRead?.revision == baseline.revision,
          radioWiFiEditorID == editorID else {
      throw CancellationError()
    }
    guard RadioWiFiCredentialBaseline.validCredentials(ssid: ssid, password: password) else {
      throw SettingsServiceError.invalidResponse
    }
    guard let token = await binding.state.beginMutation(expectedRevision: baseline.revision) else {
      throw CancellationError()
    }
    guard !radioWiFiOperationsRetired else {
      await binding.state.settle(token, outcome: .rejected)
      throw CancellationError()
    }
    let worker: Task<RadioWiFiWorkResult, any Error> = Task {
      await self.performRadioWiFiSave(
        ssid: ssid,
        password: password,
        baseline: baseline,
        token: token,
        binding: binding,
        ownerIsCurrent: ownerIsCurrent
      )
    }
    radioWiFiWorkers[token.id] = worker
    await emitRadioWiFiChanged()
    guard case let .credentials(receipt) = try await worker.value else {
      throw SettingsServiceError.invalidResponse
    }
    return receipt
  }

  public func changeRadioWiFiEnabled(
    _ enabled: Bool,
    expectedContextID: UUID,
    expectedRevision: UInt64
  ) async throws -> RadioWiFiEnabledReceipt {
    let value = enabled ? RadioWiFiSnapshot.enabledValue : RadioWiFiSnapshot.disabledValue
    let result = try await performTrackedRadioWiFiCommand(
      "set \(RadioCLIKey.wifiEnabled) \(value)",
      expectedContextID: expectedContextID,
      expectedRevision: expectedRevision,
      correlated: true
    )
    var failure = result.error
    if failure == nil {
      do {
        guard let reply = result.reply else { throw SettingsServiceError.invalidResponse }
        try Self.validateRadioCLIWrite(reply)
      } catch {
        failure = error
      }
    }
    return RadioWiFiEnabledReceipt(
      contextID: result.contextID,
      revision: result.revision,
      outcome: result.outcome,
      error: failure
    )
  }

  @discardableResult
  public func setRadioWiFiEnabled(
    _ enabled: Bool,
    expectedContextID: UUID,
    expectedRevision: UInt64
  ) async throws -> UInt64? {
    let receipt = try await changeRadioWiFiEnabled(
      enabled,
      expectedContextID: expectedContextID,
      expectedRevision: expectedRevision
    )
    if let error = receipt.error {
      throw error
    }
    return receipt.revision
  }

  public func clearRadioWiFi(
    expectedContextID: UUID,
    expectedRevision: UInt64
  ) async throws -> RadioWiFiReadResult? {
    let result = try await sendTrackedRadioWiFiCommand(
      "set \(RadioCLIKey.wifiClear)",
      expectedContextID: expectedContextID,
      expectedRevision: expectedRevision,
      correlated: true
    )
    try Self.validateRadioCLIWrite(result.reply)
    guard case let .supported(probe) = try await probeRadioWiFiSettings(
      expectedContextID: expectedContextID
    ) else {
      return nil
    }
    return await readRadioWiFiObservation(probe: probe)
  }

  @discardableResult
  public func confirmExpectedRadioWiFiReboot(
    id: UUID,
    expectedRadioID: UUID,
    ownerIsCurrent: @MainActor @Sendable () -> Bool
  ) async -> Bool {
    let binding = radioWiFiBinding
    guard !radioWiFiOperationsRetired,
          binding.state.radioID == expectedRadioID,
          let revision = await binding.state.stableRevision(),
          await radioWiFiReadIsCurrent(revision: revision) else {
      return false
    }
    let cleared = await MainActor.run {
      ownerIsCurrent() && binding.state.confirmRebootAfterReconnect(
        id: id,
        contextID: binding.contextID,
        readRevision: revision
      )
    }
    if cleared {
      await emitRadioWiFiChanged()
    }
    return cleared
  }

  private func sendTrackedRadioWiFiCommand(
    _ command: String,
    expectedContextID: UUID? = nil,
    expectedRevision: UInt64? = nil,
    replyPrefix: String? = nil,
    correlated: Bool = false
  ) async throws -> (reply: String, revision: UInt64?) {
    let result = try await performTrackedRadioWiFiCommand(
      command,
      expectedContextID: expectedContextID,
      expectedRevision: expectedRevision,
      replyPrefix: replyPrefix,
      correlated: correlated
    )
    if let error = result.error {
      throw error
    }
    guard let reply = result.reply else {
      throw SettingsServiceError.invalidResponse
    }
    return (reply, result.revision)
  }

  private func performTrackedRadioWiFiCommand(
    _ command: String,
    expectedContextID: UUID? = nil,
    expectedRevision: UInt64? = nil,
    replyPrefix: String? = nil,
    correlated: Bool = false
  ) async throws -> RadioWiFiCommandResult {
    try Task.checkCancellation()
    let binding = radioWiFiBinding
    guard !radioWiFiOperationsRetired,
          expectedContextID == nil || expectedContextID == binding.contextID,
          let token = await binding.state.beginMutation(expectedRevision: expectedRevision) else {
      throw CancellationError()
    }
    guard !radioWiFiOperationsRetired else {
      await binding.state.settle(token, outcome: .rejected)
      throw CancellationError()
    }
    let worker: Task<RadioWiFiWorkResult, any Error> = Task {
      try await self.performRawRadioWiFiCommand(
        command,
        token: token,
        binding: binding,
        requiresUncontended: expectedRevision != nil,
        replyPrefix: replyPrefix,
        correlated: correlated
      )
    }
    radioWiFiWorkers[token.id] = worker
    await emitRadioWiFiChanged()
    guard case let .raw(result) = try await worker.value else {
      throw SettingsServiceError.invalidResponse
    }
    return result
  }

  private func performRawRadioWiFiCommand(
    _ command: String,
    token: RadioWiFiState.MutationToken,
    binding: RadioWiFiBinding,
    requiresUncontended: Bool,
    replyPrefix: String?,
    correlated: Bool
  ) async throws -> RadioWiFiWorkResult {
    var attempted = false
    do {
      guard !radioWiFiOperationsRetired else {
        throw CancellationError()
      }
      if requiresUncontended {
        guard await binding.state.isUncontended(token), !radioWiFiOperationsRetired else {
          throw CancellationError()
        }
      }
      attempted = true
      let reply = if correlated {
        try await sendCorrelatedRadioCLI(command)
      } else {
        try await sendVerbatimRadioCLI(command, replyPrefix: replyPrefix)
      }
      let classificationText: String = if let replyPrefix, reply.utf8.starts(with: replyPrefix.utf8) {
        String(decoding: reply.utf8.dropFirst(replyPrefix.utf8.count), as: UTF8.self)
      } else {
        reply
      }
      let outcome: RadioWiFiState.MutationOutcome = switch RadioCLIReply(text: classificationText) {
      case .ok, .value:
        .accepted
      case let .other(text) where text == Self.barePromptMarker:
        .accepted
      case .error, .unknownCommand:
        .rejected
      case let .other(text) where Self.isUnknownRadioCLIReply(text):
        .rejected
      case .other:
        .uncertain
      }
      let revision = await binding.state.settle(token, outcome: outcome)
      await emitRadioWiFiChanged()
      radioWiFiWorkers[token.id] = nil
      return .raw(
        RadioWiFiCommandResult(
          contextID: binding.contextID,
          reply: reply,
          revision: revision,
          outcome: outcome,
          error: nil
        )
      )
    } catch {
      let rejected = !attempted || Self.radioCLIWasRejectedBeforeAcceptance(error)
      let outcome: RadioWiFiState.MutationOutcome = rejected ? .rejected : .uncertain
      let revision = await binding.state.settle(token, outcome: outcome)
      await emitRadioWiFiChanged()
      radioWiFiWorkers[token.id] = nil
      return .raw(
        RadioWiFiCommandResult(
          contextID: binding.contextID,
          reply: nil,
          revision: revision,
          outcome: outcome,
          error: error
        )
      )
    }
  }

  private func performRadioWiFiSave(
    ssid: String,
    password: String,
    baseline: RadioWiFiCredentialBaseline,
    token: RadioWiFiState.MutationToken,
    binding: RadioWiFiBinding,
    ownerIsCurrent: @MainActor @Sendable () -> Bool
  ) async -> RadioWiFiWorkResult {
    var ssidAccepted = false
    var passwordAccepted = false
    var uncertain = false
    var failure: (any Error)?
    var attempted = false
    do {
      try await requireRadioWiFiSaveOwner(
        baseline: baseline,
        token: token,
        binding: binding,
        ownerIsCurrent: ownerIsCurrent
      )
      let passwordChanged = !RadioWiFiCredentialBaseline.hasSameBytes(password, baseline.password)
      if !RadioWiFiCredentialBaseline.hasSameBytes(ssid, baseline.ssid) || passwordChanged {
        attempted = true
        let reply = try await sendCorrelatedRadioCLI("set \(RadioCLIKey.wifiSSID) \(ssid)")
        try Self.validateRadioCLIWrite(reply)
        attempted = false
        ssidAccepted = true
      }
      if passwordChanged {
        try await requireRadioWiFiSaveOwner(
          baseline: baseline,
          token: token,
          binding: binding,
          ownerIsCurrent: ownerIsCurrent
        )
        attempted = true
        let reply = try await sendCorrelatedRadioCLI("set \(RadioCLIKey.wifiPassword) \(password)")
        try Self.validateRadioCLIWrite(reply)
        attempted = false
        passwordAccepted = true
      }
    } catch {
      failure = error
      if Self.radioCLIWasRejectedBeforeAcceptance(error) {
        uncertain = false
      } else {
        uncertain = attempted
      }
    }
    let outcome: RadioWiFiState.MutationOutcome = uncertain
      ? .uncertain
      : (ssidAccepted || passwordAccepted ? .accepted : .rejected)
    let revision = await binding.state.settle(token, outcome: outcome)
    var updatedBaseline: RadioWiFiCredentialBaseline?
    if radioWiFiEditorID == baseline.editorID, radioWiFiEditorRead?.id == baseline.readID {
      if let revision, !uncertain {
        radioWiFiEditorRead = (id: baseline.readID, revision: revision)
        updatedBaseline = baseline.updating(
          ssid: ssidAccepted ? ssid : baseline.ssid,
          password: passwordAccepted ? password : baseline.password,
          revision: revision
        )
      } else {
        radioWiFiEditorRead = nil
      }
    }
    await emitRadioWiFiChanged()
    radioWiFiWorkers[token.id] = nil
    return .credentials(
      RadioWiFiMutationReceipt(
        contextID: binding.contextID,
        ssidAccepted: ssidAccepted,
        passwordAccepted: passwordAccepted,
        revision: revision,
        uncertain: uncertain,
        error: failure,
        updatedBaseline: updatedBaseline
      )
    )
  }

  private func requireRadioWiFiSaveOwner(
    baseline: RadioWiFiCredentialBaseline,
    token: RadioWiFiState.MutationToken,
    binding: RadioWiFiBinding,
    ownerIsCurrent: @MainActor @Sendable () -> Bool
  ) async throws {
    let current = await MainActor.run {
      ownerIsCurrent() && binding.state.isUncontended(token)
    }
    guard current,
          !radioWiFiOperationsRetired,
          radioWiFiEditorID == baseline.editorID,
          radioWiFiEditorRead?.id == baseline.readID else {
      throw CancellationError()
    }
  }

  private func performReboot(
    expectedContextID: UUID?,
    expectedRevision: UInt64?
  ) async throws {
    try Task.checkCancellation()
    try checkNotRetired()
    let binding = radioWiFiBinding
    guard !radioWiFiOperationsRetired,
          expectedContextID == nil || expectedContextID == binding.contextID else {
      throw CancellationError()
    }
    let workerID = UUID()
    let worker: Task<RadioWiFiWorkResult, any Error> = Task {
      try await self.performRadioWiFiReboot(
        workerID: workerID,
        binding: binding,
        expectedRevision: expectedRevision
      )
    }
    radioWiFiWorkers[workerID] = worker
    guard case .reboot = try await worker.value else {
      throw SettingsServiceError.invalidResponse
    }
  }

  private func performRadioWiFiReboot(
    workerID: UUID,
    binding: RadioWiFiBinding,
    expectedRevision: UInt64?
  ) async throws -> RadioWiFiWorkResult {
    defer { radioWiFiWorkers[workerID] = nil }
    guard !radioWiFiOperationsRetired else {
      throw CancellationError()
    }
    try checkNotRetired()
    let candidate = await binding.state.prepareExpectedReboot(
      contextID: binding.contextID,
      expectedRevision: expectedRevision
    )
    guard !radioWiFiOperationsRetired, expectedRevision == nil || candidate != nil else {
      throw CancellationError()
    }
    try checkNotRetired()
    do {
      try await settingsFacade.reboot()
      if let candidate {
        await binding.state.completeRebootSubmission(id: candidate, succeeded: true)
      }
      await emitRadioWiFiChanged()
      return .reboot
    } catch {
      if let candidate {
        await binding.state.completeRebootSubmission(id: candidate, succeeded: false)
      }
      await emitRadioWiFiChanged()
      throw error
    }
  }

  private func sendCorrelatedRadioCLI(_ command: String) async throws -> String {
    try checkNotRetired()
    try Self.validateRadioCLICommand(command, allowsNullBytes: false)
    let prefix = try cliCorrelationScope.allocate()
    let taggedCommand = prefix + command
    try Self.validateRadioCLICommand(taggedCommand, allowsNullBytes: false)
    try checkNotRetired()
    let reply = try await settingsFacade.runCliCommand(taggedCommand)
    guard reply.utf8.starts(with: prefix.utf8) else {
      return reply
    }
    return String(decoding: reply.utf8.dropFirst(prefix.utf8.count), as: UTF8.self)
  }

  private func sendVerbatimRadioCLI(_ command: String, replyPrefix: String?) async throws -> String {
    try checkNotRetired()
    try Self.validateRadioCLICommand(command, allowsNullBytes: true)
    if let replyPrefix {
      try cliCorrelationScope.reserve(replyPrefix)
    } else {
      try cliCorrelationScope.requireUnprefixedReplyAuthority()
    }
    do {
      try checkNotRetired()
      let rawReply = try await settingsFacade.runCliCommand(command)
      if let replyPrefix, !rawReply.utf8.starts(with: replyPrefix.utf8) {
        return replyPrefix + rawReply
      }
      return rawReply
    } catch {
      if replyPrefix == nil {
        cliCorrelationScope.noteUnprefixedReplyUncertainty()
      }
      throw error
    }
  }

  private static func validateRadioCLICommand(_ command: String, allowsNullBytes: Bool) throws {
    guard allowsNullBytes || !command.utf8.contains(RadioCLISyntax.nullByte) else {
      throw SettingsServiceError.sessionError(.invalidInput("CLI text contains a null character"))
    }
    let isBlank = command.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    guard !isBlank, command.utf8.count >= RadioCLISyntax.minUTF8Bytes else {
      throw SettingsServiceError.sessionError(
        .invalidInput(isBlank ? "CLI command is empty" : "CLI command is too short")
      )
    }
    guard command.utf8.count <= RadioCLISyntax.maxUTF8Bytes else {
      throw SettingsServiceError.sessionError(.invalidInput("CLI command exceeds maximum length"))
    }
  }

  private static func isUnknownRadioCLIReply(_ marker: String) -> Bool {
    marker.hasPrefix(unknownGetPrefix)
      || marker.lowercased().hasPrefix(unknownConfigPrefix)
      || marker.caseInsensitiveCompare(unknownCommandText) == .orderedSame
  }

  private static func validateRadioCLIWrite(_ reply: String) throws {
    switch RadioCLIReply(text: reply) {
    case .ok, .value:
      return
    case let .other(text) where text == barePromptMarker:
      return
    case let .error(text):
      throw SettingsServiceError.radioCLIRejected(text)
    case .unknownCommand:
      throw SettingsServiceError.radioCLIRejected("Unknown command")
    case let .other(text) where isUnknownRadioCLIReply(text):
      throw SettingsServiceError.radioCLIRejected(text)
    case .other:
      throw SettingsServiceError.invalidResponse
    }
  }

  private func radioWiFiReadIsCurrent(revision: UInt64) async -> Bool {
    guard !radioWiFiOperationsRetired else { return false }
    let currentRevision = await radioWiFiState.stableRevision()
    return !radioWiFiOperationsRetired && currentRevision == revision
  }

  private static func radioWiFiNetworkName(_ value: String) -> String? {
    value.isEmpty || value == RadioCLIReply.notSet ? nil : value
  }

  private func emitRadioWiFiChanged() async {
    let revision = await radioWiFiState.revision
    eventHub.publish(.radioWiFiChanged(revision: revision))
  }

  private func requireCurrentDevice() async throws -> DeviceDTO {
    guard let device = try await dataStore.fetchDevice(radioID: radioID) else {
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

  private static func radioCLIWasRejectedBeforeAcceptance(_ error: any Error) -> Bool {
    guard let settingsError = error as? SettingsServiceError else { return false }
    switch settingsError {
    case .radioCLIRejected, .sessionError(.invalidInput):
      return true
    default:
      return false
    }
  }
}

public actor NodeConfigService {
  private static let kHzPerMHz = 1000.0

  public let host: RustRuntimeHost
  public let nodeConfigFacade: RustNodeConfigFacade
  private let serviceLifetime = ReceiveScope.Lifetime()
  private let operationGate: RadioOperationGate
  private var isRetired = false

  init(
    host: RustRuntimeHost,
    nodeConfigFacade: RustNodeConfigFacade? = nil,
    operationGate: RadioOperationGate
  ) {
    self.host = host
    self.nodeConfigFacade = nodeConfigFacade ?? RustNodeConfigFacade(host: host)
    self.operationGate = operationGate.with(serviceLifetime: serviceLifetime)
  }

  public init(
    host: RustRuntimeHost,
    nodeConfigFacade: RustNodeConfigFacade? = nil
  ) {
    self.host = host
    self.nodeConfigFacade = nodeConfigFacade ?? RustNodeConfigFacade(host: host)
    operationGate = RadioOperationGate(host: host, serviceLifetime: serviceLifetime)
  }

  public func retire() {
    isRetired = true
    serviceLifetime.retire()
  }

  public func exportConfig(sections: ConfigSections) async throws -> MeshCoreNodeConfig {
    guard !isRetired, !operationGate.isRetired else { throw CancellationError() }
    try operationGate.requireActiveBound(throwing: CancellationError())
    return try await nodeConfigFacade.exportConfig(sections: sections)
  }

  public func previewImport(
    _ config: MeshCoreNodeConfig,
    sections: ConfigSections
  ) async throws -> ImportPreview {
    guard !isRetired, !operationGate.isRetired else { throw CancellationError() }
    try operationGate.requireActiveBound(throwing: CancellationError())
    return try await nodeConfigFacade.previewImport(config, sections: sections)
  }

  public func importConfig(
    _ config: MeshCoreNodeConfig,
    sections: ConfigSections,
    radioID: UUID,
    onProgress: (@Sendable (ImportProgress) -> Void)? = nil
  ) async throws {
    guard !isRetired, !operationGate.isRetired else { throw CancellationError() }
    try operationGate.requireActive(radioID: radioID, throwing: SettingsServiceError.notConnected)
    try await nodeConfigFacade.importConfig(
      config,
      sections: sections,
      onProgress: onProgress
    )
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
}

public actor AdvertisementService {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let settingsFacade: RustSettingsFacade
  private let notificationService: NotificationService?
  private let serviceLifetime = ReceiveScope.Lifetime()
  private let operationGate: RadioOperationGate
  private var monitoredRadioID: UUID?
  private let eventHub = StreamBroadcastHub<AdvertisementEvent>(bufferingPolicy: .unbounded)
  private let pushEventsTask = Mutex<Task<Void, Never>?>(nil)

  init(
    host: RustRuntimeHost,
    radioID: UUID? = nil,
    dataStore: RustDataStore? = nil,
    settingsFacade: RustSettingsFacade? = nil,
    notificationService: NotificationService? = nil,
    operationGate: RadioOperationGate
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    self.host = host
    monitoredRadioID = radioID
    self.dataStore = resolvedStore
    self.settingsFacade = settingsFacade ?? RustSettingsFacade(host: host)
    self.notificationService = notificationService
    self.operationGate = operationGate.with(serviceLifetime: serviceLifetime)

    let pushStream = host.pushEvents()
    let task = Task { [weak self] in
      for await event in pushStream {
        guard let self, !Task.isCancelled else { return }
        await self.handlePushEvent(event)
      }
    }
    pushEventsTask.withLock { $0 = task }
  }

  public init(
    host: RustRuntimeHost,
    radioID: UUID? = nil,
    dataStore: RustDataStore? = nil,
    settingsFacade: RustSettingsFacade? = nil,
    notificationService: NotificationService? = nil
  ) {
    self.init(
      host: host,
      radioID: radioID,
      dataStore: dataStore,
      settingsFacade: settingsFacade,
      notificationService: notificationService,
      operationGate: RadioOperationGate(host: host, boundRadioID: radioID)
    )
  }

  deinit {
    pushEventsTask.withLock { $0?.cancel() }
    eventHub.close()
  }

  public nonisolated func events() -> AsyncStream<AdvertisementEvent> {
    eventHub.makeStream()
  }

  public func startEventMonitoring(radioID: UUID) {
    monitoredRadioID = radioID
  }

  public func stopEventMonitoring() async {
    serviceLifetime.retire()
    let monitor = pushEventsTask.withLock { task -> Task<Void, Never>? in
      let current = task
      current?.cancel()
      task = nil
      return current
    }
    await monitor?.value
    eventHub.close()
  }

  public func handleReturnToForeground() async {
    await host.appWillEnterForeground()
  }

  public func sendSelfAdvertisement(flood: Bool) async throws {
    if let monitoredRadioID {
      try operationGate.requireActive(radioID: monitoredRadioID, throwing: AdvertisementError.notConnected)
    } else {
      try operationGate.requireActiveBound(throwing: AdvertisementError.notConnected)
    }
    do {
      try await settingsFacade.sendSelfAdvertisement(flood: flood)
    } catch {
      throw Self.mapAdvertisementError(error)
    }
  }

  private func handlePushEvent(_ event: PushEvent) async {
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

  private static func mapAdvertisementError(_ error: any Error) -> any Error {
    if error is CancellationError {
      return CancellationError()
    }
    switch error {
    case let advertError as AdvertisementError:
      return advertError
    case SettingsServiceError.notConnected:
      return AdvertisementError.notConnected
    case SettingsServiceError.invalidResponse:
      return AdvertisementError.invalidResponse
    case let SettingsServiceError.sessionError(meshError):
      return AdvertisementError.sessionError(meshError)
    case let meshError as MeshCoreError:
      return AdvertisementError.sessionError(meshError)
    default:
      return AdvertisementError.sendFailed
    }
  }
}

public actor RxLogService {
  public let host: RustRuntimeHost
  public let dataStore: RustDataStore
  public let rxLogFacade: RustRxLogFacade
  private var monitoredRadioID: UUID?
  private let regionUpdateHub = StreamBroadcastHub<[UUID]>(bufferingPolicy: .unbounded)
  private var pushEventsTask: Task<Void, Never>?

  public init(
    host: RustRuntimeHost,
    radioID: UUID? = nil,
    dataStore: RustDataStore? = nil,
    rxLogFacade: RustRxLogFacade? = nil
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    self.host = host
    monitoredRadioID = radioID
    self.dataStore = resolvedStore
    self.rxLogFacade = rxLogFacade ?? RustRxLogFacade(host: host, dataStore: resolvedStore)

    let pushStream = host.pushEvents()
    let hub = regionUpdateHub
    pushEventsTask = Task {
      for await event in pushStream {
        if case let .messagesRegionUpdated(rawIDs) = event {
          let ids = rawIDs.compactMap(UUID.init(ffiBytes:))
          if !ids.isEmpty {
            hub.publish(ids)
          }
        }
      }
    }
  }

  deinit {
    pushEventsTask?.cancel()
    regionUpdateHub.close()
  }

  public nonisolated func entryStream() -> AsyncStream<RxLogEntryDTO> {
    rxLogFacade.entryStream()
  }

  public nonisolated func regionUpdateEvents() -> AsyncStream<[UUID]> {
    regionUpdateHub.makeStream()
  }

  public func startEventMonitoring(radioID: UUID) {
    monitoredRadioID = radioID
  }

  public func stopEventMonitoring() async {
    pushEventsTask?.cancel()
    pushEventsTask = nil
    regionUpdateHub.close()
  }

  public func loadExistingEntries() async -> [RxLogEntryDTO] {
    guard let radioID = resolvedRadioID() else { return [] }
    return await (try? rxLogFacade.fetchEntries(radioID: radioID)) ?? []
  }

  public func clearEntries() async {
    guard let radioID = resolvedRadioID() else { return }
    try? await rxLogFacade.clearEntries(radioID: radioID)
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
  private var pushEventsTask: Task<Void, Never>?

  public init(
    host: RustRuntimeHost,
    radioID _: UUID? = nil,
    dataStore: RustDataStore? = nil
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    self.host = host
    self.dataStore = resolvedStore

    let pushStream = host.pushEvents()
    let hub = eventHub
    pushEventsTask = Task {
      for await event in pushStream {
        if case let .heardRepeatRecorded(rawMessageID, count) = event,
           let messageID = UUID(ffiBytes: rawMessageID) {
          hub.publish(HeardRepeatEvent(messageID: messageID, count: Int(clamping: count)))
        }
      }
    }
  }

  deinit {
    pushEventsTask?.cancel()
    eventHub.close()
  }

  public nonisolated func events() -> AsyncStream<HeardRepeatEvent> {
    eventHub.makeStream()
  }

  public func stopEventMonitoring() {
    pushEventsTask?.cancel()
    pushEventsTask = nil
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
    containerLifetime: ReceiveScope.Lifetime?
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    let fallbackRadioID = radioID ?? UUID()
    let resolvedScope = receiveScope ?? ReceiveScope(
      radioID: fallbackRadioID,
      link: ReceiveScope.Lifetime(),
      partition: containerLifetime ?? ReceiveScope.Lifetime()
    )
    let (initialStage, pushStream) = host.pushEventsWithSyncStage(for: radioID)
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
    initialSyncStage = initialStage
    activeSyncStage = initialStage
    scopeBox = Mutex(resolvedScope)

    let pushTask = Task { [weak self] in
      for await event in pushStream {
        guard let self, !Task.isCancelled, self.isActive else { return }
        await self.handlePushEvent(event)
      }
    }
    pushEventsTask.withLock { $0 = pushTask }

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

  private func handlePushEvent(_ event: PushEvent) async {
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
