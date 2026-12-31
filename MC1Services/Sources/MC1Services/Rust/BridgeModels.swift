import Foundation
internal import MC1FFIBindings

public struct RustRadioWiFiCredentials: Sendable, Equatable {
  public let ssid: String
  public let password: String

  public init(ssid: String, password: String) {
    self.ssid = ssid
    self.password = password
  }
}

extension MC1FFIBindings.ContactType {
  var wireRawValue: UInt8 {
    switch self {
    case .none: 0
    case .chat: 1
    case .repeater: 2
    case .room: 3
    case .sensor: 4
    case let .unknown(raw): raw
    }
  }

  init(wireRawValue: UInt8) {
    switch wireRawValue {
    case 0: self = .none
    case 1: self = .chat
    case 2: self = .repeater
    case 3: self = .room
    case 4: self = .sensor
    default: self = .unknown(wireRawValue)
    }
  }
}

extension MC1Services.AutoAddConfig {
  init(ffi: MC1FFIBindings.AutoAddConfig) {
    self.init(bitmask: ffi.bitmask, maxHops: ffi.maxHops)
  }

  var ffiValue: MC1FFIBindings.AutoAddConfig {
    MC1FFIBindings.AutoAddConfig(bitmask: bitmask, maxHops: maxHops)
  }
}

extension MC1Services.BatteryInfo {
  init(ffi: MC1FFIBindings.BatteryInfo) {
    self.init(
      level: Int(ffi.levelMv),
      usedStorageKB: ffi.storage.map { Int($0.usedKb) },
      totalStorageKB: ffi.storage.map { Int($0.totalKb) }
    )
  }
}

extension MC1Services.DeviceCapabilities {
  init(ffi: MC1FFIBindings.DeviceCapabilities) {
    self.init(
      firmwareVersion: ffi.firmwareVersion,
      maxContacts: Int(ffi.maxContacts),
      maxChannels: Int(ffi.maxChannels),
      blePin: ffi.blePin,
      firmwareBuild: ffi.firmwareBuild,
      model: ffi.model,
      version: ffi.version,
      clientRepeat: ffi.clientRepeat,
      pathHashMode: ffi.pathHashMode
    )
  }
}

extension MC1Services.SelfInfo {
  init(ffi: MC1FFIBindings.SelfInfo) {
    self.init(
      advertisementType: ffi.advertisementType.wireRawValue,
      txPower: ffi.txPower,
      maxTxPower: ffi.maxTxPower,
      publicKey: ffi.publicKey,
      latitude: Double(ffi.latitudeE6) / 1_000_000.0,
      longitude: Double(ffi.longitudeE6) / 1_000_000.0,
      multiAcks: ffi.otherParams.multiAcks,
      advertisementLocationPolicy: ffi.otherParams.advertisementLocationPolicy,
      telemetryModeEnvironment: ffi.otherParams.telemetryModeEnvironment,
      telemetryModeLocation: ffi.otherParams.telemetryModeLocation,
      telemetryModeBase: ffi.otherParams.telemetryModeBase,
      manualAddContacts: ffi.otherParams.manualAddContacts,
      radioFrequency: Double(ffi.radioFrequencyKhz) / 1000.0,
      radioBandwidth: Double(ffi.radioBandwidthHz) / 1000.0,
      radioSpreadingFactor: ffi.radioSpreadingFactor,
      radioCodingRate: ffi.radioCodingRate,
      name: ffi.name
    )
  }
}

extension MC1Services.DiscoverResponse {
  init(ffi: MC1FFIBindings.DiscoverResponse) {
    self.init(
      nodeType: ffi.nodeType.wireRawValue,
      snrIn: Double(ffi.snrInQuarterDb) / 4.0,
      snr: Double(ffi.snrQuarterDb) / 4.0,
      rssi: Int(ffi.rssi),
      pathLength: ffi.pathLength,
      tag: ffi.tag,
      publicKey: ffi.publicKey
    )
  }
}

extension MC1Services.LPPSensorType {
  init?(ffi: MC1FFIBindings.LppSensorType) {
    guard ffi != .polyline else { return nil }
    self.init(rawValue: ffi.rawValue)
  }

  var ffiValue: MC1FFIBindings.LppSensorType {
    MC1FFIBindings.LppSensorType(rawValue: rawValue) ?? .genericSensor
  }
}

extension MC1Services.LPPValue {
  init?(ffi: MC1FFIBindings.LppValue) {
    switch ffi {
    case let .digital(flag):
      self = .digital(flag)
    case let .integer(value):
      self = .integer(Int(clamping: value))
    case let .float(value):
      self = .float(value)
    case let .vector3(x, y, z):
      self = .vector3(x: x, y: y, z: z)
    case let .gps(latitude, longitude, altitude):
      self = .gps(latitude: latitude, longitude: longitude, altitude: altitude)
    case let .rgb(red, green, blue):
      self = .rgb(red: red, green: green, blue: blue)
    case let .timestamp(seconds):
      self = .timestamp(Date(timeIntervalSince1970: TimeInterval(seconds)))
    case .polyline:
      return nil
    }
  }
}

extension MC1Services.LPPDataPoint {
  init?(ffi: MC1FFIBindings.LppDataPoint) {
    guard let sensorType = MC1Services.LPPSensorType(ffi: ffi.sensorType),
          let value = MC1Services.LPPValue(ffi: ffi.value) else {
      return nil
    }
    self.init(channel: ffi.channel, type: sensorType, value: value)
  }
}

