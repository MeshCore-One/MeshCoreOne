import Foundation
import MC1FFIBindings
@testable import MC1Services
import Security
import Synchronization
import Testing

private struct SimulatedObserverFault: Error {}

@Suite("RustRuntimeHost & AppleRustEngineBridge Tests")
struct RustRuntimeHostTests {
  private static let inboundRxLogCode: UInt8 = 0x88
  private static let inboundRxLogSnrQuarterDb: UInt8 = 24
  private static let inboundRxLogRssiByte = UInt8(bitPattern: Int8(-70))
  private static let unexpectedKeychainStatus: OSStatus = -36

  @Test
  func `Storage configuration enforces Class C protection and backup exclusion including existing SQLite files`() throws {
    let root = FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-rust-prot-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }

    let dbDir = root.appendingPathComponent(RustRuntimeHost.dbSubdirectoryName, isDirectory: true)
    let stagingDir = root.appendingPathComponent(RustRuntimeHost.stagingSubdirectoryName, isDirectory: true)
    try FileManager.default.createDirectory(at: dbDir, withIntermediateDirectories: true)
    try FileManager.default.createDirectory(at: stagingDir, withIntermediateDirectories: true)

    let writer = try FfiLocalMigrationWriter.create(
      dbDir: dbDir.path,
      stagingDir: stagingDir.path,
      nowSecs: 1_700_000_000
    )
    _ = try writer.finalize(fingerprint: "prot-seed", archivePriorEpochSecs: nil, cancel: FfiCancelToken())

    let sqliteFile = dbDir.appendingPathComponent("mc1.sqlite")
    #expect(FileManager.default.fileExists(atPath: sqliteFile.path))
    for target in [root, dbDir, stagingDir, sqliteFile] {
      var unlockedValues = URLResourceValues()
      unlockedValues.isExcludedFromBackup = false
      var mutableTarget = URL(fileURLWithPath: target.path)
      try mutableTarget.setResourceValues(unlockedValues)
      let preResource = try URL(fileURLWithPath: target.path).resourceValues(forKeys: [.isExcludedFromBackupKey])
      #expect(preResource.isExcludedFromBackup == false)
    }

    let host = try RustRuntimeHost.open(rootDirectory: root, isProtectedDataAvailable: true)
    defer { host.shutdown() }

