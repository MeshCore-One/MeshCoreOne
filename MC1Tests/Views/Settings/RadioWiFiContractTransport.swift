import Foundation
import MC1Services

actor RadioWiFiContractTransport: iOSMeshTransport {
  private var firmware = RadioWiFiFirmware(defaultSSID: "initial")
  private var stream: AsyncStream<Data>
  private var continuation: AsyncStream<Data>.Continuation
  private var streamNeedsRenewal = false
  private var deviceID: UUID?
  private var generation: UInt64 = 0
  private var originTime = CFAbsoluteTimeGetCurrent()
  private var binding: SessionTransportBinding?
  private var lifecycleHandler: (@Sendable (BLELifecycleEvent) -> Void)?
  private var holds: [String: Int] = [:]
  private var held: [String: [Data]] = [:]
  private var rejected: Set<String> = []
  private var unsupported: Set<String> = []
  private var droppedBeforeApply: Set<String> = []
  private var reflectsPrefixes = true
  private(set) var commands: [String] = []
  private(set) var sentData: [Data] = []
  private(set) var isConnected = false

  init() {
    (stream, continuation) = AsyncStream.makeStream(of: Data.self)
  }

  var receivedData: AsyncStream<Data> {
    stream
  }

  var lifecycleOrigin: BLELifecycleOrigin? {
    guard let deviceID, isConnected else { return nil }
    return BLELifecycleOrigin(deviceID: deviceID, generation: generation, eventTime: originTime)
  }

  func setLifecycleHandler(_ handler: @escaping @Sendable (BLELifecycleEvent) -> Void) {
    lifecycleHandler = handler
  }

  func makeSessionTransport(deviceID: UUID, binding: SessionTransportBinding) -> SessionBoundTransport {
    try? binding.performIfActive {
      if self.binding !== binding { self.binding?.revoke() }
      self.deviceID = deviceID
      self.binding = binding
    }
    return SessionBoundTransport(transport: self, binding: binding)
  }

  func connect() async throws {
    if streamNeedsRenewal { refreshDataStream() }
    isConnected = true
    generation += 1
    originTime = CFAbsoluteTimeGetCurrent()
  }

  func connect(sessionBinding: SessionTransportBinding) async throws {
    try sessionBinding.performIfActive {
      if binding !== sessionBinding { binding?.revoke(); binding = sessionBinding }
    }
    try await connect()
  }

  func disconnect() async {
    isConnected = false
    continuation.finish()
    streamNeedsRenewal = true
  }

  func disconnect(sessionBinding: SessionTransportBinding) async {
    guard binding === sessionBinding else { return }
    await disconnect()
  }

  func cancelPendingEstablishment(sessionBinding _: SessionTransportBinding) {}
  func cancelUnsubmittedWrites(sessionBinding _: SessionTransportBinding) {}

  func refreshDataStream() {
    continuation.finish()
    (stream, continuation) = AsyncStream.makeStream(of: Data.self)
    streamNeedsRenewal = false
  }

  func refreshDataStream(sessionBinding: SessionTransportBinding) {
    guard binding === sessionBinding, sessionBinding.isActive else { return }
    refreshDataStream()
  }

  func receivedData(sessionBinding: SessionTransportBinding) -> AsyncStream<Data> {
    guard binding === sessionBinding, sessionBinding.isActive else { return AsyncStream { $0.finish() } }
    return stream
  }

  func send(_ data: Data, sessionBinding: SessionTransportBinding) async throws {
    try sessionBinding.checkActive()
    try send(data)
  }

  func sendWithoutResponse(_ data: Data, sessionBinding: SessionTransportBinding) async throws {
    try sessionBinding.checkActive()
    try send(data)
  }

  func send(_ data: Data) throws {
    guard isConnected else { throw MeshTransportError.notConnected }
    guard let code = data.first else { return }
    sentData.append(data)
    switch CommandCode(rawValue: code) {
    case .getStats:
      var reply = Data([ResponseCode.stats.rawValue, 0, 0x74, 0x0E])
      reply.append(withUnsafeBytes(of: UInt32(1000).littleEndian) { Data($0) })
      reply.append(contentsOf: [0, 0, 0])
      continuation.yield(reply)
      return
    case .appStart:
      continuation.yield(Self.selfInfoPacket())
      return
    case .deviceQuery:
      continuation.yield(Data([ResponseCode.deviceInfo.rawValue, 14, 50, 1]) + Data(repeating: 0, count: 76))
      return
    case .getContacts:
      continuation.yield(Data([ResponseCode.contactStart.rawValue, 0, 0, 0, 0]))
      continuation.yield(Data([ResponseCode.contactEnd.rawValue, 1, 0, 0, 0]))
      return
    case .getChannel:
      let index = data.count > 1 ? data[1] : 0
      continuation.yield(Data([ResponseCode.channelInfo.rawValue, index]) + Data(repeating: 0, count: 48))
      return
    case .getMessage:
      continuation.yield(Data([ResponseCode.noMoreMessages.rawValue]))
      return
    case .getAutoAddConfig:
      continuation.yield(Data([ResponseCode.autoAddConfig.rawValue, 0]))
      return
    case .getDefaultFloodScope:
      continuation.yield(Data([ResponseCode.defaultFloodScope.rawValue]))
      return
    case .exportPrivateKey:
      continuation.yield(Data([ResponseCode.disabled.rawValue]))
      return
    case .getBattery:
      continuation.yield(Data([ResponseCode.battery.rawValue, 0x74, 0x0E]))
      return
    case .getTime:
      var reply = Data([ResponseCode.currentTime.rawValue])
      reply.append(withUnsafeBytes(of: UInt32(1_700_000_000).littleEndian) { Data($0) })
      continuation.yield(reply)
      return
    case .setTime, .reboot, .setFloodScope:
      continuation.yield(Data([ResponseCode.ok.rawValue]))
      return
    default:
      break
    }
    guard code == CommandCode.runCliCommand.rawValue else { return }
    let command = String(decoding: data.dropFirst(), as: UTF8.self)
    commands.append(command)
    let firmwareCommand = String(decoding: command.utf8.prefix(while: { $0 != 0 }), as: UTF8.self)
    let effective = Self.effective(firmwareCommand)
    if droppedBeforeApply.remove(effective) != nil { return }
    // An unreflected command never answers, so the session owns a real timeout.
    if !reflectsPrefixes { return }
    let reply: Data
    if rejected.remove(effective) != nil {
      let text = RadioWiFiFirmware.reflectedReply("Error: rejected", to: firmwareCommand)
      reply = Data([ResponseCode.cliReply.rawValue]) + Data(text.utf8)
    } else {
      let text = unsupported.contains(effective)
        ? RadioWiFiFirmware.reflectedReply("Unknown command", to: firmwareCommand)
        : firmware.reply(to: firmwareCommand) ?? "Unknown command"
      reply = Data([ResponseCode.cliReply.rawValue]) + Data(text.utf8)
    }
    if holds[effective, default: 0] > 0 {
      holds[effective, default: 0] -= 1
      held[effective, default: []].append(reply)
    } else {
      continuation.yield(reply)
    }
  }

  func useFirmware(_ firmware: RadioWiFiFirmware) {
    self.firmware = firmware
  }

  func setReflectsPrefixes(_ value: Bool) {
    reflectsPrefixes = value
  }

  func rejectNext(_ command: String) {
    rejected.insert(command)
  }

  func dropNextBeforeApply(_ command: String) {
    droppedBeforeApply.insert(command)
  }

  func markUnsupported(_ command: String) {
    unsupported.insert(command)
  }

  func support(_ command: String) {
    unsupported.remove(command)
  }

  func holdNext(_ command: String) {
    holds[command, default: 0] += 1
  }

  func heldCount(_ command: String) -> Int {
    held[command]?.count ?? 0
  }

  func count(_ command: String) -> Int {
    commands.filter { Self.effective($0) == command }.count
  }

  func release(_ command: String) {
    for reply in held.removeValue(forKey: command) ?? [] {
      continuation.yield(reply)
    }
  }

  func releaseAll() {
    holds.removeAll()
    for replies in held.values {
      for reply in replies {
        continuation.yield(reply)
      }
    }
    held.removeAll()
  }

  func injectCLIReply(_ text: String) {
    continuation.yield(Data([ResponseCode.cliReply.rawValue]) + Data(text.utf8))
  }

  func effectiveCommands() -> [String] {
    commands.map(Self.effective)
  }

  static func effective(_ command: String) -> String {
    var bytes = Array(command.utf8.drop(while: { $0 == 0x20 }))
    if bytes.count > 4, bytes[2] == 0x7C { bytes.removeFirst(3) }
    return String(decoding: bytes, as: UTF8.self)
  }

  private static func selfInfoPacket() -> Data {
    var reply = Data([ResponseCode.selfInfo.rawValue, 1, 22, 22])
    reply.append(Data(repeating: 0xA1, count: ProtocolLimits.publicKeySize))
    reply.append(Data(repeating: 0, count: 12))
    for value: UInt32 in [915_000, 125_000] {
      reply.append(withUnsafeBytes(of: value.littleEndian) { Data($0) })
    }
    reply.append(contentsOf: [7, 5])
    reply.append(contentsOf: "Contract Radio".utf8)
    return reply
  }
}