extension MC1Services.MessageSentInfo {
  init(ffi: MC1FFIBindings.MessageSentInfo) {
    self.init(
      route: ffi.route,
      expectedAck: ffi.expectedAck,
      suggestedTimeoutMs: ffi.suggestedTimeoutMs
    )
  }
}

extension MC1Services.Neighbour {
  init(ffi: MC1FFIBindings.Neighbour) {
    self.init(
      publicKeyPrefix: ffi.publicKeyPrefix,
      secondsAgo: Int(ffi.secondsAgo),
      snr: Double(ffi.snrQuarterDb) / 4.0
    )
  }
}

extension MC1Services.NeighboursResponse {
  init(ffi: MC1FFIBindings.NeighboursResponse) {
    self.init(
      publicKeyPrefix: ffi.publicKeyPrefix,
      tag: ffi.tag,
      totalCount: Int(ffi.totalCount),
      neighbours: ffi.neighbours.map(MC1Services.Neighbour.init(ffi:))
    )
  }

  init(ffi: MC1FFIBindings.RemoteNeighboursResult) {
    self.init(
      publicKeyPrefix: ffi.publicKeyPrefix,
      tag: ffi.tag,
      totalCount: Int(ffi.totalCount),
      neighbours: ffi.neighbours.map(MC1Services.Neighbour.init(ffi:))
    )
  }
}

extension MC1Services.OwnerInfoResponse {
  init(ffi: MC1FFIBindings.OwnerInfoResponse) {
    self.init(
      firmwareVersion: ffi.firmwareVersion,
      nodeName: ffi.nodeName,
      ownerInfo: ffi.ownerInfo
    )
  }
}

extension MC1FFIBindings.MeshPath {
  init(wirePathLength: UInt8, wireBytes: Data) {
    guard let decoded = decodePathLen(wirePathLength),
          (1...3).contains(decoded.hashSize) else {
      self.init(hashSize: 0, bytes: Data())
      return
    }
    let clampedLen = min(decoded.byteLength, wireBytes.count, PathEncoding.maxPathBytes)
    let alignedLen = clampedLen - (clampedLen % decoded.hashSize)
    self.init(hashSize: UInt8(decoded.hashSize), bytes: Data(wireBytes.prefix(alignedLen)))
  }

  var wireEncoding: (pathLength: UInt8, bytes: Data) {
    let size = Int(hashSize)
    guard (1...3).contains(size) else {
      return (ProtocolLimits.floodPathSentinel, Data())
    }
    let hopCount = min(bytes.count / size, PathEncoding.maxHopCount)
    let encodedLength = encodePathLen(hashSize: size, hopCount: hopCount)
    return (encodedLength, Data(bytes.prefix(hopCount * size)))
  }
}

extension MC1Services.PathInfo {
  init(ffi: MC1FFIBindings.PathInfo) {
    let outWire = ffi.outPath.wireEncoding
    let inWire = ffi.inPath.wireEncoding
    self.init(
      publicKeyPrefix: ffi.publicKeyPrefix,
      outPathLength: outWire.pathLength,
      outPath: outWire.bytes,
      inPathLength: inWire.pathLength,
      inPath: inWire.bytes
    )
  }
}

extension MC1Services.RadioStats {
  init(ffi: MC1FFIBindings.RadioStats) {
    self.init(
      noiseFloor: ffi.noiseFloor,
      lastRSSI: ffi.lastRssi,
      lastSNR: Double(ffi.lastSnrQuarterDb) / 4.0,
      txAirtimeSeconds: ffi.txAirtimeSeconds,
      rxAirtimeSeconds: ffi.rxAirtimeSeconds
    )
  }
}

extension MC1Services.StatusResponse {
  init(ffi: MC1FFIBindings.StatusResponse) {
    let layout: Layout
    let tail: MC1Services.StatusTail
    let rxAirtime: UInt32
    let receiveErrors: UInt32
    let postedCount: UInt16?
    let postPushCount: UInt16?

    switch ffi.tail {
    case .legacy48:
      layout = .repeater
      tail = .legacy48
      rxAirtime = 0
      receiveErrors = 0
      postedCount = nil
      postPushCount = nil
    case let .repeater56(rx, errors):
      layout = .repeater
      tail = .repeater56(rxAirtime: rx, receiveErrors: errors)
      rxAirtime = rx
      receiveErrors = errors
      postedCount = nil
      postPushCount = nil
    case let .room52(posted, postPush):
      layout = .roomServer
      tail = .room52(postedCount: posted, postPushCount: postPush)
      rxAirtime = 0
      receiveErrors = 0
      postedCount = posted
      postPushCount = postPush
    case let .unresolved(tailBytes):
      layout = .repeater
      tail = .unresolved(tailBytes)
      if tailBytes.count >= 8 {
        rxAirtime = Self.readUInt32LE(tailBytes, offset: 0)
        receiveErrors = Self.readUInt32LE(tailBytes, offset: 4)
      } else {
        rxAirtime = 0
        receiveErrors = 0
      }
      postedCount = nil
      postPushCount = nil
    }

    self.init(
      layout: layout,
      tail: tail,
      publicKeyPrefix: ffi.publicKeyPrefix,
      battery: Int(ffi.batteryMv),
      txQueueLength: Int(ffi.txQueueLength),
      noiseFloor: Int(ffi.noiseFloor),
      lastRSSI: Int(ffi.lastRssi),
      packetsReceived: ffi.packetsReceived,
      packetsSent: ffi.packetsSent,
      airtime: ffi.airtime,
      uptime: ffi.uptime,
      sentFlood: ffi.sentFlood,
      sentDirect: ffi.sentDirect,
      receivedFlood: ffi.receivedFlood,
      receivedDirect: ffi.receivedDirect,
      fullEvents: Int(ffi.fullEvents),
      lastSNR: Double(ffi.lastSnrQuarterDb) / 4.0,
      directDuplicates: Int(ffi.directDuplicates),
      floodDuplicates: Int(ffi.floodDuplicates),
      rxAirtime: rxAirtime,
      receiveErrors: receiveErrors,
      roomServerPostedCount: postedCount,
      roomServerPostPushCount: postPushCount
    )
  }