    let expectedTargets = [
      host.paths.rootDirectory,
      host.paths.dbDirectory,
      host.paths.stagingDirectory,
      sqliteFile
    ]
    for target in expectedTargets {
      let freshURL = URL(fileURLWithPath: target.path)
      let attrs = try FileManager.default.attributesOfItem(atPath: freshURL.path)
      let protection = attrs[.protectionKey] as? FileProtectionType
      #expect(protection == .completeUntilFirstUserAuthentication)
      let resourceValues = try freshURL.resourceValues(forKeys: [.isExcludedFromBackupKey])
      #expect(resourceValues.isExcludedFromBackup == true)
    }
  }

  @Test
  func `TestMeshLink handshake backup seeding framed stream and bounded RxLog overflow work end to end`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    let seededRadioID = UUID()
    let seededRadioKey = Data(repeating: 0x31, count: TestMeshLink.publicKeyLength)
    let seededContactKey = Data(repeating: 0x42, count: TestMeshLink.publicKeyLength)
    let importResult = try await fixture.seedBackup(
      devices: [
        TestRustRuntime.SeedDevice(
          radioID: seededRadioID,
          publicKey: seededRadioKey,
          nodeName: "SeededAlpha"
        )
      ],
      contacts: [
        TestRustRuntime.SeedContact(
          radioID: seededRadioID,
          publicKey: seededContactKey,
          name: "RangerBob"
        )
      ],
      channels: [
        TestRustRuntime.SeedChannel(radioID: seededRadioID, index: 0, name: "Public")
      ]
    )
    #expect(importResult.restoredDevices.count == 1)
    #expect(importResult.restoredDevices.first?.nodeName == "SeededAlpha")

    let storedContacts = try await fixture.host.runRead { runtime in
      try runtime.fetchContacts(radioId: seededRadioID.ffiBytes, filter: .all)
    }
    #expect(storedContacts.count == 1)
    #expect(storedContacts.first?.contact.name == "RangerBob")

    let liveKey = Data(repeating: 0x55, count: TestMeshLink.publicKeyLength)
    let link = TestMeshLink(publicKey: liveKey, nodeName: "LiveCompanion", batteryMillivolts: 4120)
    let (generation, liveRadioID) = try await fixture.connectLink(link)
    #expect(generation >= 1)
    if case let .ready(phaseGen, _, phaseRadioID, phaseKey) = fixture.host.connectionPhase {
      #expect(phaseGen == generation)
      #expect(phaseRadioID == liveRadioID)
      #expect(phaseKey == liveKey)
    } else {
      Issue.record("Expected ready connectionPhase, got \(fixture.host.connectionPhase)")
    }

    let battery = try await fixture.host.runAsyncOp { runtime, clock in
      try await runtime.getBattery(clock: clock)
    }
    #expect(battery.levelMv == 4120)

    let rxStream = fixture.host.rxLogEntries()
    let initialRxEpoch = fixture.host.dirtyEpochs.rxLog
    let overflowCount = RustRuntimeHost.rxLogBufferCapacity + 12
    for index in 0..<overflowCount {
      let packet = Data([
        Self.inboundRxLogCode,
        Self.inboundRxLogSnrQuarterDb,
        Self.inboundRxLogRssiByte,
        0x11,
        0x00
      ]) + TestMeshLink.littleEndianBytes(UInt32(index)) + Data(repeating: 0xAB, count: 28)
      try await fixture.host.runWrite { runtime in
        try runtime.inboundFrame(generation: generation, bytes: packet, clock: fixture.host.currentClock())
      }
    }

    var epochUpdates = fixture.host.dirtyEpochUpdates().makeAsyncIterator()
    while let epochs = await epochUpdates.next() {
      if epochs.rxLog > initialRxEpoch {
        break
      }
    }
    #expect(fixture.host.dirtyEpochs.rxLog > initialRxEpoch)

    var rxIterator = rxStream.makeAsyncIterator()
    let firstRetained = await rxIterator.next()
    #expect(firstRetained != nil)

    await fixture.bridge.disconnectRequested()

    let peerRadio = TestMeshLink(
      publicKey: Data(repeating: 0x66, count: TestMeshLink.publicKeyLength),
      nodeName: "FramedTCPNode",
      batteryMillivolts: 3990
    )
    try await peerRadio.connect()
    let peerFramer = FfiStreamFramer()
    let framedAdapterBox = Mutex<FramedStreamLinkAdapter?>(nil)
    peerRadio.setListener(
      RustMeshLinkListener(
        onReceived: { replyPayload in
          var inboundWire = Data([0x3E])
          inboundWire.append(TestMeshLink.littleEndianBytes(UInt16(replyPayload.count)))
          inboundWire.append(replyPayload)
          let splitIndex = min(2, inboundWire.count)
          let adapter = framedAdapterBox.withLock { $0 }
          adapter?.feedInboundChunk(Data(inboundWire[..<splitIndex]))
          adapter?.feedInboundChunk(Data(inboundWire[splitIndex...]))
        },
        onDisconnected: { _ in }
      )
    )
    let framedLink = FramedStreamLinkAdapter(
      onWriteRawChunk: { rawWire in
        var clientWire = rawWire
        if !clientWire.isEmpty {
          clientWire[clientWire.startIndex] = 0x3E
        }
        for payload in peerFramer.decodeChunk(chunk: clientWire) {
          _ = await peerRadio.writeFrame(payload)
        }
      }
    )
    framedAdapterBox.withLock { $0 = framedLink }

    let states = fixture.host.connectionStates()
    let tcpGen = try await fixture.bridge.attachLink(
      framedLink,
      transportID: UUID(),
      endpoint: .wifi(host: "127.0.0.1", port: 5000, displayName: "FramedTCPNode")
    )
    for await state in states {
      if case let .ready(readyGen, _, _, _) = state, readyGen == tcpGen {
        break
      }
    }
    let tcpBattery = try await fixture.host.runAsyncOp { runtime, clock in
      try await runtime.getBattery(clock: clock)
    }
    #expect(tcpBattery.levelMv == 3990)
  }

  @Test
  func `Subscriber snapshot ordering prevents transition-woken PushEvent subscribers from receiving same-batch events`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    let earlyStream = fixture.host.pushEvents()
    let lateStreamBox = Mutex<AsyncStream<PushEvent>?>(nil)
    let registeredOnReady = Mutex(false)

    fixture.host.setConnectionStateObserver { state in
      guard case .ready = state else { return }
      let shouldRegister = registeredOnReady.withLock { flag -> Bool in
        guard !flag else { return false }
        flag = true
        return true
      }
      if shouldRegister {
        let newStream = fixture.host.pushEvents()
        lateStreamBox.withLock { $0 = newStream }
      }
    }

    let earlyEventsBox = Mutex<[PushEvent]>([])
    let earlyCollector = Task {
      for await event in earlyStream {
        earlyEventsBox.withLock { $0.append(event) }
        if case .connectionStateChanged(.disconnected(.some)) = event {
          break
        }
      }
    }

    let link = TestMeshLink(
      publicKey: Data(repeating: 0x71, count: TestMeshLink.publicKeyLength),
      nodeName: "SnapshotNode"
    )
    let (generation, _) = try await fixture.connectLink(link)
    #expect(registeredOnReady.withLock { $0 })

    let lateStream = try #require(lateStreamBox.withLock { $0 })
    await fixture.bridge.disconnectRequested()
    await earlyCollector.value

    let earlyEvents = earlyEventsBox.withLock { $0 }
    let earlySawReadyTransition = earlyEvents.contains { event in
      if case let .connectionStateChanged(.ready(readyGen, _, _, _)) = event {
        return readyGen == generation
      }
      return false
    }
    let earlySawSyncCompleted = earlyEvents.contains { event in
      if case .syncCompleted = event {
        return true
      }
      return false
    }
    #expect(earlySawReadyTransition)
    #expect(earlySawSyncCompleted)

    var lateEvents: [PushEvent] = []
    for await event in lateStream {
      lateEvents.append(event)
      if case let .connectionStateChanged(.disconnected(disconnectedGen)) = event,
         disconnectedGen == generation {
        break
      }
    }

    let lateSawSameBatchEvent = lateEvents.contains { event in
      switch event {
      case .connectionStateChanged(.ready), .syncCompleted, .syncActivityEnded:
        true
      default:
        false
      }
    }
    #expect(!lateSawSameBatchEvent)
    let lateSawSubsequentDisconnect = lateEvents.contains { event in
      if case let .connectionStateChanged(.disconnected(disconnectedGen)) = event {
        return disconnectedGen == generation
      }
      return false
    }
    #expect(lateSawSubsequentDisconnect)
  }

  @Test(arguments: [
    AppleRustEngineBridge.LinkDropReason.bondLost,
    AppleRustEngineBridge.LinkDropReason.peerRemoved,
    AppleRustEngineBridge.LinkDropReason.connectionLost
  ])
  func `Typed link-drop reason fires strictly before Rust emits generic Disconnected even if observer throws`(
    expectedReason: AppleRustEngineBridge.LinkDropReason
  ) async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    enum EventStep: Equatable, Sendable {
      case typedDrop(AppleRustEngineBridge.LinkDropReason, UInt64, wasStillReady: Bool)
      case rustDisconnected(UInt64?)
    }

    let timeline = Mutex<[EventStep]>([])
    let disconnectedSignal = AsyncStream<Void>.makeStream(bufferingPolicy: .bufferingNewest(1))
    let pushStream = fixture.host.pushEvents()
    let pushWatcher = Task {
      for await event in pushStream {
        if case let .connectionStateChanged(.disconnected(gen)) = event {
          timeline.withLock { $0.append(.rustDisconnected(gen)) }
          disconnectedSignal.continuation.yield()
          break
        }
      }
    }

    let observerThrew = Mutex(false)
    fixture.bridge.setOnLinkDropped { reason, generation in
      let stillReady = if case .ready = fixture.host.connectionState {
        true
      } else {
        false
      }
      timeline.withLock {
        $0.append(.typedDrop(reason, generation, wasStillReady: stillReady))
      }
      if expectedReason == .peerRemoved {
        observerThrew.withLock { $0 = true }
        throw SimulatedObserverFault()
      }
    }

    let link = TestMeshLink(
      publicKey: Data(repeating: 0x82, count: TestMeshLink.publicKeyLength),
      nodeName: "DropOrderNode"
    )
    let (generation, _) = try await fixture.connectLink(link)
    link.drop(reason: expectedReason)

    var iterator = disconnectedSignal.stream.makeAsyncIterator()
    _ = await iterator.next()
    await pushWatcher.value

    if expectedReason == .peerRemoved {
      #expect(observerThrew.withLock { $0 })
    }
    let recorded = timeline.withLock { $0 }
    #expect(
      recorded == [
        .typedDrop(expectedReason, generation, wasStillReady: true),
        .rustDisconnected(generation)
      ]
    )
  }

  @Test
  func `withCancelToken wakes cancelled Swift Task under 100ms handles pre-cancelled tasks and frees request gate`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    let link = TestMeshLink(
      publicKey: Data(repeating: 0x93, count: TestMeshLink.publicKeyLength),
      nodeName: "CancelNode"
    )
    link.setLoginBehavior(.stallAfterSentAck(suggestedTimeoutMs: 10000))
    _ = try await fixture.connectLink(link)

    let preCancelledEnteredBody = Mutex(false)
    let preCancelledTask = Task {
      withUnsafeCurrentTask { $0?.cancel() }
      return try await fixture.host.runCancellableAsyncOp { runtime, clock, cancel in
        preCancelledEnteredBody.withLock { $0 = true }
        return try await runtime.discoverRegions(knownRegions: ["#west"], tag: 7, clock: clock, cancel: cancel)
      }
    }
    await #expect(throws: CancellationError.self) {
      _ = try await preCancelledTask.value
    }
    #expect(!preCancelledEnteredBody.withLock { $0 })

    let repeaterKey = Data(repeating: 0xA4, count: TestMeshLink.publicKeyLength)
    let loginTarget = FfiRemoteLoginTarget.node(
      publicKey: repeaterKey,
      role: 2,
      name: "RidgeRepeater",
      password: .explicit(Data("secret".utf8)),
      passwordPersistence: .preserveStored,
      requireAdmin: true,
      isBackground: false,
      useFloodOverride: false
    )

    let loginTask = Task {
      try await fixture.host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.loginRemote(
          target: loginTarget,
          onFloodRetry: nil,
          clock: clock,
          cancel: cancel
        )
      }
    }

    let sentLoginFrame = try await link.waitForSentFrame { $0.first == TestMeshLink.cmdSendLogin }
    #expect(sentLoginFrame.first == TestMeshLink.cmdSendLogin)

    let cancelStart = ContinuousClock.now
    loginTask.cancel()
    await #expect(throws: CancellationError.self) {
      _ = try await loginTask.value
    }
    let elapsed = ContinuousClock.now - cancelStart
    #expect(elapsed < .milliseconds(100))

    link.setLoginBehavior(.succeed(isAdmin: true, permissions: 3, firmwareLevel: 1))
    let retryOutcome = try await fixture.host.runCancellableAsyncOp { runtime, clock, cancel in
      try await runtime.loginRemote(
        target: loginTarget,
        onFloodRetry: nil,
        clock: clock,
        cancel: cancel
      )
    }
    #expect(retryOutcome.isAdmin)
  }

  @Test
  func `KeychainFfiSecretStore interoperates with KeychainService and maps locked and IO OSStatus codes`() async throws {
    let store = TestKeychainStore()
    let client = store.makeClient()
    let legacyKeychain = KeychainService(client: client, sleep: { _ in })
    let ffiSecrets = KeychainFfiSecretStore(client: client)

    let nodeKeyA = Data((0..<32).map(UInt8.init))
    let nodeKeyB = Data((32..<64).map(UInt8.init))

    #expect(ffiSecrets.loadSecret(publicKey: nodeKeyA) == .notFound)
    #expect(ffiSecrets.deleteSecret(publicKey: nodeKeyA) == .ok)
    #expect(try ffiSecrets.hasPassword(forNodeKey: nodeKeyA) == false)

    try await legacyKeychain.storePassword("alpha-1.x-password", forNodeKey: nodeKeyA)
    let expectedKeyA = TestKeychainStore.EntryKey(
      service: "com.pocketmesh.nodepasswords",
      account: nodeKeyA.base64EncodedString()
    )
    #expect(store.recordedKeys().contains(expectedKeyA))
    #expect(ffiSecrets.loadSecret(publicKey: nodeKeyA) == .found(secretUtf8: Data("alpha-1.x-password".utf8)))
    #expect(try ffiSecrets.hasPassword(forNodeKey: nodeKeyA) == true)

    #expect(ffiSecrets.saveSecret(publicKey: nodeKeyB, secretUtf8: Data("bravo-2.0-secret".utf8)) == .ok)
    #expect(try await legacyKeychain.retrievePassword(forNodeKey: nodeKeyB) == "bravo-2.0-secret")
    #expect(ffiSecrets.saveSecret(publicKey: nodeKeyB, secretUtf8: Data("bravo-rotated".utf8)) == .ok)
    #expect(try await legacyKeychain.retrievePassword(forNodeKey: nodeKeyB) == "bravo-rotated")

    for lockedStatus in [errSecInteractionNotAllowed, errSecNotAvailable] {
      store.setForcedStatus(lockedStatus)
      #expect(ffiSecrets.loadSecret(publicKey: nodeKeyA) == .deviceLocked)
      #expect(ffiSecrets.saveSecret(publicKey: nodeKeyA, secretUtf8: Data("x".utf8)) == .deviceLocked)
      #expect(ffiSecrets.deleteSecret(publicKey: nodeKeyA) == .deviceLocked)
      #expect(throws: KeychainError.deviceLocked(.retrieve)) {
        _ = try ffiSecrets.hasPassword(forNodeKey: nodeKeyA)
      }
    }

    store.setForcedStatus(Self.unexpectedKeychainStatus)
    if case .ioError = ffiSecrets.loadSecret(publicKey: nodeKeyA) {
    } else {
      Issue.record("Expected ioError on loadSecret for unexpected OSStatus")
    }
    if case .ioError = ffiSecrets.saveSecret(publicKey: nodeKeyA, secretUtf8: Data("x".utf8)) {
    } else {
      Issue.record("Expected ioError on saveSecret for unexpected OSStatus")
    }
    if case .ioError = ffiSecrets.deleteSecret(publicKey: nodeKeyA) {
    } else {
      Issue.record("Expected ioError on deleteSecret for unexpected OSStatus")
    }

    store.setForcedStatus(nil)
    #expect(ffiSecrets.deleteSecret(publicKey: nodeKeyA) == .ok)
    #expect(try await legacyKeychain.retrievePassword(forNodeKey: nodeKeyA) == nil)
  }

  @Test
  func `Lock lifecycle and deterministic shutdown release SQLite handles for immediate reopen on same dbDir`() async throws {
    let root = FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-rust-reopen-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }

    let first = try TestRustRuntime(rootDirectory: root, isProtectedDataAvailable: false)
    await #expect(throws: FfiError.DeviceLocked) {
      _ = try await first.host.runAsyncOp { runtime, clock in
        try await runtime.readRadioWifiCredentials(clock: clock)
      }
    }
    await first.host.notifyProtectedDataAvailable()

    let seededID = UUID()
    try await first.seedBackup(
      devices: [
        TestRustRuntime.SeedDevice(
          radioID: seededID,
          publicKey: Data(repeating: 0xC7, count: TestMeshLink.publicKeyLength),
          nodeName: "PersistentRadio"
        )
      ]
    )

    let checkpoint = try await first.host.prepareForBackground()
    #expect(checkpoint.busy == 0)

    let bgToken = first.host.beginBackgroundWork()
    #expect(!bgToken.isCancelled)
    await first.host.cancelBackgroundWorkAndWait()
    #expect(bgToken.isCancelled)
    bgToken.finish()

    await first.host.handleDeviceLocked()
    await #expect(throws: FfiError.DeviceLocked) {
      _ = try await first.host.runAsyncOp { runtime, clock in
        try await runtime.readRadioWifiCredentials(clock: clock)
      }
    }

    let inFlightRead = Task {
      try? await first.host.runRead { runtime in
        try runtime.fetchDevices()
      }
    }
    first.shutdown(removeDirectory: false)
    _ = await inFlightRead.value
    await #expect(throws: RustRuntimeError.closed) {
      _ = try await first.host.prepareForBackground()
    }

    let migrationProbe = try FfiLocalMigrationWriter.create(
      dbDir: first.host.paths.dbDirectory.path,
      stagingDir: first.host.paths.stagingDirectory.path,
      nowSecs: 1_700_000_500
    )
    migrationProbe.abort()

    let reopened = try TestRustRuntime(rootDirectory: root, isProtectedDataAvailable: true)
    defer { reopened.shutdown(removeDirectory: false) }

    let devices = try await reopened.host.runRead { runtime in
      try runtime.fetchDevices()
    }
    #expect(devices.count == 1)
    #expect(devices.first?.nodeName == "PersistentRadio")
    #expect(UUID(ffiBytes: devices.first?.radioId ?? Data()) == seededID)

    withExtendedLifetime(first) {}
  }

  @Test
  func `Deadline ticker drives runtime tick and oversized MTU write rejects without dropping link`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    let link = TestMeshLink(
      publicKey: Data(repeating: 0xD8, count: TestMeshLink.publicKeyLength),
      nodeName: "TickerMtuNode",
      batteryMillivolts: 4010
    )
    link.setLoginBehavior(.stallAfterSentAck(suggestedTimeoutMs: 1500))
    _ = try await fixture.connectLink(link)

    link.setMaximumWriteLength(0)
    await #expect(throws: FfiError.self) {
      _ = try await fixture.host.runAsyncOp { runtime, clock in
        try await runtime.getBattery(clock: clock)
      }
    }
    #expect(link.disconnectCount == 0)
    #expect(await link.isConnected)

    link.setMaximumWriteLength(nil)
    let recoveredBattery = try await fixture.host.runAsyncOp { runtime, clock in
      try await runtime.getBattery(clock: clock)
    }
    #expect(recoveredBattery.levelMv == 4010)

    let target = FfiRemoteLoginTarget.node(
      publicKey: Data(repeating: 0xE9, count: TestMeshLink.publicKeyLength),
      role: 2,
      name: "TimedOutRepeater",
      password: .explicit(Data("pw".utf8)),
      passwordPersistence: .preserveStored,
      requireAdmin: true,
      isBackground: false,
      useFloodOverride: false
    )
    let loginTask = Task {
      try await fixture.host.runAsyncOp { runtime, clock in
        try await runtime.loginRemote(
          target: target,
          onFloodRetry: nil,
          clock: clock,
          cancel: nil
        )
      }
    }

    _ = try await link.waitForSentFrame { $0.first == TestMeshLink.cmdSendLogin }
    let deadlineAdvances = Mutex(0)
    let tickerDriver = Task {
      while !Task.isCancelled {
        await fixture.clock.waitForSleeper()
        guard !Task.isCancelled else { break }
        deadlineAdvances.withLock { $0 += 1 }
        fixture.clock.advance(milliseconds: 20000)
      }
    }
    defer { tickerDriver.cancel() }

    await #expect {
      _ = try await loginTask.value
    } throws: { error in
      if case FfiError.Op(error: .timeout) = error { return true }
      return false
    }
    #expect(deadlineAdvances.withLock { $0 >= 1 })
  }

  @Test
  func `cancelBackgroundWork cancels registered background token backup op and closed host keygen`() async throws {
    let fixture = try TestRustRuntime()
    let entered = AsyncStream<FfiCancelToken>.makeStream()
    let release = DispatchSemaphore(value: 0)

    let workTask = Task {
      try await fixture.host.withBackgroundCancelToken { token in
        entered.continuation.yield(token)
        entered.continuation.finish()
        while !token.isCancelled() {
          try await Task.sleep(for: .milliseconds(5))
        }
        throw FfiError.Cancelled
      }
    }

    var tokenIterator = entered.stream.makeAsyncIterator()
    let registeredToken = try #require(await tokenIterator.next())
    #expect(!registeredToken.isCancelled())
    fixture.host.cancelBackgroundWork()
    await #expect(throws: CancellationError.self) {
      _ = try await workTask.value
    }
    #expect(registeredToken.isCancelled())

    let backupEntered = AsyncStream<FfiCancelToken>.makeStream()
    let backupTask = Task {
      try await fixture.host.runCancellableBackup { _, token in
        backupEntered.continuation.yield(token)
        backupEntered.continuation.finish()
        release.wait()
        if token.isCancelled() {
          throw FfiError.Cancelled
        }
        return true
      }
    }

    var backupIterator = backupEntered.stream.makeAsyncIterator()
    let backupToken = try #require(await backupIterator.next())
    #expect(!backupToken.isCancelled())
    await fixture.host.cancelBackgroundWorkAndWait()
    #expect(backupToken.isCancelled())
    release.signal()
    await #expect(throws: CancellationError.self) {
      _ = try await backupTask.value
    }

    fixture.shutdown()
    await #expect(throws: CancellationError.self) {
      _ = try await KeyGenerationService.generateIdentity(hexPrefix: "A1B2", host: fixture.host)
    }
  }

  @Test
  func `SessionTransportBinding revocation rejects pre-submit writes and quiescence waits for in-flight BLE and WiFi writes`() async throws {
    let bleBinding = SessionTransportBinding()
    let bleTransport = GatedBindingBLETransport()
    let bleAdapter = BLEMeshLinkAdapter(
      transport: bleTransport,
      deviceID: UUID(),
      sessionBinding: bleBinding
    )
    try await bleAdapter.connect()

    let bleWriteTask = Task { await bleAdapter.writeFrame(Data([0x01, 0x02])) }
    await bleTransport.waitForEnteredSend()
    bleBinding.revoke()

    let bleQuiesceEntered = AsyncStream<Void>.makeStream()
    let bleQuiesced = Mutex(false)
    let bleQuiesceTask = Task {
      bleQuiesceEntered.continuation.yield()
      bleQuiesceEntered.continuation.finish()
      await bleBinding.waitForQuiescence()
      bleQuiesced.withLock { $0 = true }
    }
    for await _ in bleQuiesceEntered.stream {}
    #expect(!bleQuiesced.withLock { $0 })

    #expect(await bleAdapter.writeFrame(Data([0x03])) == .linkRejectedBeforeSubmit)

    await bleTransport.releaseSend()
    #expect(await bleWriteTask.value == .acked)
    await bleQuiesceTask.value
    #expect(bleQuiesced.withLock { $0 })
    await bleAdapter.disconnect()

    let wifiBinding = SessionTransportBinding()
    let wifiTransport = GatedBindingWiFiTransport()
    let wifiAdapter = WiFiTransportLinkAdapter(
      transport: wifiTransport,
      host: "127.0.0.1",
      port: 5000,
      sessionBinding: wifiBinding
    )
    try await wifiAdapter.connect()

    let wifiWriteTask = Task { await wifiAdapter.writeFrame(Data([0x01, 0x02])) }
    await wifiTransport.waitForEnteredSend()
    wifiBinding.revoke()

    let wifiQuiesceEntered = AsyncStream<Void>.makeStream()
    let wifiQuiesced = Mutex(false)
    let wifiQuiesceTask = Task {
      wifiQuiesceEntered.continuation.yield()
      wifiQuiesceEntered.continuation.finish()
      await wifiBinding.waitForQuiescence()
      wifiQuiesced.withLock { $0 = true }
    }
    for await _ in wifiQuiesceEntered.stream {}
    #expect(!wifiQuiesced.withLock { $0 })

    #expect(await wifiAdapter.writeFrame(Data([0x03])) == .linkRejectedBeforeSubmit)

    await wifiTransport.releaseSend()
    #expect(await wifiWriteTask.value == .acked)
    await wifiQuiesceTask.value
    #expect(wifiQuiesced.withLock { $0 })
    await wifiAdapter.disconnect()
  }

  @Test
  func `BLEMeshLinkAdapter and WiFiTransportLinkAdapter classify pre- and post-submission WriteOutcome`() async throws {
    struct SyntheticWriteError: Error {}

    let bleBinding = SessionTransportBinding()
    let bleTransport = GatedBindingBLETransport()
    let bleAdapter = BLEMeshLinkAdapter(
      transport: bleTransport,
      deviceID: UUID(),
      sessionBinding: bleBinding
    )
    try await bleAdapter.connect()

    await bleTransport.setSendBehavior(.throwBeforeSubmit(MeshTransportError.cancelledBeforeSubmission))
    #expect(await bleAdapter.writeFrame(Data([0x01])) == .cancelledBeforeSubmit)

    await bleTransport.setSendBehavior(.throwBeforeSubmit(CancellationError()))
    #expect(await bleAdapter.writeFrame(Data([0x01])) == .cancelledBeforeSubmit)

    await bleTransport.setSendBehavior(.throwAfterSubmit(CancellationError()))
    #expect(await bleAdapter.writeFrame(Data([0x01])) == .failedAfterPossibleSubmit)

    await bleTransport.setSendBehavior(.throwBeforeSubmit(BLEError.notConnected))
    #expect(await bleAdapter.writeFrame(Data([0x01])) == .linkRejectedBeforeSubmit)

    await bleTransport.setSendBehavior(.throwBeforeSubmit(BLEError.dataTooLarge(maxSize: 200, actualSize: 512)))
    #expect(await bleAdapter.writeFrame(Data([0x01])) == .linkRejectedBeforeSubmit)

    await bleTransport.setSendBehavior(.throwBeforeSubmit(BLEError.operationTimeout))
    #expect(await bleAdapter.writeFrame(Data([0x01])) == .failedAfterPossibleSubmit)

    await bleTransport.setSendBehavior(.throwAfterSubmit(BLEError.notConnected))
    #expect(await bleAdapter.writeFrame(Data([0x01])) == .failedAfterPossibleSubmit)

    await bleTransport.setSendBehavior(.throwBeforeSubmit(SyntheticWriteError()))
    #expect(await bleAdapter.writeFrame(Data([0x01])) == .linkRejectedBeforeSubmit)

    await bleTransport.setSendBehavior(.throwAfterSubmit(SyntheticWriteError()))
    #expect(await bleAdapter.writeFrame(Data([0x01])) == .failedAfterPossibleSubmit)

    await bleTransport.setSendBehavior(.revokeAndThrowCancellationBeforeSubmit)
    #expect(await bleAdapter.writeFrame(Data([0x01])) == .linkRejectedBeforeSubmit)
    await bleAdapter.disconnect()

    let wifiBinding = SessionTransportBinding()
    let wifiTransport = GatedBindingWiFiTransport()
    let wifiAdapter = WiFiTransportLinkAdapter(
      transport: wifiTransport,
      host: "127.0.0.1",
      port: 5000,
      sessionBinding: wifiBinding
    )
    try await wifiAdapter.connect()

    await wifiTransport.setSendBehavior(.throwBeforeSubmit(CancellationError()))
    #expect(await wifiAdapter.writeFrame(Data([0x01])) == .cancelledBeforeSubmit)

    await wifiTransport.setSendBehavior(.throwAfterSubmit(CancellationError()))
    #expect(await wifiAdapter.writeFrame(Data([0x01])) == .failedAfterPossibleSubmit)

    await wifiTransport.setSendBehavior(.throwBeforeSubmit(WiFiTransportError.notConnected))
    #expect(await wifiAdapter.writeFrame(Data([0x01])) == .linkRejectedBeforeSubmit)

    await wifiTransport.setSendBehavior(.throwAfterSubmit(WiFiTransportError.notConnected))
    #expect(await wifiAdapter.writeFrame(Data([0x01])) == .failedAfterPossibleSubmit)

    await wifiTransport.setSendBehavior(.revokeAndThrowCancellationBeforeSubmit)
    #expect(await wifiAdapter.writeFrame(Data([0x01])) == .linkRejectedBeforeSubmit)
    await wifiAdapter.disconnect()
  }
}

