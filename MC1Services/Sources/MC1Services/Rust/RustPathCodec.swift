import Foundation
internal import MC1FFIBindings

public enum PathEncoding {
  public static let maxPathHashMode = 2
  public static let maxHopCount = 63
  public static let maxPathBytes = 64

  public static func maxHops(forHashSize hashSize: Int) -> Int? {
    guard (0...Int(UInt8.max)).contains(hashSize) else { return nil }
    return MC1FFIBindings.maxHopsForHashSize(hashSize: UInt8(hashSize)).map(Int.init)
  }

  public static func hashMode(forEncoded encoded: UInt8) -> UInt8 {
    MC1FFIBindings.pathHashMode(encoded: UInt32(encoded))
  }

  public static func hopChunks(bytes: Data, hashSize: Int) -> [Data] {
    guard (0...Int(UInt8.max)).contains(hashSize) else { return [] }
    return MC1FFIBindings.pathHopChunks(bytes: bytes, hashSize: UInt8(hashSize))
  }

  public static func hops(bytes: Data, hashSize: Int) -> [(raw: Data, hex: String)] {
    guard (0...Int(UInt8.max)).contains(hashSize) else { return [] }
    return MC1FFIBindings.pathHops(bytes: bytes, hashSize: UInt8(hashSize)).map { ($0.raw, $0.hex) }
  }

  public static func validate(hashSize: Int, hopCount: Int) throws -> PathLenDecoded {
    let decoded = try MC1FFIBindings.validatePathLen(
      hashSize: UInt8(clamping: max(0, hashSize)),
      hopCount: UInt32(clamping: max(0, hopCount))
    )
    return PathLenDecoded(
      hashSize: Int(decoded.hashSize),
      hopCount: Int(decoded.hopCount),
      byteLength: Int(decoded.byteLength)
    )
  }

  public static func tryEncode(hashSize: Int, hopCount: Int) throws -> UInt8 {
    try MC1FFIBindings.tryEncodePathLen(
      hashSize: UInt8(clamping: max(0, hashSize)),
      hopCount: UInt32(clamping: max(0, hopCount))
    )
  }

  public static func routingHashSize(mode: UInt8) -> Int? {
    MC1FFIBindings.routingHashSize(mode: mode).map(Int.init)
  }

  public static func traceHashSize(mode: UInt8) -> Int? {
    MC1FFIBindings.traceHashSize(mode: mode).map(Int.init)
  }

  public static func traceHashMode(forSize size: Int) -> UInt8? {
    guard (0...Int(UInt8.max)).contains(size) else { return nil }
    return MC1FFIBindings.traceHashModeForSize(size: UInt8(size))
  }

  public static func maxHops(forTraceHashWidth width: TraceHashWidth) -> Int {
    Int(MC1FFIBindings.maxHopsForTraceHashWidth(width: width.ffiValue))
  }

  public static func routingHashWidthMatchingTrace(_ width: RoutingHashWidth) -> TraceHashWidth? {
    MC1FFIBindings.routingHashWidthMatchingTrace(width: width.ffiValue).map(TraceHashWidth.init(ffi:))
  }

  public static func effectiveTraceHashWidth(
    override: TraceHashWidth?,
    deviceRoutingWidth: RoutingHashWidth?
  ) -> TraceHashWidth {
    TraceHashWidth(
      ffi: MC1FFIBindings.effectiveTraceHashWidth(
        overrideWidth: override?.ffiValue,
        deviceRoutingWidth: deviceRoutingWidth?.ffiValue
      )
    )
  }

  public static func effectiveTraceMode(overrideMode: UInt8?, devicePathHashMode: UInt8?) -> UInt8 {
    MC1FFIBindings.effectiveTraceMode(
      overrideMode: overrideMode,
      devicePathHashMode: devicePathHashMode
    )
  }

  public static func inferredTraceHashWidth(from input: String) -> TraceHashWidth? {
    MC1FFIBindings.inferredTraceHashWidth(input: input).map(TraceHashWidth.init(ffi:))
  }

  public static func inferredTraceHashMode(from input: String) -> UInt8? {
    MC1FFIBindings.inferredTraceHashMode(input: input)
  }

  public static func parseTraceHexPath(_ input: String, hashWidth: TraceHashWidth) -> Data? {
    MC1FFIBindings.parseTraceHexPath(input: input, hashWidth: hashWidth.ffiValue)
  }

  public static func formatTraceHexPath(
    _ path: Data,
    hashWidth: TraceHashWidth,
    uppercase: Bool = true
  ) -> String {
    MC1FFIBindings.formatTraceHexPath(path: path, hashWidth: hashWidth.ffiValue, uppercase: uppercase)
  }
}

public struct PathLenDecoded: Sendable, Equatable {
  public let hashSize: Int
  public let hopCount: Int
  public let byteLength: Int

  public init(hashSize: Int, hopCount: Int, byteLength: Int) {
    self.hashSize = hashSize
    self.hopCount = hopCount
    self.byteLength = byteLength
  }
}

public func decodePathLen(_ encoded: UInt8) -> PathLenDecoded? {
  guard let decoded = MC1FFIBindings.decodePathLen(encoded: UInt32(encoded)) else { return nil }
  return PathLenDecoded(
    hashSize: Int(decoded.hashSize),
    hopCount: Int(decoded.hopCount),
    byteLength: Int(decoded.byteLength)
  )
}

