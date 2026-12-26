import Foundation
@testable import MC1Services

actor ConnectionTestRadioTransport: iOSMeshTransport, WiFiMeshTransport {
  private enum Gate: Hashable { case connect, submission, completion, disconnect, commandSubmission(UInt8) }
  private var heldGates: Set<Gate> = []
  private var waiters: [Gate: [CheckedContinuation<Void, Never>]] = [:]
  private var heldReplyCodes: Set<UInt8> = []
  private var heldReplies: [UInt8: [Data]] = [:]
  private var rejection: [UInt8: (remaining: Int, code: UInt8)] = [:]
  private var cliResponses: [String: String] = [:]
  private var cliResponder: (@Sendable (String) -> String?)?
  private var heldCLICommands: Set<String> = []
  private var heldCLIReplies: [String: [Data]] = [:]
  private var responsePackets: [UInt8: [Data]] = [:]
  private var responseSequences: [UInt8: [[Data]]] = [:]
  private var channels: [UInt8: (name: String, secret: Data)] = [:]
  private var contacts: [Data: Data] = [:]
  private var devicePublicKeys: [UUID: Data] = [:]
  private var identityImportPublicKey: Data?
  private var importedPublicKey: Data?
  private var selfInfoName = "Test Radio"
  private var selfInfoTxPower: UInt8 = 22
  private var selfInfoCoordinates = Data(repeating: 0, count: 8)
  private var selfInfoOtherParams = Data(repeating: 0, count: 4)
  private var selfInfoRadio = Data(PacketBuilder.setRadio(
    frequency: 915, bandwidth: 125, spreadingFactor: 7, codingRate: 5
  ).dropFirst())
  private var holdsLoginResults = false
  private var heldLoginResults: [Data] = []
  private var stream: AsyncStream<Data>
  private var continuation: AsyncStream<Data>.Continuation
  private var streamNeedsRenewal = false
  private var deviceID: UUID?
  private var generation: UInt64 = 0
  private var originTime = CFAbsoluteTimeGetCurrent()
  private var binding: SessionTransportBinding?
  private var lifecycleHandler: (@Sendable (BLELifecycleEvent) -> Void)?
  private var socketDisconnectionHandler: (@Sendable (Error?, CFAbsoluteTime) -> Void)?
  private var connectError: (any Error)?
  private var sendError: (any Error)?
  private var commandSendErrors: [UInt8: any Error] = [:]
  private var postSubmissionSendErrors: [UInt8: any Error] = [:]
  private var recovering = false
  let publicKey: Data
  let firmwareVersion: UInt8
  let maxChannels: UInt8
  private(set) var connectionInfo: (host: String, port: UInt16)?
  private(set) var isConnected = false
  private(set) var connectCount = 0
  private(set) var disconnectCount = 0
  private(set) var sentData: [Data] = []
  private var lastYieldedByCommand: [UInt8: Data] = [:]
  private(set) var yieldedChannelInfoCount = 0
  private(set) var failedSendCount = 0
  private(set) var sessionDeviceIDs: [UUID] = []
  private(set) var cliCommands: [String] = []
  private(set) var timeReads = 0
  private(set) var timeWrites = 0
  private(set) var channelWriteIndices: [UInt8] = []
  private(set) var unconfiguredChannelSendCount = 0
  var radioTime = Date()

  init(
    publicKey: Data = Data(repeating: 1, count: 32),
    firmwareVersion: UInt8 = 14,
    maxChannels: UInt8 = 1,
    nodeName: String = "Test Radio"
  ) {
    self.publicKey = publicKey
    self.firmwareVersion = firmwareVersion
    self.maxChannels = maxChannels
    selfInfoName = nodeName
    (stream, continuation) = AsyncStream.makeStream(of: Data.self)
  }

  var receivedData: AsyncStream<Data> {
    stream
  }

  var connectIsHeld: Bool {
    waiters[.connect]?.isEmpty == false
  }

  var submissionIsHeld: Bool {
    waiters[.submission]?.isEmpty == false
  }

  var sendCompletionIsHeld: Bool {
    waiters[.completion]?.isEmpty == false
  }

  var disconnectIsHeld: Bool {
    waiters[.disconnect]?.isEmpty == false
  }

  var hasLifecycleHandler: Bool {
    lifecycleHandler != nil
  }

  var heldLoginResultCount: Int {
    heldLoginResults.count
  }

  var lifecycleOrigin: BLELifecycleOrigin? {
    guard let deviceID, isConnected || recovering else { return nil }
    return BLELifecycleOrigin(deviceID: deviceID, generation: generation, eventTime: originTime)
  }

  func primePhysicalLink(deviceID: UUID, generation: UInt64 = 1, recovering: Bool = false) {
    self.deviceID = deviceID
    self.generation = generation
    originTime = CFAbsoluteTimeGetCurrent()
    self.recovering = recovering
    isConnected = !recovering
  }

  func releaseAllGates() {
    for gate in heldGates {
      release(gate)
    }
    let replies = heldReplies.values.flatMap(\.self)
    heldReplies.removeAll()
    heldReplyCodes.removeAll()
    for reply in replies {
      continuation.yield(reply)
    }
    let cliReplies = heldCLIReplies.values.flatMap(\.self)
    heldCLICommands.removeAll()
    heldCLIReplies.removeAll()
    for reply in cliReplies {
      continuation.yield(reply)
    }
    releaseLoginResults()
  }

  func setDeviceID(_ id: UUID) {
    deviceID = id
  }

  func setPublicKey(_ key: Data, for deviceID: UUID) {
    devicePublicKeys[deviceID] = key
  }

  func setIdentityImportPublicKey(_ key: Data) {
    identityImportPublicKey = key
  }

  func setConnectionInfo(host: String, port: UInt16) {
    connectionInfo = (host, port)
  }

  func setConnectError(_ error: (any Error)?) {
    connectError = error
  }

  func setSendError(_ error: (any Error)?) {
    sendError = error
  }

  func setSendError(_ error: (any Error)?, for command: CommandCode) {
    commandSendErrors[command.rawValue] = error
  }

  func failNextSendAfterSubmission(_ command: CommandCode, error: any Error) {
    postSubmissionSendErrors[command.rawValue] = error
  }

  func setCLIResponse(_ command: String, response: String) {
    cliResponses[command] = response
  }

  func setCLIResponder(_ responder: @escaping @Sendable (String) -> String?) {
    cliResponder = responder
  }

  func clearCLICommands() {
    cliCommands.removeAll()
  }

  func holdCLIReplies(for command: String) {
    heldCLICommands.insert(command)
  }

  func heldCLIReplyCount(for command: String) -> Int {
    heldCLIReplies[command]?.count ?? 0
  }

  func releaseCLIReplies(for command: String) {
    heldCLICommands.remove(command)
    for reply in heldCLIReplies.removeValue(forKey: command) ?? [] {
      continuation.yield(reply)
    }
  }

  static func splitCLICommand(_ command: String) -> (prefix: String, command: String) {
    let bytes = Array(command.utf8.prefix(while: { $0 != 0 }).drop(while: { $0 == 0x20 }))
    guard bytes.count > 4, bytes[2] == 0x7C else {
      return ("", String(decoding: bytes, as: UTF8.self))
    }
    return (String(decoding: bytes.prefix(3), as: UTF8.self), String(decoding: bytes.dropFirst(3), as: UTF8.self))
  }

  func setChannel(index: UInt8, name: String, secret: Data) {
    channels[index] = (name, secret)
  }

  func setContact(_ contact: MeshContact) {
    _ = responses(to: PacketBuilder.updateContact(contact))
  }

  func channelMatches(index: UInt8, secret: Data) -> Bool {
    channels[index]?.secret == secret
  }

  func isChannelConfigured(index: UInt8) -> Bool {
    guard let channel = channels[index] else { return false }
    return !channel.name.isEmpty || channel.secret.contains { $0 != 0 }
  }

  func setResponsePackets(for command: CommandCode, packets: [Data]) {
    responsePackets[command.rawValue] = packets
  }

  func enqueueResponsePackets(for command: CommandCode, packets: [Data]) {
    responseSequences[command.rawValue, default: []].append(packets)
  }

  func latestCommandExchange() -> (sent: Bool, response: Data?) {
    guard let code = sentData.last?.first else { return (false, nil) }
    return (true, lastYieldedByCommand[code])
  }

  func setRadioTime(_ date: Date) {
    radioTime = date
  }

  func setTelemetryModeBase(_ mode: UInt8) {
    let mask = OtherParamsIntent.telemetryModeMask
    selfInfoOtherParams[2] = (selfInfoOtherParams[2] & ~mask) | (mode & mask)
  }

  func setAdvertLocationPolicy(_ policy: UInt8) {
    selfInfoOtherParams[1] = policy
  }

  func rejectNext(_ command: CommandCode, count: Int = 1, code: UInt8 = 1) {
    rejection[command.rawValue] = (count, code)
  }

  func holdConnect() {
    heldGates.insert(.connect)
  }

  func releaseConnect() {
    release(.connect)
  }

  func holdDisconnect() {
    heldGates.insert(.disconnect)
  }

  func releaseDisconnect() {
    release(.disconnect)
  }

  func holdNextSubmission() {
    heldGates.insert(.submission)
  }

  func releaseSubmission() {
    release(.submission)
  }

  func holdNextSendCompletion() {
    heldGates.insert(.completion)
  }

  func releaseSendCompletion() {
    release(.completion)
  }

  func holdReplies(for command: CommandCode) {
    heldReplyCodes.insert(command.rawValue)
  }

  func heldReplyCount(for command: CommandCode) -> Int {
    heldReplies[command.rawValue]?.count ?? 0
  }

  func holdSubmissions(for command: CommandCode) {
    heldGates.insert(.commandSubmission(command.rawValue))
  }

  func submissionIsHeld(for command: CommandCode) -> Bool {
    waiters[.commandSubmission(command.rawValue)]?.isEmpty == false
  }

  func releaseSubmissions(for command: CommandCode) {
    release(.commandSubmission(command.rawValue))
  }

  func holdLoginResults() {
    holdsLoginResults = true
  }

  func releaseLoginResults() {
    holdsLoginResults = false
    let results = heldLoginResults
    heldLoginResults.removeAll()
    for result in results {
      continuation.yield(result)
    }
  }

  func releaseReplies(for command: CommandCode) {
    heldReplyCodes.remove(command.rawValue)
    for reply in heldReplies.removeValue(forKey: command.rawValue) ?? [] {
      continuation.yield(reply)
      lastYieldedByCommand[command.rawValue] = reply
    }
  }

  func releaseNextHeldReply(for command: CommandCode) {
    guard var queued = heldReplies[command.rawValue], !queued.isEmpty else { return }
    let reply = queued.removeFirst()
    heldReplies[command.rawValue] = queued
    continuation.yield(reply)
    lastYieldedByCommand[command.rawValue] = reply
  }

  func discardHeldReplies(for command: CommandCode) {
    heldReplies[command.rawValue] = []
  }

  func sentCount(for command: CommandCode) -> Int {
    sentData.count { $0.first == command.rawValue }
  }

  func makeSessionTransport(deviceID: UUID, binding: SessionTransportBinding) -> SessionBoundTransport {
    try? binding.performIfActive {
      if self.binding !== binding { self.binding?.revoke() }
      self.deviceID = deviceID
      self.sessionDeviceIDs.append(deviceID)
      self.binding = binding
    }
    return SessionBoundTransport(transport: self, binding: binding)
  }

  func connect() async throws {
    try await performConnect(binding: nil)
  }

  func connect(sessionBinding: SessionTransportBinding) async throws {
    try sessionBinding.performIfActive {
      if binding !== sessionBinding { binding?.revoke(); binding = sessionBinding }
    }
    try await performConnect(binding: sessionBinding)
  }

  private func performConnect(binding: SessionTransportBinding?) async throws {
    try binding?.checkActive()
    if isConnected { return }
    connectCount += 1
    await wait(.connect)
    try binding?.checkActive()
    if let connectError { throw connectError }
    if streamNeedsRenewal { refreshDataStream() }
    let submit = {
      self.isConnected = true
      self.recovering = false
      self.generation += 1
      self.originTime = CFAbsoluteTimeGetCurrent()
    }
    if let binding { try binding.performIfActive(submit) } else { submit() }
  }

  func disconnect() async {
    disconnectCount += 1
    await wait(.disconnect)
    isConnected = false
    recovering = false
    continuation.finish()
    streamNeedsRenewal = true
  }

  func disconnect(sessionBinding: SessionTransportBinding) async {
    guard binding === sessionBinding else { return }
    await disconnect()
  }

  func cancelPendingEstablishment(sessionBinding: SessionTransportBinding) {
    guard binding === sessionBinding, !isConnected else { return }
    release(.connect)
  }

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

  func send(_ data: Data) async throws {
    try await performSend(data, binding: nil)
  }

  func send(_ data: Data, sessionBinding: SessionTransportBinding) async throws {
    try await performSend(data, binding: sessionBinding)
  }

  func sendWithoutResponse(_ data: Data, sessionBinding: SessionTransportBinding) async throws {
    try await performSend(data, binding: sessionBinding)
  }

  private func performSend(_ data: Data, binding: SessionTransportBinding?) async throws {
    if let code = data.first { await wait(.commandSubmission(code)) }
    await wait(.submission)
    try binding?.checkActive()
    guard isConnected else { throw MeshTransportError.notConnected }
    if let error = data.first.flatMap({ commandSendErrors[$0] }) {
      failedSendCount += 1
      throw error
    }
    if let sendError {
      failedSendCount += 1
      throw sendError
    }
    let submit = {
      let responses = self.receiveFramedCommand(data)
      guard let code = data.first else { return }
      var delivered: Data?
      for response in responses {
        if self.holdsLoginResults, response.first == ResponseCode.loginSuccess.rawValue {
          self.heldLoginResults.append(response)
        } else if code == CommandCode.runCliCommand.rawValue,
                  self.heldCLICommands.contains(Self.splitCLICommand(String(decoding: data.dropFirst(), as: UTF8.self)).command) {
          let command = Self.splitCLICommand(String(decoding: data.dropFirst(), as: UTF8.self)).command
          self.heldCLIReplies[command, default: []].append(response)
        } else if self.heldReplyCodes.contains(code) {
          self.heldReplies[code, default: []].append(response)
        } else {
          delivered = response
          if code == CommandCode.getChannel.rawValue, response.first == ResponseCode.channelInfo.rawValue {
            self.yieldedChannelInfoCount += 1
          }
          self.continuation.yield(response)
        }
      }
      if let delivered {
        self.lastYieldedByCommand[code] = delivered
      } else {
        self.lastYieldedByCommand.removeValue(forKey: code)
      }
    }
    if let binding { try binding.performIfActive(submit) } else { submit() }
    let postSubmissionError = data.first.flatMap { postSubmissionSendErrors.removeValue(forKey: $0) }
    await wait(.completion)
    if let postSubmissionError {
      failedSendCount += 1
      throw postSubmissionError
    }
  }

  func setLifecycleHandler(_ handler: @escaping @Sendable (BLELifecycleEvent) -> Void) {
    lifecycleHandler = handler
  }

  func setDisconnectionHandler(_ handler: @escaping @Sendable (Error?, CFAbsoluteTime) -> Void) {
    socketDisconnectionHandler = handler
  }

  func simulateAutoReconnecting(deviceID: UUID) {
    self.deviceID = deviceID
    binding?.revoke()
    isConnected = false
    recovering = true
    generation += 1
    originTime = CFAbsoluteTimeGetCurrent()
    continuation.finish()
    lifecycleHandler?(.autoReconnecting(lifecycleOrigin!, errorInfo: "radio link lost"))
  }

  func simulateReconnected() {
    guard let deviceID else { return }
    isConnected = true
    recovering = false
    refreshDataStream()
    let origin = BLELifecycleOrigin(deviceID: deviceID, generation: generation, eventTime: CFAbsoluteTimeGetCurrent())
    lifecycleHandler?(.reconnected(origin))
  }

  func simulateRemoteLoss(error: BLEError? = nil) {
    let timestamp = CFAbsoluteTimeGetCurrent()
    binding?.revoke()
    if let deviceID {
      let origin = BLELifecycleOrigin(deviceID: deviceID, generation: generation, eventTime: timestamp)
      lifecycleHandler?(.remoteLinkLost(origin))
      lifecycleHandler?(.disconnected(origin, error: error))
    }
    isConnected = false
    continuation.finish()
    streamNeedsRenewal = true
    socketDisconnectionHandler?(error, timestamp)
  }

  func simulateSocketReceiveLoss(error: (any Error)? = MeshTransportError.notConnected) {
    isConnected = false
    continuation.finish()
    streamNeedsRenewal = true
    socketDisconnectionHandler?(error, CFAbsoluteTimeGetCurrent())
  }

  func inject(_ packet: Data) {
    continuation.yield(packet)
  }

  func receiveFramedCommand(_ data: Data) -> [Data] {
    sentData.append(data)
    return responses(to: data)
  }

  private func wait(_ gate: Gate) async {
    guard heldGates.contains(gate) else { return }
    await withCheckedContinuation { waiters[gate, default: []].append($0) }
  }

  private func release(_ gate: Gate) {
    heldGates.remove(gate)
    let pending = waiters.removeValue(forKey: gate) ?? []
    for continuation in pending {
      continuation.resume()
    }
  }

  private func responses(to data: Data) -> [Data] {
    guard let rawCode = data.first, let code = CommandCode(rawValue: rawCode) else { return [] }
    if responseSequences[rawCode]?.isEmpty == false {
      return responseSequences[rawCode]!.removeFirst()
    }
    if let reject = rejection[rawCode], reject.remaining > 0 {
      rejection[rawCode] = (reject.remaining - 1, reject.code)
      return [Data([ResponseCode.error.rawValue, reject.code])]
    }
    if let packets = responsePackets[rawCode] { return packets }
    if let response = configurationResponse(to: code, data: data) { return [response] }
    switch code {
    case .deviceQuery:
      var reply = Data([ResponseCode.deviceInfo.rawValue, firmwareVersion, 50, maxChannels])
      reply.append(Data(repeating: 0, count: 76))
      return [reply]
    case .getContacts:
      let count = UInt32(contacts.count).littleEndian
      let start = Data([ResponseCode.contactStart.rawValue]) + withUnsafeBytes(of: count) { Data($0) }
      let rows = contacts.sorted { $0.key.lexicographicallyPrecedes($1.key) }.map {
        Data([ResponseCode.contact.rawValue]) + $0.value
      }
      return [start] + rows + [Data([ResponseCode.contactEnd.rawValue, 1, 0, 0, 0])]
    case .getContactByKey:
      let key = Data(data.dropFirst().prefix(ProtocolLimits.publicKeySize))
      guard let contact = contacts[key] else {
        return [Data([ResponseCode.error.rawValue, ProtocolError.notFound.rawValue])]
      }
      return [Data([ResponseCode.contact.rawValue]) + contact]
    case .updateContact:
      guard data.count >= 144 else { return [Data([ResponseCode.error.rawValue, 1])] }
      let key = Data(data.dropFirst().prefix(32))
      contacts[key] = Data(data.dropFirst().prefix(143)) + Data([1, 0, 0, 0])
      return [Data([ResponseCode.ok.rawValue])]
    case .getChannel:
      let index = data.count > 1 ? data[1] : 0
      let channel = channels[index]
      let name = Data((channel?.name ?? "").utf8.prefix(32))
      let secret = Data((channel?.secret ?? Data()).prefix(16))
      return [Data([ResponseCode.channelInfo.rawValue, index])
        + name + Data(repeating: 0, count: 32 - name.count)
        + secret + Data(repeating: 0, count: 16 - secret.count)]
    case .setChannel:
      guard data.count >= 50 else {
        return [Data([ResponseCode.error.rawValue, 1])]
      }
      let index = data[1]
      let name = String(decoding: data.dropFirst(2).prefix(32).prefix { $0 != 0 }, as: UTF8.self)
      channels[index] = (name, Data(data.dropFirst(34).prefix(16)))
      channelWriteIndices.append(index)
      return [Data([ResponseCode.ok.rawValue])]
    case .sendChannelMessage:
      if data.count > 2, !isChannelConfigured(index: data[2]) { unconfiguredChannelSendCount += 1 }
      return [Data([ResponseCode.ok.rawValue])]
    case .getMessage: return [Data([ResponseCode.noMoreMessages.rawValue])]
    case .getAutoAddConfig: return [Data([ResponseCode.autoAddConfig.rawValue, 0])]
    case .getDefaultFloodScope: return [Data([ResponseCode.defaultFloodScope.rawValue])]
    case .getBattery: return [Data([ResponseCode.battery.rawValue, 0x74, 0x0E])]
    case .exportPrivateKey: return [Data([ResponseCode.disabled.rawValue])]
    case .getTime:
      timeReads += 1
      var reply = Data([ResponseCode.currentTime.rawValue])
      reply.append(withUnsafeBytes(of: UInt32(max(0, radioTime.timeIntervalSince1970)).littleEndian) { Data($0) })
      return [reply]
    case .setTime:
      timeWrites += 1
      if data.count >= 5 {
        let seconds = data.dropFirst().prefix(4).enumerated().reduce(UInt32(0)) { value, element in
          value | (UInt32(element.element) << (8 * element.offset))
        }
        radioTime = Date(timeIntervalSince1970: TimeInterval(seconds))
      }
      return [Data([ResponseCode.ok.rawValue])]
    case .runCliCommand:
      return cliResponsePackets(for: data)
    case .sendLogin:
      let publicKey = Data(data.dropFirst().prefix(ProtocolLimits.publicKeySize))
      guard publicKey.count == ProtocolLimits.publicKeySize, contacts[publicKey] != nil else {
        return [Data([ResponseCode.error.rawValue, ProtocolError.notFound.rawValue])]
      }
      let destination = Data(publicKey.prefix(6))
      return [
        Data([ResponseCode.messageSent.rawValue, 0, 1, 2, 3, 4, 0x88, 0x13, 0, 0]),
        Data([ResponseCode.loginSuccess.rawValue, 0]) + destination
      ]
    case .factoryReset:
      return []
    default: return [Data([ResponseCode.ok.rawValue])]
    }
  }

  private func cliResponsePackets(for data: Data) -> [Data] {
    let command = String(decoding: data.dropFirst(), as: UTF8.self)
    cliCommands.append(command)
    let parsed = Self.splitCLICommand(command)
    if parsed.command == PacketBuilder.powerOffCommand, cliResponses[command] == nil { return [] }
    let firmwareCommand = String(decoding: command.utf8.prefix(while: { $0 != 0 }), as: UTF8.self)
    if let raw = cliResponder?(firmwareCommand) {
      let text = parsed.prefix.isEmpty || raw.hasPrefix(parsed.prefix) ? raw : parsed.prefix + raw
      return [Data([ResponseCode.cliReply.rawValue]) + Data(text.utf8)]
    }
    let body = cliResponses[command] ?? cliResponses[parsed.command]
      ?? (parsed.command.hasPrefix("get ") ? "> 0" : "OK")
    let text = parsed.prefix.isEmpty || body.hasPrefix(parsed.prefix) ? body : parsed.prefix + body
    return [Data([ResponseCode.cliReply.rawValue]) + Data(text.utf8)]
  }

  private func configurationResponse(to code: CommandCode, data: Data) -> Data? {
    switch code {
    case .importPrivateKey:
      if let identityImportPublicKey {
        importedPublicKey = identityImportPublicKey
        if let deviceID { devicePublicKeys[deviceID] = identityImportPublicKey }
      }
      return Data([ResponseCode.ok.rawValue])
    case .setName:
      selfInfoName = String(decoding: data.dropFirst().prefix { $0 != 0 }, as: UTF8.self)
      return Data([ResponseCode.ok.rawValue])
    case .setCoordinates:
      if data.count >= 9 { selfInfoCoordinates = Data(data.dropFirst().prefix(8)) }
      return Data([ResponseCode.ok.rawValue])
    case .setOtherParams:
      if data.count >= 4 {
        if data.count >= 5 { selfInfoOtherParams[0] = data[4] }
        selfInfoOtherParams[1] = data[3]
        selfInfoOtherParams[2] = data[2]
        selfInfoOtherParams[3] = data[1]
      }
      return Data([ResponseCode.ok.rawValue])
    case .setRadio:
      if data.count >= 11 { selfInfoRadio = Data(data.dropFirst().prefix(10)) }
      return Data([ResponseCode.ok.rawValue])
    case .setTxPower:
      if data.count >= 2 { selfInfoTxPower = data[1] }
      return Data([ResponseCode.ok.rawValue])
    case .resetPath:
      guard data.count >= 33 else { return Data([ResponseCode.error.rawValue, 1]) }
      let key = Data(data.dropFirst().prefix(ProtocolLimits.publicKeySize))
      if var contact = contacts[key], contact.count >= 99 {
        contact[34] = PacketBuilder.floodPathSentinel
        contact.replaceSubrange(35..<99, with: Data(repeating: 0, count: 64))
        contacts[key] = contact
      }
      return Data([ResponseCode.ok.rawValue])
    case .appStart: return selfInfoPacket()
    case .sendMessage: return Data([ResponseCode.messageSent.rawValue, 0, 1, 2, 3, 4, 0x88, 0x13, 0, 0])
    default: return nil
    }
  }

  private func selfInfoPacket() -> Data {
    var reply = Data([ResponseCode.selfInfo.rawValue, 1, selfInfoTxPower, 22])
    reply.append(deviceID.flatMap { devicePublicKeys[$0] } ?? importedPublicKey ?? publicKey)
    reply.append(selfInfoCoordinates)
    reply.append(selfInfoOtherParams)
    reply.append(selfInfoRadio)
    reply.append(contentsOf: selfInfoName.utf8)
    return reply
  }
}