  private static func readUInt32LE(_ data: Data, offset: Int) -> UInt32 {
    let b0 = UInt32(data[data.startIndex + offset])
    let b1 = UInt32(data[data.startIndex + offset + 1]) << 8
    let b2 = UInt32(data[data.startIndex + offset + 2]) << 16
    let b3 = UInt32(data[data.startIndex + offset + 3]) << 24
    return b0 | b1 | b2 | b3
  }
}

extension MC1Services.TelemetryResponse {
  init(ffi: MC1FFIBindings.DecodedTelemetry) {
    self.init(
      publicKeyPrefix: ffi.raw.publicKeyPrefix,
      tag: ffi.raw.tag,
      rawData: ffi.raw.rawData,
      dataPoints: ffi.points.compactMap(MC1Services.LPPDataPoint.init(ffi:))
    )
  }
}

extension MC1Services.TraceHopEntry {
  init(ffi: MC1FFIBindings.TraceHopEntry) {
    switch ffi {
    case let .intermediate(hopHash, snrQuarterDb):
      self = .intermediate(hopHash: hopHash, snr: Double(snrQuarterDb) / 4.0)
    case let .localReceiverSnr(snrQuarterDb):
      self = .localReceiverSnr(snr: Double(snrQuarterDb) / 4.0)
    }
  }
}

extension MC1Services.TraceInfo {
  init(ffi: MC1FFIBindings.TraceInfo) {
    self.init(
      tag: ffi.tag,
      authCode: ffi.authCode,
      flags: ffi.flags,
      pathLength: ffi.pathLength,
      path: ffi.path.map(MC1Services.TraceHopEntry.init(ffi:))
    )
  }
}

extension MC1Services.TraceExecutionMode {
  var ffiValue: MC1FFIBindings.TraceExecutionMode {
    switch self {
    case .pathTrace: .pathTrace
    case .zeroHopPing: .zeroHopPing
    }
  }
}

extension MC1Services.TraceExecutionResult {
  init(ffi: MC1FFIBindings.TraceExecutionOutput) {
    switch ffi {
    case let .traceData(trace, roundTripMs):
      self = .traceData(trace: MC1Services.TraceInfo(ffi: trace), roundTripMs: Int(roundTripMs))
    case let .snrObserved(tag, localSnr, remoteSnr, roundTripMs):
      self = .snrObserved(
        tag: tag,
        localSnr: localSnr,
        remoteSnr: remoteSnr,
        roundTripMs: Int(roundTripMs)
      )
    }
  }
}

extension MC1Services.OtherParamsIntent {
  var ffiValue: MC1FFIBindings.OtherParamsIntent {
    MC1FFIBindings.OtherParamsIntent(
      manualAddContacts: manualAddContacts,
      telemetryModeBase: telemetryModeBase,
      telemetryModeLocation: telemetryModeLocation,
      telemetryModeEnvironment: telemetryModeEnvironment,
      advertisementLocationPolicy: advertisementLocationPolicy,
      multiAcks: multiAcks
    )
  }
}

extension ConfigSections {
  var ffiValue: MC1FFIBindings.ConfigSections {
    MC1FFIBindings.ConfigSections(
      nodeIdentity: nodeIdentity,
      radioSettings: radioSettings,
      positionSettings: positionSettings,
      otherSettings: otherSettings,
      channels: channels,
      contacts: contacts
    )
  }
}

extension ImportStep {
  init(ffi: MC1FFIBindings.ConfigImportStep) {
    switch ffi {
    case .privateKey: self = .privateKey
    case .nodeName: self = .nodeName
    case .position: self = .position
    case .otherParameters: self = .otherParameters
    case let .channel(name): self = .channel(name: name)
    case let .contact(name): self = .contact(name: name)
    case .radioParameters: self = .radioParameters
    case .txPower: self = .txPower
    }
  }
}

extension RadioField {
  init(ffi: MC1FFIBindings.RadioField) {
    switch ffi {
    case .frequency: self = .frequency
    case .bandwidth: self = .bandwidth
    case .spreadingFactor: self = .spreadingFactor
    case .codingRate: self = .codingRate
    case .txPower: self = .txPower
    }
  }
}

extension CoordinateField {
  init(ffi: MC1FFIBindings.CoordinateField) {
    switch ffi {
    case .positionLatitude: self = .positionLatitude
    case .positionLongitude: self = .positionLongitude
    case let .contactLatitude(name): self = .contactLatitude(name: name)
    case let .contactLongitude(name): self = .contactLongitude(name: name)
    }
  }
}

extension RegionDiscoveryService.Outcome {
  init(ffi: MC1FFIBindings.RegionDiscoveryOutcome) {
    switch ffi {
    case .sendFailed, .notConnected, .busy, .rateLimited, .cancelled:
      self = .sendFailed
    case .noRepeatersResponded:
      self = .noRepeatersResponded
    case .queryFailed:
      self = .errorLoadingRepeaters
    case let .completed(newRegions, _, allRepeatersTableFull):
      self = .completed(newRegions: newRegions, allRepeatersTableFull: allRepeatersTableFull)
    }
  }
}

