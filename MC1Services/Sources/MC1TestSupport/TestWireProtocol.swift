import Foundation
import MC1Services

public enum CommandCode: UInt8, Sendable {
  case appStart = 0x01
  case sendMessage = 0x02
  case sendChannelMessage = 0x03
  case getContacts = 0x04
  case getTime = 0x05
  case setTime = 0x06
  case sendAdvertisement = 0x07
  case setName = 0x08
  case updateContact = 0x09
  case getMessage = 0x0A
  case setRadio = 0x0B
  case setTxPower = 0x0C
  case resetPath = 0x0D
  case setCoordinates = 0x0E
  case removeContact = 0x0F
  case shareContact = 0x10
  case exportContact = 0x11
  case importContact = 0x12
  case reboot = 0x13
  case getBattery = 0x14
  case setTuning = 0x15
  case deviceQuery = 0x16
  case exportPrivateKey = 0x17
  case importPrivateKey = 0x18
  case sendRawData = 0x19
  case sendLogin = 0x1A
  case sendStatusRequest = 0x1B
  case hasConnection = 0x1C
  case sendLogout = 0x1D
  case getContactByKey = 0x1E
  case getChannel = 0x1F
  case setChannel = 0x20
  case signStart = 0x21
  case signData = 0x22
  case signFinish = 0x23
  case sendTrace = 0x24
  case setDevicePin = 0x25
  case setOtherParams = 0x26
  case getSelfTelemetry = 0x27
  case getCustomVars = 0x28
  case setCustomVar = 0x29
  case getAdvertPath = 0x2A
  case getTuningParams = 0x2B
  case binaryRequest = 0x32
  case factoryReset = 0x33
  case pathDiscovery = 0x34
  case setFloodScope = 0x36
  case sendControlData = 0x37
  case getStats = 0x38
  case sendAnonReq = 0x39
  case setAutoAddConfig = 0x3A
  case getAutoAddConfig = 0x3B
  case getRepeatFreq = 0x3C
  case setPathHashMode = 0x3D
  case sendChannelData = 0x3E
  case setDefaultFloodScope = 0x3F
  case getDefaultFloodScope = 0x40
  case sendRawPacket = 0x41
  case runCliCommand = 0x42
}

public enum ResponseCode: UInt8, Sendable {
  case ok = 0x00
  case error = 0x01
  case contactStart = 0x02
  case contact = 0x03
  case contactEnd = 0x04
  case selfInfo = 0x05
  case messageSent = 0x06
  case contactMessageReceived = 0x07
  case channelMessageReceived = 0x08
  case currentTime = 0x09
  case noMoreMessages = 0x0A
  case contactURI = 0x0B
  case battery = 0x0C
  case deviceInfo = 0x0D
  case privateKey = 0x0E
  case disabled = 0x0F
  case contactMessageReceivedV3 = 0x10
  case channelMessageReceivedV3 = 0x11
  case channelInfo = 0x12
  case signStart = 0x13
  case signature = 0x14
  case customVars = 0x15
  case advertPath = 0x16
  case tuningParams = 0x17
  case stats = 0x18
  case autoAddConfig = 0x19
  case allowedRepeatFreq = 0x1A
  case channelDataReceived = 0x1B
  case defaultFloodScope = 0x1C
  case cliReply = 0x1D
  case advertisement = 0x80
  case pathUpdate = 0x81
  case ack = 0x82
  case messagesWaiting = 0x83
  case rawData = 0x84
  case loginSuccess = 0x85
  case loginFailed = 0x86
  case statusResponse = 0x87
  case logData = 0x88
  case traceData = 0x89
  case newAdvertisement = 0x8A
  case telemetryResponse = 0x8B
  case binaryResponse = 0x8C
  case pathDiscoveryResponse = 0x8D
  case controlData = 0x8E
  case contactDeleted = 0x8F
  case contactsFull = 0x90
}

public enum StatsType: UInt8, Sendable {
  case core = 0x00
  case radio = 0x01
  case packets = 0x02
}