private final class WeakRadioConfigurationTransportProxy: iOSMeshTransport, @unchecked Sendable {
  private weak var target: RadioConfigurationTestTransport?

  init(target: RadioConfigurationTestTransport) {
    self.target = target
  }

  var isConnected: Bool {
    get async { await target?.isConnected ?? false }
  }

  var receivedData: AsyncStream<Data> {
    get async {
      guard let target else { return AsyncStream { $0.finish() } }
      return await target.receivedData
    }
  }

  var lifecycleOrigin: BLELifecycleOrigin? {
    get async { await target?.lifecycleOrigin }
  }

  func setLifecycleHandler(_ handler: @escaping @Sendable (BLELifecycleEvent) -> Void) async {
    await target?.setLifecycleHandler(handler)
  }

  func makeSessionTransport(deviceID: UUID, binding: SessionTransportBinding) async -> SessionBoundTransport {
    await target?.bindSession(deviceID: deviceID, binding: binding)
    return SessionBoundTransport(transport: self, binding: binding)
  }

  func connect() async throws {
    guard let target else { throw MeshTransportError.notConnected }
    try await target.connect()
  }

  func connect(sessionBinding: SessionTransportBinding) async throws {
    guard let target else { throw MeshTransportError.notConnected }
    try await target.connect(sessionBinding: sessionBinding)
  }