private enum AdapterSendBehavior: Sendable {
  case waitForGate
  case throwBeforeSubmit(any Error)
  case throwAfterSubmit(any Error)
  case revokeAndThrowCancellationBeforeSubmit
}

private actor GatedBindingBLETransport: iOSMeshTransport {
  private var connected = false
  private var entered = false
  private var enteredWaiters: [CheckedContinuation<Void, Never>] = []
  private var sendGate: CheckedContinuation<Void, Never>?
  private var sendBehavior: AdapterSendBehavior = .waitForGate
  private var currentBinding: SessionTransportBinding?
  private let stream = AsyncStream<Data> { $0.finish() }

  var isConnected: Bool { connected }
  var receivedData: AsyncStream<Data> { stream }
  var lifecycleOrigin: BLELifecycleOrigin? { nil }

  func setSendBehavior(_ behavior: AdapterSendBehavior) {
    sendBehavior = behavior
  }

  func makeSessionTransport(deviceID: UUID, binding: SessionTransportBinding) -> SessionBoundTransport {
    currentBinding = binding
    return SessionBoundTransport(transport: self, binding: binding)
  }

  func setLifecycleHandler(_: @escaping @Sendable (BLELifecycleEvent) -> Void) {}
  func cancelPendingEstablishment(sessionBinding _: SessionTransportBinding) {}
  func cancelUnsubmittedWrites(sessionBinding _: SessionTransportBinding) {}
  func refreshDataStream() {}
  func refreshDataStream(sessionBinding _: SessionTransportBinding) {}

  func connect() async throws { connected = true }
  func disconnect() async { connected = false }

  func send(_: Data) async throws {
    entered = true
    for waiter in enteredWaiters { waiter.resume() }
    enteredWaiters.removeAll()
    await withCheckedContinuation { sendGate = $0 }
  }

  func send(_ data: Data, sessionBinding: SessionTransportBinding) async throws {
    guard currentBinding === sessionBinding else { throw CancellationError() }
    try await send(data)
  }

  func send(
    _ data: Data,
    sessionBinding: SessionTransportBinding,
    notifyingSubmitted: @escaping @Sendable () -> Void
  ) async throws {
    guard currentBinding === sessionBinding else { throw CancellationError() }
    switch sendBehavior {
    case .waitForGate:
      notifyingSubmitted()
      try await send(data)
    case let .throwBeforeSubmit(error):
      throw error
    case let .throwAfterSubmit(error):
      notifyingSubmitted()
      throw error
    case .revokeAndThrowCancellationBeforeSubmit:
      sessionBinding.revoke()
      throw CancellationError()
    }
  }

  func waitForEnteredSend() async {
    guard !entered else { return }
    await withCheckedContinuation { enteredWaiters.append($0) }
  }

  func releaseSend() {
    sendGate?.resume()
    sendGate = nil
  }
}

