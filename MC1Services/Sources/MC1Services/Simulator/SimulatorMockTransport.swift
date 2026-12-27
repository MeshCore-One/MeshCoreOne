import CryptoKit
import Foundation
internal import MC1FFIBindings
import Synchronization

/// Mock transport for simulator connections and unit tests.
/// Defaults to a no-op stub; pass `respondsToCommands: true` for interactive simulator loopback.
actor SimulatorMockTransport: MeshTransport, RustMeshLink {
  private static let simulatorAdvertisementType: UInt8 = 1
  private static let coordinateScale: Double = 1_000_000
  private static let telemetryModeMask: UInt8 = 0b11
  private static let telemetryEnvironmentShift: UInt8 = 4
  private static let telemetryLocationShift: UInt8 = 2
  private static let sendMessageHeaderLength = 13
  private static let sendMessageTextTypeOffset = 1
  private static let sendMessageAttemptOffset = 2
  private static let sendMessageTimestampOffset = 3
  private static let uint32ByteCount = 4
  private static let byteBitShiftMultiplier = 8
  private static let directRouteFlag: UInt8 = 0x01
  private static let simulatedAckTimeoutMilliseconds: UInt32 = 4000
  private static let simulatedRoundTripMilliseconds: UInt32 = 120
  private static let simulatedBatteryMillivolts: UInt16 = 4100
  private static let fallbackAckByteCount = 4
  private static let publicKeyLength = 32
  private static let maxPathBytes = 64
  private static let contactNameLength = 32
  private static let channelNameLength = 32
  private static let channelSecretLength = 16
  private static let buildDateLength = 12
  private static let manufacturerNameLength = 40
  private static let firmwareVersionLength = 20
  private static let deviceInfoClientRepeatMinFirmware: UInt8 = 9
  private static let deviceInfoPathHashModeMinFirmware: UInt8 = 10

  private static let cmdAppStart: UInt8 = 0x01
  private static let cmdSendMessage: UInt8 = 0x02
  private static let cmdSendChannelMessage: UInt8 = 0x03
  private static let cmdGetContacts: UInt8 = 0x04
  private static let cmdGetTime: UInt8 = 0x05
  private static let cmdSetTime: UInt8 = 0x06
  private static let cmdGetMessage: UInt8 = 0x0A
  private static let cmdResetPath: UInt8 = 0x0D
  private static let cmdGetBattery: UInt8 = 0x14
  private static let cmdDeviceQuery: UInt8 = 0x16
  private static let cmdExportPrivateKey: UInt8 = 0x17
  private static let cmdGetChannel: UInt8 = 0x1F
  private static let cmdSetFloodScope: UInt8 = 0x36
  private static let cmdSendControlData: UInt8 = 0x37
  private static let cmdGetAutoAddConfig: UInt8 = 0x3B
  private static let cmdSendChannelData: UInt8 = 0x3E

  private static let respOk: UInt8 = 0x00
  private static let respError: UInt8 = 0x01
  private static let respContactsStart: UInt8 = 0x02
  private static let respContact: UInt8 = 0x03
  private static let respEndOfContacts: UInt8 = 0x04
  private static let respSelfInfo: UInt8 = 0x05
  private static let respMessageSent: UInt8 = 0x06
  private static let respCurrentTime: UInt8 = 0x09
  private static let respNoMoreMessages: UInt8 = 0x0A
  private static let respBattery: UInt8 = 0x0C
  private static let respDeviceInfo: UInt8 = 0x0D
  private static let respDisabled: UInt8 = 0x0F
  private static let respChannelInfo: UInt8 = 0x12
  private static let respAutoAddConfig: UInt8 = 0x19
  private static let respAck: UInt8 = 0x82
  private static let errNotFound: UInt8 = 0x02
  private static let plainTextType: UInt8 = 0x00

  private let respondsToCommands: Bool
  private let device: DeviceDTO
  private let contacts: [ContactDTO]
  private let channelsByIndex: [UInt8: ChannelDTO]
  private let currentUnixTime: @Sendable () -> UInt32
  private let continuation: AsyncStream<Data>.Continuation
  private let inboundQueue = DispatchQueue(label: "com.mc1.simulator.transport.inbound")
  private let listenerBox = Mutex<RustMeshLinkListener?>(nil)
  private let connectedFlag = Mutex(false)
  private var _isConnected = false

  let receivedData: AsyncStream<Data>

  var isConnected: Bool {
    _isConnected
  }

  init(
    respondsToCommands: Bool = false,
    device: DeviceDTO = MockDataProvider.simulatorDevice,
    contacts: [ContactDTO] = MockDataProvider.contacts,
    channels: [ChannelDTO] = MockDataProvider.channels,
    currentUnixTime: @escaping @Sendable () -> UInt32 = {
      UInt32(clamping: max(0, Int64(Date().timeIntervalSince1970)))
    }
  ) {
    self.respondsToCommands = respondsToCommands
    self.device = device
    self.contacts = contacts
    channelsByIndex = Dictionary(uniqueKeysWithValues: channels.map { ($0.index, $0) })
    self.currentUnixTime = currentUnixTime
    var cont: AsyncStream<Data>.Continuation!
    receivedData = AsyncStream { continuation in
      cont = continuation
    }
    continuation = cont
  }

  nonisolated func setListener(_ listener: RustMeshLinkListener?) {
    listenerBox.withLock { $0 = listener }
  }

  func receivedData(sessionBinding: SessionTransportBinding?) -> AsyncStream<Data> {
    guard sessionBinding?.isActive ?? true else { return AsyncStream { $0.finish() } }
    return receivedData
  }

  func connect() async throws {
    _isConnected = true
    connectedFlag.withLock { $0 = true }
  }

  func connect(sessionBinding: SessionTransportBinding?) async throws {
    try sessionBinding?.checkActive()
    try await connect()
  }

  func disconnect() async {
    _isConnected = false
    connectedFlag.withLock { $0 = false }
    continuation.finish()
  }

  func disconnect(sessionBinding: SessionTransportBinding?) async {
    await disconnect()
  }

  func send(
    _ data: Data,
    sessionBinding: SessionTransportBinding?,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws {
    try sessionBinding?.checkActive()
    guard _isConnected else {
      throw MeshTransportError.notConnected
    }
    notifyingSubmitted?()
    if respondsToCommands {
      emit(buildReplies(to: data))
    }
  }

  func writeFrame(_ bytes: Data) async -> WriteOutcome {
    guard _isConnected else {
      return .linkRejectedBeforeSubmit
    }
    if respondsToCommands {
      emit(buildReplies(to: bytes))
    }
    return .acked
  }

  func cancelUnsubmittedWrites() async {}

  private func emit(_ frames: [Data]) {
    guard !frames.isEmpty else { return }
    for frame in frames {
      continuation.yield(frame)
    }
    // Deliver asynchronously on a serial queue so writeFrame returns .acked before inboundFrame runs.
    if listenerBox.withLock({ $0 != nil }) {
      inboundQueue.async { [self] in
        guard connectedFlag.withLock({ $0 }),
              let listener = listenerBox.withLock({ $0 }) else { return }
        for frame in frames {
          listener.onReceived(frame)
        }
      }
    }
  }

  private func buildReplies(to data: Data) -> [Data] {
    guard let command = data.first else { return [] }
    switch command {
    case Self.cmdDeviceQuery:
      return [buildDeviceInfoFrame()]
    case Self.cmdAppStart:
      return [buildSelfInfoFrame()]
    case Self.cmdGetContacts:
      return buildContactsFrames()
    case Self.cmdGetChannel:
      return [buildChannelFrame(for: data)]
    case Self.cmdGetTime:
      var frame = Data([Self.respCurrentTime])
      appendLittleEndian(currentUnixTime(), to: &frame)
      return [frame]
    case Self.cmdSetTime:
      return [Data([Self.respOk])]
    case Self.cmdGetAutoAddConfig:
      return [Data([Self.respAutoAddConfig, 0x00, 0x00])]
    case Self.cmdExportPrivateKey:
      return [Data([Self.respDisabled])]
    case Self.cmdGetMessage:
      return [Data([Self.respNoMoreMessages])]
    case Self.cmdGetBattery:
      var frame = Data([Self.respBattery])
      appendLittleEndian(Self.simulatedBatteryMillivolts, to: &frame)
      return [frame]
    case Self.cmdSetFloodScope, Self.cmdSendChannelMessage, Self.cmdSendChannelData, Self.cmdResetPath,
         Self.cmdSendControlData:
      return [Data([Self.respOk])]
    case Self.cmdSendMessage:
      return buildSendMessageReplies(data)
    default:
      return []
    }
  }

  private func buildSendMessageReplies(_ data: Data) -> [Data] {
    guard data.count >= Self.sendMessageHeaderLength else { return [] }
    let textType = data[Self.sendMessageTextTypeOffset]
    let attempt = data[Self.sendMessageAttemptOffset]
    let timestamp = readUInt32LE(from: data, at: Self.sendMessageTimestampOffset)
    let text = String(decoding: data[Self.sendMessageHeaderLength...], as: UTF8.self)
    let expectedAck: Data = if attempt < Self.maxAttemptCount {
      Self.expectedAck(
        timestamp: timestamp,
        attempt: attempt,
        text: text,
        senderPublicKey: device.publicKey
      )
    } else {
      Data(repeating: 0, count: Self.fallbackAckByteCount)
    }

    var sentFrame = Data([Self.respMessageSent, Self.directRouteFlag])
    sentFrame.append(expectedAck)
    appendLittleEndian(Self.simulatedAckTimeoutMilliseconds, to: &sentFrame)
    var replies = [sentFrame]

    if textType == Self.plainTextType {
      var ackFrame = Data([Self.respAck])
      ackFrame.append(expectedAck)
      appendLittleEndian(Self.simulatedRoundTripMilliseconds, to: &ackFrame)
      replies.append(ackFrame)
    }
    return replies
  }

  private static let maxAttemptCount: UInt8 = 8
  private static let attemptMask: UInt8 = 0x03

  private static func expectedAck(
    timestamp: UInt32,
    attempt: UInt8,
    text: String,
    senderPublicKey: Data
  ) -> Data {
    var input = Data()
    var le = timestamp.littleEndian
    withUnsafeBytes(of: &le) { input.append(contentsOf: $0) }
    input.append(attempt & attemptMask)
    input.append(contentsOf: text.utf8)
    input.append(senderPublicKey)
    return Data(SHA256.hash(data: input).prefix(fallbackAckByteCount))
  }

  private func buildDeviceInfoFrame() -> Data {
    let contactsHalf = UInt8(clamping: device.maxContacts / 2)
    var frame = Data([
      Self.respDeviceInfo,
      device.firmwareVersion,
      contactsHalf,
      device.maxChannels
    ])
    appendLittleEndian(device.blePin, to: &frame)
    frame.append(Self.paddedUTF8(device.buildDate, length: Self.buildDateLength))
    frame.append(Self.paddedUTF8(device.manufacturerName, length: Self.manufacturerNameLength))
    frame.append(Self.paddedUTF8(device.firmwareVersionString, length: Self.firmwareVersionLength))
    if device.firmwareVersion >= Self.deviceInfoClientRepeatMinFirmware {
      frame.append(device.clientRepeat ? 1 : 0)
    }
    if device.firmwareVersion >= Self.deviceInfoPathHashModeMinFirmware {
      frame.append(device.pathHashMode)
    }
    return frame
  }

  private func buildSelfInfoFrame() -> Data {
    var frame = Data([
      Self.respSelfInfo,
      Self.simulatorAdvertisementType,
      UInt8(bitPattern: Int8(clamping: device.txPower)),
      UInt8(bitPattern: Int8(clamping: device.maxTxPower))
    ])
    frame.append(Self.paddedBytes(device.publicKey, length: Self.publicKeyLength))
    appendLittleEndian(Int32((device.latitude * Self.coordinateScale).rounded()), to: &frame)
    appendLittleEndian(Int32((device.longitude * Self.coordinateScale).rounded()), to: &frame)
    let telemetryByte = ((device.telemetryModeEnv & Self.telemetryModeMask) << Self.telemetryEnvironmentShift)
      | ((device.telemetryModeLoc & Self.telemetryModeMask) << Self.telemetryLocationShift)
      | (device.telemetryModeBase & Self.telemetryModeMask)
    frame.append(contentsOf: [
      device.multiAcks,
      device.advertLocationPolicy,
      telemetryByte,
      device.manualAddContacts ? 1 : 0
    ])
    appendLittleEndian(device.frequency, to: &frame)
    appendLittleEndian(device.bandwidth, to: &frame)
    frame.append(contentsOf: [device.spreadingFactor, device.codingRate])
    frame.append(contentsOf: device.nodeName.utf8)
    return frame
  }

  private func buildContactsFrames() -> [Data] {
    var frames: [Data] = []
    frames.reserveCapacity(contacts.count + 2)

    var start = Data([Self.respContactsStart])
    appendLittleEndian(UInt32(clamping: contacts.count), to: &start)
    frames.append(start)

    var maxModified: UInt32 = 0
    for contact in contacts {
      maxModified = max(maxModified, contact.lastModified)
      frames.append(buildContactFrame(contact))
    }

    var end = Data([Self.respEndOfContacts])
    appendLittleEndian(maxModified == 0 ? currentUnixTime() : maxModified, to: &end)
    frames.append(end)
    return frames
  }

  private func buildContactFrame(_ contact: ContactDTO) -> Data {
    var frame = Data([Self.respContact])
    frame.append(Self.paddedBytes(contact.publicKey, length: Self.publicKeyLength))
    frame.append(contact.typeRawValue)
    frame.append(contact.flags)
    frame.append(contact.outPathLength)
    frame.append(Self.paddedBytes(contact.outPath, length: Self.maxPathBytes))
    frame.append(Self.paddedUTF8(contact.name, length: Self.contactNameLength))
    appendLittleEndian(contact.lastAdvertTimestamp, to: &frame)
    appendLittleEndian(Int32((contact.latitude * Self.coordinateScale).rounded()), to: &frame)
    appendLittleEndian(Int32((contact.longitude * Self.coordinateScale).rounded()), to: &frame)
    appendLittleEndian(contact.lastModified, to: &frame)
    return frame
  }

  private func buildChannelFrame(for data: Data) -> Data {
    let slot = data.count > 1 ? data[1] : 0
    guard slot < device.maxChannels else {
      return Data([Self.respError, Self.errNotFound])
    }
    let channel = channelsByIndex[slot]
    var frame = Data([Self.respChannelInfo, slot])
    frame.append(Self.paddedUTF8(channel?.name ?? "", length: Self.channelNameLength))
    frame.append(Self.paddedBytes(channel?.secret ?? Data(), length: Self.channelSecretLength))
    return frame
  }

  private static func paddedBytes(_ bytes: Data, length: Int) -> Data {
    let prefix = bytes.prefix(length)
    return prefix + Data(repeating: 0, count: length - prefix.count)
  }

  private static func paddedUTF8(_ text: String, length: Int) -> Data {
    var slice = Data(text.utf8.prefix(length))
    if slice.count == length, slice.last.map({ $0 & 0x80 != 0 }) == true {
      while let last = slice.last, last & 0xC0 == 0x80 {
        slice.removeLast()
      }
      if let lead = slice.last, lead & 0xC0 == 0xC0 {
        slice.removeLast()
      }
    }
    return slice + Data(repeating: 0, count: length - slice.count)
  }

  private func appendLittleEndian(_ value: some FixedWidthInteger, to data: inout Data) {
    var le = value.littleEndian
    withUnsafeBytes(of: &le) { data.append(contentsOf: $0) }
  }

  private func readUInt32LE(from data: Data, at offset: Int) -> UInt32 {
    var value: UInt32 = 0
    for byteIndex in 0..<Self.uint32ByteCount {
      value |= UInt32(data[offset + byteIndex]) << (byteIndex * Self.byteBitShiftMultiplier)
    }
    return value
  }
}
