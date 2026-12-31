@preconcurrency import CoreBluetooth
import Darwin
import Foundation
import MC1FFIBindings
@testable import MC1Services
@testable import MC1TestSupport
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
    try writer.finalize(fingerprint: "prot-seed", cancel: FfiCancelToken())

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
    let canonicalSeededRadioID = try TestRustSeed.canonicalRadioID(publicKey: seededRadioKey, legacyRadioID: seededRadioID)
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
      try runtime.fetchContacts(radioId: RadioId(canonicalSeededRadioID), filter: .all)
    }
    #expect(storedContacts.count == 1)
    #expect(storedContacts.first?.name == "RangerBob")

    let liveKey = Data(repeating: 0x55, count: TestMeshLink.publicKeyLength)
    let link = TestMeshLink(publicKey: liveKey, nodeName: "LiveCompanion", batteryMillivolts: 4120)
    let (generation, liveRadioID) = try await fixture.connectLink(link)
    #expect(generation >= 1)
    if case let .ready(phaseGen, phaseRadioID, phaseKey, _, capabilities) = fixture.host.connectionPhase {
      #expect(phaseGen == generation)
      #expect(phaseRadioID == liveRadioID)
      #expect(phaseKey == liveKey)
      #expect(capabilities.firmwareVersion > 0)
    } else {
      Issue.record("Expected ready connectionPhase, got \(fixture.host.connectionPhase)")
    }

    let battery = try await fixture.host.runAsyncOp { runtime, clock in
      try await runtime.getBattery(clock: clock)
    }
    #expect(battery.levelMv == 4120)

    let rxStream = fixture.host.rxLogEntries()
    let pulseStream = fixture.host.rxPacketPulses()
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

    var pulseIterator = pulseStream.makeAsyncIterator()
    let firstPulse = await pulseIterator.next()
    #expect(firstPulse?.radioID == liveRadioID)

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
      endpoint: .wifi(host: "127.0.0.1", port: 5000, displayName: "FramedTCPNode")
    )
    for await state in states {
      if case let .ready(readyGen, _, _, _, _) = state, readyGen == tcpGen {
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
        if case .connectionStateChanged(.disconnected(.some, _)) = event {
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
      if case let .connectionStateChanged(.ready(readyGen, _, _, _, _)) = event {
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
      if case let .connectionStateChanged(.disconnected(disconnectedGen, _)) = event,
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
      if case let .connectionStateChanged(.disconnected(disconnectedGen, _)) = event {
        return disconnectedGen == generation
      }
      return false
    }
    #expect(lateSawSubsequentDisconnect)
  }

  @Test(arguments: [
    AppleRustEngineBridge.LinkDropReason.bondLost,
    AppleRustEngineBridge.LinkDropReason.peerRemoved,
    AppleRustEngineBridge.LinkDropReason.connectionLost,
    AppleRustEngineBridge.LinkDropReason.autoReconnecting,
    AppleRustEngineBridge.LinkDropReason.localDisconnect
  ])
  func `Typed link-drop reason propagates directly on EngineConnectionState disconnected without a drop observer`(
    expectedReason: AppleRustEngineBridge.LinkDropReason
  ) async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    let observedDisconnect = Mutex<(generation: UInt64?, reason: AppleRustEngineBridge.LinkDropReason?)?>(nil)
    let disconnectedSignal = AsyncStream<Void>.makeStream(bufferingPolicy: .bufferingNewest(1))
    let pushStream = fixture.host.pushEvents()
    let pushWatcher = Task {
      for await event in pushStream {
        if case let .connectionStateChanged(.disconnected(gen, ffiReason)) = event {
          let mapped = ffiReason.map(AppleRustEngineBridge.LinkDropReason.init(ffi:))
          observedDisconnect.withLock { $0 = (gen, mapped) }
          disconnectedSignal.continuation.yield()
          break
        }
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

    let recorded = try #require(observedDisconnect.withLock { $0 })
    #expect(recorded.generation == generation)
    #expect(recorded.reason == expectedReason)
    #expect(fixture.host.connectionPhase == .disconnected(generation: generation, reason: expectedReason))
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

    let repeaterKey = try PublicKey(data: Data(repeating: 0xA4, count: TestMeshLink.publicKeyLength))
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
    // 1. Prove the active_mesh request gate freed immediately without advancing the clock
    // by logging in against a distinct peer key (0xA5...).
    let distinctKey = try PublicKey(data: Data(repeating: 0xA5, count: TestMeshLink.publicKeyLength))
    let distinctTarget = FfiRemoteLoginTarget.node(
      publicKey: distinctKey,
      role: 2,
      name: "OtherRepeater",
      password: .explicit(Data("secret".utf8)),
      passwordPersistence: .preserveStored,
      requireAdmin: true,
      isBackground: false,
      useFloodOverride: false
    )
    let immediateRetry = try await fixture.host.runCancellableAsyncOp { runtime, clock, cancel in
      try await runtime.loginRemote(
        target: distinctTarget,
        onFloodRetry: nil,
        clock: clock,
        cancel: cancel
      )
    }
    #expect(immediateRetry.isAdmin)

    // 2. Advance the deterministic clock past the cancelled SendLogin's 4-byte prefix wire hold
    // and verify the original peer key (0xA4...) can now log in cleanly.
    fixture.clock.advance(milliseconds: 20000)
    let samePeerRetry = try await fixture.host.runCancellableAsyncOp { runtime, clock, cancel in
      try await runtime.loginRemote(
        target: loginTarget,
        onFloodRetry: nil,
        clock: clock,
        cancel: cancel
      )
    }
    #expect(samePeerRetry.isAdmin)
  }

  @Test
  func `KeychainFfiSecretStore persists scoped entries and maps locked and IO OSStatus codes`() throws {
    let store = TestKeychainStore()
    let client = store.makeClient()
    let ffiSecrets = KeychainFfiSecretStore(client: client)

    let nodeKeyAData = Data((0..<32).map(UInt8.init))
    let nodeKeyBData = Data((32..<64).map(UInt8.init))
    let nodeKeyA = try PublicKey(data: nodeKeyAData)
    let nodeKeyB = try PublicKey(data: nodeKeyBData)

    #expect(ffiSecrets.loadSecret(scope: .remoteAdmin, publicKey: nodeKeyA) == .notFound)
    #expect(ffiSecrets.loadSecret(scope: .roomMember, publicKey: nodeKeyA) == .notFound)
    #expect(ffiSecrets.deleteSecret(scope: .remoteAdmin, publicKey: nodeKeyA) == .ok)
    #expect(try ffiSecrets.hasPassword(forNodeKey: nodeKeyAData, scope: .remoteAdmin) == false)

    #expect(ffiSecrets.saveSecret(scope: .remoteAdmin, publicKey: nodeKeyA, secretUtf8: Data("admin-pw".utf8)) == .ok)
    #expect(ffiSecrets.saveSecret(scope: .roomMember, publicKey: nodeKeyA, secretUtf8: Data("room-pw".utf8)) == .ok)
    let expectedAdminKeyA = TestKeychainStore.EntryKey(
      service: KeychainFfiSecretStore.defaultService,
      account: KeychainFfiSecretStore.scopedAccount(scope: .remoteAdmin, for: nodeKeyAData)
    )
    let expectedRoomKeyA = TestKeychainStore.EntryKey(
      service: KeychainFfiSecretStore.defaultService,
      account: KeychainFfiSecretStore.scopedAccount(scope: .roomMember, for: nodeKeyAData)
    )
    #expect(store.recordedKeys().contains(expectedAdminKeyA))
    #expect(store.recordedKeys().contains(expectedRoomKeyA))
    #expect(ffiSecrets.loadSecret(scope: .remoteAdmin, publicKey: nodeKeyA) == .found(secretUtf8: Data("admin-pw".utf8)))
    #expect(ffiSecrets.loadSecret(scope: .roomMember, publicKey: nodeKeyA) == .found(secretUtf8: Data("room-pw".utf8)))
    #expect(try ffiSecrets.hasPassword(forNodeKey: nodeKeyAData, scope: .remoteAdmin) == true)
    #expect(try ffiSecrets.hasPassword(forNodeKey: nodeKeyAData, scope: .roomMember) == true)

    #expect(ffiSecrets.saveSecret(scope: .roomMember, publicKey: nodeKeyB, secretUtf8: Data("bravo-2.0-secret".utf8)) == .ok)
    #expect(ffiSecrets.loadSecret(scope: .roomMember, publicKey: nodeKeyB) == .found(secretUtf8: Data("bravo-2.0-secret".utf8)))
    #expect(ffiSecrets.saveSecret(scope: .roomMember, publicKey: nodeKeyB, secretUtf8: Data("bravo-rotated".utf8)) == .ok)
    #expect(ffiSecrets.loadSecret(scope: .roomMember, publicKey: nodeKeyB) == .found(secretUtf8: Data("bravo-rotated".utf8)))
    #expect(ffiSecrets.loadSecret(scope: .remoteAdmin, publicKey: nodeKeyB) == .notFound)

    for lockedStatus in [errSecInteractionNotAllowed, errSecNotAvailable] {
      store.setForcedStatus(lockedStatus)
      #expect(ffiSecrets.loadSecret(scope: .remoteAdmin, publicKey: nodeKeyA) == .deviceLocked)
      #expect(ffiSecrets.saveSecret(scope: .remoteAdmin, publicKey: nodeKeyA, secretUtf8: Data("x".utf8)) == .deviceLocked)
      #expect(ffiSecrets.deleteSecret(scope: .remoteAdmin, publicKey: nodeKeyA) == .deviceLocked)
      #expect(throws: KeychainError.deviceLocked(.retrieve)) {
        _ = try ffiSecrets.hasPassword(forNodeKey: nodeKeyAData, scope: .remoteAdmin)
      }
    }

    store.setForcedStatus(Self.unexpectedKeychainStatus)
    if case .ioError = ffiSecrets.loadSecret(scope: .remoteAdmin, publicKey: nodeKeyA) {
    } else {
      Issue.record("Expected ioError on loadSecret for unexpected OSStatus")
    }
    if case .ioError = ffiSecrets.saveSecret(scope: .remoteAdmin, publicKey: nodeKeyA, secretUtf8: Data("x".utf8)) {
    } else {
      Issue.record("Expected ioError on saveSecret for unexpected OSStatus")
    }
    if case .ioError = ffiSecrets.deleteSecret(scope: .remoteAdmin, publicKey: nodeKeyA) {
    } else {
      Issue.record("Expected ioError on deleteSecret for unexpected OSStatus")
    }

    store.setForcedStatus(nil)
    #expect(ffiSecrets.deleteSecret(scope: .roomMember, publicKey: nodeKeyA) == .ok)
    #expect(ffiSecrets.loadSecret(scope: .roomMember, publicKey: nodeKeyA) == .notFound)
    #expect(ffiSecrets.loadSecret(scope: .remoteAdmin, publicKey: nodeKeyA) == .found(secretUtf8: Data("admin-pw".utf8)))
  }

  @Test
  func `KeychainFfiSecretStore falls back to 1.x legacy entry without fabricating sibling credentials`() throws {
    let store = TestKeychainStore()
    let ffiSecrets = KeychainFfiSecretStore(client: store.makeClient())
    let service = KeychainFfiSecretStore.defaultService

    let sharedKeyData = Data((100..<132).map(UInt8.init))
    let sharedKey = try PublicKey(data: sharedKeyData)
    let legacyAccount = KeychainFfiSecretStore.legacyAccount(for: sharedKeyData)
    let roomAccount = KeychainFfiSecretStore.scopedAccount(scope: .roomMember, for: sharedKeyData)
    let adminAccount = KeychainFfiSecretStore.scopedAccount(scope: .remoteAdmin, for: sharedKeyData)
    let legacyPassword = Data("legacy-1x-shared".utf8)

    store.setRawData(legacyPassword, service: service, account: legacyAccount)
    #expect(ffiSecrets.loadSecret(scope: .roomMember, publicKey: sharedKey) == .found(secretUtf8: legacyPassword))
    #expect(ffiSecrets.loadSecret(scope: .remoteAdmin, publicKey: sharedKey) == .found(secretUtf8: legacyPassword))
    #expect(try ffiSecrets.hasPassword(forNodeKey: sharedKeyData, scope: .roomMember) == true)
    #expect(try ffiSecrets.hasPassword(forNodeKey: sharedKeyData, scope: .remoteAdmin) == true)

    // Deleting roomMember removes legacy so roomMember cannot resurrect, without fabricating remoteAdmin.
    #expect(ffiSecrets.deleteSecret(scope: .roomMember, publicKey: sharedKey) == .ok)
    #expect(store.rawData(service: service, account: legacyAccount) == nil)
    #expect(store.rawData(service: service, account: adminAccount) == nil)
    #expect(store.rawData(service: service, account: roomAccount) == nil)
    #expect(ffiSecrets.loadSecret(scope: .roomMember, publicKey: sharedKey) == .notFound)
    #expect(try ffiSecrets.hasPassword(forNodeKey: sharedKeyData, scope: .roomMember) == false)
    #expect(ffiSecrets.loadSecret(scope: .remoteAdmin, publicKey: sharedKey) == .notFound)

    // Existing sibling scoped entry is preserved when legacy is deleted alongside another scope.
    let overwriteKeyData = Data((140..<172).map(UInt8.init))
    let overwriteKey = try PublicKey(data: overwriteKeyData)
    let overwriteLegacy = KeychainFfiSecretStore.legacyAccount(for: overwriteKeyData)
    let overwriteAdmin = KeychainFfiSecretStore.scopedAccount(scope: .remoteAdmin, for: overwriteKeyData)
    let scopedAdminPassword = Data("new-admin-pw".utf8)
    store.setRawData(Data("stale-legacy".utf8), service: service, account: overwriteLegacy)
    store.setRawData(scopedAdminPassword, service: service, account: overwriteAdmin)

    #expect(ffiSecrets.deleteSecret(scope: .roomMember, publicKey: overwriteKey) == .ok)
    #expect(store.rawData(service: service, account: overwriteLegacy) == nil)
    #expect(ffiSecrets.loadSecret(scope: .roomMember, publicKey: overwriteKey) == .notFound)
    #expect(ffiSecrets.loadSecret(scope: .remoteAdmin, publicKey: overwriteKey) == .found(secretUtf8: scopedAdminPassword))

    // Scoped save writes only the requested scope without copying legacy into the sibling scope.
    let splitKeyData = Data((180..<212).map(UInt8.init))
    let splitKey = try PublicKey(data: splitKeyData)
    let splitLegacy = KeychainFfiSecretStore.legacyAccount(for: splitKeyData)
    let splitAdmin = KeychainFfiSecretStore.scopedAccount(scope: .remoteAdmin, for: splitKeyData)
    store.setRawData(legacyPassword, service: service, account: splitLegacy)
    #expect(ffiSecrets.saveSecret(scope: .roomMember, publicKey: splitKey, secretUtf8: Data("room-only".utf8)) == .ok)
    #expect(store.rawData(service: service, account: splitAdmin) == nil)
    #expect(ffiSecrets.loadSecret(scope: .roomMember, publicKey: splitKey) == .found(secretUtf8: Data("room-only".utf8)))
    #expect(ffiSecrets.loadSecret(scope: .remoteAdmin, publicKey: splitKey) == .found(secretUtf8: legacyPassword))
  }

  @Test
  func `KeychainFfiSecretStore deleteSecret propagates legacy locked and IO errors after scoped success`() throws {
    let keyData = Data((212..<244).map(UInt8.init))
    let key = try PublicKey(data: keyData)
    let scopedAccount = KeychainFfiSecretStore.scopedAccount(scope: .remoteAdmin, for: keyData)
    let legacyAccount = KeychainFfiSecretStore.legacyAccount(for: keyData)

    func makeStore(legacyDeleteStatus: OSStatus) -> KeychainFfiSecretStore {
      let client = KeychainService.Client(
        copyMatching: { _, _, _ in (errSecItemNotFound, nil) },
        add: { _, _, _ in errSecSuccess },
        update: { _, _, _ in errSecSuccess },
        delete: { _, account in
          if account == scopedAccount {
            return errSecSuccess
          }
          if account == legacyAccount {
            return legacyDeleteStatus
          }
          return errSecItemNotFound
        }
      )
      return KeychainFfiSecretStore(client: client)
    }

    for lockedStatus in [errSecInteractionNotAllowed, errSecNotAvailable] {
      let store = makeStore(legacyDeleteStatus: lockedStatus)
      #expect(store.deleteSecret(scope: .remoteAdmin, publicKey: key) == .deviceLocked)
    }

    let ioErrorStore = makeStore(legacyDeleteStatus: errSecIO)
    if case .ioError = ioErrorStore.deleteSecret(scope: .remoteAdmin, publicKey: key) {
    } else {
      Issue.record("Expected ioError when legacy unscoped delete returns errSecIO after scoped success")
    }
  }

  @Test
  func `QuickReplyTextCodec parse ignores duplicate allowedTokens when filtering`() {
    let duplicateAllowed = Array(
      repeating: MC1Services.QuickReplyToken.sender,
      count: MC1Services.QuickReplyToken.allCases.count
    )
    let segments = QuickReplyTextCodec.parse("{sender} {hops}", allowedTokens: duplicateAllowed)
    #expect(segments.contains(.token(.sender)))
    #expect(!segments.contains(.token(.hops)))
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
    let seededPK = Data(repeating: 0xC7, count: TestMeshLink.publicKeyLength)
    let expectedRadioID = try TestRustSeed.canonicalRadioID(publicKey: seededPK, legacyRadioID: seededID)
    try await first.seedBackup(
      devices: [
        TestRustRuntime.SeedDevice(
          radioID: seededID,
          publicKey: seededPK,
          nodeName: "PersistentRadio"
        )
      ]
    )

    let checkpoint = try await first.host.drainReadersAndCheckpointBeforeSuspend()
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
      _ = try await first.host.drainReadersAndCheckpointBeforeSuspend()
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
    #expect(UUID(ffiBytes: devices.first?.radioId ?? Data()) == expectedRadioID)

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

    let target = try FfiRemoteLoginTarget.node(
      publicKey: PublicKey(data: Data(repeating: 0xE9, count: TestMeshLink.publicKeyLength)),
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
  func `BLEMeshLinkAdapter and WiFiTransportLinkAdapter classify pre- and post-submission WriteOutcome`() async throws {
    struct SyntheticWriteError: Error {}

    let bleTransport = GatedBindingBLETransport()
    let bleAdapter = BLEMeshLinkAdapter(
      transport: bleTransport,
      deviceID: UUID()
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

    await bleAdapter.disconnect()
    #expect(await bleAdapter.writeFrame(Data([0x01])) == .linkRejectedBeforeSubmit)

    let wifiTransport = GatedBindingWiFiTransport()
    let wifiAdapter = WiFiTransportLinkAdapter(
      transport: wifiTransport,
      host: "127.0.0.1",
      port: 5000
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

    await wifiAdapter.disconnect()
    #expect(await wifiAdapter.writeFrame(Data([0x01])) == .linkRejectedBeforeSubmit)
  }

  @Test
  func `StreamBroadcastHub and ReplayStreamHub deallocate and terminate consumers when dropped without close`() async throws {
    weak var weakBroadcast: StreamBroadcastHub<Int>?
    let broadcastPlainStream: AsyncStream<Int>
    let broadcastSyncStream: AsyncStream<Int>
    do {
      let hub = StreamBroadcastHub<Int>(bufferingPolicy: .unbounded)
      weakBroadcast = hub
      broadcastPlainStream = hub.makeStream()
      broadcastSyncStream = hub.makeStream()
      #expect(weakBroadcast != nil)
      hub.publish(42)
    }
    #expect(weakBroadcast == nil)

    var plainValues: [Int] = []
    for await value in broadcastPlainStream {
      plainValues.append(value)
    }
    #expect(plainValues == [42])

    var syncValues: [Int] = []
    for await value in broadcastSyncStream {
      syncValues.append(value)
    }
    #expect(syncValues == [42])

    let activeAck = AsyncStream<Int>.makeStream()
    var activeBroadcastHub: StreamBroadcastHub<Int>? = StreamBroadcastHub(bufferingPolicy: .unbounded)
    weak let weakActiveBroadcast = activeBroadcastHub
    let activeStream = try #require(activeBroadcastHub).makeStream()
    let activeConsumer = Task { () -> [Int] in
      var received: [Int] = []
      for await value in activeStream {
        received.append(value)
        activeAck.continuation.yield(value)
      }
      return received
    }
    try #require(activeBroadcastHub).publish(7)
    var ackIterator = activeAck.stream.makeAsyncIterator()
    #expect(await ackIterator.next() == 7)
    activeAck.continuation.finish()
    #expect(weakActiveBroadcast != nil)
    activeBroadcastHub = nil
    #expect(await activeConsumer.value == [7])
    #expect(weakActiveBroadcast == nil)

    weak var weakReplay: ReplayStreamHub<Int>?
    let replayStream: AsyncStream<Int>
    do {
      let hub = ReplayStreamHub<Int>(initial: 1, bufferingPolicy: .unbounded)
      weakReplay = hub
      replayStream = hub.makeStream()
      #expect(weakReplay != nil)
      hub.update(2)
    }
    #expect(weakReplay == nil)

    var replayValues: [Int] = []
    for await value in replayStream {
      replayValues.append(value)
    }
    #expect(replayValues == [1, 2])
  }

  @Test
  func `StreamBroadcastHub toggles subscriber callback synchronously on 0 to 1 and 1 to 0 transitions`() async {
    let transitions = Mutex<[Bool]>([])
    let hub = StreamBroadcastHub<Int>(bufferingPolicy: .bufferingNewest(4))
    hub.setActiveSubscribersChangedObserver { active in
      transitions.withLock { $0.append(active) }
    }

    let firstStream = hub.makeStream()
    #expect(transitions.withLock { $0 } == [true])

    let secondStream = hub.makeStream()
    #expect(transitions.withLock { $0 } == [true])

    let firstTask = Task {
      for await _ in firstStream {}
    }
    firstTask.cancel()
    await firstTask.value
    #expect(transitions.withLock { $0 } == [true])

    hub.close()
    #expect(transitions.withLock { $0 } == [true, false])
    var secondIterator = secondStream.makeAsyncIterator()
    #expect(await secondIterator.next() == nil)
    #expect(transitions.withLock { $0 } == [true, false])
  }

  @Test
  func `ReplayStreamHub signals drop when bounded capacity overflows`() async {
    let hub = ReplayStreamHub<Int>(initial: 0, bufferingPolicy: .bufferingNewest(2))
    let stream = hub.makeStream()
    let droppedFirst = hub.update(1)
    let droppedSecond = hub.update(2)
    #expect(!droppedFirst)
    #expect(droppedSecond)

    hub.close()
    var values: [Int] = []
    for await value in stream {
      values.append(value)
    }
    #expect(values == [1, 2])
  }

  @Test
  func `25-cycle RustRuntimeHost and ServiceContainer lifecycle releases weak refs without FD growth`() async throws {
    let soakCycles = 25
    let maxAllowedFDDelta = 2

    let warmupRefs = try await Self.runSingleLifecycleCycle(index: 0)
    try await waitUntil(timeout: .seconds(5), pollingInterval: .milliseconds(5)) {
      warmupRefs.allReleased
    }
    #expect(warmupRefs.allReleased)

    let baselineFDs = Self.countOpenFileDescriptors()
    #expect(baselineFDs > 0)

    for cycle in 1...soakCycles {
      let refs = try await Self.runSingleLifecycleCycle(index: cycle)
      try await waitUntil(timeout: .seconds(5), pollingInterval: .milliseconds(5)) {
        refs.allReleased
      }
      #expect(refs.allReleased, "Retained references after teardown on cycle \(cycle): \(refs.retainedNames)")
    }

    let finalFDs = Self.countOpenFileDescriptors()
    #expect(
      finalFDs <= baselineFDs + maxAllowedFDDelta,
      "Open FD count grew from \(baselineFDs) to \(finalFDs) across \(soakCycles) cycles"
    )
  }

  @Test
  func `BLETransportHarness through BLEStateMachine and AppleRustEngineBridge drives real RustRuntimeHost handshake backpressure reconnect and bond loss`() async throws {
    let root = FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-rust-ble-int-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }

    let deviceID = UUID()
    let radioKey = Data(repeating: 0x5A, count: TestMeshLink.publicKeyLength)
    let contactKey = Data(repeating: 0x6B, count: TestMeshLink.publicKeyLength)
    let initialBatteryMv: UInt16 = 4120
    let reconnectedBatteryMv: UInt16 = 4080

    let env = try await Self.makeIntegratedBLEEnvironment(
      root: root,
      deviceID: deviceID,
      radioKey: radioKey,
      contactKey: contactKey,
      initialBatteryMv: initialBatteryMv
    )
    let harness = env.harness
    let stateMachine = env.stateMachine
    let bleDelegate = env.bleDelegate
    let responder = env.responder
    let host = env.host
    let bridge = env.bridge
    defer {
      bridge.close()
      host.shutdown()
    }

    struct ObservedDisconnect: Equatable, Sendable {
      let generation: UInt64?
      let reason: AppleRustEngineBridge.LinkDropReason?
    }

    let timeline = Mutex<[ObservedDisconnect]>([])
    let disconnectedLifecycleErrors = Mutex<[BLEError?]>([])
    let reconnectedSignal = AsyncStream<BLELifecycleOrigin>.makeStream()
    let disconnectSignal = AsyncStream<ObservedDisconnect>.makeStream()

    bridge.setOnBLEReconnected { origin in
      reconnectedSignal.continuation.yield(origin)
    }
    bridge.setOnBLELifecycleEvent { event in
      if case let .disconnected(_, error) = event {
        disconnectedLifecycleErrors.withLock { $0.append(error) }
      }
    }

    let pushStream = host.pushEvents()
    let disconnectWatcher = Task {
      for await event in pushStream {
        if case let .connectionStateChanged(.disconnected(generation, ffiReason)) = event {
          let entry = ObservedDisconnect(
            generation: generation,
            reason: ffiReason.map(AppleRustEngineBridge.LinkDropReason.init(ffi:))
          )
          timeline.withLock { $0.append(entry) }
          disconnectSignal.continuation.yield(entry)
        }
      }
    }
    defer { disconnectWatcher.cancel() }

    let states = host.connectionStates()
    let generation1 = try await bridge.attachBLE(
      transport: stateMachine,
      deviceID: deviceID,
      displayName: "BLEIntegratedRadio"
    )
    var readyRadioID: UUID?
    for await state in states {
      if case let .ready(readyGen, radioId, key, _, _) = state, readyGen == generation1 {
        #expect(key.data == radioKey)
        readyRadioID = radioId.uuid
        break
      }
    }
    let radioID = try #require(readyRadioID)

    #expect(harness.connectCount == 1)
    #expect(harness.serviceDiscoveryCount == 1)
    #expect(harness.characteristicDiscoveryCount == 1)
    #expect(harness.subscriptionCount == 1)
    #expect(harness.writePayloads.count >= 4)

    let storedDevices = try await host.runRead { try $0.fetchDevices() }
    #expect(storedDevices.contains { UUID(ffiBytes: $0.radioId) == radioID && $0.nodeName == "BLEIntegratedRadio" })
    let storedContacts = try await host.runRead { try $0.fetchContacts(radioId: RadioId(radioID), filter: .all) }
    #expect(storedContacts.contains { $0.name == "TrailScout" })
    let storedChannels = try await host.runRead { try $0.fetchChannels(radioId: RadioId(radioID)) }
    #expect(storedChannels.contains { $0.slotIndex == 0 && $0.name == "Public" })

    let initialBattery = try await host.runAsyncOp { runtime, opClock in
      try await runtime.getBattery(clock: opClock)
    }
    #expect(initialBattery.levelMv == initialBatteryMv)

    responder.setBatteryMillivolts(reconnectedBatteryMv)
    var disconnectIterator = disconnectSignal.stream.makeAsyncIterator()
    let dropError = NSError(domain: CBErrorDomain, code: CBError.peripheralDisconnected.rawValue)
    bleDelegate.centralManager(
      harness.central,
      didDisconnectPeripheral: harness.peripheral,
      timestamp: CFAbsoluteTimeGetCurrent(),
      isReconnecting: true,
      error: dropError
    )

    let disconnectedGen1 = await disconnectIterator.next()
    #expect(disconnectedGen1 == ObservedDisconnect(generation: generation1, reason: .autoReconnecting))
    try await waitUntil(timeout: .seconds(5), pollingInterval: .milliseconds(5)) {
      await stateMachine.currentPhase.name == "autoReconnecting"
    }
    #expect(harness.cancellationCount == 0)

    var reconnectedIterator = reconnectedSignal.stream.makeAsyncIterator()
    harness.peripheralState = .connected
    bleDelegate.centralManager(harness.central, didConnect: harness.peripheral)

    let reconnectedOrigin = try #require(await reconnectedIterator.next())
    #expect(reconnectedOrigin.deviceID == deviceID)
    try await waitUntil(timeout: .seconds(5), pollingInterval: .milliseconds(5)) {
      await stateMachine.isConnected
    }

    let reconnectStates = host.connectionStates()
    let generation2 = try await bridge.attachBLE(
      transport: stateMachine,
      deviceID: deviceID,
      displayName: "BLEIntegratedRadio"
    )
    #expect(generation2 > generation1)
    for await state in reconnectStates {
      if case let .ready(readyGen, readyRadio, _, _, _) = state, readyGen == generation2 {
        #expect(readyRadio.uuid == radioID)
        break
      }
    }

    let resyncedBattery = try await host.runAsyncOp { runtime, opClock in
      try await runtime.getBattery(clock: opClock)
    }
    #expect(resyncedBattery.levelMv == reconnectedBatteryMv)

    let bondError = NSError(
      domain: CBErrorDomain,
      code: CBError.peerRemovedPairingInformation.rawValue
    )
    bleDelegate.centralManager(
      harness.central,
      didDisconnectPeripheral: harness.peripheral,
      timestamp: CFAbsoluteTimeGetCurrent(),
      isReconnecting: false,
      error: bondError
    )

    let disconnectedGen2 = await disconnectIterator.next()
    #expect(disconnectedGen2 == ObservedDisconnect(generation: generation2, reason: .bondLost))
    try await waitUntil(timeout: .seconds(5), pollingInterval: .milliseconds(5)) {
      await stateMachine.currentPhase.name == "idle"
    }

    let lifecycleErrors = disconnectedLifecycleErrors.withLock { $0 }
    #expect(lifecycleErrors.count == 1)
    if case .authenticationFailed = lifecycleErrors.first ?? nil {
    } else {
      Issue.record("Expected BLEError.authenticationFailed, got \(String(describing: lifecycleErrors.first))")
    }

    let recordedTimeline = timeline.withLock { $0 }
    #expect(recordedTimeline.contains(ObservedDisconnect(generation: generation1, reason: .autoReconnecting)))
    #expect(recordedTimeline.contains(ObservedDisconnect(generation: generation2, reason: .bondLost)))

    disconnectWatcher.cancel()
    await bridge.closeAndWait()
    await stateMachine.shutdown()
    host.shutdown()
  }

  private struct IntegratedBLEEnvironment {
    let harness: BLETransportHarness
    let stateMachine: BLEStateMachine
    let bleDelegate: BLEDelegateHandler
    let responder: BLEIntegratedRadioResponder
    let host: RustRuntimeHost
    let bridge: AppleRustEngineBridge
  }

  private static func makeIntegratedBLEEnvironment(
    root: URL,
    deviceID: UUID,
    radioKey: Data,
    contactKey: Data,
    initialBatteryMv: UInt16
  ) async throws -> IntegratedBLEEnvironment {
    let harness = BLETransportHarness(deviceID: deviceID)

    let stateMachine = BLEStateMachine(centralManager: harness.central)
    let bleDelegate = await stateMachine.delegateHandler

    let responder = BLEIntegratedRadioResponder(
      publicKey: radioKey,
      nodeName: "BLEIntegratedRadio",
      contactPublicKey: contactKey,
      contactName: "TrailScout",
      batteryMillivolts: initialBatteryMv,
      backpressureWritesRemaining: 0
    )
    harness.enableAutomaticCallbacks(bleDelegate) { frame in
      responder.replyFrames(for: frame)
    }

    let clock = TestRustClock()
    let keychainStore = TestKeychainStore()
    let host = try RustRuntimeHost.open(
      rootDirectory: root,
      isProtectedDataAvailable: true,
      clock: clock,
      keychainClient: keychainStore.makeClient()
    )
    let bridge = AppleRustEngineBridge(host: host, clock: clock, bleStateMachine: stateMachine)
    return IntegratedBLEEnvironment(
      harness: harness,
      stateMachine: stateMachine,
      bleDelegate: bleDelegate,
      responder: responder,
      host: host,
      bridge: bridge
    )
  }

  private static func countOpenFileDescriptors() -> Int {
    let limit = min(Int(Darwin.getdtablesize()), 16384)
    var count = 0
    for fd in 0..<limit where Darwin.fcntl(Int32(fd), F_GETFD) != -1 {
      count += 1
    }
    return count
  }

  private static func runSingleLifecycleCycle(index: Int) async throws -> CycleWeakReferences {
    let root = FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-rust-soak-\(index)-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }

    let clock = TestRustClock()
    let keychainStore = TestKeychainStore()
    let host = try RustRuntimeHost.open(
      rootDirectory: root,
      isProtectedDataAvailable: true,
      clock: clock,
      keychainClient: keychainStore.makeClient()
    )
    let bridge = AppleRustEngineBridge(host: host, clock: clock)
    let link = TestMeshLink(
      publicKey: Data(repeating: UInt8(truncatingIfNeeded: index &+ 1), count: TestMeshLink.publicKeyLength),
      nodeName: "SoakRadio-\(index)"
    )

    let connectionStates = host.connectionStates()
    let pushStream = host.pushEvents()
    let phaseStream = host.connectionPhaseUpdates()
    let dirtyStream = host.dirtyEpochUpdates()
    let rxStream = host.rxLogEntries()

    let observedPush = Mutex(false)
    let observedPhase = Mutex(false)
    let observedDirty = Mutex(false)

    let pushConsumer = Task {
      for await _ in pushStream {
        observedPush.withLock { $0 = true }
      }
    }
    let phaseConsumer = Task {
      for await _ in phaseStream {
        observedPhase.withLock { $0 = true }
      }
    }
    let dirtyConsumer = Task {
      for await _ in dirtyStream {
        observedDirty.withLock { $0 = true }
      }
    }
    let rxConsumer = Task {
      for await _ in rxStream {}
    }

    let transportID = UUID()
    let generation = try await bridge.attachLink(
      link,
      endpoint: .bluetooth(peripheralUUID: transportID, displayName: link.nodeName)
    )
    var readyRadioID: UUID?
    for await state in connectionStates {
      if case let .ready(readyGen, readyRadio, _, _, _) = state, readyGen == generation {
        readyRadioID = readyRadio.uuid
        break
      }
    }
    let radioID = try #require(readyRadioID)

    let battery = try await host.runAsyncOp { runtime, opClock in
      try await runtime.getBattery(clock: opClock)
    }
    #expect(battery.levelMv == TestMeshLink.defaultBatteryMillivolts)

    let container = await MainActor.run {
      ServiceContainer.forTesting(
        host: host,
        radioID: radioID,
        connectionGeneration: generation
      )
    }
    await container.startEventMonitoring(radioID: radioID)
    let discoverStream = await container.discoverResponses()
    let discoverConsumer = Task {
      for await _ in discoverStream {}
    }

    let weakRefs = await MainActor.run {
      CycleWeakReferences(
        host: host,
        bridge: bridge,
        container: container,
        dataStore: container.dataStore,
        contactService: container.contactService,
        messageService: container.messageService,
        channelService: container.channelService,
        settingsService: container.settingsService,
        syncCoordinator: container.syncCoordinator,
        rxLogService: container.rxLogService
      )
    }
    #expect(weakRefs.allAlive)

    await bridge.disconnectRequested()
    await bridge.closeAndWait()
    await container.tearDown()
    host.shutdown()

    await pushConsumer.value
    await phaseConsumer.value
    await dirtyConsumer.value
    await rxConsumer.value
    await discoverConsumer.value

    #expect(observedPush.withLock { $0 })
    #expect(observedPhase.withLock { $0 })
    #expect(observedDirty.withLock { $0 })
    return weakRefs
  }

  @Test
  func `Rapid connect disconnect reconnect fences stale generation reader frames and drop callbacks`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    let observedDisconnectedReasons = Mutex<[(UInt64?, AppleRustEngineBridge.LinkDropReason?)]>([])
    let pushStream = fixture.host.pushEvents()
    let pushWatcher = Task {
      for await event in pushStream {
        if case let .connectionStateChanged(.disconnected(gen, ffiReason)) = event {
          observedDisconnectedReasons.withLock {
            $0.append((gen, ffiReason.map(AppleRustEngineBridge.LinkDropReason.init(ffi:))))
          }
        }
      }
    }
    defer { pushWatcher.cancel() }

    func connectRetainingLink(_ link: StaleCallbackRetainingLink) async throws -> (UInt64, UUID) {
      let states = fixture.host.connectionStates()
      let transportID = UUID()
      let generation = try await fixture.bridge.attachLink(
        link,
        endpoint: .bluetooth(peripheralUUID: transportID, displayName: link.inner.nodeName)
      )
      for await state in states {
        if case let .ready(readyGen, radioId, _, _, _) = state,
           readyGen == generation {
          return (generation, radioId.uuid)
        }
      }
      throw CancellationError()
    }

    let staleLink = StaleCallbackRetainingLink(
      inner: TestMeshLink(
        publicKey: Data(repeating: 0x61, count: TestMeshLink.publicKeyLength),
        nodeName: "Gen1Radio",
        batteryMillivolts: 4111
      )
    )
    let (gen1, _) = try await connectRetainingLink(staleLink)
    #expect(staleLink.startReceivingCount == 1)
    let gen1Battery = try await fixture.host.runAsyncOp { runtime, clock in
      try await runtime.getBattery(clock: clock)
    }
    #expect(gen1Battery.levelMv == 4111)

    await fixture.bridge.disconnectRequested()

    var currentGen = gen1
    for cycle in 0..<3 {
      let quickLink = TestMeshLink(
        publicKey: Data(repeating: UInt8(0x62 + cycle), count: TestMeshLink.publicKeyLength),
        nodeName: "CycleRadio\(cycle)",
        batteryMillivolts: UInt16(4150 + cycle)
      )
      let (nextGen, _) = try await fixture.connectLink(quickLink)
      #expect(nextGen > currentGen)
      currentGen = nextGen
      await fixture.bridge.disconnectRequested()
    }

    let activeLink = StaleCallbackRetainingLink(
      inner: TestMeshLink(
        publicKey: Data(repeating: 0x69, count: TestMeshLink.publicKeyLength),
        nodeName: "GenActiveRadio",
        batteryMillivolts: 4222
      )
    )
    let (genActive, activeRadioID) = try await connectRetainingLink(activeLink)
    #expect(genActive > currentGen)
    #expect(activeLink.startReceivingCount == 1)

    let rxBefore = try await fixture.host.runRead { runtime in
      try runtime.fetchRxLogEntries(radioId: RadioId(activeRadioID), limit: 50, offset: 0).count
    }

    let staleRxPacket = Data([
      Self.inboundRxLogCode,
      Self.inboundRxLogSnrQuarterDb,
      Self.inboundRxLogRssiByte,
      0x11,
      0x00
    ]) + TestMeshLink.littleEndianBytes(UInt32(0xDEAD)) + Data(repeating: 0xAA, count: 28)
    #expect(staleLink.emitStaleFrame(staleRxPacket))
    #expect(staleLink.emitStaleDisconnect(.bondLost))

    let liveRxPacket = Data([
      Self.inboundRxLogCode,
      Self.inboundRxLogSnrQuarterDb,
      Self.inboundRxLogRssiByte,
      0x11,
      0x00
    ]) + TestMeshLink.littleEndianBytes(UInt32(0xBEEF)) + Data(repeating: 0xBB, count: 28)
    activeLink.inner.pushInboundFrame(liveRxPacket)

    try await waitUntil("live generation RX log entry should be persisted") {
      let count = try? await fixture.host.runRead { runtime in
        try runtime.fetchRxLogEntries(radioId: RadioId(activeRadioID), limit: 50, offset: 0).count
      }
      return (count ?? 0) >= rxBefore + 1
    }

    let genActiveBattery = try await fixture.host.runAsyncOp { runtime, clock in
      try await runtime.getBattery(clock: clock)
    }
    #expect(genActiveBattery.levelMv == 4222)

    let rxAfter = try await fixture.host.runRead { runtime in
      try runtime.fetchRxLogEntries(radioId: RadioId(activeRadioID), limit: 50, offset: 0).count
    }
    #expect(rxAfter == rxBefore + 1)
    #expect(!observedDisconnectedReasons.withLock { $0.contains { $0.1 == .bondLost } })
    if case let .ready(phaseGen, phaseRadioID, _, _, _) = fixture.host.connectionPhase {
      #expect(phaseGen == genActive)
      #expect(phaseRadioID == activeRadioID)
    } else {
      Issue.record("Expected active generation \(genActive) to stay ready, got \(fixture.host.connectionPhase)")
    }
  }

  @Test
  @MainActor
  func `Process-lifetime domain clients persist across reconnects while ServiceContainer preserves per-snapshot identity and clears keepalive on disconnect`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    let host = fixture.host
    let hostDebugLog = host.debugLogBuffer
    let hostDimensions = host.inlineImageDimensionsStore
    let hostRemote = host.remoteNodeService
    let hostMessage = host.messageService
    let hostSettings = host.settingsService

    let linkKey = Data(repeating: 0x41, count: TestMeshLink.publicKeyLength)
    let link0 = TestMeshLink(publicKey: linkKey, nodeName: "PersistentRadio")
    let (_, radioID) = try await fixture.connectLink(link0)
    await fixture.bridge.disconnectRequested()
    try await waitUntil("initial link should disconnect before seeding room membership") {
      if case .disconnected = host.connectionPhase { return true }
      return false
    }

    let roomID = UUID()
    let roomKey = Data(repeating: 0x52, count: TestMeshLink.publicKeyLength)
    try await host.dataStore.saveRoomMembershipDTO(
      RoomMembershipDTO(
        id: roomID,
        radioID: radioID,
        publicKey: roomKey,
        name: "Lobby",
        isConnected: true
      )
    )

    let link1 = TestMeshLink(publicKey: linkKey, nodeName: "PersistentRadio")
    let (gen1, radioID1) = try await fixture.connectLink(link1)
    #expect(radioID1 == radioID)

    let snapshot1 = ServiceContainer.forTesting(host: host, radioID: radioID, connectionGeneration: gen1)
    await snapshot1.remoteNodeService.startSessionKeepAlive(sessionID: roomID)
    #expect(hostRemote.currentActiveKeepAliveSessionID == roomID)
    #expect(snapshot1.remoteNodeService.currentActiveKeepAliveSessionID == roomID)

    #expect(snapshot1.debugLogBuffer === hostDebugLog)
    #expect(snapshot1.inlineImageDimensionsStore === hostDimensions)
    #expect(snapshot1.channelService === host.channelService)

    link1.drop(reason: .connectionLost)
    try await waitUntil("disconnect should clear activeKeepAliveSessionID on host RemoteNodeService") {
      hostRemote.currentActiveKeepAliveSessionID == nil
    }
    await snapshot1.tearDown()

    let link2 = TestMeshLink(
      publicKey: Data(repeating: 0x41, count: TestMeshLink.publicKeyLength),
      nodeName: "PersistentRadio"
    )
    let (gen2, radioID2) = try await fixture.connectLink(link2)
    #expect(radioID2 == radioID)

    let snapshot2 = ServiceContainer.forTesting(host: host, radioID: radioID2, connectionGeneration: gen2)
    defer { Task { await snapshot2.tearDown() } }

    #expect(host.debugLogBuffer === hostDebugLog)
    #expect(host.inlineImageDimensionsStore === hostDimensions)
    #expect(host.remoteNodeService === hostRemote)
    #expect(host.messageService === hostMessage)
    #expect(host.settingsService === hostSettings)

    #expect(snapshot2.debugLogBuffer === hostDebugLog)
    #expect(snapshot2.inlineImageDimensionsStore === hostDimensions)
    #expect(snapshot2.channelService === host.channelService)
    #expect(snapshot1 !== snapshot2)
    #expect(snapshot1.remoteNodeService !== snapshot2.remoteNodeService)
    #expect(snapshot1.settingsService !== snapshot2.settingsService)
    #expect(snapshot1.binaryProtocolService !== snapshot2.binaryProtocolService)
    #expect(snapshot1.contactService !== snapshot2.contactService)

    await snapshot2.remoteNodeService.startSessionKeepAlive(sessionID: roomID)
    #expect(hostRemote.currentActiveKeepAliveSessionID == roomID)
    try await snapshot2.remoteNodeService.logout(sessionID: roomID)
    #expect(hostRemote.currentActiveKeepAliveSessionID == nil)
  }

  @Test
  func `attachLink awaits in-flight teardown before successor connect and detached catch skips duplicate disconnect`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }

    func attachReady(_ link: GatedLifecycleLink) async throws -> UInt64 {
      let states = fixture.host.connectionStates()
      let gen = try await fixture.bridge.attachLink(link, endpoint: .bluetooth(peripheralUUID: UUID(), displayName: link.inner.nodeName))
      for await state in states {
        if case let .ready(readyGen, _, _, _, _) = state, readyGen == gen { return gen }
      }
      throw CancellationError()
    }

    let link1 = GatedLifecycleLink(TestMeshLink(nodeName: "Link1", batteryMillivolts: 4001), gateDisconnect: true)
    let gen1 = try await attachReady(link1)
    link1.inner.drop(reason: .connectionLost)
    try await waitUntil("dropped link should enter teardown disconnect") { link1.isDisconnectBlocked }

    let link2 = GatedLifecycleLink(TestMeshLink(nodeName: "Link2", batteryMillivolts: 4002))
    let attach2Task = Task { try await fixture.bridge.attachLink(link2, endpoint: .bluetooth(peripheralUUID: UUID(), displayName: "Link2")) }
    for _ in 0..<25 { await Task.yield() }
    #expect(link2.connectCount == 0)

    link1.releaseDisconnect()
    #expect(try await attach2Task.value > gen1)
    #expect(link1.disconnectCount == 1 && link2.connectCount == 1 && link2.disconnectCount == 0)

    let linkA = GatedLifecycleLink(TestMeshLink(nodeName: "LinkA"), gateConnect: true)
    let attachATask = Task { try await fixture.bridge.attachLink(linkA, endpoint: .bluetooth(peripheralUUID: UUID(), displayName: "LinkA")) }
    try await waitUntil("linkA should enter connect") { linkA.connectCount == 1 }

    let linkB = GatedLifecycleLink(TestMeshLink(nodeName: "LinkB", batteryMillivolts: 4003))
    _ = try await attachReady(linkB)
    #expect(linkA.disconnectCount == 1)

    linkA.releaseConnect(.failure(CancellationError()))
    await #expect(throws: Error.self) { _ = try await attachATask.value }
    #expect(linkA.disconnectCount == 1 && linkB.disconnectCount == 0)
    #expect(try await fixture.host.runAsyncOp { try await $0.getBattery(clock: $1) }.levelMv == 4003)
  }

  @Test
  func `RustRuntimeHost deallocates and shuts down without explicit shutdown even after accessing domain clients`() async throws {
    let root = FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-rust-deinit-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }

    weak var weakHost: RustRuntimeHost?
    let pushStream: AsyncStream<PushEvent>
    do {
      let host = try RustRuntimeHost.open(rootDirectory: root, isProtectedDataAvailable: true)
      weakHost = host
      pushStream = host.pushEvents()
      _ = host.dataStore
      _ = host.contactService
      _ = host.messageService
      _ = host.channelService
      _ = host.settingsService
      _ = host.deviceService
      _ = host.advertisementService
      _ = host.binaryProtocolService
      _ = host.rxLogService
      _ = host.heardRepeatsService
      _ = host.nodeConfigService
      _ = host.remoteNodeService
      _ = host.roomServerService
      _ = host.debugLogBuffer
    }

    #expect(weakHost == nil)
    for await _ in pushStream {}

    weak var weakContainerHost: RustRuntimeHost?
    let containerPushStream: AsyncStream<PushEvent>
    let containerRoot: URL
    var retainedStore: PersistenceStore?
    do {
      let container = try PersistenceStore.createContainer(inMemory: true)
      weakContainerHost = container.host
      containerPushStream = container.host.pushEvents()
      containerRoot = container.rootDirectory
      retainedStore = PersistenceStore(modelContainer: container)
    }

    #expect(weakContainerHost != nil)
    #expect(try await retainedStore?.fetchDevices().isEmpty == true)
    retainedStore = nil
    #expect(weakContainerHost == nil)
    for await _ in containerPushStream {}
    #expect(!FileManager.default.fileExists(atPath: containerRoot.path))
  }

  @Test
  @MainActor
  func `ConnectionManager attachRuntime shuts down a displaced owned RustRuntimeHost`() throws {
    let containerA = try PersistenceStore.createContainer(inMemory: true)
    let containerB = try PersistenceStore.createContainer(inMemory: true)
    defer {
      containerA.shutdown()
      containerB.shutdown()
    }
    let suite = "test.attach-displace.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }

    let manager = ConnectionManager(
      host: containerA.host,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      pairing: MockAccessorySetupKitService()
    )
    #expect(manager.rustHost === containerA.host)
    #expect(!containerA.host.isClosed)

    manager.attachRuntime(containerB.host)
    #expect(manager.rustHost === containerB.host)
    #expect(containerA.host.isClosed)
    #expect(!containerB.host.isClosed)
  }
}