private actor GatedBindingWiFiTransport: WiFiMeshTransport {
  private var connected = false
  private var entered = false
  private var enteredWaiters: [CheckedContinuation<Void, Never>] = []
  private var sendGate: CheckedContinuation<Void, Never>?
  private var sendBehavior: AdapterSendBehavior = .waitForGate
  private let stream = AsyncStream<Data> { $0.finish() }

  var isConnected: Bool { connected }
  var receivedData: AsyncStream<Data> { stream }
  var connectionInfo: (host: String, port: UInt16)? { nil }

  func setSendBehavior(_ behavior: AdapterSendBehavior) {
    sendBehavior = behavior
  }

  func setConnectionInfo(host _: String, port _: UInt16) {}
  func setDisconnectionHandler(_: @escaping @Sendable (Error?, CFAbsoluteTime) -> Void) {}
  func connect() async throws { connected = true }
  func disconnect() async { connected = false }

  func send(_: Data) async throws {
    entered = true
    for waiter in enteredWaiters { waiter.resume() }
    enteredWaiters.removeAll()
    await withCheckedContinuation { sendGate = $0 }
  }

  func send(
    _ data: Data,
    sessionBinding: SessionTransportBinding,
    notifyingSubmitted: @escaping @Sendable () -> Void
  ) async throws {
    switch sendBehavior {
    case .waitForGate:
      notifyingSubmitted()
      try await send(data)
    case let .throwBeforeSubmit(error):
      throw error
    case let .throwAfterSubmit(error):
      notifyingSubmitted()
      throw error
    case .revokeAndThrowCancellationBeforeSubmit:
      sessionBinding.revoke()
      throw CancellationError()
    }
  }

  func waitForEnteredSend() async {
    guard !entered else { return }
    await withCheckedContinuation { enteredWaiters.append($0) }
  }

  func releaseSend() {
    sendGate?.resume()
    sendGate = nil
  }
}

