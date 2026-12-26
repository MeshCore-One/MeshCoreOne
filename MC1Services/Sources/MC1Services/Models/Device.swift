import CoreLocation
import Foundation

// MARK: - Sendable DTO

/// A sendable snapshot of Device for cross-actor transfers
public struct DeviceDTO: Sendable, Equatable, Identifiable, Codable {
  public var id: UUID
  public var radioID: UUID
  public var publicKey: Data
  public var nodeName: String
  public var firmwareVersion: UInt8
  public var firmwareVersionString: String
  public var manufacturerName: String
  public var buildDate: String
  public var maxContacts: UInt16
  public var maxChannels: UInt8
  public var frequency: UInt32
  public var bandwidth: UInt32
  public var spreadingFactor: UInt8
  public var codingRate: UInt8
  public var txPower: Int8
  public var maxTxPower: Int8
  public var latitude: Double
  public var longitude: Double
  public var blePin: UInt32
  public var clientRepeat: Bool
  public var pathHashMode: UInt8

  /// Name of the device's persisted default flood scope, or `nil` when cleared. Firmware v11+.
  public var defaultFloodScopeName: String?

  /// The hash size per hop in bytes (1, 2, or 3), derived from ``pathHashMode``.
  public var hashSize: Int {
    Int(pathHashMode) + 1
  }

  /// Hash size per hop in trace packets (1, 2, or 4 bytes), derived from ``pathHashMode``.
  /// Trace protocol uses power-of-2 encoding: `1 << pathHashMode`.
  public var traceHashSize: Int {
    1 << Int(pathHashMode)
  }

  public var hasLocation: Bool {
    let hasNonZero = latitude != 0 || longitude != 0
    guard hasNonZero else { return false }
    return CLLocationCoordinate2DIsValid(
      CLLocationCoordinate2D(latitude: latitude, longitude: longitude)
    )
  }

  public var preRepeatFrequency: UInt32?
  public var preRepeatBandwidth: UInt32?
  public var preRepeatSpreadingFactor: UInt8?
  public var preRepeatCodingRate: UInt8?
  public var manualAddContacts: Bool
  public var autoAddConfig: UInt8
  public var autoAddMaxHops: UInt8
  public var multiAcks: UInt8
  public var telemetryModeBase: UInt8
  public var telemetryModeLoc: UInt8
  public var telemetryModeEnv: UInt8
  public var advertLocationPolicy: UInt8
  public var lastConnected: Date
  public var lastContactSync: UInt32
  public var isActive: Bool
  public var ocvPreset: String?
  public var appliedRadioPresetID: String?
  public var customOCVArrayString: String?
  public var connectionMethods: [ConnectionMethod]

  /// The method from the most recent connect. Duplicate rows for the same transport are ignored.
  public var lastUsedConnectionMethod: ConnectionMethod? {
    ConnectionMethod.canonicalized(connectionMethods).last
  }

  /// Peripheral UUID stored on the Bluetooth method.
  public var bluetoothPeripheralID: UUID? {
    for method in connectionMethods {
      if case let .bluetooth(peripheralUUID, _) = method {
        return peripheralUUID
      }
    }
    return nil
  }

  /// The first saved WiFi method. Later WiFi rows are duplicates.
  public var wifiConnectionMethod: ConnectionMethod? {
    for method in connectionMethods where method.isWiFi {
      return method
    }
    return nil
  }

  /// Where a saved-device connect dials. With no methods, Bluetooth uses `id`.
  public var savedDeviceConnectTarget: SavedDeviceConnectTarget {
    switch lastUsedConnectionMethod {
    case let .wifi(host, port, _):
      .wifi(host: host, port: port)
    case .bluetooth, nil:
      .bluetooth(peripheralID: bluetoothPeripheralID ?? id)
    }
  }

  public var knownRegions: [String]

  /// Computed auto-add mode based on manualAddContacts and autoAddConfig
  public var autoAddMode: AutoAddMode {
    AutoAddMode.mode(manualAddContacts: manualAddContacts, autoAddConfig: autoAddConfig)
  }