  func disconnect() async {
    await target?.disconnect()
  }

  func disconnect(sessionBinding: SessionTransportBinding) async {
    await target?.disconnect(sessionBinding: sessionBinding)
  }

  func cancelPendingEstablishment(sessionBinding: SessionTransportBinding) async {
    await target?.cancelPendingEstablishment(sessionBinding: sessionBinding)
  }

  func cancelUnsubmittedWrites(sessionBinding: SessionTransportBinding) async {
    await target?.cancelUnsubmittedWrites(sessionBinding: sessionBinding)
  }

  func refreshDataStream() async {
    await target?.refreshDataStream()
  }

  func refreshDataStream(sessionBinding: SessionTransportBinding) async {
    await target?.refreshDataStream(sessionBinding: sessionBinding)
  }

  func receivedData(sessionBinding: SessionTransportBinding) async -> AsyncStream<Data> {
    guard let target else { return AsyncStream { $0.finish() } }
    return await target.receivedData(sessionBinding: sessionBinding)
  }

  func send(_ data: Data) async throws {
    guard let target else { throw MeshTransportError.notConnected }
    try await target.send(data)
  }

  func send(_ data: Data, sessionBinding: SessionTransportBinding) async throws {
    guard let target else { throw MeshTransportError.notConnected }
    try await target.send(data, sessionBinding: sessionBinding)
  }