public struct ChannelInfo: Sendable, Equatable {
  public let index: UInt8
  public let name: String
  public let secret: Data

  public init(index: UInt8, name: String, secret: Data) {
    self.index = index
    self.name = name
    self.secret = secret
  }
}

public struct SessionConfiguration: Sendable {
  public let contactStreamInactivityTimeout: TimeInterval = 15.0
  public let contactStreamHardTimeout: TimeInterval = 180.0
  public let channelPipelineIdleTimeout: TimeInterval = 1.5
  public let channelPipelineHardTimeout: TimeInterval = 30.0
  public let channelPipelinePostDrainGrace: TimeInterval = 0.05

  public init() {}

  public static let `default` = SessionConfiguration()
}

public struct LPPEncoder: Sendable {
  private var buffer = Data()

  public init() {}

  public func encode() -> Data {
    buffer
  }

  public mutating func addTemperature(channel: UInt8, celsius: Double) {
    let raw = Int16(celsius * 10)
    buffer.append(channel)
    buffer.append(LPPSensorType.temperature.rawValue)
    buffer.append(UInt8((raw >> 8) & 0xFF))
    buffer.append(UInt8(raw & 0xFF))
  }
}

public enum PacketBuilder: Sendable {
  public static let floodPathSentinel = ProtocolLimits.floodPathSentinel
  public static let powerOffCommand = ProtocolLimits.powerOffCommand
  public static let runCliCommandMaxUTF8Bytes = ProtocolLimits.maxFrameSize - 1

  private static let coordinateScale: Double = 1_000_000
  private static let radioScale: Double = 1000
  private static let channelNameFieldBytes = 32
  private static let channelMaxNameBytes = 31

  public static func scaledCoordinate(_ degrees: Double, in range: ClosedRange<Double>) -> Int32 {
    let clamped = degrees.isFinite ? min(max(degrees, range.lowerBound), range.upperBound) : 0
    return Int32(clamped * coordinateScale)
  }

  private static func scaledRadioValue(_ value: Double, in range: ClosedRange<UInt32>) -> UInt32 {
    guard value.isFinite else { return range.lowerBound }
    let scaled = (value * radioScale).rounded()
    return UInt32(min(max(scaled, Double(range.lowerBound)), Double(range.upperBound)))
  }

  public static func setName(_ name: String) -> Data {
    var data = Data([CommandCode.setName.rawValue])
    data.append(Data(name.utf8Prefix(maxBytes: ProtocolLimits.maxUsableNameBytes).utf8))
    return data
  }

  public static func setCoordinates(latitude: Double, longitude: Double) -> Data {
    var data = Data([CommandCode.setCoordinates.rawValue])
    let lat = scaledCoordinate(latitude, in: ProtocolLimits.latitudeRange)
    let lon = scaledCoordinate(longitude, in: ProtocolLimits.longitudeRange)
    data.append(contentsOf: withUnsafeBytes(of: lat.littleEndian) { Array($0) })
    data.append(contentsOf: withUnsafeBytes(of: lon.littleEndian) { Array($0) })
    data.append(contentsOf: [0, 0, 0, 0])
    return data
  }

  public static func setTxPower(_ power: Int8) -> Data {
    Data([CommandCode.setTxPower.rawValue, UInt8(bitPattern: power)])
  }

  public static func setRadio(
    frequency: Double,
    bandwidth: Double,
    spreadingFactor: UInt8,
    codingRate: UInt8,
    clientRepeat: Bool? = nil
  ) -> Data {
    var data = Data([CommandCode.setRadio.rawValue])
    let freq = scaledRadioValue(frequency, in: ProtocolLimits.frequencyRangeKHz)
    let bw = scaledRadioValue(bandwidth, in: ProtocolLimits.bandwidthRangeHz)
    data.append(contentsOf: withUnsafeBytes(of: freq.littleEndian) { Array($0) })
    data.append(contentsOf: withUnsafeBytes(of: bw.littleEndian) { Array($0) })
    data.append(spreadingFactor)
    data.append(codingRate)
    if let clientRepeat {
      data.append(clientRepeat ? 1 : 0)
    }
    return data
  }