  /// Whether to auto-add Contact type nodes
  public var autoAddContacts: Bool {
    autoAddConfig & AutoAddConfig.contactsBit != 0
  }

  /// Whether to auto-add Repeater type nodes
  public var autoAddRepeaters: Bool {
    autoAddConfig & AutoAddConfig.repeatersBit != 0
  }

  /// Whether to auto-add Room Server type nodes
  public var autoAddRoomServers: Bool {
    autoAddConfig & AutoAddConfig.roomServersBit != 0
  }

  /// Whether to overwrite oldest non-favorite when storage is full
  public var overwriteOldest: Bool {
    autoAddConfig & AutoAddConfig.overwriteOldestBit != 0
  }

  private static let autoAddConfigMinimumFirmwareVersion: UInt8 = 9
  private static let channelDataMinimumFirmwareVersion: UInt8 = 11
  private static let autoAddMaxHopsMinimumFirmwareVersion: UInt8 = 10
  private static let fractionalTimezoneMinimumFirmwareVersion: UInt8 = 15
  private static let fractionalTimezoneMinimumMajor = 1
  private static let fractionalTimezoneMinimumMinor = 19

  /// Whether the device supports auto-add configuration beyond the manualAddContacts toggle.
  /// Code 8 covers 1.10 through 1.12, so a 1.12 version string still counts before code 9.
  /// `CMD_SEND_CHANNEL_DATA` (MeshCore 1.15.0). Older radios send a channel MCOimg as group text.
  public var supportsChannelData: Bool {
    firmwareVersion >= Self.channelDataMinimumFirmwareVersion
  }

  public static func supportsAutoAddConfig(firmwareVersion: UInt8, version: String) -> Bool {
    firmwareVersion >= autoAddConfigMinimumFirmwareVersion
      || version.isAtLeast(major: 1, minor: 12)
  }

  public var supportsAutoAddConfig: Bool {
    Self.supportsAutoAddConfig(firmwareVersion: firmwareVersion, version: firmwareVersionString)
  }

  /// Whether the device supports auto-add max hops (code 10 or version 1.14).
  public var supportsAutoAddMaxHops: Bool {
    firmwareVersion >= Self.autoAddMaxHopsMinimumFirmwareVersion
      || firmwareVersionString.isAtLeast(major: 1, minor: 14)
  }

  /// Whether the trace command honors a per-trace hash size in its flags byte,
  /// letting a trace use a hash size different from `pathHashMode`. Added in
  /// firmware v1.11.0; FIRMWARE_VER_CODE stayed 8 from v1.10.0 through v1.12.0,
  /// so the version string disambiguates the v1.11/v1.12 window while
  /// firmwareVersion >= 9 (v1.13+) still holds if a fork rewrites the string.
  public var supportsTraceHashSizeOverride: Bool {
    firmwareVersion >= 9 || firmwareVersionString.isAtLeast(major: 1, minor: 11)
  }

  /// Whether this device supports client repeat mode (firmware v9+)
  public var supportsClientRepeat: Bool {
    firmwareVersion >= 9
  }

  /// Whether this device supports path hash mode configuration (firmware v10+)
  public var supportsPathHashMode: Bool {
    firmwareVersion >= 10
  }

  /// Whether this device supports the persisted default flood scope (firmware v11+).
  public var supportsDefaultFloodScope: Bool {
    firmwareVersion >= 11
  }

  /// Whether this device supports forcing un-scoped flood broadcasts that override
  /// the persisted default flood scope (firmware v12+).
  public var supportsUnscopedFloodSend: Bool {
    firmwareVersion >= 12
  }

  /// Whether the radio honors an anonymous request to a non-contact public key,
  /// auto-adding a temporary zero-hop entry so the app can query a nearby repeater
  /// (e.g. for region discovery) without first adding it. Added with
  /// FIRMWARE_VER_CODE 13; the version string covers a fork that leaves it unbumped.
  public var supportsAdHocRepeaterRequest: Bool {
    firmwareVersion >= 13 || firmwareVersionString.isAtLeast(major: 1, minor: 16)
  }