private final class GatedLifecycleLink: RustMeshLink, Sendable {
  private struct State: Sendable {
    var connectCount = 0
    var disconnectCount = 0
    var connectGate: CheckedContinuation<Void, Error>?
    var disconnectGate: CheckedContinuation<Void, Never>?
  }

  let inner: TestMeshLink
  private let gateConnect: Bool
  private let gateDisconnect: Bool
  private let state = Mutex(State())

  init(_ inner: TestMeshLink, gateConnect: Bool = false, gateDisconnect: Bool = false) {
    self.inner = inner
    self.gateConnect = gateConnect
    self.gateDisconnect = gateDisconnect
  }

  var isBindingActive: Bool { true }
  var isConnected: Bool { get async { await inner.isConnected } }
  var connectCount: Int { state.withLock(\.connectCount) }
  var disconnectCount: Int { state.withLock(\.disconnectCount) }
  var isDisconnectBlocked: Bool { state.withLock { $0.disconnectGate != nil } }
  func setListener(_ listener: RustMeshLinkListener?) { inner.setListener(listener) }
  func startReceiving() { inner.startReceiving() }
  func writeFrame(_ bytes: Data) async -> WriteOutcome { await inner.writeFrame(bytes) }
  func cancelUnsubmittedWrites() async { await inner.cancelUnsubmittedWrites() }
  func releaseConnect(_ result: Result<Void, Error>) { state.withLock { let g = $0.connectGate; $0.connectGate = nil; return g }?.resume(with: result) }
  func releaseDisconnect() { state.withLock { let g = $0.disconnectGate; $0.disconnectGate = nil; return g }?.resume() }