extension SensorSetting {
  init(ffi: MC1FFIBindings.SensorSetting) {
    self.init(key: ffi.key, value: ffi.value)
  }
}

extension RxPacketPulse {
  init?(ffi: MC1FFIBindings.FfiRxPacketPulse) {
    guard let entryID = UUID(ffiBytes: ffi.entryId) else { return nil }
    self.init(
      radioID: ffi.radioId.uuid,
      entryID: entryID,
      receivedAtMs: ffi.receivedAtMs
    )
  }
}

extension RemoteRegionEntry {
  init(ffi: MC1FFIBindings.RepeaterRegionEntry) {
    self.init(
      name: ffi.name,
      parentName: ffi.parentName,
      depth: Int(ffi.depth),
      floodAllowed: ffi.floodAllowed,
      isHome: ffi.isHome
    )
  }
}

extension RemoteDefaultScope {
  init(ffi: MC1FFIBindings.ParsedDefaultScope) {
    switch ffi {
    case .cleared:
      self = .cleared
    case let .named(name):
      self = .named(name)
    }
  }
}

extension RemoteRegionMutationOutcome {
  init(ffi: MC1FFIBindings.RegionMutationOutcome) {
    self.init(savedToFlash: ffi.savedToFlash)
  }
}

extension RemoteRegionRemoveOutcome {
  init(ffi: MC1FFIBindings.RegionRemoveOutcome) {
    switch ffi {
    case let .removed(savedToFlash):
      self = .removed(savedToFlash: savedToFlash)
    case .notEmpty:
      self = .notEmpty
    case .unknownRegion:
      self = .unknownRegion
    case .failed:
      self = .failed
    }
  }
}

extension RemoteClockReading {
  init(ffi: MC1FFIBindings.RemoteClockReading) {
    self.init(formattedUTC: ffi.formattedUtc, utcEpochSeconds: ffi.utcEpochSeconds)
  }
}

extension RemoteClockSyncOutcome {
  init(ffi: MC1FFIBindings.ClockSyncOutcome) {
    switch ffi {
    case let .synced(clock):
      self = .synced(clock: clock.map(RemoteClockReading.init(ffi:)))
    case .clockAhead:
      self = .clockAhead
    case let .failed(message):
      self = .failed(message: message)
    case let .unexpected(response):
      self = .unexpected(response: response)
    }
  }
}

extension RemoteAdvertOutcome {
  init(ffi: MC1FFIBindings.RemoteAdvertOutcome) {
    switch ffi {
    case .sent:
      self = .sent
    case let .failed(message):
      self = .failed(message: message)
    case let .unexpected(response):
      self = .unexpected(response: response)
    }
  }
}

extension RemoteNodeSettingsLimits {
  init(ffi: MC1FFIBindings.RemoteNodeSettingsLimits) {
    self.init(
      ownerInfoMaxLength: Int(ffi.ownerInfoMaxLength),
      advertIntervalMinutesRange: Int(ffi.advertIntervalMinMinutes)...Int(ffi.advertIntervalMaxMinutes),
      floodIntervalHoursRange: Int(ffi.floodIntervalMinHours)...Int(ffi.floodIntervalMaxHours),
      floodMaxHopsRange: Int(ffi.floodMaxHopsMin)...Int(ffi.floodMaxHopsMax),
      maxNodeNameBytes: Int(ffi.maxNodeNameBytes),
      maxRegionNameBytes: Int(ffi.maxRegionNameBytes),
      firmwareRegionDumpMaxPayloadBytes: Int(ffi.firmwareRegionDumpMaxPayloadBytes),
      latitudeRange: ffi.latitudeMin...ffi.latitudeMax,
      longitudeRange: ffi.longitudeMin...ffi.longitudeMax
    )
  }
}

extension RemoteBehaviorValidation {
  init(ffi: MC1FFIBindings.RemoteBehaviorValidation) {
    self.init(
      advertIntervalInvalid: ffi.advertIntervalInvalid,
      floodIntervalInvalid: ffi.floodIntervalInvalid,
      floodMaxHopsInvalid: ffi.floodMaxHopsInvalid
    )
  }
}

extension RemoteIdentityValidation {
  init(ffi: MC1FFIBindings.RemoteIdentityValidation) {
    self.init(
      nameTooLong: ffi.nameTooLong,
      latitudeOutOfRange: ffi.latitudeOutOfRange,
      longitudeOutOfRange: ffi.longitudeOutOfRange
    )
  }
}

extension RustRadioWiFiCredentials {
  init(ffi: MC1FFIBindings.RadioWiFiCredentials) {
    self.init(
      ssid: ffi.ssid,
      password: String(decoding: ffi.password, as: UTF8.self)
    )
  }
}

extension ContactFrame {
  var ffiMeshContact: MC1FFIBindings.MeshContact {
    MC1FFIBindings.MeshContact(
      publicKey: publicKey,
      contactType: MC1FFIBindings.ContactType(wireRawValue: nodeType.rawValue),
      flags: flags,
      outPath: MC1FFIBindings.MeshPath(wirePathLength: outPathLength, wireBytes: outPath),
      advertisedName: name,
      lastAdvertisementSecs: lastAdvertTimestamp,
      latitudeE6: ContactDTO.degreesToMicrodegrees(latitude),
      longitudeE6: ContactDTO.degreesToMicrodegrees(longitude),
      lastModifiedSecs: lastModified
    )
  }
}

