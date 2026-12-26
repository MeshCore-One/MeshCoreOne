import Foundation

public enum LPPSensorType: UInt8, Sendable, CaseIterable {
  case digitalInput = 0
  case digitalOutput = 1
  case analogInput = 2
  case analogOutput = 3
  case genericSensor = 100
  case illuminance = 101
  case presence = 102
  case temperature = 103
  case humidity = 104
  case accelerometer = 113
  case barometer = 115
  case voltage = 116
  case current = 117
  case frequency = 118
  case percentage = 120
  case altitude = 121
  case load = 122
  case concentration = 125
  case power = 128
  case distance = 130
  case energy = 131
  case direction = 132
  case unixTime = 133
  case gyrometer = 134
  case colour = 135
  case gps = 136
  case switchValue = 142

  public var dataSize: Int {
    switch self {
    case .digitalInput, .digitalOutput, .presence, .humidity, .percentage, .switchValue:
      1
    case .analogInput, .analogOutput, .illuminance, .temperature, .barometer,
         .voltage, .current, .altitude, .concentration, .power, .direction:
      2
    case .colour, .load:
      3
    case .genericSensor, .frequency, .distance, .energy, .unixTime:
      4
    case .accelerometer, .gyrometer:
      6
    case .gps:
      9
    }
  }

  public var name: String {
    switch self {
    case .digitalInput: "Digital Input"
    case .digitalOutput: "Digital Output"
    case .analogInput: "Analog Input"
    case .analogOutput: "Analog Output"
    case .genericSensor: "Sensor"
    case .illuminance: "Illuminance"
    case .presence: "Presence"
    case .temperature: "Temperature"
    case .humidity: "Humidity"
    case .accelerometer: "Accelerometer"
    case .barometer: "Pressure"
    case .voltage: "Voltage"
    case .current: "Current"
    case .frequency: "Frequency"
    case .percentage: "Percentage"
    case .altitude: "Altitude"
    case .load: "Load"
    case .concentration: "Concentration"
    case .power: "Power"
    case .distance: "Distance"
    case .energy: "Energy"
    case .direction: "Direction"
    case .unixTime: "Time"
    case .gyrometer: "Gyrometer"
    case .colour: "Colour"
    case .gps: "GPS"
    case .switchValue: "Switch"
    }
  }

  public var unit: String {
    switch self {
    case .voltage: "V"
    case .temperature: "\u{00B0}C"
    case .humidity, .percentage: "%"
    case .barometer: "hPa"
    case .illuminance: "lux"
    case .current: "A"
    case .power: "W"
    case .frequency: "Hz"
    case .altitude, .distance: "m"
    case .energy: "kWh"
    case .direction: "\u{00B0}"
    case .load: "kg"
    case .concentration: "ppm"
    default: ""
    }
  }

  public init?(name: String) {
    guard let match = Self.allCases.first(where: { $0.name == name }) else { return nil }
    self = match
  }
}

public enum LPPValue: Sendable, Equatable, Hashable {
  case digital(Bool)
  case integer(Int)
  case float(Double)
  case vector3(x: Double, y: Double, z: Double)
  case gps(latitude: Double, longitude: Double, altitude: Double)
  case rgb(red: UInt8, green: UInt8, blue: UInt8)
  case timestamp(Date)
}

public struct LPPDataPoint: Sendable, Equatable, Hashable {
  public let channel: UInt8
  public let type: LPPSensorType
  public let value: LPPValue

  public init(channel: UInt8, type: LPPSensorType, value: LPPValue) {
    self.channel = channel
    self.type = type
    self.value = value
  }
}

public enum LPPDecoder {
  private static let polylineTypeCode: UInt8 = 240
  private static let polylineMinSize = 8