  func connect() async throws {
    if gateConnect {
      try await withCheckedThrowingContinuation { c in state.withLock { $0.connectCount += 1; $0.connectGate = c } }
    } else { state.withLock { $0.connectCount += 1 } }
    try await inner.connect()
  }

  func disconnect() async {
    if gateDisconnect {
      await withCheckedContinuation { c in state.withLock { $0.disconnectCount += 1; $0.disconnectGate = c } }
    } else { state.withLock { $0.disconnectCount += 1 } }
    await inner.disconnect()
  }
}

private final class StaleCallbackRetainingLink: RustMeshLink, Sendable {
  private struct State: Sendable {
    var retainedListener: RustMeshLinkListener?
    var startReceivingCount = 0
  }

  let inner: TestMeshLink
  private let state = Mutex(State())

  init(inner: TestMeshLink) {
    self.inner = inner
  }

  var isConnected: Bool {
    get async { await inner.isConnected }
  }

  var startReceivingCount: Int {
    state.withLock { $0.startReceivingCount }
  }

  func setListener(_ listener: RustMeshLinkListener?) {
    if let listener {
      state.withLock { $0.retainedListener = listener }
    }
    inner.setListener(listener)
  }

  func connect() async throws {
    try await inner.connect()
  }

  func startReceiving() {
    state.withLock { $0.startReceivingCount += 1 }
    inner.startReceiving()
  }

