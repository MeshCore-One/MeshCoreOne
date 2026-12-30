import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

extension ContactCleanupTests {
  @Test
  func `removeStaleNodes removes oldest first, respects batch cap, and excludes V-contact`() async throws {
    let expectedRemoved = ContactService.staleCleanupBatchLimit
    let expectedDeferred = 5
    let env = try await makeHardeningEnvironment(
      staleCount: expectedRemoved + expectedDeferred,
      includeVContact: true
    )
    defer { env.stop() }

    let responder = Task {
      for count in 1...expectedRemoved {
        try await waitForRemoveCommands(count, radio: env.radio)
        await replyOK(on: env.radio)
      }
    }

    let result = try await env.manager.removeStaleNodes(olderThanDays: 7)
    try await responder.value

    #expect(result.removed == expectedRemoved)
    #expect(result.total == expectedRemoved)
    #expect(result.deferredCount == expectedDeferred)

    let remaining = try await env.services.dataStore.fetchContacts(radioID: env.radioID)
    let remainingKeys = Set(remaining.map(\.publicKey))
    #expect(remainingKeys.contains(env.vContactKey))

    let nonVRemaining = remaining.filter { $0.publicKey != env.vContactKey }
    let remainingTimestamps = nonVRemaining.map(\.recencyTimestamp).sorted()
    let expectedNewestTimestamps = Array(env.staleTimestamps.sorted().suffix(expectedDeferred))
    #expect(remainingTimestamps == expectedNewestTimestamps)
  }

