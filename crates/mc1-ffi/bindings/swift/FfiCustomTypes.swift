import Foundation

public enum FfiCustomTypeError: Error, Equatable, Sendable, LocalizedError {
  case invalidByteLength(typeName: String, expected: Int, actual: Int)

  public var errorDescription: String? {
    switch self {
    case let .invalidByteLength(typeName, expected, actual):
      "\(typeName) must be \(expected) bytes, got \(actual)"
    }
  }
}

private func uuidFromData(_ data: Data, typeName: String) throws -> UUID {
  guard data.count == 16 else {
    throw FfiCustomTypeError.invalidByteLength(typeName: typeName, expected: 16, actual: data.count)
  }
  let b = Array(data)
  return UUID(uuid: (
    b[0], b[1], b[2], b[3],
    b[4], b[5], b[6], b[7],
    b[8], b[9], b[10], b[11],
    b[12], b[13], b[14], b[15]
  ))
}

private func dataFromUuid(_ uuid: UUID) -> Data {
  withUnsafeBytes(of: uuid.uuid) { Data($0) }
}

private func copyExactData(_ data: Data, expected: Int, typeName: String) throws -> Data {
  guard data.count == expected else {
    throw FfiCustomTypeError.invalidByteLength(typeName: typeName, expected: expected, actual: data.count)
  }
  return Data(data)
}

private func hexLower(_ data: Data) -> String {
  data.map { String(format: "%02x", $0) }.joined()
}

private func colonHexUpper(_ data: Data) -> String {
  data.map { String(format: "%02X", $0) }.joined(separator: ":")
}

public struct RadioId: Hashable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
  public static let byteLength = 16
  public let uuid: UUID

  public init(_ uuid: UUID) {
    self.uuid = uuid
  }

  public init(data: Data) throws {
    self.uuid = try uuidFromData(data, typeName: "RadioId")
  }

  public init(bytes: [UInt8]) throws {
    try self.init(data: Data(bytes))
  }

  public init?(uuidString: String) {
    guard let uuid = UUID(uuidString: uuidString) else { return nil }
    self.uuid = uuid
  }

  public var data: Data { dataFromUuid(uuid) }
  public var uuidString: String { uuid.uuidString }
  public var description: String { uuid.uuidString }
  public var debugDescription: String { "RadioId(\(uuid.uuidString))" }
}

public struct DeviceId: Hashable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
  public static let byteLength = 16
  public let uuid: UUID

  public init(_ uuid: UUID) {
    self.uuid = uuid
  }

  public init(data: Data) throws {
    self.uuid = try uuidFromData(data, typeName: "DeviceId")
  }

  public init(bytes: [UInt8]) throws {
    try self.init(data: Data(bytes))
  }

  public init?(uuidString: String) {
    guard let uuid = UUID(uuidString: uuidString) else { return nil }
    self.uuid = uuid
  }

  public var data: Data { dataFromUuid(uuid) }
  public var uuidString: String { uuid.uuidString }
  public var description: String { uuid.uuidString }
  public var debugDescription: String { "DeviceId(\(uuid.uuidString))" }
}

public struct ChannelId: Hashable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
  public static let byteLength = 16
  public let uuid: UUID

  public init(_ uuid: UUID) {
    self.uuid = uuid
  }

  public init(data: Data) throws {
    self.uuid = try uuidFromData(data, typeName: "ChannelId")
  }

  public init(bytes: [UInt8]) throws {
    try self.init(data: Data(bytes))
  }

  public init?(uuidString: String) {
    guard let uuid = UUID(uuidString: uuidString) else { return nil }
    self.uuid = uuid
  }

  public var data: Data { dataFromUuid(uuid) }
  public var uuidString: String { uuid.uuidString }
  public var description: String { uuid.uuidString }
  public var debugDescription: String { "ChannelId(\(uuid.uuidString))" }
}

public struct ContactId: Hashable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
  public static let byteLength = 16
  public let uuid: UUID

  public init(_ uuid: UUID) {
    self.uuid = uuid
  }

  public init(data: Data) throws {
    self.uuid = try uuidFromData(data, typeName: "ContactId")
  }

  public init(bytes: [UInt8]) throws {
    try self.init(data: Data(bytes))
  }

  public init?(uuidString: String) {
    guard let uuid = UUID(uuidString: uuidString) else { return nil }
    self.uuid = uuid
  }

  public var data: Data { dataFromUuid(uuid) }
  public var uuidString: String { uuid.uuidString }
  public var description: String { uuid.uuidString }
  public var debugDescription: String { "ContactId(\(uuid.uuidString))" }
}

public struct PublicKey: Hashable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
  public static let byteLength = 32
  public let data: Data

  public init(data: Data) throws {
    self.data = try copyExactData(data, expected: Self.byteLength, typeName: "PublicKey")
  }

  public init(bytes: [UInt8]) throws {
    try self.init(data: Data(bytes))
  }

  public var hexString: String { hexLower(data) }
  public var prefix6: Data { Data(data.prefix(6)) }
  public var description: String { hexString }
  public var debugDescription: String { "PublicKey(\(hexString))" }
}

public struct ChannelSecret16: Hashable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
  public static let byteLength = 16
  public let data: Data

  public init(data: Data) throws {
    self.data = try copyExactData(data, expected: Self.byteLength, typeName: "ChannelSecret16")
  }

  public init(bytes: [UInt8]) throws {
    try self.init(data: Data(bytes))
  }

  public var description: String { "ChannelSecret16([REDACTED])" }
  public var debugDescription: String { "ChannelSecret16([REDACTED])" }
}

public struct Seed32: Hashable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
  public static let byteLength = 32
  public let data: Data

  public init(data: Data) throws {
    self.data = try copyExactData(data, expected: Self.byteLength, typeName: "Seed32")
  }

  public init(bytes: [UInt8]) throws {
    try self.init(data: Data(bytes))
  }

  public var description: String { "Seed32([REDACTED])" }
  public var debugDescription: String { "Seed32([REDACTED])" }
}

public struct BleMacBytes: Hashable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
  public static let byteLength = 6
  public let data: Data

  public init(data: Data) throws {
    self.data = try copyExactData(data, expected: Self.byteLength, typeName: "BleMacBytes")
  }

  public init(bytes: [UInt8]) throws {
    try self.init(data: Data(bytes))
  }

  public var formatted: String { colonHexUpper(data) }
  public var description: String { formatted }
  public var debugDescription: String { "BleMacBytes(\(formatted))" }
}