  func disconnect() async {
    await inner.disconnect()
  }

  func writeFrame(_ bytes: Data) async -> WriteOutcome {
    await inner.writeFrame(bytes)
  }

  func emitStaleFrame(_ bytes: Data) -> Bool {
    guard let listener = state.withLock({ $0.retainedListener }) else { return false }
    listener.onReceived(bytes)
    return true
  }

  func emitStaleDisconnect(_ reason: AppleRustEngineBridge.LinkDropReason) -> Bool {
    guard let listener = state.withLock({ $0.retainedListener }) else { return false }
    listener.onDisconnected(reason)
    return true
  }
}

private final class CycleWeakReferences: @unchecked Sendable {
  weak var host: RustRuntimeHost?
  weak var bridge: AppleRustEngineBridge?
  weak var container: ServiceContainer?
  weak var dataStore: RustDataStore?
  weak var contactService: ContactService?
  weak var messageService: MessageService?
  weak var channelService: ChannelService?
  weak var settingsService: SettingsService?
  weak var syncCoordinator: SyncCoordinator?
  weak var rxLogService: RxLogService?

  init(
    host: RustRuntimeHost,
    bridge: AppleRustEngineBridge,
    container: ServiceContainer,
    dataStore: RustDataStore?,
    contactService: ContactService,
    messageService: MessageService,
    channelService: ChannelService,
    settingsService: SettingsService,
    syncCoordinator: SyncCoordinator,
    rxLogService: RxLogService
  ) {
    self.host = host
    self.bridge = bridge
    self.container = container
    self.dataStore = dataStore
    self.contactService = contactService
    self.messageService = messageService
    self.channelService = channelService
    self.settingsService = settingsService
    self.syncCoordinator = syncCoordinator
    self.rxLogService = rxLogService
  }