  /// Whether the paired radio accepts `CMD_RUN_CLI_COMMAND` (66). Firmware v14+ (v1.18.0).
  public var supportsRadioCLI: Bool {
    firmwareVersion >= 14
  }

  /// Fractional `tz.offset` landed in v1.19.0 while `FIRMWARE_VER_CODE` stayed 14; code 15+ covers forks that rewrite the string.
  public var supportsFractionalTimezoneOffset: Bool {
    supportsRadioCLI && (
      firmwareVersion >= Self.fractionalTimezoneMinimumFirmwareVersion
        || firmwareVersionString.isAtLeast(
          major: Self.fractionalTimezoneMinimumMajor,
          minor: Self.fractionalTimezoneMinimumMinor
        )
    )
  }

  /// Advertisement location policy interpreted from raw value.
  public var advertLocationPolicyMode: AdvertLocationPolicy {
    AdvertLocationPolicy(rawValue: advertLocationPolicy) ?? .none
  }

  /// Telemetry modes constructed from raw base/location/environment values.
  public var telemetryModes: TelemetryModes {
    TelemetryModes(base: telemetryModeBase, location: telemetryModeLoc, environment: telemetryModeEnv)
  }

  /// Whether location is shared publicly in advertisements.
  public var sharesLocationPublicly: Bool {
    advertLocationPolicy > 0
  }

  /// Whether pre-repeat radio settings are saved for restoration.
  public var hasPreRepeatSettings: Bool {
    preRepeatFrequency != nil && preRepeatBandwidth != nil &&
      preRepeatSpreadingFactor != nil && preRepeatCodingRate != nil
  }

  public init(
    id: UUID,
    radioID: UUID = UUID(),
    publicKey: Data,
    nodeName: String,
    firmwareVersion: UInt8,
    firmwareVersionString: String,
    manufacturerName: String,
    buildDate: String,
    maxContacts: UInt16,
    maxChannels: UInt8,
    frequency: UInt32,
    bandwidth: UInt32,
    spreadingFactor: UInt8,
    codingRate: UInt8,
    txPower: Int8,
    maxTxPower: Int8,
    latitude: Double,
    longitude: Double,
    blePin: UInt32,
    clientRepeat: Bool = false,
    pathHashMode: UInt8 = 0,
    defaultFloodScopeName: String? = nil,
    preRepeatFrequency: UInt32? = nil,
    preRepeatBandwidth: UInt32? = nil,
    preRepeatSpreadingFactor: UInt8? = nil,
    preRepeatCodingRate: UInt8? = nil,
    manualAddContacts: Bool,
    autoAddConfig: UInt8 = 0,
    autoAddMaxHops: UInt8 = 0,
    multiAcks: UInt8,
    telemetryModeBase: UInt8,
    telemetryModeLoc: UInt8,
    telemetryModeEnv: UInt8,
    advertLocationPolicy: UInt8,
    lastConnected: Date,
    lastContactSync: UInt32,
    isActive: Bool,
    ocvPreset: String?,
    customOCVArrayString: String?,
    connectionMethods: [ConnectionMethod] = [],
    knownRegions: [String] = [],
    appliedRadioPresetID: String? = nil
  ) {
    self.id = id
    self.radioID = radioID
    self.publicKey = publicKey
    self.nodeName = nodeName
    self.firmwareVersion = firmwareVersion
    self.firmwareVersionString = firmwareVersionString
    self.manufacturerName = manufacturerName
    self.buildDate = buildDate
    self.maxContacts = maxContacts
    self.maxChannels = maxChannels
    self.frequency = frequency
    self.bandwidth = bandwidth
    self.spreadingFactor = spreadingFactor
    self.codingRate = codingRate
    self.txPower = txPower
    self.maxTxPower = maxTxPower
    self.latitude = latitude
    self.longitude = longitude
    self.blePin = blePin
    self.clientRepeat = clientRepeat
    self.pathHashMode = pathHashMode
    self.defaultFloodScopeName = defaultFloodScopeName
    self.preRepeatFrequency = preRepeatFrequency
    self.preRepeatBandwidth = preRepeatBandwidth
    self.preRepeatSpreadingFactor = preRepeatSpreadingFactor
    self.preRepeatCodingRate = preRepeatCodingRate
    self.manualAddContacts = manualAddContacts
    self.autoAddConfig = autoAddConfig
    self.autoAddMaxHops = autoAddMaxHops
    self.multiAcks = multiAcks
    self.telemetryModeBase = telemetryModeBase
    self.telemetryModeLoc = telemetryModeLoc
    self.telemetryModeEnv = telemetryModeEnv
    self.advertLocationPolicy = advertLocationPolicy
    self.lastConnected = lastConnected
    self.lastContactSync = lastContactSync
    self.isActive = isActive
    self.ocvPreset = ocvPreset
    self.customOCVArrayString = customOCVArrayString
    self.connectionMethods = connectionMethods
    self.knownRegions = knownRegions
    self.appliedRadioPresetID = appliedRadioPresetID
  }