  @Test
  func `automatic cleanup skips in background and runs on foreground return preserving shortcut publish`() async throws {
    configureAutomaticCleanup()
    let env = try await makeHardeningEnvironment(staleCount: 2, includeOpsChannel: true)
    defer { env.stop() }

    let appState = AppState(
      modelContainer: env.manager.modelContainer,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }

    appState.updateScenePhase(.background)
    await appState.handleDeviceSynced(hasCleanRecipientData: true)
    #expect(appState.staleNodeCleanupTask == nil)
    #expect(await env.radio.sentCount(for: .removeContact) == 0)
    let publishedBeforeCleanup = try #require(appState.lastPublishedRecipientIDs)
    #expect(publishedBeforeCleanup.count == 3)

    appState.updateScenePhase(.active)
    let responder = Task {
      for count in 1...2 {
        try await waitForRemoveCommands(count, radio: env.radio)
        await replyOK(on: env.radio)
      }
    }
    await appState.handleReturnToForeground()
    let running = try #require(appState.staleNodeCleanupTask)
    try await responder.value
    await running.value

    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).isEmpty)
    #expect(appState.lastPublishedRecipientIDs?.count == 1)
    #expect(appState.lastPublishedRecipientIDs != publishedBeforeCleanup)
    #expect(defaults.double(forKey: AppState.lastStaleCleanupDateKey(for: env.radioID)) > 0)
  }

  @Test
  func `backgrounding mid-cleanup pauses cooperatively after in-flight contact without stamping cooldown`() async throws {
    configureAutomaticCleanup()
    let env = try await makeHardeningEnvironment(staleCount: 3)
    defer { env.stop() }

    let appState = AppState(
      modelContainer: env.manager.modelContainer,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    appState.updateScenePhase(.active)

    #expect(appState.performStaleNodeCleanup())
    let running = try #require(appState.staleNodeCleanupTask)
    try await waitForRemoveCommands(1, radio: env.radio)

    appState.updateScenePhase(.background)
    await replyOK(on: env.radio)
    await running.value

    #expect(await env.radio.sentCount(for: .removeContact) == 1)
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).count == 2)
    #expect(defaults.double(forKey: AppState.lastStaleCleanupDateKey(for: env.radioID)) == 0)
    #expect(appState.staleNodeCleanupBackoffUntil[env.radioID] == nil)

    appState.updateScenePhase(.active)
    let responder = Task {
      for count in 2...3 {
        try await waitForRemoveCommands(count, radio: env.radio)
        await replyOK(on: env.radio)
      }
    }
    await appState.handleReturnToForeground()
    let resumed = try #require(appState.staleNodeCleanupTask)
    try await responder.value
    await resumed.value

    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).isEmpty)
    #expect(defaults.double(forKey: AppState.lastStaleCleanupDateKey(for: env.radioID)) > 0)
    #expect(appState.staleNodeCleanupBackoffUntil[env.radioID] == nil)
  }

  @Test
  func `partial error arms 15-minute backoff without stamping cooldown and force clears it`() async throws {
    configureAutomaticCleanup()
    let env = try await makeHardeningEnvironment(staleCount: 3)
    defer { env.stop() }

    let appState = AppState(
      modelContainer: env.manager.modelContainer,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    appState.updateScenePhase(.active)

    #expect(appState.performStaleNodeCleanup())
    let firstRun = try #require(appState.staleNodeCleanupTask)
    try await waitForRemoveCommands(1, radio: env.radio)
    await replyOK(on: env.radio)
    try await waitForRemoveCommands(2, radio: env.radio)
    await replyError(code: ErrorCode.illegalArgument.rawValue, on: env.radio)
    await firstRun.value

    #expect(defaults.double(forKey: AppState.lastStaleCleanupDateKey(for: env.radioID)) == 0)
    let backoffDeadline = try #require(appState.staleNodeCleanupBackoffUntil[env.radioID])
    #expect(backoffDeadline > Date())
    #expect(!appState.performStaleNodeCleanup())

    #expect(appState.performStaleNodeCleanup(force: true))
    let forcedRun = try #require(appState.staleNodeCleanupTask)
    for count in 3...4 {
      try await waitForRemoveCommands(count, radio: env.radio)
      await replyOK(on: env.radio)
    }
    await forcedRun.value

    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).isEmpty)
    #expect(defaults.double(forKey: AppState.lastStaleCleanupDateKey(for: env.radioID)) > 0)
    #expect(appState.staleNodeCleanupBackoffUntil[env.radioID] == nil)
  }

  @Test(arguments: [false, true])
  func `retireLostBLE during cleanup arms backoff only for unintended disconnects`(
    userDisconnected: Bool
  ) async throws {
    configureAutomaticCleanup()
    let env = try await makeHardeningEnvironment(staleCount: 3)
    defer { env.stop() }

    let appState = AppState(
      modelContainer: env.manager.modelContainer,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    appState.updateScenePhase(.active)

    let device = try #require(env.manager.connectedDevice)
    let request = try #require(env.manager.desiredRequest)

    #expect(appState.performStaleNodeCleanup())
    let running = try #require(appState.staleNodeCleanupTask)
    try await waitForRemoveCommands(1, radio: env.radio)

    if userDisconnected {
      let disconnectTask = Task {
        _ = await env.manager.disconnect(reason: .userInitiated)
      }
      try await waitUntil("disconnect should detach services") {
        env.manager.services == nil
      }
      await replyOK(on: env.radio)
      await disconnectTask.value
    } else {
      let peripheralID = try #require(device.bluetoothPeripheralID)
      let origin = BLELifecycleOrigin(deviceID: peripheralID, generation: 1, eventTime: request.admittedAt)
      let lossTask = Task {
        await env.manager.handleBLELifecycleEvent(.disconnected(origin, error: nil))
      }
      try await waitUntil("beginOwnedRetirement should detach services") {
        env.manager.services == nil
      }
      await replyOK(on: env.radio)
      await lossTask.value
    }
    await running.value

    if userDisconnected {
      #expect(appState.staleNodeCleanupBackoffUntil[env.radioID] == nil)
    } else {
      #expect(appState.staleNodeCleanupBackoffUntil[env.radioID] != nil)
      #expect(defaults.double(forKey: AppState.lastStaleCleanupDateKey(for: env.radioID)) == 0)
    }
  }

  @Test
  func `onAutoReconnectStarted mid-cleanup cancels task and arms backoff`() async throws {
    configureAutomaticCleanup()
    let env = try await makeHardeningEnvironment(staleCount: 3)
    defer { env.stop() }

    let appState = AppState(
      modelContainer: env.manager.modelContainer,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    appState.updateScenePhase(.active)

    #expect(appState.performStaleNodeCleanup())
    let running = try #require(appState.staleNodeCleanupTask)
    try await waitForRemoveCommands(1, radio: env.radio)

    let request = try #require(env.manager.desiredRequest)
    let barrier = env.manager.beginOwnedRetirement(
      previousRequest: request,
      phase: .connecting,
      closePhysical: false
    )
    await env.manager.onAutoReconnectStarted?(barrier.receipt)
    await barrier.value
    await running.value

    #expect(appState.staleNodeCleanupTask == nil)
    #expect(appState.staleNodeCleanupBackoffUntil[env.radioID] != nil)
  }

  @Test
  func `capped backlog pass arms 15-minute backoff without stamping cooldown until final pass`() async throws {
    configureAutomaticCleanup()
    let env = try await makeHardeningEnvironment(staleCount: 22)
    defer { env.stop() }

    let appState = AppState(
      modelContainer: env.manager.modelContainer,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    appState.updateScenePhase(.active)

    let pass1Responder = Task {
      for count in 1...20 {
        try await waitForRemoveCommands(count, radio: env.radio)
        await replyOK(on: env.radio)
      }
    }
    #expect(appState.performStaleNodeCleanup())
    let pass1 = try #require(appState.staleNodeCleanupTask)
    try await pass1Responder.value
    await pass1.value

    #expect(defaults.double(forKey: AppState.lastStaleCleanupDateKey(for: env.radioID)) == 0)
    #expect(appState.staleNodeCleanupBackoffUntil[env.radioID] != nil)
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).count == 2)
    #expect(!appState.performStaleNodeCleanup())

    appState.staleNodeCleanupBackoffUntil[env.radioID] = .distantPast
    let pass2Responder = Task {
      for count in 21...22 {
        try await waitForRemoveCommands(count, radio: env.radio)
        await replyOK(on: env.radio)
      }
    }
    #expect(appState.performStaleNodeCleanup())
    let pass2 = try #require(appState.staleNodeCleanupTask)
    try await pass2Responder.value
    await pass2.value

    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).isEmpty)
    #expect(defaults.double(forKey: AppState.lastStaleCleanupDateKey(for: env.radioID)) > 0)
    #expect(appState.staleNodeCleanupBackoffUntil[env.radioID] == nil)
  }
}