public func encodePathLen(hashSize: Int, hopCount: Int) -> UInt8 {
  guard let encoded = MC1FFIBindings.encodePathLen(
    hashSize: UInt8(clamping: max(0, hashSize)),
    hopCount: UInt32(clamping: max(0, hopCount))
  ) else {
    preconditionFailure("hashSize must be 1, 2, or 3")
  }
  return encoded
}

public struct EditablePathHopValue: Sendable, Equatable {
  public let hashBytes: Data
  public let publicKey: Data?
  public let resolvedName: String?

  public init(hashBytes: Data, publicKey: Data? = nil, resolvedName: String? = nil) {
    self.hashBytes = hashBytes
    self.publicKey = publicKey
    self.resolvedName = resolvedName
  }

  var ffiValue: EditablePathHop {
    EditablePathHop(hashBytes: hashBytes, publicKey: publicKey, resolvedName: resolvedName)
  }

  init(ffi: EditablePathHop) {
    hashBytes = ffi.hashBytes
    publicKey = ffi.publicKey
    resolvedName = ffi.resolvedName
  }
}

public enum EditablePathSaveRejection: Sendable, Equatable {
  case hopResizeRequired
  case tooManyHops(maxHopCount: Int)

  init(ffi: PathSaveRejection) {
    switch ffi {
    case .hopResizeRequired:
      self = .hopResizeRequired
    case let .tooManyHops(maxHopCount):
      self = .tooManyHops(maxHopCount: Int(maxHopCount))
    }
  }
}

public enum EditablePathCodec {
  public static func normalizeHop(_ hop: EditablePathHopValue, targetHashSize: Int) throws -> EditablePathHopValue {
    try EditablePathHopValue(
      ffi: MC1FFIBindings.normalizeEditableHop(
        hop: hop.ffiValue,
        targetHashSize: UInt8(clamping: max(0, targetHashSize))
      )
    )
  }

  public static func normalizeHops(
    _ hops: [EditablePathHopValue],
    targetHashSize: Int
  ) throws -> [EditablePathHopValue] {
    try MC1FFIBindings.normalizeEditableHops(
      hops: hops.map(\.ffiValue),
      targetHashSize: UInt8(clamping: max(0, targetHashSize))
    ).map(EditablePathHopValue.init(ffi:))
  }

  public static func parseHexHops(_ input: String, targetHashSize: Int) throws -> [EditablePathHopValue] {
    try MC1FFIBindings.parseEditableHexHops(
      input: input,
      targetHashSize: UInt8(clamping: max(0, targetHashSize))
    ).map(EditablePathHopValue.init(ffi:))
  }

  public static func insertHop(
    _ hops: [EditablePathHopValue],
    at index: Int,
    hop: EditablePathHopValue
  ) -> [EditablePathHopValue]? {
    guard index >= 0 else { return nil }
    return MC1FFIBindings.insertEditableHop(
      hops: hops.map(\.ffiValue),
      index: UInt32(index),
      hop: hop.ffiValue
    )?.map(EditablePathHopValue.init(ffi:))
  }

  public static func removeHop(
    _ hops: [EditablePathHopValue],
    at index: Int
  ) -> [EditablePathHopValue]? {
    guard index >= 0 else { return nil }
    return MC1FFIBindings.removeEditableHop(
      hops: hops.map(\.ffiValue),
      index: UInt32(index)
    )?.map(EditablePathHopValue.init(ffi:))
  }

  public static func moveHop(
    _ hops: [EditablePathHopValue],
    from: Int,
    to: Int
  ) -> [EditablePathHopValue]? {
    guard from >= 0, to >= 0 else { return nil }
    return MC1FFIBindings.moveEditableHop(
      hops: hops.map(\.ffiValue),
      from: UInt32(from),
      to: UInt32(to)
    )?.map(EditablePathHopValue.init(ffi:))
  }

  public static func reverseHops(_ hops: [EditablePathHopValue]) -> [EditablePathHopValue] {
    MC1FFIBindings.reverseEditableHops(hops: hops.map(\.ffiValue)).map(EditablePathHopValue.init(ffi:))
  }

  public static func validateSave(
    _ hops: [EditablePathHopValue],
    targetHashSize: Int,
    maxHopCount: Int
  ) throws -> EditablePathSaveRejection? {
    try MC1FFIBindings.validateEditablePathSave(
      hops: hops.map(\.ffiValue),
      targetHashSize: UInt8(clamping: max(0, targetHashSize)),
      maxHopCount: UInt32(clamping: max(0, maxHopCount))
    ).map(EditablePathSaveRejection.init(ffi:))
  }

  public static func encode(
    _ hops: [EditablePathHopValue],
    targetHashSize: Int
  ) throws -> (path: Data, length: UInt8) {
    let encoded = try MC1FFIBindings.encodeEditablePath(
      hops: hops.map(\.ffiValue),
      targetHashSize: UInt8(clamping: max(0, targetHashSize))
    )
    return (encoded.path, encoded.pathLen)
  }

  public static func deriveDeviceUUID(from publicKey: Data) -> UUID? {
    guard let key = try? PublicKey(data: publicKey) else { return nil }
    return MC1FFIBindings.deriveDeviceUuid(publicKey: key).uuid
  }
}