  public static func setChannel(index: UInt8, name: String, secret: Data) -> Data {
    var data = Data([CommandCode.setChannel.rawValue, index])
    data.append(name.utf8Prefix(maxBytes: channelMaxNameBytes).utf8PaddedOrTruncated(to: channelNameFieldBytes))
    data.append(secret.prefix(ProtocolLimits.channelSecretSize))
    return data
  }

  public static func getStatsRadio() -> Data {
    Data([CommandCode.getStats.rawValue, StatsType.radio.rawValue])
  }

  public static func setOtherParams(
    manualAddContacts: Bool,
    telemetryModeEnvironment: UInt8,
    telemetryModeLocation: UInt8,
    telemetryModeBase: UInt8,
    advertisementLocationPolicy: UInt8,
    multiAcks: UInt8? = nil
  ) -> Data {
    var data = Data([CommandCode.setOtherParams.rawValue])
    data.append(manualAddContacts ? 1 : 0)
    let telemetryMode = ((telemetryModeEnvironment & 0b11) << 4)
      | ((telemetryModeLocation & 0b11) << 2)
      | (telemetryModeBase & 0b11)
    data.append(telemetryMode)
    data.append(advertisementLocationPolicy)
    if let multiAcks {
      data.append(multiAcks)
    }
    return data
  }

  public static func updateContact(_ contact: MeshContact) -> Data {
    var data = Data([CommandCode.updateContact.rawValue])
    let key = contact.publicKey.prefix(ProtocolLimits.publicKeySize)
    data.append(key + Data(repeating: 0, count: ProtocolLimits.publicKeySize - key.count))
    data.append(contact.typeRawValue)
    data.append(contact.flags.rawValue)
    data.append(contact.outPathLength)
    let path = contact.outPath.prefix(ProtocolLimits.maxPathSize)
    data.append(path + Data(repeating: 0, count: ProtocolLimits.maxPathSize - path.count))
    let nameBytes = Data(contact.advertisedName.utf8.prefix(ProtocolLimits.maxNameLength))
    data.append(nameBytes + Data(repeating: 0, count: ProtocolLimits.maxNameLength - nameBytes.count))
    var lastAdv = UInt32(clamping: Int64(contact.lastAdvertisement.timeIntervalSince1970)).littleEndian
    withUnsafeBytes(of: &lastAdv) { data.append(contentsOf: $0) }
    var lat = Int32((contact.latitude * 1_000_000).rounded()).littleEndian
    withUnsafeBytes(of: &lat) { data.append(contentsOf: $0) }
    var lon = Int32((contact.longitude * 1_000_000).rounded()).littleEndian
    withUnsafeBytes(of: &lon) { data.append(contentsOf: $0) }
    return data
  }
}

public struct MeshContact: Sendable, Identifiable, Equatable {
  public let id: String
  public let publicKey: Data
  public let type: ContactType
  public let typeRawValue: UInt8
  public let flags: ContactFlags
  public let outPathLength: UInt8
  public let outPath: Data
  public let advertisedName: String
  public let lastAdvertisement: Date
  public let latitude: Double
  public let longitude: Double
  public let lastModified: Date

  public init(
    id: String,
    publicKey: Data,
    type: ContactType,
    typeRawValue: UInt8? = nil,
    flags: ContactFlags,
    outPathLength: UInt8,
    outPath: Data,
    advertisedName: String,
    lastAdvertisement: Date,
    latitude: Double,
    longitude: Double,
    lastModified: Date
  ) {
    self.id = id
    self.publicKey = publicKey
    self.type = type
    self.typeRawValue = typeRawValue ?? type.rawValue
    self.flags = flags
    self.outPathLength = outPathLength
    self.outPath = outPath
    self.advertisedName = advertisedName
    self.lastAdvertisement = lastAdvertisement
    self.latitude = latitude
    self.longitude = longitude
    self.lastModified = lastModified
  }
}