  private enum CodingKeys: String, CodingKey {
    case id, radioID, publicKey, nodeName
    case firmwareVersion, firmwareVersionString, manufacturerName, buildDate
    case maxContacts, maxChannels, frequency, bandwidth, spreadingFactor, codingRate
    case txPower, maxTxPower, latitude, longitude, blePin
    case clientRepeat, pathHashMode, defaultFloodScopeName
    case preRepeatFrequency, preRepeatBandwidth, preRepeatSpreadingFactor, preRepeatCodingRate
    case manualAddContacts, autoAddConfig, autoAddMaxHops
    case multiAcks, telemetryModeBase, telemetryModeLoc, telemetryModeEnv, advertLocationPolicy
    case lastConnected, lastContactSync, isActive
    case ocvPreset, appliedRadioPresetID, customOCVArrayString
    case connectionMethods, knownRegions
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    id = try container.decode(UUID.self, forKey: .id)
    radioID = try container.decode(UUID.self, forKey: .radioID)
    publicKey = try container.decode(Data.self, forKey: .publicKey)
    nodeName = try container.decode(String.self, forKey: .nodeName)
    firmwareVersion = try container.decode(UInt8.self, forKey: .firmwareVersion)
    firmwareVersionString = try container.decode(String.self, forKey: .firmwareVersionString)
    manufacturerName = try container.decode(String.self, forKey: .manufacturerName)
    buildDate = try container.decode(String.self, forKey: .buildDate)
    maxContacts = try container.decode(UInt16.self, forKey: .maxContacts)
    maxChannels = try container.decode(UInt8.self, forKey: .maxChannels)
    frequency = try container.decode(UInt32.self, forKey: .frequency)
    bandwidth = try container.decode(UInt32.self, forKey: .bandwidth)
    spreadingFactor = try container.decode(UInt8.self, forKey: .spreadingFactor)
    codingRate = try container.decode(UInt8.self, forKey: .codingRate)
    txPower = try container.decode(Int8.self, forKey: .txPower)
    maxTxPower = try container.decode(Int8.self, forKey: .maxTxPower)
    latitude = try container.decode(Double.self, forKey: .latitude)
    longitude = try container.decode(Double.self, forKey: .longitude)
    blePin = try container.decode(UInt32.self, forKey: .blePin)
    clientRepeat = try container.decodeIfPresent(Bool.self, forKey: .clientRepeat) ?? Defaults.clientRepeat
    pathHashMode = try container.decodeIfPresent(UInt8.self, forKey: .pathHashMode) ?? Defaults.pathHashMode
    defaultFloodScopeName = try container.decodeIfPresent(String.self, forKey: .defaultFloodScopeName)
    preRepeatFrequency = try container.decodeIfPresent(UInt32.self, forKey: .preRepeatFrequency)
    preRepeatBandwidth = try container.decodeIfPresent(UInt32.self, forKey: .preRepeatBandwidth)
    preRepeatSpreadingFactor = try container.decodeIfPresent(UInt8.self, forKey: .preRepeatSpreadingFactor)
    preRepeatCodingRate = try container.decodeIfPresent(UInt8.self, forKey: .preRepeatCodingRate)
    manualAddContacts = try container.decode(Bool.self, forKey: .manualAddContacts)
    autoAddConfig = try container.decodeIfPresent(UInt8.self, forKey: .autoAddConfig) ?? Defaults.autoAddConfig
    autoAddMaxHops = try container.decodeIfPresent(UInt8.self, forKey: .autoAddMaxHops) ?? Defaults.autoAddMaxHops
    multiAcks = try container.decode(UInt8.self, forKey: .multiAcks)
    telemetryModeBase = try container.decode(UInt8.self, forKey: .telemetryModeBase)
    telemetryModeLoc = try container.decode(UInt8.self, forKey: .telemetryModeLoc)
    telemetryModeEnv = try container.decode(UInt8.self, forKey: .telemetryModeEnv)
    advertLocationPolicy = try container.decode(UInt8.self, forKey: .advertLocationPolicy)
    lastConnected = try container.decode(Date.self, forKey: .lastConnected)
    lastContactSync = try container.decode(UInt32.self, forKey: .lastContactSync)
    isActive = try container.decode(Bool.self, forKey: .isActive)
    ocvPreset = try container.decodeIfPresent(String.self, forKey: .ocvPreset)
    appliedRadioPresetID = try container.decodeIfPresent(String.self, forKey: .appliedRadioPresetID)
    customOCVArrayString = try container.decodeIfPresent(String.self, forKey: .customOCVArrayString)
    connectionMethods = try container.decodeIfPresent([ConnectionMethod].self, forKey: .connectionMethods) ?? []
    knownRegions = try container.decodeIfPresent([String].self, forKey: .knownRegions) ?? []
  }

