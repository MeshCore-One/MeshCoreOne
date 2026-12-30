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

  public var wireName: String {
    switch self {
    case .digitalInput: "digitalInput"
    case .digitalOutput: "digitalOutput"
    case .analogInput: "analogInput"
    case .analogOutput: "analogOutput"
    case .genericSensor: "genericSensor"
    case .illuminance: "illuminance"
    case .presence: "presence"
    case .temperature: "temperature"
    case .humidity: "humidity"
    case .accelerometer: "accelerometer"
    case .barometer: "barometer"
    case .voltage: "voltage"
    case .current: "current"
    case .frequency: "frequency"
    case .percentage: "percentage"
    case .altitude: "altitude"
    case .load: "load"
    case .concentration: "concentration"
    case .power: "power"
    case .distance: "distance"
    case .energy: "energy"
    case .direction: "direction"
    case .unixTime: "unixTime"
    case .gyrometer: "gyrometer"
    case .colour: "colour"
    case .gps: "gps"
    case .switchValue: "switchValue"
    }
  }

  public init?(name: String) {
    guard let match = Self.allCases.first(where: { $0.name == name }) else { return nil }
    self = match
  }

  public init?(wireName: String) {
    guard let match = Self.allCases.first(where: { $0.wireName == wireName }) else { return nil }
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