private final class FramedStreamLinkAdapter: RustMeshLink, Sendable {
  private let streamFramer = FfiStreamFramer()
  private let listenerBox = Mutex<RustMeshLinkListener?>(nil)
  private let connectedFlag = Mutex(false)
  private let connectHandler: @Sendable () async throws -> Void
  private let disconnectHandler: @Sendable () async -> Void
  private let rawWriteHandler: @Sendable (Data) async throws -> Void

  init(
    onConnect: @escaping @Sendable () async throws -> Void = {},
    onDisconnect: @escaping @Sendable () async -> Void = {},
    onWriteRawChunk: @escaping @Sendable (Data) async throws -> Void
  ) {
    connectHandler = onConnect
    disconnectHandler = onDisconnect
    rawWriteHandler = onWriteRawChunk
  }

  var isConnected: Bool {
    get async {
      connectedFlag.withLock { $0 }
    }
  }

  func setListener(_ listener: RustMeshLinkListener?) {
    listenerBox.withLock { $0 = listener }
  }

  func connect() async throws {
    try await connectHandler()
    connectedFlag.withLock { $0 = true }
  }

  func disconnect() async {
    connectedFlag.withLock { $0 = false }
    await disconnectHandler()
  }

  func writeFrame(_ bytes: Data) async -> WriteOutcome {
    guard connectedFlag.withLock({ $0 }) else {
      return .linkRejectedBeforeSubmit
    }
    let framed: Data
    do {
      framed = try encodeOutboundFrame(payload: bytes)
    } catch {
      return .linkRejectedBeforeSubmit
    }
    do {
      try Task.checkCancellation()
      try await rawWriteHandler(framed)
      return .acked
    } catch is CancellationError {
      return .cancelledBeforeSubmit
    } catch {
      return .failedAfterPossibleSubmit
    }
  }

  func feedInboundChunk(_ chunk: Data) {
    guard connectedFlag.withLock({ $0 }) else { return }
    let frames = streamFramer.decodeChunk(chunk: chunk)
    guard !frames.isEmpty, let listener = listenerBox.withLock({ $0 }) else { return }
    for frame in frames {
      listener.onReceived(frame)
    }
  }

  func notifyDrop(_ reason: AppleRustEngineBridge.LinkDropReason = .connectionLost) {
    let wasConnected = connectedFlag.withLock { connected -> Bool in
      guard connected else { return false }
      connected = false
      return true
    }
    if wasConnected {
      listenerBox.withLock { $0 }?.onDisconnected(reason)
    }
  }
}