  func sendWithoutResponse(_ data: Data, sessionBinding: SessionTransportBinding) async throws {
    guard let target else { throw MeshTransportError.notConnected }
    try await target.sendWithoutResponse(data, sessionBinding: sessionBinding)
  }
}

actor RadioConfigurationTestTransport: iOSMeshTransport {
  enum WiFiFailure: Sendable {
    case rejected
    case timeoutBeforeApply
    case timeoutAfterApply
  }

  private let clock = TestRustClock()
  private var container: TestRustContainer?
  private var bridge: AppleRustEngineBridge?
  private var connectedRadioID: UUID?
  private var seededPeripheralID: UUID?
  private var isHandshaking = false
  private var preservesRawCLICommands: Bool

  private var stream: AsyncStream<Data>
  private var continuation: AsyncStream<Data>.Continuation
  private var streamNeedsRenewal = false
  private var deviceID: UUID?
  private var generation: UInt64 = 0
  private var originTime = CFAbsoluteTimeGetCurrent()
  private var binding: SessionTransportBinding?
  private var lifecycleHandler: (@Sendable (BLELifecycleEvent) -> Void)?

  private var selfName: String
  private var selfTxPower: Int8
  private let selfPublicKey: Data
  private var selfLatitude: Double
  private var selfLongitude: Double
  private var selfMultiAcks: UInt8
  private var selfManualAddContacts: Bool
  private var selfTelemetry: UInt8 = 0
  private var selfAdvertLocationPolicy: UInt8 = 0
  private var selfFreqKHz: UInt32
  private var selfBwHz: UInt32
  private var selfSF: UInt8
  private var selfCR: UInt8
  private let capVersion: String
  private let capFirmwareBuild: String
  private let capModel: String
  private var capPathHashMode: UInt8
  private let capFirmwareVersion: UInt8
  private let batteryMillivolts: Int
  private var deviceTime: Date
  private var customVars: [String: String]

  private var suppressWrites = false
  private var acceptCustomVarWrites = true
  private var latitudeAfterGPSOff: Double?
  private var longitudeAfterGPSOff: Double?
  private var nextSetCustomVarErrorCode: UInt8?
  private var nextGetCustomVarsErrorCode: UInt8?

  private(set) var isConnected = false
  private(set) var readCount = 0
  private(set) var rebootCalled = false
  private(set) var rebootCallCount = 0
  private var rebootError: (any Error)?
  private(set) var setNameCalls: [String] = []
  private(set) var setTxPowerCalls: [Int8] = []
  private(set) var setPathHashModeCalls: [UInt8] = []
  private(set) var setTimeCalls: [Date] = []
  private(set) var setRadioCalls: [(frequency: Double, bandwidth: Double, spreadingFactor: UInt8, codingRate: UInt8)] = []
  private(set) var setCoordinatesCalls: [(latitude: Double, longitude: Double)] = []
  private(set) var setCustomVarCalls: [(key: String, value: String)] = []
  private(set) var appliedOtherParamsIntents: [OtherParamsIntent] = []
  private(set) var operationTrace: [String] = []
  private(set) var runCliCommandCalls: [String] = []

  private(set) var heldCLICommand: String?
  private var heldRawCLICommand: String?
  private var cliReply = "OK"
  private var cliReplyQueue: [String] = []
  private var cliError: (any Error)?
  private var deferredCLIFailures: [(remaining: Int, error: any Error)] = []
  private var holdNextCLI = false
  private var holdSkip: Int?
  private var wiFiFirmware: RadioWiFiFirmware?
  private var heldWiFiReply: String?
  private var wiFiFailures: [String: WiFiFailure] = [:]

  init(
    name: String = "TestDevice",
    txPower: Int8 = 20,
    publicKey: Data = Data(repeating: 0x01, count: 32),
    latitude: Double = 0,
    longitude: Double = 0,
    multiAcks: UInt8 = 0,
    manualAddContacts: Bool = false,
    radioFrequency: Double = 869.525,
    radioBandwidth: Double = 250,
    radioSpreadingFactor: UInt8 = 11,
    radioCodingRate: UInt8 = 5,
    version: String = "1.13.0",
    firmwareBuild: String = "testbuild",
    model: String = "TestBoard",
    pathHashMode: UInt8 = 0,
    firmwareVersion: UInt8 = 14,
    batteryMillivolts: Int = 3700,
    deviceTime: Date = Date(timeIntervalSince1970: 0),
    customVars: [String: String] = [:],
    preservesRawCLICommands: Bool = false
  ) {
    selfName = name
    selfTxPower = txPower
    if publicKey.count == ProtocolLimits.publicKeySize {
      selfPublicKey = publicKey
    } else {
      selfPublicKey = publicKey + Data(repeating: 0, count: max(0, ProtocolLimits.publicKeySize - publicKey.count))
    }
    selfLatitude = latitude
    selfLongitude = longitude
    selfMultiAcks = multiAcks
    selfManualAddContacts = manualAddContacts
    selfFreqKHz = UInt32((radioFrequency * 1000.0).rounded())
    selfBwHz = UInt32((radioBandwidth * 1000.0).rounded())
    selfSF = radioSpreadingFactor
    selfCR = radioCodingRate
    capVersion = version
    capFirmwareBuild = firmwareBuild
    capModel = model
    capPathHashMode = pathHashMode
    capFirmwareVersion = firmwareVersion
    self.batteryMillivolts = batteryMillivolts
    self.deviceTime = deviceTime
    self.customVars = customVars
    self.preservesRawCLICommands = preservesRawCLICommands
    (stream, continuation) = AsyncStream.makeStream(of: Data.self)
  }

  deinit {
    bridge?.close()
    container?.shutdown()
  }

  func makeSettingsService(
    radioID: UUID? = nil,
    radioWiFiState: RadioWiFiState? = nil
  ) async -> SettingsService {
    let targetRadioID = radioWiFiState?.radioID ?? radioID ?? connectedRadioID ?? UUID()
    let opened: TestRustContainer
    if let existing = container {
      opened = existing
    } else {
      guard let created = try? TestRustContainer(clock: clock) else {
        preconditionFailure("Failed to open TestRustContainer")
      }
      container = created
      opened = created
      let store = PersistenceStore(modelContainer: created)
      let peripheralID = UUID()
      seededPeripheralID = peripheralID
      let seed = DeviceDTO(
        id: peripheralID,
        radioID: targetRadioID,
        publicKey: selfPublicKey,
        nodeName: selfName,
        firmwareVersion: capFirmwareVersion,
        firmwareVersionString: capVersion,
        manufacturerName: capModel,
        buildDate: capFirmwareBuild,
        maxContacts: 100,
        maxChannels: 8,
        frequency: selfFreqKHz,
        bandwidth: selfBwHz,
        spreadingFactor: selfSF,
        codingRate: selfCR,
        txPower: selfTxPower,
        maxTxPower: 30,
        latitude: selfLatitude,
        longitude: selfLongitude,
        blePin: 0,
        pathHashMode: capPathHashMode,
        manualAddContacts: selfManualAddContacts,
        multiAcks: selfMultiAcks,
        telemetryModeBase: selfTelemetry & 3,
        telemetryModeLoc: (selfTelemetry >> 2) & 3,
        telemetryModeEnv: (selfTelemetry >> 4) & 3,
        advertLocationPolicy: selfAdvertLocationPolicy,
        lastConnected: Date(),
        lastContactSync: 0,
        isActive: true,
        ocvPreset: nil,
        customOCVArrayString: nil,
        connectionMethods: [.bluetooth(peripheralUUID: peripheralID, displayName: nil)]
      )
      try? await store.saveDevice(seed)
    }
    if bridge == nil {
      let peripheralID = seededPeripheralID ?? UUID()
      seededPeripheralID = peripheralID
      isHandshaking = true
      let proxy = WeakRadioConfigurationTransportProxy(target: self)
      if let (connectedBridge, resolvedID) = try? await opened.connectTestRadio(proxy, deviceID: peripheralID) {
        bridge = connectedBridge
        connectedRadioID = resolvedID
      }
      isHandshaking = false
    }
    let resolvedState = radioWiFiState ?? RadioWiFiState(radioID: targetRadioID)
    return SettingsService(host: opened.host, radioID: targetRadioID, radioWiFiState: resolvedState)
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

  fileprivate func bindSession(deviceID: UUID, binding: SessionTransportBinding) {
    try? binding.performIfActive {
      if self.binding !== binding { self.binding?.revoke() }
      self.deviceID = deviceID
      self.binding = binding
    }
  }

  func makeSessionTransport(deviceID: UUID, binding: SessionTransportBinding) -> SessionBoundTransport {
    bindSession(deviceID: deviceID, binding: binding)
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

  func send(_ data: Data) async throws {
    try handleSend(data)
  }

  func send(_ data: Data, sessionBinding: SessionTransportBinding) async throws {
    try sessionBinding.checkActive()
    try handleSend(data)
  }

  func sendWithoutResponse(_ data: Data, sessionBinding: SessionTransportBinding) async throws {
    try sessionBinding.checkActive()
    try handleSend(data)
  }

  func setSuppressWrites(_ suppress: Bool) {
    suppressWrites = suppress
  }

  func setPreservesRawCLICommands(_ value: Bool) {
    preservesRawCLICommands = value
  }

  func setAcceptCustomVarWrites(_ accept: Bool) {
    acceptCustomVarWrites = accept
  }

  func setCoordinatesAfterGPSOff(latitude: Double? = nil, longitude: Double? = nil) {
    if let latitude { latitudeAfterGPSOff = latitude }
    if let longitude { longitudeAfterGPSOff = longitude }
  }

  func failNextSetCustomVar(code: UInt8) {
    nextSetCustomVarErrorCode = code
  }

  func failNextGetCustomVars(code: UInt8) {
    nextGetCustomVarsErrorCode = code
  }

  func failReboot(_ error: any Error) {
    rebootError = error
  }

  func failWiFiCommand(_ command: String, with failure: WiFiFailure) {
    wiFiFailures[command] = failure
  }

  func useWiFiFirmware(_ firmware: RadioWiFiFirmware) {
    wiFiFirmware = firmware
  }

  func wiFiBootUses(ssid: String, password: String) -> Bool {
    wiFiFirmware?.bootUses(ssid: ssid, password: password) == true
  }

  func bootWiFiFirmware() {
    wiFiFirmware?.boot()
    bridge?.close()
    bridge = nil
    isConnected = false
    continuation.finish()
    streamNeedsRenewal = true
  }

  func setCLIReply(_ reply: String) {
    cliReply = reply
  }

  func setCLIReplyQueue(_ replies: [String]) {
    cliReplyQueue = replies
    cliReply = "OK"
  }

  func failNextCLICommand(_ error: any Error) {
    cliError = error
  }

  func failCLICommand(after skip: Int, _ error: any Error) {
    deferredCLIFailures.append((remaining: skip, error: error))
  }

  func holdNextCLIReply() {
    holdNextCLI = true
  }

  func holdCLIReply(after skip: Int) {
    holdSkip = skip
  }

  func releaseHeldCLIReply() {
    guard let raw = heldRawCLICommand else { return }
    let reply = heldWiFiReply ?? dequeueCLIReply()
    heldWiFiReply = nil
    heldRawCLICommand = nil
    heldCLICommand = nil
    let reflected = RadioWiFiFirmware.reflectedReply(reply, to: raw)
    continuation.yield(Data([ResponseCode.cliReply.rawValue]) + Data(reflected.utf8))
  }

  private func handleSend(_ data: Data) throws {
    guard isConnected else { throw MeshTransportError.notConnected }
    guard let rawCode = data.first, let code = CommandCode(rawValue: rawCode) else { return }
    if isHandshaking {
      handleHandshakeSend(code: code, data: data)
      return
    }
    if handleReadCommand(code: code) {
      return
    }
    if code == .runCliCommand {
      try handleCLISend(data)
      return
    }
    handleWriteCommand(code: code, data: data)
  }

  private func handleReadCommand(code: CommandCode) -> Bool {
    switch code {
    case .appStart:
      operationTrace.append("sendAppStart")
      readCount += 1
      continuation.yield(selfInfoPacket())
    case .deviceQuery:
      readCount += 1
      continuation.yield(deviceInfoPacket())
    case .getBattery:
      readCount += 1
      let lo = UInt8(batteryMillivolts & 0xFF)
      let hi = UInt8((batteryMillivolts >> 8) & 0xFF)
      continuation.yield(Data([ResponseCode.battery.rawValue, lo, hi]))
    case .getTime:
      readCount += 1
      var reply = Data([ResponseCode.currentTime.rawValue])
      reply.append(contentsOf: Self.uint32LE(UInt32(max(0, deviceTime.timeIntervalSince1970))))
      continuation.yield(reply)
    case .getCustomVars:
      operationTrace.append("getCustomVars")
      readCount += 1
      if let code = nextGetCustomVarsErrorCode {
        nextGetCustomVarsErrorCode = nil
        continuation.yield(Data([ResponseCode.error.rawValue, code]))
        return true
      }
      let encoded = customVars
        .sorted { $0.key < $1.key }
        .map { "\($0.key):\($0.value)" }
        .joined(separator: ",")
      continuation.yield(Data([ResponseCode.customVars.rawValue]) + Data(encoded.utf8))
    case .exportPrivateKey:
      continuation.yield(Data([ResponseCode.disabled.rawValue]))
    case .getStats:
      var reply = Data([ResponseCode.stats.rawValue, 0, 0x74, 0x0E])
      reply.append(contentsOf: Self.uint32LE(1000))
      reply.append(contentsOf: [0, 0, 0])
      continuation.yield(reply)
    default:
      return false
    }
    return true
  }

  private func handleWriteCommand(code: CommandCode, data: Data) {
    switch code {
    case .setTime:
      if data.count >= 5 {
        let secs = Self.readUInt32LE(data, at: 1)
        let date = Date(timeIntervalSince1970: TimeInterval(secs))
        setTimeCalls.append(date)
        if !suppressWrites { deviceTime = date }
      }
      continuation.yield(Data([ResponseCode.ok.rawValue]))
    case .setName:
      let name = String(decoding: data.dropFirst().prefix { $0 != 0 }, as: UTF8.self)
      setNameCalls.append(name)
      if !suppressWrites { selfName = name }
      continuation.yield(Data([ResponseCode.ok.rawValue]))
    case .setCoordinates:
      applySetCoordinates(data)
    case .setTxPower:
      if data.count >= 2 {
        let power = Int8(bitPattern: data[1])
        setTxPowerCalls.append(power)
        if !suppressWrites { selfTxPower = power }
      }
      continuation.yield(Data([ResponseCode.ok.rawValue]))
    case .setRadio:
      applySetRadio(data)
    case .setOtherParams:
      applySetOtherParams(data)
    case .setPathHashMode:
      if data.count >= 3 {
        let mode = data[2]
        setPathHashModeCalls.append(mode)
        if !suppressWrites { capPathHashMode = mode }
      }
      continuation.yield(Data([ResponseCode.ok.rawValue]))
    case .setCustomVar:
      applySetCustomVar(data)
    case .reboot:
      applyReboot()
    case .factoryReset:
      scheduleRebootGraceAdvance()
    default:
      continuation.yield(Data([ResponseCode.ok.rawValue]))
    }
  }

  private func applySetCoordinates(_ data: Data) {
    if data.count >= 9 {
      let latE6 = Int32(bitPattern: Self.readUInt32LE(data, at: 1))
      let lonE6 = Int32(bitPattern: Self.readUInt32LE(data, at: 5))
      let lat = Double(latE6) / 1_000_000.0
      let lon = Double(lonE6) / 1_000_000.0
      operationTrace.append("setCoordinates")
      setCoordinatesCalls.append((lat, lon))
      if !suppressWrites {
        selfLatitude = lat
        selfLongitude = lon
      }
    }
    continuation.yield(Data([ResponseCode.ok.rawValue]))
  }

  private func applySetRadio(_ data: Data) {
    if data.count >= 11 {
      let freqKHz = Self.readUInt32LE(data, at: 1)
      let bwHz = Self.readUInt32LE(data, at: 5)
      let sf = data[9]
      let cr = data[10]
      setRadioCalls.append((Double(freqKHz) / 1000.0, Double(bwHz) / 1000.0, sf, cr))
      if !suppressWrites {
        selfFreqKHz = freqKHz
        selfBwHz = bwHz
        selfSF = sf
        selfCR = cr
      }
    }
    continuation.yield(Data([ResponseCode.ok.rawValue]))
  }

  private func applySetOtherParams(_ data: Data) {
    if data.count >= 4 {
      let manual = data[1] != 0
      let telemetry = data[2]
      let alp = data[3]
      let multiAcks = data.count >= 5 ? data[4] : selfMultiAcks
      appliedOtherParamsIntents.append(
        OtherParamsIntent(
          manualAddContacts: manual != selfManualAddContacts ? manual : nil,
          telemetryModeBase: telemetry & 3,
          telemetryModeLocation: (telemetry >> 2) & 3,
          telemetryModeEnvironment: (telemetry >> 4) & 3,
          advertisementLocationPolicy: alp,
          multiAcks: multiAcks
        )
      )
      if !suppressWrites {
        selfManualAddContacts = manual
        selfTelemetry = telemetry
        selfAdvertLocationPolicy = alp
        selfMultiAcks = multiAcks
      }
    }
    continuation.yield(Data([ResponseCode.ok.rawValue]))
  }

  private func applySetCustomVar(_ data: Data) {
    let pair = String(decoding: data.dropFirst().prefix { $0 != 0 }, as: UTF8.self)
    if let colon = pair.firstIndex(of: ":") {
      let key = String(pair[..<colon])
      let value = String(pair[pair.index(after: colon)...])
      operationTrace.append("setCustomVar(\(key),\(value))")
      setCustomVarCalls.append((key, value))
      if let code = nextSetCustomVarErrorCode {
        nextSetCustomVarErrorCode = nil
        continuation.yield(Data([ResponseCode.error.rawValue, code]))
        return
      }
      if acceptCustomVarWrites, !suppressWrites {
        customVars[key] = value
        if key == "gps", value == "0" {
          if let lat = latitudeAfterGPSOff { selfLatitude = lat }
          if let lon = longitudeAfterGPSOff { selfLongitude = lon }
        }
      }
    }
    continuation.yield(Data([ResponseCode.ok.rawValue]))
  }

  private func applyReboot() {
    rebootCalled = true
    rebootCallCount += 1
    if let error = rebootError {
      switch error {
      case BLEError.notConnected, BLEError.operationTimeout,
           MeshTransportError.notConnected,
           WiFiTransportError.notConnected, WiFiTransportError.sendTimeout:
        scheduleRebootGraceAdvance()
        return
      default:
        continuation.yield(Data([ResponseCode.error.rawValue, ErrorCode.illegalArgument.rawValue]))
        return
      }
    }
    scheduleRebootGraceAdvance()
  }

  private func handleHandshakeSend(code: CommandCode, data: Data) {
    switch code {
    case .deviceQuery:
      continuation.yield(deviceInfoPacket())
    case .appStart:
      continuation.yield(selfInfoPacket())
    case .getContacts:
      continuation.yield(Data([ResponseCode.contactStart.rawValue, 0, 0, 0, 0]))
      continuation.yield(Data([ResponseCode.contactEnd.rawValue, 1, 0, 0, 0]))
    case .getChannel:
      let index = data.count > 1 ? data[1] : 0
      continuation.yield(Data([ResponseCode.channelInfo.rawValue, index]) + Data(repeating: 0, count: 48))
    case .getMessage:
      continuation.yield(Data([ResponseCode.noMoreMessages.rawValue]))
    case .getAutoAddConfig:
      continuation.yield(Data([ResponseCode.autoAddConfig.rawValue, 0]))
    case .getDefaultFloodScope:
      continuation.yield(Data([ResponseCode.defaultFloodScope.rawValue]))
    case .exportPrivateKey:
      continuation.yield(Data([ResponseCode.disabled.rawValue]))
    case .getBattery:
      let lo = UInt8(batteryMillivolts & 0xFF)
      let hi = UInt8((batteryMillivolts >> 8) & 0xFF)
      continuation.yield(Data([ResponseCode.battery.rawValue, lo, hi]))
    case .getTime:
      var reply = Data([ResponseCode.currentTime.rawValue])
      reply.append(contentsOf: Self.uint32LE(UInt32(max(0, deviceTime.timeIntervalSince1970))))
      continuation.yield(reply)
    default:
      continuation.yield(Data([ResponseCode.ok.rawValue]))
    }
  }

  private func handleCLISend(_ data: Data) throws {
    let rawCommand = String(decoding: data.dropFirst().prefix { $0 != 0 }, as: UTF8.self)
    let effective = ConnectionTestRadioTransport.splitCLICommand(rawCommand).command
    runCliCommandCalls.append(preservesRawCLICommands ? rawCommand : effective)

    if let failure = wiFiFailures.removeValue(forKey: rawCommand) ?? wiFiFailures.removeValue(forKey: effective) {
      switch failure {
      case .rejected:
        let text = RadioWiFiFirmware.reflectedReply("Error: rejected", to: rawCommand)
        continuation.yield(Data([ResponseCode.cliReply.rawValue]) + Data(text.utf8))
      case .timeoutBeforeApply:
        scheduleClockTimeoutAdvance(milliseconds: 35000)
      case .timeoutAfterApply:
        _ = wiFiFirmware?.reply(to: rawCommand)
        scheduleClockTimeoutAdvance(milliseconds: 35000)
      }
      return
    }

    if let dueError = takeDueCLIFailure() {
      applyCLIFailure(dueError)
      return
    }
    if let error = cliError {
      cliError = nil
      applyCLIFailure(error)
      return
    }

    if let skip = holdSkip {
      if skip == 0 {
        holdSkip = nil
        parkCLI(rawCommand: rawCommand, effective: effective)
        return
      }
      holdSkip = skip - 1
    }
    if holdNextCLI {
      holdNextCLI = false
      parkCLI(rawCommand: rawCommand, effective: effective)
      return
    }

    let replyText = wiFiFirmware?.reply(to: rawCommand)
      ?? RadioWiFiFirmware.reflectedReply(dequeueCLIReply(), to: rawCommand)
    continuation.yield(Data([ResponseCode.cliReply.rawValue]) + Data(replyText.utf8))
  }

  private func applyCLIFailure(_ error: any Error) {
    if error is CancellationError {
      scheduleClockTimeoutAdvance(milliseconds: 35000)
      return
    }
    scheduleClockTimeoutAdvance(milliseconds: 35000)
  }

  private func scheduleClockTimeoutAdvance(milliseconds: UInt64) {
    let clock = clock
    Task {
      await clock.waitForSleeper()
      clock.advance(milliseconds: milliseconds)
    }
  }

  func simulateLinkDrop(error: BLEError? = nil) {
    let origin = lifecycleOrigin
    let handler = lifecycleHandler
    isConnected = false
    continuation.finish()
    streamNeedsRenewal = true
    guard let origin, let handler else { return }
    handler(.disconnected(origin, error: error))
  }

  private func scheduleRebootGraceAdvance(error: BLEError? = nil) {
    let origin = lifecycleOrigin
    let handler = lifecycleHandler
    isConnected = false
    continuation.finish()
    streamNeedsRenewal = true
    guard let origin, let handler else { return }
    Task {
      await Task.yield()
      handler(.disconnected(origin, error: error))
    }
  }

  private func takeDueCLIFailure() -> (any Error)? {
    defer {
      deferredCLIFailures = deferredCLIFailures.map { (remaining: $0.remaining - 1, error: $0.error) }
    }
    guard let index = deferredCLIFailures.firstIndex(where: { $0.remaining == 0 }) else {
      return nil
    }
    return deferredCLIFailures.remove(at: index).error
  }

  private func parkCLI(rawCommand: String, effective: String) {
    heldRawCLICommand = rawCommand
    let prefix = ConnectionTestRadioTransport.splitCLICommand(rawCommand).prefix
    let isTypedCorrelationPrefix = prefix.utf8.first.map { $0 >= 0x41 && $0 <= 0x5A } == true
    heldCLICommand = (preservesRawCLICommands || (!prefix.isEmpty && !isTypedCorrelationPrefix))
      ? rawCommand
      : effective
    heldWiFiReply = wiFiFirmware?.reply(to: rawCommand)
  }

  private func dequeueCLIReply() -> String {
    if !cliReplyQueue.isEmpty {
      return cliReplyQueue.removeFirst()
    }
    return cliReply
  }

  private func selfInfoPacket() -> Data {
    var payload = Data([1, UInt8(bitPattern: selfTxPower), 30])
    payload.append(selfPublicKey)
    payload.append(contentsOf: Self.uint32LE(UInt32(bitPattern: Int32((selfLatitude * 1_000_000).rounded()))))
    payload.append(contentsOf: Self.uint32LE(UInt32(bitPattern: Int32((selfLongitude * 1_000_000).rounded()))))
    payload.append(selfMultiAcks)
    payload.append(selfAdvertLocationPolicy)
    payload.append(selfTelemetry)
    payload.append(selfManualAddContacts ? 1 : 0)
    payload.append(contentsOf: Self.uint32LE(selfFreqKHz))
    payload.append(contentsOf: Self.uint32LE(selfBwHz))
    payload.append(selfSF)
    payload.append(selfCR)
    payload.append(contentsOf: selfName.utf8)
    return Data([ResponseCode.selfInfo.rawValue]) + payload
  }

  private func deviceInfoPacket() -> Data {
    var payload = Data([ResponseCode.deviceInfo.rawValue, capFirmwareVersion, 50, 8])
    payload.append(contentsOf: [0, 0, 0, 0])
    payload.append(Self.paddedCString(capFirmwareBuild, length: 12))
    payload.append(Self.paddedCString(capModel, length: 40))
    payload.append(Self.paddedCString(capVersion, length: 20))
    payload.append(0)
    payload.append(capPathHashMode)
    return payload
  }

  private static func paddedCString(_ text: String, length: Int) -> Data {
    let bytes = Data(text.utf8.prefix(length))
    return bytes + Data(repeating: 0, count: max(0, length - bytes.count))
  }

  private static func uint32LE(_ value: UInt32) -> [UInt8] {
    [
      UInt8(value & 0xFF),
      UInt8((value >> 8) & 0xFF),
      UInt8((value >> 16) & 0xFF),
      UInt8((value >> 24) & 0xFF),
    ]
  }

  private static func readUInt32LE(_ data: Data, at offset: Int) -> UInt32 {
    UInt32(data[offset])
      | (UInt32(data[offset + 1]) << 8)
      | (UInt32(data[offset + 2]) << 16)
      | (UInt32(data[offset + 3]) << 24)
  }
}