extension ContactDTO {
  var ffiMeshContact: MC1FFIBindings.MeshContact {
    MC1FFIBindings.MeshContact(
      publicKey: publicKey,
      contactType: MC1FFIBindings.ContactType(wireRawValue: nodeType.rawValue),
      flags: flags,
      outPath: MC1FFIBindings.MeshPath(wirePathLength: outPathLength, wireBytes: outPath),
      advertisedName: name,
      lastAdvertisementSecs: lastAdvertTimestamp,
      latitudeE6: Self.degreesToMicrodegrees(latitude),
      longitudeE6: Self.degreesToMicrodegrees(longitude),
      lastModifiedSecs: lastModified
    )
  }

  static func degreesToMicrodegrees(_ degrees: Double) -> Int32 {
    guard degrees.isFinite else { return 0 }
    let scaled = (degrees * 1_000_000.0).rounded()
    if scaled >= Double(Int32.max) { return Int32.max }
    if scaled <= Double(Int32.min) { return Int32.min }
    return Int32(scaled)
  }
}

enum RustErrorBridge {
  static func describeFfiError(_ ffiError: FfiError) -> String {
    switch ffiError {
    case let .InvalidArgument(detail),
         let .InvalidState(detail),
         let .NotFound(detail),
         let .Storage(detail),
         let .Crypto(detail),
         let .BackupInvalidFile(detail),
         let .Backup(detail),
         let .Session(detail),
         let .Keygen(detail),
         let .KeygenInvalidPrefix(detail),
         let .KeygenReservedPrefix(detail),
         let .Io(detail):
      detail
    case let .MessageTooLong(max, actual):
      "Message is too long (\(actual) bytes, max \(max))."
    case let .FrameTooLarge(max, actual):
      "Frame is too large (\(actual) bytes, max \(max))."
    case .ChannelDataUnsupported:
      "Channel data is not supported."
    case .NotConnected:
      "Device is not connected."
    case .RadioConnected:
      "Disconnect the radio before continuing."
    case .DeviceLocked:
      "Device storage is locked."
    case .Closed:
      "Storage runtime is closed."
    case .Cancelled:
      "Operation was cancelled."
    case .DiskFull:
      "Not enough storage space available."
    case let .BackgroundDrainTimeout(activeReaders):
      "Background work timed out with \(activeReaders) active readers."
    case let .UnsupportedSchemaVersion(found, maxSupported):
      "Unsupported database schema version \(found) (max supported \(maxSupported))."
    case .RadioErasePending:
      "A radio erase operation is pending."
    case .VirtualLocalCliNotAllowed:
      "Operation is not allowed on the virtual local CLI contact."
    case let .BackupFileTooLarge(actualBytes, maxBytes):
      "Backup file is too large (\(actualBytes) bytes, max \(maxBytes))."
    case let .BackupDecompressedTooLarge(maxBytes):
      "Backup exceeds maximum decompressed size (\(maxBytes) bytes)."
    case let .BackupUnsupportedVersion(found, maxSupported):
      "Unsupported backup version \(found) (max supported \(maxSupported))."
    case .BackupCorruptedManifest:
      "Backup manifest is corrupted."
    case let .Op(opError):
      describeOpError(opError)
    }
  }

  static func describeError(_ error: any Error) -> String {
    if let ffiError = error as? FfiError {
      return describeFfiError(ffiError)
    }
    if let runtimeError = error as? RustRuntimeError {
      return runtimeError.description
    }
    return error.localizedDescription
  }

  private static func unwrapFfiError(_ error: any Error) -> FfiError? {
    guard let ffiError = error as? FfiError else { return nil }
    return ffiError
  }

  private static func isCancellation(_ error: any Error) -> Bool {
    if error is CancellationError { return true }
    switch error as? FfiError {
    case .Cancelled, .Op(error: .cancelled):
      return true
    default:
      return false
    }
  }

  static func mapRuntimeError(_ error: any Error) -> any Error {
    if isCancellation(error) { return CancellationError() }
    if error is RustRuntimeError { return error }
    guard let ffiError = unwrapFfiError(error) else { return error }
    switch ffiError {
    case .DeviceLocked, .Op(error: .deviceLocked):
      return RustRuntimeError.deviceLocked
    case .DiskFull:
      return RustRuntimeError.diskFull
    case let .UnsupportedSchemaVersion(found, maxSupported):
      return RustRuntimeError.unsupportedSchemaVersion(found: found, maxSupported: maxSupported)
    case let .BackgroundDrainTimeout(activeReaders):
      return RustRuntimeError.backgroundDrainTimeout(activeReaders: activeReaders)
    case .Closed:
      return RustRuntimeError.closed
    default:
      return RustRuntimeError.storageFailed(describeFfiError(ffiError))
    }
  }

  private static func describeRadioField(_ field: MC1FFIBindings.RadioField) -> String {
    switch field {
    case .frequency: "frequency"
    case .bandwidth: "bandwidth"
    case .spreadingFactor: "spreading factor"
    case .codingRate: "coding rate"
    case .txPower: "transmit power"
    }
  }

  private static func describeCoordinateField(_ field: MC1FFIBindings.CoordinateField) -> String {
    switch field {
    case .positionLatitude: "position latitude"
    case .positionLongitude: "position longitude"
    case let .contactLatitude(name): "latitude for \(name)"
    case let .contactLongitude(name): "longitude for \(name)"
    }
  }