  /// The 6-byte public key prefix used for identifying messages
  public var publicKeyPrefix: Data {
    publicKey.prefix(6)
  }

  /// Returns a new DeviceDTO with the given mutations applied.
  public func copy(_ mutations: (inout DeviceDTO) -> Void) -> DeviceDTO {
    var copy = self
    mutations(&copy)
    return copy
  }

  /// The active OCV array for this device (preset or custom)
  public var activeOCVArray: [Int] {
    // If custom preset with valid custom string, parse it
    if ocvPreset == OCVPreset.custom.rawValue, let customString = customOCVArrayString {
      let parsed = customString.split(separator: ",")
        .compactMap { Int($0.trimmingCharacters(in: .whitespaces)) }
      if parsed.count == 11 {
        return parsed
      }
    }

    // Use preset if set
    if let presetName = ocvPreset, let preset = OCVPreset(rawValue: presetName) {
      return preset.ocvArray
    }

    // Default to Li-Ion
    return OCVPreset.liIon.ocvArray
  }

  /// Copies one refresh onto this device. Device ID, Radio ID, and local metadata stay.
  public func applyingRefresh(_ mapped: DeviceDTO) -> DeviceDTO {
    copy {
      $0.publicKey = mapped.publicKey
      $0.nodeName = mapped.nodeName
      $0.latitude = mapped.latitude
      $0.longitude = mapped.longitude
      $0.frequency = mapped.frequency
      $0.bandwidth = mapped.bandwidth
      $0.spreadingFactor = mapped.spreadingFactor
      $0.codingRate = mapped.codingRate
      $0.txPower = mapped.txPower
      $0.manualAddContacts = mapped.manualAddContacts
      $0.multiAcks = mapped.multiAcks
      $0.telemetryModeBase = mapped.telemetryModeBase
      $0.telemetryModeLoc = mapped.telemetryModeLoc
      $0.telemetryModeEnv = mapped.telemetryModeEnv
      $0.advertLocationPolicy = mapped.advertLocationPolicy
      $0.appliedRadioPresetID = mapped.appliedRadioPresetID
    }
  }

