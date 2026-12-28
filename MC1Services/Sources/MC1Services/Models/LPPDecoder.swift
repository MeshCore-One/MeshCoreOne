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