  var allAlive: Bool {
    retainedNames.count == 10
  }

  var allReleased: Bool {
    retainedNames.isEmpty
  }

  var retainedNames: [String] {
    var retained: [String] = []
    if host != nil { retained.append("RustRuntimeHost") }
    if bridge != nil { retained.append("AppleRustEngineBridge") }
    if container != nil { retained.append("ServiceContainer") }
    if dataStore != nil { retained.append("RustDataStore") }
    if contactService != nil { retained.append("ContactService") }
    if messageService != nil { retained.append("MessageService") }
    if channelService != nil { retained.append("ChannelService") }
    if settingsService != nil { retained.append("SettingsService") }
    if syncCoordinator != nil { retained.append("SyncCoordinator") }
    if rxLogService != nil { retained.append("RxLogService") }
    return retained
  }
}

private final class BLEIntegratedRadioResponder: Sendable {
  private struct State: Sendable {
    var batteryMillivolts: UInt16
    var backpressureWritesRemaining: Int
  }

  private let baseLink: TestMeshLink
  private let contactPublicKey: Data
  private let contactName: String
  private let state: Mutex<State>

  init(
    publicKey: Data,
    nodeName: String,
    contactPublicKey: Data,
    contactName: String,
    batteryMillivolts: UInt16,
    backpressureWritesRemaining: Int
  ) {
    baseLink = TestMeshLink(
      publicKey: publicKey,
      nodeName: nodeName,
      maxChannels: 2,
      batteryMillivolts: batteryMillivolts
    )
    self.contactPublicKey = contactPublicKey
    self.contactName = contactName
    state = Mutex(
      State(
        batteryMillivolts: batteryMillivolts,
        backpressureWritesRemaining: backpressureWritesRemaining
      )
    )
  }