  /// Returns a new DeviceDTO with settings updated from SelfInfo.
  /// Used after device settings are changed via SettingsService.
  public func updating(from selfInfo: SelfInfo) -> DeviceDTO {
    copy {
      $0.publicKey = selfInfo.publicKey
      $0.nodeName = selfInfo.name
      $0.frequency = UInt32(selfInfo.radioFrequency * 1000)
      $0.bandwidth = UInt32(selfInfo.radioBandwidth * 1000)
      $0.spreadingFactor = selfInfo.radioSpreadingFactor
      $0.codingRate = selfInfo.radioCodingRate
      $0.txPower = selfInfo.txPower
      $0.latitude = selfInfo.latitude
      $0.longitude = selfInfo.longitude
      $0.manualAddContacts = selfInfo.manualAddContacts
      $0.multiAcks = selfInfo.multiAcks
      $0.telemetryModeBase = selfInfo.telemetryModeBase
      $0.telemetryModeLoc = selfInfo.telemetryModeLocation
      $0.telemetryModeEnv = selfInfo.telemetryModeEnvironment
      $0.advertLocationPolicy = selfInfo.advertisementLocationPolicy
    }
  }

  /// Returns a new DeviceDTO with current radio settings saved as pre-repeat settings.
  public func savingPreRepeatSettings() -> DeviceDTO {
    copy {
      $0.preRepeatFrequency = frequency
      $0.preRepeatBandwidth = bandwidth
      $0.preRepeatSpreadingFactor = spreadingFactor
      $0.preRepeatCodingRate = codingRate
    }
  }

  /// Returns a new DeviceDTO with pre-repeat settings cleared.
  public func clearingPreRepeatSettings() -> DeviceDTO {
    copy {
      $0.preRepeatFrequency = nil
      $0.preRepeatBandwidth = nil
      $0.preRepeatSpreadingFactor = nil
      $0.preRepeatCodingRate = nil
    }
  }
}

// MARK: - Shared Defaults

public extension DeviceDTO {
  /// Radio and location defaults used by `Device.init`.
  enum Defaults {
    public static let frequency: UInt32 = 915_000
    public static let bandwidth: UInt32 = 250_000
    public static let spreadingFactor: UInt8 = 10
    public static let codingRate: UInt8 = 5
    public static let txPower: Int8 = 20
    public static let maxTxPower: Int8 = 20
    public static let latitude: Double = 0
    public static let longitude: Double = 0
    public static let blePin: UInt32 = 0
    public static let clientRepeat: Bool = false
    public static let pathHashMode: UInt8 = 0
    public static let defaultFloodScopeName: String? = nil
    public static let preRepeatFrequency: UInt32? = nil
    public static let preRepeatBandwidth: UInt32? = nil
    public static let preRepeatSpreadingFactor: UInt8? = nil
    public static let preRepeatCodingRate: UInt8? = nil
    public static let manualAddContacts: Bool = false
    public static let autoAddConfig: UInt8 = 0
    public static let autoAddMaxHops: UInt8 = 0
    public static let multiAcks: UInt8 = 2
    public static let telemetryModeBase: UInt8 = 2
    public static let telemetryModeLoc: UInt8 = 0
    public static let telemetryModeEnv: UInt8 = 0
    public static let advertLocationPolicy: UInt8 = 0
  }
}

// MARK: - Version String Comparison

public extension String {
  /// True when the first major.minor pair is at least the required version.
  /// Accepts "v1.12.0", "1.12", and CLI banners like "MeshCore v1.15.0 (2025-04-18)".
  func isAtLeast(major requiredMajor: Int, minor requiredMinor: Int) -> Bool {
    guard let (major, minor) = firstMajorMinorVersion else { return false }
    if major > requiredMajor { return true }
    if major < requiredMajor { return false }
    return minor >= requiredMinor
  }

  private var firstMajorMinorVersion: (Int, Int)? {
    for token in split(whereSeparator: { !$0.isNumber && $0 != "." }) {
      let parts = token.split(separator: ".")
      if parts.count >= 2, let major = Int(parts[0]), let minor = Int(parts[1]) {
        return (major, minor)
      }
    }
    return nil
  }
}