  private static func describeOpError(_ op: OpError) -> String {
    switch op {
    case .notConnected:
      "Device is not connected."
    case .connectionLost:
      "Connection was lost."
    case .deviceLocked:
      "Device storage is locked."
    case .cancelled:
      "Operation was cancelled."
    case .timeout:
      "Operation timed out."
    case .busy:
      "Device is busy."
    case .invalidInput:
      "Invalid operation input."
    case .invalidResponse:
      "Invalid response from device."
    case .parseError:
      "Failed to decode device payload."
    case .featureDisabled:
      "Feature is disabled by firmware."
    case .writeRejected:
      "Write was rejected."
    case .writeFailed:
      "Write failed."
    case let .deviceError(code):
      "Device error (code \(code))."
    case let .dataTooLarge(max, len):
      "Data is too large (\(len) bytes, max \(max))."
    case let .storageError(detail):
      detail
    case .sessionNotFound:
      "Session not found."
    case .contactNotFound:
      "Contact not found."
    case .channelNotSlotted:
      "Channel is not assigned to a radio slot."
    case .permissionDenied:
      "Permission denied."
    case .invalidPasswordLength:
      "Invalid password length."
    case .passwordNotFound:
      "Password not found."
    case .messageTooLong:
      "Message is too long."
    case .radioContactsFull:
      "Radio contact table is full."
    case let .loginFailed(reason):
      reason
    case .floodRouted:
      "Route fell back to flood."
    case let .preempted(afterHandOff):
      afterHandOff ? "Operation was preempted after hand-off." : "Operation was preempted."
    case .invalidSensorSetting,
         .sensorSettingRejected,
         .sensorOutcomeUnknown,
         .removeFromWatchlistBeforeUnfavorite,
         .virtualLocalCliNotAllowed,
         .radioCliRejected,
         .powerOffUnsupported,
         .invalidChannelSecret,
         .invalidContactPublicKey,
         .invalidPathHashMode,
         .invalidPrivateKey,
         .invalidRadioSettings,
         .noAvailableChannelSlot,
         .invalidCoordinate,
         .invalidOutPath,
         .contactCapacityExceeded,
         .identityImportFailed:
      describeValidationOrConfigOpError(op) ?? "Operation failed."
    }
  }

  private static func describeValidationOrConfigOpError(_ op: OpError) -> String? {
    switch op {
    case .invalidSensorSetting:
      "Invalid sensor setting."
    case .sensorSettingRejected:
      "Sensor setting was rejected."
    case .sensorOutcomeUnknown:
      "Sensor operation outcome is unknown."
    case .removeFromWatchlistBeforeUnfavorite:
      "Remove contact from watchlist before unfavoriting."
    case .virtualLocalCliNotAllowed:
      "Operation is not allowed on the virtual local CLI contact."
    case let .radioCliRejected(text):
      text
    case .powerOffUnsupported:
      "Power off is not supported by this device."
    case let .invalidChannelSecret(index, hexLength):
      "Channel \(index) secret has invalid hex length (\(hexLength))."
    case let .invalidContactPublicKey(name):
      "Contact \(name) has an invalid public key."
    case let .invalidPathHashMode(name, mode):
      "Contact \(name) has an invalid path hash mode (\(mode))."
    case let .invalidPrivateKey(hexLength):
      "Private key has invalid hex length (\(hexLength))."
    case let .invalidRadioSettings(field):
      "Invalid radio setting: \(describeRadioField(field))."
    case let .noAvailableChannelSlot(name):
      "No available channel slot for \(name)."
    case let .invalidCoordinate(field):
      "Invalid coordinate: \(describeCoordinateField(field))."
    case let .invalidOutPath(name):
      "Contact \(name) has an invalid outbound path."
    case let .contactCapacityExceeded(needed, available):
      "Need \(needed) contact slots, but only \(available) are available."
    case let .identityImportFailed(failure):
      switch failure {
      case .staleSource:
        "Identity import source is no longer valid."
      case let .deviceError(code):
        "Identity import failed with device error (code \(code))."
      case .featureDisabled:
        "Identity import is disabled by firmware."
      case .identityImportFailed:
        "Identity import failed."
      }
    default:
      nil
    }
  }

  static func mapPersistenceError(
    _ error: any Error,
    isWrite: Bool,
    notFoundError: (any Error)? = nil
  ) -> any Error {
    if isCancellation(error) { return CancellationError() }
    if error is PersistenceStoreError { return error }
    guard let ffiError = unwrapFfiError(error) else { return error }
    switch ffiError {
    case .NotFound:
      if let notFoundError { return notFoundError }
    case .VirtualLocalCliNotAllowed, .Op(error: .virtualLocalCliNotAllowed):
      return PersistenceStoreError.virtualLocalCliNotAllowed
    case .Op(error: .contactNotFound):
      return notFoundError ?? PersistenceStoreError.contactNotFound
    default:
      break
    }
    let description = describeFfiError(ffiError)
    return isWrite
      ? PersistenceStoreError.saveFailed(description)
      : PersistenceStoreError.fetchFailed(description)
  }

  static func mapMeshCoreError(_ error: any Error) -> any Error {
    if isCancellation(error) { return CancellationError() }
    guard let ffiError = unwrapFfiError(error) else { return error }
    return mapNonCancelledFfiToMeshCoreError(ffiError)
  }

  static func mapOpToMeshCoreError(_ op: OpError) -> any Error {
    if case .cancelled = op { return CancellationError() }
    return mapNonCancelledOpToMeshCoreError(op)
  }

