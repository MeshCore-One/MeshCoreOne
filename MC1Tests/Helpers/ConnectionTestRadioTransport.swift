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
  private var capVersion = "1.13.0"
  private var capFirmwareBuild = "testbuild"
  private var capModel = "TestBoard"
  private var capPathHashMode: UInt8 = 0
  private var capBlePin: UInt32 = 0
  private var capClientRepeat = false
  private var capLastContactSync: UInt32 = 1
  private var batteryMillivolts = 3700
  private var customVars: [String: String] = [:]
  private var preservesRawCLICommands = false
  private var suppressWrites = false
  private var nextSetCustomVarErrorCode: UInt8?
  private var nextGetCustomVarsErrorCode: UInt8?
  private var cliReplyQueue: [String] = []
  private var defaultCLIReply: String?
  private let settingsClock = TestRustClock()
  private var settingsContainer: TestRustContainer?
  private var settingsBridge: AppleRustEngineBridge?
  private var connectedRadioID: UUID?
  private var seededPeripheralID: UUID?
  private var isHandshakingSettings = false
  private var holdsLoginResults = false
  private var heldLoginResults: [Data] = []
  private var stream: AsyncStream<Data>
  private var continuation: AsyncStream<Data>.Continuation
  private var streamNeedsRenewal = false
  private var deviceID: UUID?
  private var generation: UInt64 = 0
  private var originTime = CFAbsoluteTimeGetCurrent()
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
  private(set) var runCliCommandCalls: [String] = []
  private(set) var operationTrace: [String] = []
  private(set) var readCount = 0
  private(set) var rebootCalled = false
  private(set) var setTimeCalls: [Date] = []
  private(set) var setNameCalls: [String] = []
  private(set) var setCoordinatesCalls: [(latitude: Double, longitude: Double)] = []
  private(set) var setTxPowerCalls: [Int8] = []
  private(set) var setRadioCalls: [(frequency: Double, bandwidth: Double, spreadingFactor: UInt8, codingRate: UInt8)] = []
  private(set) var setPathHashModeCalls: [UInt8] = []
  private(set) var setCustomVarCalls: [(key: String, value: String)] = []
  private(set) var appliedOtherParamsIntents: [OtherParamsIntent] = []
  private(set) var timeReads = 0
  private(set) var timeWrites = 0
  private(set) var channelWriteIndices: [UInt8] = []
  private(set) var unconfiguredChannelSendCount = 0
  var radioTime = Date()

  init(
    publicKey: Data = Data(repeating: 1, count: 32),
    firmwareVersion: UInt8 = 14,
    maxChannels: UInt8 = 1,
    nodeName: String = "Test Radio",
    txPower: Int8 = 22,
    latitude: Double = 0,
    longitude: Double = 0,
    manualAddContacts: Bool = false,
    radioFrequency: Double = 915,
    radioBandwidth: Double = 125,
    radioSpreadingFactor: UInt8 = 7,
    radioCodingRate: UInt8 = 5,
    version: String = "1.13.0",
    firmwareBuild: String = "testbuild",
    model: String = "TestBoard",
    pathHashMode: UInt8 = 0,
    batteryMillivolts: Int = 3700,
    deviceTime: Date? = nil,
    customVars: [String: String] = [:],
    preservesRawCLICommands: Bool = false
  ) {
    self.publicKey = publicKey.count == ProtocolLimits.publicKeySize
      ? publicKey
      : publicKey + Data(repeating: 0, count: max(0, ProtocolLimits.publicKeySize - publicKey.count))
    self.firmwareVersion = firmwareVersion
    self.maxChannels = maxChannels
    selfInfoName = nodeName
    selfInfoTxPower = UInt8(bitPattern: txPower)
    let latBytes = withUnsafeBytes(of: Int32((latitude * 1_000_000).rounded()).littleEndian) { Data($0) }
    let lonBytes = withUnsafeBytes(of: Int32((longitude * 1_000_000).rounded()).littleEndian) { Data($0) }
    selfInfoCoordinates = latBytes + lonBytes
    selfInfoOtherParams[3] = manualAddContacts ? 1 : 0
    selfInfoRadio = Data(PacketBuilder.setRadio(
      frequency: radioFrequency,
      bandwidth: radioBandwidth,
      spreadingFactor: radioSpreadingFactor,
      codingRate: radioCodingRate
    ).dropFirst())
    capVersion = version
    capFirmwareBuild = firmwareBuild
    capModel = model
    capPathHashMode = pathHashMode
    self.batteryMillivolts = batteryMillivolts
    if let deviceTime { radioTime = deviceTime }
    self.customVars = customVars
    self.preservesRawCLICommands = preservesRawCLICommands
    (stream, continuation) = AsyncStream.makeStream(of: Data.self)
  }

  deinit {
    settingsBridge?.close()
    settingsContainer?.shutdown()
  }

  struct SelfInfoSnapshot: Sendable {
    let publicKey: Data
    let nodeName: String
    let latitude: Double
    let longitude: Double
    let frequencyKHz: UInt32
    let bandwidthHz: UInt32
    let spreadingFactor: UInt8
    let codingRate: UInt8
    let txPower: Int8
    let multiAcks: UInt8
    let advertLocationPolicy: UInt8
    let telemetryModeBase: UInt8
    let telemetryModeLocation: UInt8
    let telemetryModeEnvironment: UInt8
    let manualAddContacts: Bool
  }

  func configureSelfInfo(
    publicKey: Data? = nil,
    nodeName: String? = nil,
    latitude: Double? = nil,
    longitude: Double? = nil,
    frequencyKHz: UInt32? = nil,
    bandwidthHz: UInt32? = nil,
    spreadingFactor: UInt8? = nil,
    codingRate: UInt8? = nil,
    txPower: Int8? = nil,
    multiAcks: UInt8? = nil,
    advertLocationPolicy: UInt8? = nil,
    telemetryModeBase: UInt8? = nil,
    telemetryModeLocation: UInt8? = nil,
    telemetryModeEnvironment: UInt8? = nil,
    manualAddContacts: Bool? = nil,
    blePin: UInt32? = nil,
    clientRepeat: Bool? = nil,
    pathHashMode: UInt8? = nil,
    lastContactSync: UInt32? = nil
  ) {
    if let publicKey, let deviceID {
      devicePublicKeys[deviceID] = publicKey
    } else if let publicKey {
      importedPublicKey = publicKey
    }
    if let nodeName { selfInfoName = nodeName }
    if let latitude, let longitude {
      let latBytes = withUnsafeBytes(of: Int32((latitude * 1_000_000).rounded()).littleEndian) { Data($0) }
      let lonBytes = withUnsafeBytes(of: Int32((longitude * 1_000_000).rounded()).littleEndian) { Data($0) }
      selfInfoCoordinates = latBytes + lonBytes
    }
    if frequencyKHz != nil || bandwidthHz != nil || spreadingFactor != nil || codingRate != nil {
      let currentFreq = Self.readUInt32LE(selfInfoRadio, at: 0)
      let currentBW = Self.readUInt32LE(selfInfoRadio, at: 4)
      let freq = frequencyKHz ?? currentFreq
      let bw = bandwidthHz ?? currentBW
      let sf = spreadingFactor ?? selfInfoRadio[8]
      let cr = codingRate ?? selfInfoRadio[9]
      var radio = Data()
      radio.append(withUnsafeBytes(of: freq.littleEndian) { Data($0) })
      radio.append(withUnsafeBytes(of: bw.littleEndian) { Data($0) })
      radio.append(sf)
      radio.append(cr)
      selfInfoRadio = radio
    }
    if let txPower { selfInfoTxPower = UInt8(bitPattern: txPower) }
    if let multiAcks { selfInfoOtherParams[0] = multiAcks }
    if let advertLocationPolicy { selfInfoOtherParams[1] = advertLocationPolicy }
    if telemetryModeBase != nil || telemetryModeLocation != nil || telemetryModeEnvironment != nil {
      let base = (telemetryModeBase ?? (selfInfoOtherParams[2] & 0b11)) & 0b11
      let loc = (telemetryModeLocation ?? ((selfInfoOtherParams[2] >> 2) & 0b11)) & 0b11
      let env = (telemetryModeEnvironment ?? ((selfInfoOtherParams[2] >> 4) & 0b11)) & 0b11
      selfInfoOtherParams[2] = base | (loc << 2) | (env << 4)
    }
    if let manualAddContacts { selfInfoOtherParams[3] = manualAddContacts ? 1 : 0 }
    if let blePin { capBlePin = blePin }
    if let clientRepeat { capClientRepeat = clientRepeat }
    if let pathHashMode { capPathHashMode = pathHashMode }
    if let lastContactSync { capLastContactSync = max(1, lastContactSync) }
  }

  func selfInfoSnapshot() -> SelfInfoSnapshot {
    let lat = Double(Int32(bitPattern: Self.readUInt32LE(selfInfoCoordinates, at: 0))) / 1_000_000.0
    let lon = Double(Int32(bitPattern: Self.readUInt32LE(selfInfoCoordinates, at: 4))) / 1_000_000.0
    return SelfInfoSnapshot(
      publicKey: deviceID.flatMap { devicePublicKeys[$0] } ?? importedPublicKey ?? publicKey,
      nodeName: selfInfoName,
      latitude: lat,
      longitude: lon,
      frequencyKHz: Self.readUInt32LE(selfInfoRadio, at: 0),
      bandwidthHz: Self.readUInt32LE(selfInfoRadio, at: 4),
      spreadingFactor: selfInfoRadio[8],
      codingRate: selfInfoRadio[9],
      txPower: Int8(bitPattern: selfInfoTxPower),
      multiAcks: selfInfoOtherParams[0],
      advertLocationPolicy: selfInfoOtherParams[1],
      telemetryModeBase: selfInfoOtherParams[2] & 0b11,
      telemetryModeLocation: (selfInfoOtherParams[2] >> 2) & 0b11,
      telemetryModeEnvironment: (selfInfoOtherParams[2] >> 4) & 0b11,
      manualAddContacts: selfInfoOtherParams[3] != 0
    )
  }

  func setSuppressWrites(_ suppress: Bool) {
    suppressWrites = suppress
  }

  func failNextSetCustomVar(code: UInt8) {
    nextSetCustomVarErrorCode = code
  }

  func failNextGetCustomVars(code: UInt8) {
    nextGetCustomVarsErrorCode = code
  }

  func setCLIReply(_ reply: String) {
    defaultCLIReply = reply
  }

  func setCLIReplyQueue(_ replies: [String]) {
    cliReplyQueue = replies
    defaultCLIReply = "OK"
  }

  func makeSettingsService(radioID: UUID? = nil) async -> SettingsService {
    let targetRadioID = radioID ?? connectedRadioID ?? UUID()
    let opened: TestRustContainer
    if let existing = settingsContainer {
      opened = existing
    } else {
      guard let created = try? TestRustContainer(clock: settingsClock) else {
        preconditionFailure("Failed to open TestRustContainer")
      }
      settingsContainer = created
      opened = created
      let store = PersistenceStore(modelContainer: created)
      let peripheralID = UUID()
      seededPeripheralID = peripheralID
      let freqKHz = Self.readUInt32LE(selfInfoRadio, at: 0)
      let bwHz = Self.readUInt32LE(selfInfoRadio, at: 4)
      let latE6 = Int32(bitPattern: Self.readUInt32LE(selfInfoCoordinates, at: 0))
      let lonE6 = Int32(bitPattern: Self.readUInt32LE(selfInfoCoordinates, at: 4))
      let seed = DeviceDTO(
        id: peripheralID,
        radioID: targetRadioID,
        publicKey: publicKey,
        nodeName: selfInfoName,
        firmwareVersion: firmwareVersion,
        firmwareVersionString: capVersion,
        manufacturerName: capModel,
        buildDate: capFirmwareBuild,
        maxContacts: 100,
        maxChannels: maxChannels,
        frequency: freqKHz,
        bandwidth: bwHz,
        spreadingFactor: selfInfoRadio[8],
        codingRate: selfInfoRadio[9],
        txPower: Int8(bitPattern: selfInfoTxPower),
        maxTxPower: 30,
        latitude: Double(latE6) / 1_000_000.0,
        longitude: Double(lonE6) / 1_000_000.0,
        blePin: 0,
        pathHashMode: capPathHashMode,
        manualAddContacts: selfInfoOtherParams[3] != 0,
        multiAcks: selfInfoOtherParams[0],
        telemetryModeBase: selfInfoOtherParams[2] & 3,
        telemetryModeLoc: (selfInfoOtherParams[2] >> 2) & 3,
        telemetryModeEnv: (selfInfoOtherParams[2] >> 4) & 3,
        advertLocationPolicy: selfInfoOtherParams[1],
        lastConnected: Date(),
        lastContactSync: 0,
        isActive: true,
        ocvPreset: nil,
        customOCVArrayString: nil,
        connectionMethods: [.bluetooth(peripheralUUID: peripheralID, displayName: nil)]
      )
      try? await store.saveDevice(seed)
    }
    if settingsBridge == nil {
      let peripheralID = seededPeripheralID ?? UUID()
      seededPeripheralID = peripheralID
      isHandshakingSettings = true
      let proxy = WeakConnectionTestRadioProxy(target: self)
      if let (connectedBridge, resolvedID) = try? await opened.connectTestRadio(proxy, deviceID: peripheralID) {
        settingsBridge = connectedBridge
        connectedRadioID = resolvedID
      }
      isHandshakingSettings = false
    }
    return SettingsService(host: opened.host, radioID: targetRadioID)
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
    sessionDeviceIDs.append(id)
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

  func connect() async throws {
    if isConnected { return }
    connectCount += 1
    await wait(.connect)
    if let connectError { throw connectError }
    if streamNeedsRenewal { refreshDataStream() }
    isConnected = true
    recovering = false
    generation += 1
    originTime = CFAbsoluteTimeGetCurrent()
  }

  func disconnect() async {
    disconnectCount += 1
    await wait(.disconnect)
    isConnected = false
    recovering = false
    continuation.finish()
    streamNeedsRenewal = true
  }

  func cancelPendingEstablishment() {
    guard !isConnected else { return }
    release(.connect)
  }

  func cancelUnsubmittedWrites() {}

  func refreshDataStream() {
    continuation.finish()
    (stream, continuation) = AsyncStream.makeStream(of: Data.self)
    streamNeedsRenewal = false
  }

  func send(
    _ data: Data,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws {
    try await performSend(data, notifyingSubmitted: notifyingSubmitted)
  }

  func sendWithoutResponse(
    _ data: Data,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws {
    try await performSend(data, notifyingSubmitted: notifyingSubmitted)
  }

  private func performSend(
    _ data: Data,
    notifyingSubmitted: (@Sendable () -> Void)? = nil
  ) async throws {
    if let code = data.first { await wait(.commandSubmission(code)) }
    await wait(.submission)
    guard isConnected else { throw MeshTransportError.notConnected }
    notifyingSubmitted?()
    if let error = data.first.flatMap({ commandSendErrors[$0] }) {
      failedSendCount += 1
      throw error
    }
    if let sendError {
      failedSendCount += 1
      throw sendError
    }
    let responses = receiveFramedCommand(data)
    if let code = data.first {
      var delivered: Data?
      for response in responses {
        if holdsLoginResults, response.first == ResponseCode.loginSuccess.rawValue {
          heldLoginResults.append(response)
        } else if code == CommandCode.runCliCommand.rawValue,
                  heldCLICommands.contains(Self.splitCLICommand(String(decoding: data.dropFirst(), as: UTF8.self)).command) {
          let command = Self.splitCLICommand(String(decoding: data.dropFirst(), as: UTF8.self)).command
          heldCLIReplies[command, default: []].append(response)
        } else if heldReplyCodes.contains(code) {
          heldReplies[code, default: []].append(response)
        } else {
          delivered = response
          if code == CommandCode.getChannel.rawValue, response.first == ResponseCode.channelInfo.rawValue {
            yieldedChannelInfoCount += 1
          }
          continuation.yield(response)
        }
      }
      if let delivered {
        lastYieldedByCommand[code] = delivered
      } else {
        lastYieldedByCommand.removeValue(forKey: code)
      }
    }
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
    if let packets = settingsAndTelemetryResponse(to: code, data: data) { return packets }
    switch code {
    case .deviceQuery:
      if !isHandshakingSettings { readCount += 1 }
      return [deviceInfoPacket()]
    case .getContacts:
      let count = UInt32(contacts.count).littleEndian
      let start = Data([ResponseCode.contactStart.rawValue]) + withUnsafeBytes(of: count) { Data($0) }
      let rows = contacts.sorted { $0.key.lexicographicallyPrecedes($1.key) }.map {
        Data([ResponseCode.contact.rawValue]) + $0.value
      }
      let end = Data([ResponseCode.contactEnd.rawValue])
        + withUnsafeBytes(of: capLastContactSync.littleEndian) { Data($0) }
      return [start] + rows + [end]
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
    case .exportPrivateKey: return [Data([ResponseCode.disabled.rawValue])]
    case .sendTrace:
      let tag = data.count >= 5 ? Data(data[1..<5]) : Data([1, 2, 3, 4])
      return [Data([ResponseCode.messageSent.rawValue, 0]) + tag + Data([0x88, 0x13, 0, 0])]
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

  private func settingsAndTelemetryResponse(to code: CommandCode, data: Data) -> [Data]? {
    switch code {
    case .getBattery:
      if !isHandshakingSettings { readCount += 1 }
      return [Data([ResponseCode.battery.rawValue, UInt8(batteryMillivolts & 0xFF), UInt8((batteryMillivolts >> 8) & 0xFF)])]
    case .getTime:
      if !isHandshakingSettings { readCount += 1 }
      timeReads += 1
      var reply = Data([ResponseCode.currentTime.rawValue])
      reply.append(withUnsafeBytes(of: UInt32(max(0, radioTime.timeIntervalSince1970)).littleEndian) { Data($0) })
      return [reply]
    case .setTime:
      timeWrites += 1
      if data.count >= 5 {
        let seconds = Self.readUInt32LE(data, at: 1)
        let date = Date(timeIntervalSince1970: TimeInterval(seconds))
        if !isHandshakingSettings { setTimeCalls.append(date) }
        if !suppressWrites { radioTime = date }
      }
      return [Data([ResponseCode.ok.rawValue])]
    case .getCustomVars:
      if !isHandshakingSettings {
        operationTrace.append("getCustomVars")
        readCount += 1
      }
      if let code = nextGetCustomVarsErrorCode {
        nextGetCustomVarsErrorCode = nil
        return [Data([ResponseCode.error.rawValue, code])]
      }
      let encoded = customVars
        .sorted { $0.key < $1.key }
        .map { "\($0.key):\($0.value)" }
        .joined(separator: ",")
      return [Data([ResponseCode.customVars.rawValue]) + Data(encoded.utf8)]
    case .setCustomVar:
      let pair = String(decoding: data.dropFirst().prefix { $0 != 0 }, as: UTF8.self)
      if let colon = pair.firstIndex(of: ":") {
        let key = String(pair[..<colon])
        let value = String(pair[pair.index(after: colon)...])
        operationTrace.append("setCustomVar(\(key),\(value))")
        setCustomVarCalls.append((key, value))
        if let code = nextSetCustomVarErrorCode {
          nextSetCustomVarErrorCode = nil
          return [Data([ResponseCode.error.rawValue, code])]
        }
        if !suppressWrites { customVars[key] = value }
      }
      return [Data([ResponseCode.ok.rawValue])]
    case .setPathHashMode:
      if data.count >= 3 {
        let mode = data[2]
        setPathHashModeCalls.append(mode)
        if !suppressWrites { capPathHashMode = mode }
      }
      return [Data([ResponseCode.ok.rawValue])]
    case .getStats:
      var reply = Data([ResponseCode.stats.rawValue, 0, UInt8(batteryMillivolts & 0xFF), UInt8((batteryMillivolts >> 8) & 0xFF)])
      reply.append(contentsOf: withUnsafeBytes(of: UInt32(1000).littleEndian) { Data($0) })
      reply.append(contentsOf: [0, 0, 0])
      return [reply]
    case .reboot:
      rebootCalled = true
      Task {
        await Task.yield()
        await self.simulateRemoteLoss()
      }
      return []
    default:
      return nil
    }
  }

  private func cliResponsePackets(for data: Data) -> [Data] {
    let command = String(decoding: data.dropFirst(), as: UTF8.self)
    cliCommands.append(command)
    let parsed = Self.splitCLICommand(command)
    let firmwareCommand = String(decoding: command.utf8.prefix(while: { $0 != 0 }), as: UTF8.self)
    if !isHandshakingSettings {
      runCliCommandCalls.append(preservesRawCLICommands ? firmwareCommand : parsed.command)
    }
    if parsed.command == PacketBuilder.powerOffCommand, cliResponses[command] == nil { return [] }
    if !cliReplyQueue.isEmpty {
      let body = cliReplyQueue.removeFirst()
      let text = parsed.prefix.isEmpty || body.hasPrefix(parsed.prefix) ? body : parsed.prefix + body
      return [Data([ResponseCode.cliReply.rawValue]) + Data(text.utf8)]
    }
    if let raw = cliResponder?(firmwareCommand) {
      let text = parsed.prefix.isEmpty || raw.hasPrefix(parsed.prefix) ? raw : parsed.prefix + raw
      return [Data([ResponseCode.cliReply.rawValue]) + Data(text.utf8)]
    }
    let body = cliResponses[command] ?? cliResponses[parsed.command] ?? defaultCLIReply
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
      let name = String(decoding: data.dropFirst().prefix { $0 != 0 }, as: UTF8.self)
      setNameCalls.append(name)
      if !suppressWrites { selfInfoName = name }
      return Data([ResponseCode.ok.rawValue])
    case .setCoordinates:
      if data.count >= 9 {
        let lat = Double(Int32(bitPattern: Self.readUInt32LE(data, at: 1))) / 1_000_000.0
        let lon = Double(Int32(bitPattern: Self.readUInt32LE(data, at: 5))) / 1_000_000.0
        operationTrace.append("setCoordinates")
        setCoordinatesCalls.append((lat, lon))
        if !suppressWrites { selfInfoCoordinates = Data(data.dropFirst().prefix(8)) }
      }
      return Data([ResponseCode.ok.rawValue])
    case .setOtherParams:
      if data.count >= 4 {
        let manual = data[1] != 0
        let telemetry = data[2]
        let alp = data[3]
        let multiAcks = data.count >= 5 ? data[4] : selfInfoOtherParams[0]
        appliedOtherParamsIntents.append(
          OtherParamsIntent(
            manualAddContacts: manual != (selfInfoOtherParams[3] != 0) ? manual : nil,
            telemetryModeBase: telemetry & 3,
            telemetryModeLocation: (telemetry >> 2) & 3,
            telemetryModeEnvironment: (telemetry >> 4) & 3,
            advertisementLocationPolicy: alp,
            multiAcks: multiAcks
          )
        )
        if !suppressWrites {
          if data.count >= 5 { selfInfoOtherParams[0] = data[4] }
          selfInfoOtherParams[1] = data[3]
          selfInfoOtherParams[2] = data[2]
          selfInfoOtherParams[3] = data[1]
        }
      }
      return Data([ResponseCode.ok.rawValue])
    case .setRadio:
      if data.count >= 11 {
        let freqKHz = Self.readUInt32LE(data, at: 1)
        let bwHz = Self.readUInt32LE(data, at: 5)
        setRadioCalls.append((Double(freqKHz) / 1000.0, Double(bwHz) / 1000.0, data[9], data[10]))
        if !suppressWrites { selfInfoRadio = Data(data.dropFirst().prefix(10)) }
      }
      return Data([ResponseCode.ok.rawValue])
    case .setTxPower:
      if data.count >= 2 {
        setTxPowerCalls.append(Int8(bitPattern: data[1]))
        if !suppressWrites { selfInfoTxPower = data[1] }
      }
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
    case .appStart:
      if !isHandshakingSettings {
        operationTrace.append("sendAppStart")
        readCount += 1
      }
      return selfInfoPacket()
    case .sendMessage: return Data([ResponseCode.messageSent.rawValue, 0, 1, 2, 3, 4, 0x88, 0x13, 0, 0])
    default: return nil
    }
  }

  private func selfInfoPacket() -> Data {
    var reply = Data([ResponseCode.selfInfo.rawValue, 1, selfInfoTxPower, 30])
    reply.append(deviceID.flatMap { devicePublicKeys[$0] } ?? importedPublicKey ?? publicKey)
    reply.append(selfInfoCoordinates)
    reply.append(selfInfoOtherParams)
    reply.append(selfInfoRadio)
    reply.append(contentsOf: selfInfoName.utf8)
    return reply
  }

  private func deviceInfoPacket() -> Data {
    var payload = Data([ResponseCode.deviceInfo.rawValue, firmwareVersion, 50, maxChannels])
    payload.append(withUnsafeBytes(of: capBlePin.littleEndian) { Data($0) })
    payload.append(Self.paddedCString(capFirmwareBuild, length: 12))
    payload.append(Self.paddedCString(capModel, length: 40))
    payload.append(Self.paddedCString(capVersion, length: 20))
    payload.append(capClientRepeat ? 1 : 0)
    payload.append(capPathHashMode)
    return payload
  }

  private static func paddedCString(_ text: String, length: Int) -> Data {
    let bytes = Data(text.utf8.prefix(length))
    return bytes + Data(repeating: 0, count: max(0, length - bytes.count))
  }

  private static func readUInt32LE(_ data: Data, at offset: Int) -> UInt32 {
    UInt32(data[offset])
      | (UInt32(data[offset + 1]) << 8)
      | (UInt32(data[offset + 2]) << 16)
      | (UInt32(data[offset + 3]) << 24)
  }
}

private final class WeakConnectionTestRadioProxy: iOSMeshTransport, @unchecked Sendable {
  private weak var target: ConnectionTestRadioTransport?

  init(target: ConnectionTestRadioTransport) {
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

  func setDeviceID(_ id: UUID) async {
    await target?.setDeviceID(id)
  }

  func connect() async throws {
    guard let target else { throw MeshTransportError.notConnected }
    try await target.connect()
  }

  func disconnect() async {
    await target?.disconnect()
  }

  func cancelPendingEstablishment() async {
    await target?.cancelPendingEstablishment()
  }

  func cancelUnsubmittedWrites() async {
    await target?.cancelUnsubmittedWrites()
  }

  func refreshDataStream() async {
    await target?.refreshDataStream()
  }

  func send(
    _ data: Data,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws {
    guard let target else { throw MeshTransportError.notConnected }
    try await target.send(data, notifyingSubmitted: notifyingSubmitted)
  }

  func sendWithoutResponse(
    _ data: Data,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws {
    guard let target else { throw MeshTransportError.notConnected }
    try await target.sendWithoutResponse(data, notifyingSubmitted: notifyingSubmitted)
  }
}
