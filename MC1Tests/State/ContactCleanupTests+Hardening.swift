import Foundation
@testable import MC1
@testable import MC1Services
import Testing

extension ContactCleanupTests {
  @Test(arguments: [
    (platform: DevicePlatform.nrf52, totalStale: 55, expectedRemoved: 50, expectedDeferred: 5),
    (platform: DevicePlatform.esp32, totalStale: 25, expectedRemoved: 20, expectedDeferred: 5),
    (platform: DevicePlatform.unknown, totalStale: 23, expectedRemoved: 20, expectedDeferred: 3)
  ])
  func `removeStaleNodes removes oldest first, respects platform cap, and excludes V-contact`(
    scenario: (platform: DevicePlatform, totalStale: Int, expectedRemoved: Int, expectedDeferred: Int)
  ) async throws {
    let env = try await makeHardeningEnvironment(
      staleCount: scenario.totalStale,
      includeVContact: true,
      platform: scenario.platform
    )
    defer { env.stop() }

    let responder = Task {
      for count in 1...scenario.expectedRemoved {
        try await waitForRemoveCommands(count, radio: env.radio)
        await replyOK(on: env.radio)
      }
    }

    let result = try await env.manager.removeStaleNodes(olderThanDays: 7)
    try await responder.value

    #expect(result.removed == scenario.expectedRemoved)
    #expect(result.total == scenario.expectedRemoved)
    #expect(result.deferredCount == scenario.expectedDeferred)

    let remaining = try await env.services.dataStore.fetchContacts(radioID: env.radioID)
    let remainingKeys = Set(remaining.map(\.publicKey))
    #expect(remainingKeys.contains(env.vContactKey))

    let nonVRemaining = remaining.filter { $0.publicKey != env.vContactKey }
    let remainingTimestamps = nonVRemaining.map(\.recencyTimestamp).sorted()
    let expectedNewestTimestamps = Array(env.staleTimestamps.sorted().suffix(scenario.expectedDeferred))
    #expect(remainingTimestamps == expectedNewestTimestamps)
  }

  @Test
  func `automatic cleanup skips in background and runs on foreground return preserving shortcut publish`() async throws {
    configureAutomaticCleanup()
    let env = try await makeHardeningEnvironment(staleCount: 2, platform: .nrf52)
    defer { env.stop() }
    try await env.services.dataStore.saveChannel(ChannelDTO(
      id: UUID(),
      radioID: env.radioID,
      index: 0,
      name: "Ops",
      secret: Data(repeating: 0x5A, count: 16),
      isEnabled: true,
      lastMessageDate: nil,
      unreadCount: 0
    ))

    let appState = AppState(
      modelContainer: env.manager.modelContainer,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    appState.setBLELifecycleOverridesForTesting(enterBackground: {}, becomeActive: {})
    var publishedCount = 0
    appState.updateShortcutParametersForTesting = { publishedCount += 1 }

    appState.scenePhaseOverride = .background
    await appState.handleDeviceSynced(hasCleanRecipientData: true)
    #expect(appState.staleNodeCleanupTask == nil)
    #expect(await env.radio.sentCount(for: .removeContact) == 0)
    #expect(publishedCount == 1)

    appState.scenePhaseOverride = .active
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
    #expect(publishedCount == 2)
    #expect(defaults.double(forKey: AppStorageKey.lastStaleCleanupDate.rawValue) > 0)
  }

  @Test
  func `backgrounding mid-cleanup pauses cooperatively after in-flight contact without stamping cooldown`() async throws {
    configureAutomaticCleanup()
    let env = try await makeHardeningEnvironment(staleCount: 3, platform: .nrf52)
    defer { env.stop() }

    let appState = AppState(
      modelContainer: env.manager.modelContainer,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    appState.setBLELifecycleOverridesForTesting(enterBackground: {}, becomeActive: {})
    appState.scenePhaseOverride = .active

    #expect(appState.performStaleNodeCleanup())
    let running = try #require(appState.staleNodeCleanupTask)
    try await waitForRemoveCommands(1, radio: env.radio)

    appState.scenePhaseOverride = .background
    await replyOK(on: env.radio)
    await running.value

    #expect(await env.radio.sentCount(for: .removeContact) == 1)
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).count == 2)
    #expect(defaults.double(forKey: AppStorageKey.lastStaleCleanupDate.rawValue) == 0)
    #expect(appState.staleNodeCleanupBackoffUntil[env.radioID] == nil)

    appState.scenePhaseOverride = .active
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
    #expect(defaults.double(forKey: AppStorageKey.lastStaleCleanupDate.rawValue) > 0)
  }