  private static func mapNonCancelledFfiToMeshCoreError(_ ffiError: FfiError) -> MeshCoreError {
    switch ffiError {
    case .NotConnected, .Closed:
      .notConnected
    case .DeviceLocked:
      .unknown("Device storage is locked.")
    case let .InvalidArgument(detail):
      .invalidInput(detail)
    case let .MessageTooLong(max, actual),
         let .FrameTooLarge(max, actual):
      .dataTooLarge(maxSize: Int(max), actualSize: Int(actual))
    case let .Op(opError):
      mapNonCancelledOpToMeshCoreError(opError)
    default:
      .unknown(describeFfiError(ffiError))
    }
  }

  private static func mapNonCancelledOpToMeshCoreError(_ op: OpError) -> MeshCoreError {
    switch op {
    case .notConnected:
      .notConnected
    case .connectionLost, .writeFailed:
      .connectionLost(underlying: nil)
    case .deviceLocked:
      .unknown("Device storage is locked.")
    case .timeout:
      .timeout
    case .invalidInput, .invalidPasswordLength, .invalidSensorSetting:
      .invalidInput("Invalid operation input.")
    case .invalidResponse, .sensorOutcomeUnknown:
      .invalidResponse(expected: "valid response", got: "invalid response")
    case .parseError:
      .parseError("Failed to decode device payload.")
    case .featureDisabled, .powerOffUnsupported:
      .featureDisabled
    case let .deviceError(code):
      .deviceError(code: code)
    case let .dataTooLarge(max, len):
      .dataTooLarge(maxSize: Int(max), actualSize: Int(len))
    case .contactNotFound:
      .contactNotFound(publicKeyPrefix: Data())
    case let .preempted(afterHandOff):
      .preempted(afterHandOff: afterHandOff)
    case .radioContactsFull:
      .deviceError(code: ErrorCode.tableFull.rawValue)
    case let .identityImportFailed(failure):
      switch failure {
      case let .deviceError(code):
        .deviceError(code: code)
      case .featureDisabled:
        .featureDisabled
      case .staleSource, .identityImportFailed:
        .notConnected
      }
    case .cancelled,
         .busy,
         .writeRejected,
         .storageError,
         .sessionNotFound,
         .channelNotSlotted,
         .permissionDenied,
         .passwordNotFound,
         .messageTooLong,
         .loginFailed,
         .floodRouted,
         .sensorSettingRejected,
         .removeFromWatchlistBeforeUnfavorite,
         .virtualLocalCliNotAllowed,
         .radioCliRejected,
         .noAvailableChannelSlot:
      .unknown(describeOpError(op))
    case .invalidChannelSecret,
         .invalidContactPublicKey,
         .invalidPathHashMode,
         .invalidPrivateKey,
         .invalidRadioSettings,
         .invalidCoordinate,
         .invalidOutPath,
         .contactCapacityExceeded:
      .invalidInput(describeOpError(op))
    }
  }

  static func mapSettingsError(_ error: any Error) -> any Error {
    if isCancellation(error) { return CancellationError() }
    guard let ffiError = unwrapFfiError(error) else { return error }
    switch ffiError {
    case .NotConnected, .Closed, .Op(error: .notConnected):
      return SettingsServiceError.notConnected
    case .Op(error: .writeFailed), .Op(error: .writeRejected):
      return SettingsServiceError.sendFailed
    case .Op(error: .invalidResponse), .Op(error: .parseError):
      return SettingsServiceError.invalidResponse
    case let .Op(error: .radioCliRejected(text)):
      return SettingsServiceError.radioCLIRejected(text)
    case .Op(error: .powerOffUnsupported):
      return SettingsServiceError.powerOffUnsupported
    default:
      return SettingsServiceError.sessionError(mapNonCancelledFfiToMeshCoreError(ffiError))
    }
  }

  static func mapContactError(_ error: any Error) -> any Error {
    if isCancellation(error) { return CancellationError() }
    guard let ffiError = unwrapFfiError(error) else { return error }
    switch ffiError {
    case .NotConnected, .Closed, .Op(error: .notConnected):
      return ContactServiceError.notConnected
    case .NotFound, .Op(error: .contactNotFound):
      return ContactServiceError.contactNotFound
    case .Op(error: .radioContactsFull):
      return ContactServiceError.contactTableFull
    case .Op(error: .removeFromWatchlistBeforeUnfavorite):
      return ContactServiceError.removeFromWatchlistBeforeUnfavorite
    case .VirtualLocalCliNotAllowed, .Op(error: .virtualLocalCliNotAllowed):
      return ContactServiceError.virtualLocalCliNotAllowed
    case .Op(error: .invalidResponse), .Op(error: .parseError):
      return ContactServiceError.invalidResponse
    case .Op(error: .writeFailed), .Op(error: .writeRejected):
      return ContactServiceError.sendFailed
    case let .Op(error: .deviceError(code)) where code == ErrorCode.tableFull.rawValue:
      return ContactServiceError.contactTableFull
    case let .Op(error: .deviceError(code)) where code == ErrorCode.notFound.rawValue:
      return ContactServiceError.contactNotFound
    default:
      return ContactServiceError.sessionError(mapNonCancelledFfiToMeshCoreError(ffiError))
    }
  }

  static func mapChannelError(_ error: any Error) -> any Error {
    if isCancellation(error) { return CancellationError() }
    guard let ffiError = unwrapFfiError(error) else { return error }
    switch ffiError {
    case .NotConnected, .Closed, .Op(error: .notConnected):
      return ChannelServiceError.notConnected
    case .NotFound:
      return ChannelServiceError.channelNotFound
    case .Op(error: .channelNotSlotted):
      return ChannelServiceError.channelNotSlotted
    case .InvalidArgument, .Op(error: .invalidInput):
      return ChannelServiceError.invalidChannelIndex
    case let .Storage(detail), let .Op(error: .storageError(detail)):
      return ChannelServiceError.saveFailed(detail)
    case .Op(error: .writeFailed), .Op(error: .writeRejected):
      return ChannelServiceError.sendFailed("Failed to write channel configuration.")
    default:
      return ChannelServiceError.sessionError(mapNonCancelledFfiToMeshCoreError(ffiError))
    }
  }