  public static func decode(_ data: Data) -> [LPPDataPoint] {
    var result: [LPPDataPoint] = []
    let base = data.startIndex
    var offset = 0

    while offset < data.count {
      guard offset + 2 <= data.count else { break }

      let channel = data[base + offset]
      if channel == 0 { break }
      let typeCode = data[base + offset + 1]
      offset += 2

      if typeCode == Self.polylineTypeCode {
        guard offset < data.count else { break }
        let polylineSize = Int(data[base + offset])
        guard polylineSize >= Self.polylineMinSize, offset + polylineSize <= data.count else { break }
        offset += polylineSize
        continue
      }

      guard let sensorType = LPPSensorType(rawValue: typeCode) else { break }
      guard offset + sensorType.dataSize <= data.count else { break }

      let valueStart = base + offset
      let valueData = Data(data[valueStart..<(valueStart + sensorType.dataSize)])
      offset += sensorType.dataSize

      if let value = decodeValue(type: sensorType, data: valueData) {
        result.append(LPPDataPoint(channel: channel, type: sensorType, value: value))
      }
    }

    return result
  }

  private static func decodeValue(type: LPPSensorType, data: Data) -> LPPValue? {
    switch type {
    case .digitalInput, .digitalOutput, .presence, .switchValue:
      return .digital(data[0] != 0)
    case .percentage:
      return .integer(Int(data[0]))
    case .humidity:
      return .float(Double(data[0]) * 0.5)
    case .temperature:
      return .float(Double(readInt16BE(data)) / 10.0)
    case .barometer:
      return .float(Double(readUInt16BE(data)) / 10.0)
    case .voltage:
      return .float(Double(readUInt16BE(data)) / 100.0)
    case .current:
      return .float(Double(readInt16BE(data)) / 1000.0)
    case .illuminance, .concentration, .power, .direction:
      return .integer(Int(readUInt16BE(data)))
    case .altitude:
      return .float(Double(readInt16BE(data)))
    case .load:
      return .float(Double(readInt24BE(data, offset: 0)) / 1000.0)
    case .analogInput, .analogOutput:
      return .float(Double(readInt16BE(data)) / 100.0)
    case .genericSensor, .frequency:
      return .integer(Int(readUInt32BE(data)))
    case .distance, .energy:
      return .float(Double(readUInt32BE(data)) / 1000.0)
    case .unixTime:
      return .timestamp(Date(timeIntervalSince1970: TimeInterval(readUInt32BE(data))))
    case .accelerometer:
      let x = readInt16BE(data, offset: 0)
      let y = readInt16BE(data, offset: 2)
      let z = readInt16BE(data, offset: 4)
      return .vector3(x: Double(x) / 1000.0, y: Double(y) / 1000.0, z: Double(z) / 1000.0)
    case .gyrometer:
      let x = readInt16BE(data, offset: 0)
      let y = readInt16BE(data, offset: 2)
      let z = readInt16BE(data, offset: 4)
      return .vector3(x: Double(x) / 100.0, y: Double(y) / 100.0, z: Double(z) / 100.0)
    case .colour:
      return .rgb(red: data[0], green: data[1], blue: data[2])
    case .gps:
      let lat = readInt24BE(data, offset: 0)
      let lon = readInt24BE(data, offset: 3)
      let alt = readInt24BE(data, offset: 6)
      return .gps(
        latitude: Double(lat) / 10000.0,
        longitude: Double(lon) / 10000.0,
        altitude: Double(alt) / 100.0
      )
    }
  }

  private static func readInt16BE(_ data: Data, offset: Int = 0) -> Int16 {
    guard offset + 2 <= data.count else { return 0 }
    return Int16(data[offset]) << 8 | Int16(data[offset + 1])
  }

  private static func readUInt16BE(_ data: Data, offset: Int = 0) -> UInt16 {
    guard offset + 2 <= data.count else { return 0 }
    return UInt16(data[offset]) << 8 | UInt16(data[offset + 1])
  }

  private static func readUInt32BE(_ data: Data, offset: Int = 0) -> UInt32 {
    guard offset + 4 <= data.count else { return 0 }
    return UInt32(data[offset]) << 24
      | UInt32(data[offset + 1]) << 16
      | UInt32(data[offset + 2]) << 8
      | UInt32(data[offset + 3])
  }

  private static func readInt24BE(_ data: Data, offset: Int) -> Int32 {
    guard offset + 3 <= data.count else { return 0 }
    var value = Int32(data[offset]) << 16
      | Int32(data[offset + 1]) << 8
      | Int32(data[offset + 2])
    if value & 0x800000 != 0 {
      value |= Int32(bitPattern: 0xFF00_0000)
    }
    return value
  }
}