  @Test
  func `partial error arms 15-minute backoff without stamping cooldown and force clears it`() async throws {
    configureAutomaticCleanup()
    let env = try await makeHardeningEnvironment(staleCount: 3, platform: .nrf52)
    defer { env.stop() }

    let appState = AppState(
      modelContainer: env.manager.modelContainer,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    appState.scenePhaseOverride = .active

    #expect(appState.performStaleNodeCleanup())
    let firstRun = try #require(appState.staleNodeCleanupTask)
    try await waitForRemoveCommands(1, radio: env.radio)
    await replyOK(on: env.radio)
    try await waitForRemoveCommands(2, radio: env.radio)
    await replyError(code: ProtocolError.illegalArgument.rawValue, on: env.radio)
    await firstRun.value

    #expect(defaults.double(forKey: AppStorageKey.lastStaleCleanupDate.rawValue) == 0)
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
    #expect(defaults.double(forKey: AppStorageKey.lastStaleCleanupDate.rawValue) > 0)
    #expect(appState.staleNodeCleanupBackoffUntil[env.radioID] == nil)
  }

  @Test(arguments: [false, true])
  func `retireLostBLE during cleanup arms backoff only for unintended disconnects`(
    userDisconnected: Bool
  ) async throws {
    configureAutomaticCleanup()
    let env = try await makeHardeningEnvironment(staleCount: 3, platform: .nrf52)
    defer { env.stop() }

    let appState = AppState(
      modelContainer: env.manager.modelContainer,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    appState.scenePhaseOverride = .active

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
      let origin = BLELifecycleOrigin(deviceID: device.id, generation: 1, eventTime: request.admittedAt)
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
      #expect(defaults.double(forKey: AppStorageKey.lastStaleCleanupDate.rawValue) == 0)
    }
  }

  @Test
  func `onAutoReconnectStarted mid-cleanup cancels task and arms backoff`() async throws {
    configureAutomaticCleanup()
    let env = try await makeHardeningEnvironment(staleCount: 3, platform: .nrf52)
    defer { env.stop() }

    let appState = AppState(
      modelContainer: env.manager.modelContainer,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    appState.scenePhaseOverride = .active

    #expect(appState.performStaleNodeCleanup())
    let running = try #require(appState.staleNodeCleanupTask)
    try await waitForRemoveCommands(1, radio: env.radio)

    let request = try #require(env.manager.desiredRequest)
    let receipt = ConnectionLossReceipt(requestID: request.id, retiredGeneration: env.manager.installedLink?.generation)
    env.manager.currentLossReceipt = receipt
    env.manager.setTestState(services: .some(nil), connectedDevice: .some(nil))
    await env.manager.onAutoReconnectStarted?(receipt)
    await running.value

    #expect(appState.staleNodeCleanupTask == nil)
    #expect(appState.staleNodeCleanupBackoffUntil[env.radioID] != nil)
  }

  @Test
  func `capped backlog pass arms 15-minute backoff without stamping cooldown until final pass`() async throws {
    configureAutomaticCleanup()
    let env = try await makeHardeningEnvironment(staleCount: 22, platform: .esp32)
    defer { env.stop() }

    let appState = AppState(
      modelContainer: env.manager.modelContainer,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    appState.scenePhaseOverride = .active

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

    #expect(defaults.double(forKey: AppStorageKey.lastStaleCleanupDate.rawValue) == 0)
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
    #expect(defaults.double(forKey: AppStorageKey.lastStaleCleanupDate.rawValue) > 0)
    #expect(appState.staleNodeCleanupBackoffUntil[env.radioID] == nil)
  }
}

private extension ContactCleanupTests {
  struct HardeningEnvironment {
    let container: TestRustContainer
    let manager: ConnectionManager
    let services: ServiceContainer
    let radio: ConnectionTestRadioTransport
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
    platform: DevicePlatform
  ) async throws -> HardeningEnvironment {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let selfKey = Data(repeating: 1, count: ProtocolLimits.publicKeySize)
    let radio = ConnectionTestRadioTransport(publicKey: selfKey)
    let picker = MockAccessorySetupKitService()
    picker.isSessionActive = false
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      transport: radio,
      pairing: AccessorySetupPairingService(accessorySetupKit: picker, requiresActiveSession: false)
    )
    _ = try await manager.connect(to: UUID())
    let services = try #require(manager.services)
    let device = try #require(manager.connectedDevice)
    let radioID = device.radioID
    let store = manager.persistenceStore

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
        type: .chat,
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
        type: .chat,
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
      try await store.saveContact(radioID: radioID, from: frame)
    }
    manager.setTestState(detectedPlatform: platform)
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