  static func mapRemoteNodeError(_ error: any Error) -> any Error {
    if isCancellation(error) { return CancellationError() }
    guard let ffiError = unwrapFfiError(error) else { return error }
    switch ffiError {
    case .NotConnected, .Closed, .Op(error: .notConnected):
      return RemoteNodeError.notConnected
    case .NotFound, .Op(error: .sessionNotFound):
      return RemoteNodeError.sessionNotFound
    case .Op(error: .timeout):
      return RemoteNodeError.timeout
    case .Op(error: .invalidResponse), .Op(error: .parseError):
      return RemoteNodeError.invalidResponse
    case .Op(error: .contactNotFound):
      return RemoteNodeError.contactNotFound
    case .Op(error: .permissionDenied):
      return RemoteNodeError.permissionDenied
    case .Op(error: .invalidPasswordLength):
      return RemoteNodeError.invalidPasswordLength
    case .Op(error: .passwordNotFound):
      return RemoteNodeError.passwordNotFound
    case .Op(error: .radioContactsFull):
      return RemoteNodeError.radioContactsFull
    case let .Op(error: .loginFailed(reason)):
      return RemoteNodeError.loginFailed(reason)
    case .Op(error: .floodRouted):
      return RemoteNodeError.floodRouted
    case .Op(error: .invalidSensorSetting):
      return RemoteNodeError.invalidSensorSetting
    case .Op(error: .sensorSettingRejected):
      return RemoteNodeError.sensorSettingRejected
    case .Op(error: .sensorOutcomeUnknown):
      return RemoteNodeError.sensorOutcomeUnknown
    case .Op(error: .writeFailed), .Op(error: .writeRejected):
      return RemoteNodeError.sendFailed("Transport write failed.")
    default:
      return RemoteNodeError.sessionError(mapNonCancelledFfiToMeshCoreError(ffiError))
    }
  }

  static func mapMessageError(_ error: any Error) -> any Error {
    if isCancellation(error) { return CancellationError() }
    guard let ffiError = unwrapFfiError(error) else { return error }
    switch ffiError {
    case .NotConnected, .Closed, .Op(error: .notConnected):
      return MessageServiceError.notConnected
    case .MessageTooLong, .FrameTooLarge, .Op(error: .messageTooLong), .Op(error: .dataTooLarge):
      return MessageServiceError.messageTooLong
    case .ChannelDataUnsupported:
      return MessageServiceError.channelDataUnsupported
    case .Op(error: .channelNotSlotted):
      return MessageServiceError.channelNotSlotted
    case .NotFound, .Op(error: .contactNotFound):
      return MessageServiceError.contactNotFound
    case let .InvalidArgument(detail):
      return MessageServiceError.sendFailed(detail)
    case .Op(error: .invalidInput):
      return MessageServiceError.invalidRecipient
    case let .Op(opError) where opError == .writeFailed || opError == .writeRejected:
      return MessageServiceError.sendFailed(describeOpError(opError))
    case let .Op(opError):
      return MessageServiceError.sessionError(mapNonCancelledOpToMeshCoreError(opError))
    default:
      return MessageServiceError.persistenceError(
        PersistenceStoreError.saveFailed(describeFfiError(ffiError))
      )
    }
  }

  static func mapNodeConfigError(_ error: any Error) -> any Error {
    if isCancellation(error) { return CancellationError() }
    guard let ffiError = unwrapFfiError(error) else { return error }
    guard case let .Op(opError) = ffiError else {
      return mapSettingsError(ffiError)
    }
    switch opError {
    case let .invalidChannelSecret(index, hexLength):
      return NodeConfigServiceError.invalidChannelSecret(index: Int(index), hexLength: Int(hexLength))
    case let .invalidContactPublicKey(name):
      return NodeConfigServiceError.invalidContactPublicKey(name: name)
    case let .invalidPathHashMode(name, mode):
      return NodeConfigServiceError.invalidPathHashMode(name: name, mode: mode)
    case let .invalidPrivateKey(hexLength):
      return NodeConfigServiceError.invalidPrivateKey(hexLength: Int(hexLength))
    case let .invalidRadioSettings(field):
      return NodeConfigServiceError.invalidRadioSettings(field: RadioField(ffi: field))
    case let .noAvailableChannelSlot(name):
      return NodeConfigServiceError.noAvailableChannelSlot(name: name)
    case let .invalidCoordinate(field):
      return NodeConfigServiceError.invalidCoordinate(field: CoordinateField(ffi: field))
    case let .invalidOutPath(name):
      return NodeConfigServiceError.invalidOutPath(name: name)
    case let .contactCapacityExceeded(needed, available):
      return NodeConfigServiceError.contactCapacityExceeded(needed: Int(needed), available: Int(available))
    case let .identityImportFailed(failure):
      switch failure {
      case .staleSource:
        return ConnectionError.deviceNotFound
      case let .deviceError(code):
        return SettingsServiceError.sessionError(.deviceError(code: code))
      case .featureDisabled:
        return SettingsServiceError.sessionError(.featureDisabled)
      case .identityImportFailed:
        return ConnectionError.notConnected
      }
    default:
      return mapSettingsError(ffiError)
    }
  }
}