private extension ContactCleanupTests {
  struct HardeningEnvironment {
    let container: TestRustContainer
    let manager: ConnectionManager
    let services: ServiceContainer
    let radio: TestRadioTransport
    let radioID: UUID
    let vContactKey: Data
    let staleTimestamps: [UInt32]

    @MainActor
    func stop() {
      manager.stopReconnectionWatchdog()
      let radio = radio
      let manager = manager
      let container = container
      Task { @MainActor in
        await radio.releaseAllGates()
        _ = await manager.disconnect(reason: .userInitiated)
        container.shutdown()
      }
    }
  }

  func makeHardeningEnvironment(
    staleCount: Int,
    includeVContact: Bool = false,
    includeOpsChannel: Bool = false
  ) async throws -> HardeningEnvironment {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let selfKey = Data(repeating: 1, count: ProtocolLimits.publicKeySize)
    let radioID = UUID()
    let deviceID = UUID()
    let stateMachine = MockBLEStateMachine()
    let radio = TestRadioTransport(publicKey: selfKey)
    let picker = MockAccessorySetupKitService(requiresActiveSession: false)
    picker.isSessionActive = false
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: stateMachine,
      transport: radio,
      pairing: picker
    )
    let store = manager.persistenceStore
    try await store.saveDevice(
      DeviceDTO.testFixture(
        radioID: radioID,
        publicKey: selfKey,
        nodeName: "TestRadio",
        connectionMethods: [.bluetooth(peripheralUUID: deviceID, displayName: "TestRadio")]
      )
    )
    if includeOpsChannel {
      let secret = Data(repeating: 0x5A, count: 16)
      try await store.saveChannel(ChannelDTO(
        id: UUID(),
        radioID: radioID,
        slotIndex: 0,
        name: "Ops",
        secret: secret,
        isEnabled: true,
        lastMessageDate: nil,
        unreadCount: 0
      ))
      await radio.setChannel(index: 0, name: "Ops", secret: secret)
    }

    let baseTimestamp = UInt32(Date().addingTimeInterval(-30 * 86400).timeIntervalSince1970)
    var frames: [ContactFrame] = []
    var timestamps: [UInt32] = []
    for index in 0..<staleCount {
      var key = Data(repeating: 0, count: ProtocolLimits.publicKeySize)
      key[0] = UInt8(index & 0xFF)
      key[1] = UInt8((index >> 8) & 0xFF)
      key[2] = 0xAA
      let ts = baseTimestamp + UInt32(index * 100)
      timestamps.append(ts)
      frames.append(ContactFrame(
        publicKey: key,
        nodeType: .chat,
        flags: 0,
        outPathLength: 0,
        outPath: Data(),
        name: "Stale \(index)",
        lastAdvertTimestamp: ts,
        latitude: 0,
        longitude: 0,
        lastModified: ts
      ))
    }

    let vKey = VContactIdentity.publicKey(forSelfPublicKey: selfKey) ?? Data(repeating: 0xFE, count: 32)
    if includeVContact {
      frames.append(ContactFrame(
        publicKey: vKey,
        nodeType: .chat,
        flags: 0,
        outPathLength: 0,
        outPath: Data(),
        name: "V-Contact",
        lastAdvertTimestamp: baseTimestamp,
        latitude: 0,
        longitude: 0,
        lastModified: baseTimestamp
      ))
    }

    for frame in frames {
      let saved = try await store.saveContact(radioID: radioID, from: frame)
      await radio.setContact(MeshContact(
        id: saved.id.uuidString,
        publicKey: frame.publicKey,
        type: frame.type,
        flags: ContactFlags(rawValue: frame.flags),
        outPathLength: frame.outPathLength,
        outPath: frame.outPath,
        advertisedName: frame.name,
        lastAdvertisement: Date(timeIntervalSince1970: TimeInterval(frame.lastAdvertTimestamp)),
        latitude: frame.latitude,
        longitude: frame.longitude,
        lastModified: Date(timeIntervalSince1970: TimeInterval(frame.lastModified))
      ))
    }
    _ = try await manager.connect(to: deviceID)
    await stateMachine.setStubbedIsConnected(true)
    await stateMachine.setStubbedConnectedDeviceID(deviceID)
    let services = try #require(manager.services)
    await radio.holdReplies(for: .removeContact)
    return HardeningEnvironment(
      container: container,
      manager: manager,
      services: services,
      radio: radio,
      radioID: radioID,
      vContactKey: vKey,
      staleTimestamps: timestamps
    )
  }
}