  func setBatteryMillivolts(_ value: UInt16) {
    state.withLock { $0.batteryMillivolts = value }
  }

  func consumeBackpressureTrigger() -> Bool {
    state.withLock { current in
      guard current.backpressureWritesRemaining > 0 else { return false }
      current.backpressureWritesRemaining -= 1
      return true
    }
  }

  func replyFrames(for frame: Data) -> [Data] {
    guard let command = frame.first else { return [] }
    switch CommandCode(rawValue: command) {
    case .getContacts:
      return [
        Data([ResponseCode.contactStart.rawValue]) + TestMeshLink.littleEndianBytes(UInt32(1)),
        TestMeshLink.contactFrame(publicKey: contactPublicKey, name: contactName),
        Data([ResponseCode.contactEnd.rawValue]) + TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds)
      ]
    case .getBattery:
      let mv = state.withLock { $0.batteryMillivolts }
      return [Data([ResponseCode.battery.rawValue]) + TestMeshLink.littleEndianBytes(mv)]
    default:
      return baseLink.buildDefaultReplies(for: command, frame: frame)
    }
  }
}

private enum AdapterSendBehavior: Sendable {
  case throwBeforeSubmit(any Error)
  case throwAfterSubmit(any Error)
}

private actor GatedBindingBLETransport: iOSMeshTransport {
  private var connected = false
  private var sendBehavior: AdapterSendBehavior = .throwBeforeSubmit(CancellationError())
  private let stream = AsyncStream<Data> { $0.finish() }

  var isConnected: Bool { connected }
  var receivedData: AsyncStream<Data> { stream }
  var lifecycleOrigin: BLELifecycleOrigin? { nil }

  func setSendBehavior(_ behavior: AdapterSendBehavior) {
    sendBehavior = behavior
  }

  func setDeviceID(_: UUID) {}
  func setLifecycleHandler(_: @escaping @Sendable (BLELifecycleEvent) -> Void) {}
  func cancelPendingEstablishment() {}
  func cancelUnsubmittedWrites() {}
  func refreshDataStream() {}

  func connect() async throws { connected = true }
  func disconnect() async { connected = false }

  func send(
    _ data: Data,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws {
    switch sendBehavior {
    case let .throwBeforeSubmit(error):
      throw error
    case let .throwAfterSubmit(error):
      notifyingSubmitted?()
      throw error
    }
  }
}

private actor GatedBindingWiFiTransport: WiFiMeshTransport {
  private var connected = false
  private var sendBehavior: AdapterSendBehavior = .throwBeforeSubmit(CancellationError())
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

  func send(
    _ data: Data,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws {
    switch sendBehavior {
    case let .throwBeforeSubmit(error):
      throw error
    case let .throwAfterSubmit(error):
      notifyingSubmitted?()
      throw error
    }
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
