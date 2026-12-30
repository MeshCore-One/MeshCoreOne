import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

extension ContactCleanupTests {
  @Test
  func `automatic cleanup suppresses duplicates and cancels on teardown`() async throws {
    configureAutomaticCleanup()
    let env = try await makeEnvironment()
    defer { env.stop() }
    let appState = AppState(
      modelContainer: env.manager.modelContainer, defaults: defaults, injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    appState.performStaleNodeCleanup()
    try await waitForRemoveCommands(1, radio: env.radio)
    let running = try #require(appState.staleNodeCleanupTask)

    appState.performStaleNodeCleanup()
    #expect(!running.isCancelled)

    appState.tearDownAppStateSessionState()
    #expect(running.isCancelled)
    #expect(appState.staleNodeCleanupTask == nil)
    await replyOK(on: env.radio)
    await running.value
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).count == 3)
    #expect(defaults.double(forKey: AppState.lastStaleCleanupDateKey(for: env.radioID)) == 0)
  }

  @Test
  func `replacement services get their own automatic cleanup run`() async throws {
    configureAutomaticCleanup()
    let env = try await makeEnvironment()
    defer { env.stop() }
    let appState = AppState(
      modelContainer: env.manager.modelContainer, defaults: defaults, injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    appState.performStaleNodeCleanup()
    try await waitForRemoveCommands(1, radio: env.radio)
    let old = try #require(appState.staleNodeCleanupTask)
    let replacementResult = try await env.manager.connect(to: UUID(), forceReconnect: true)
    guard case let .operational(snapshot) = replacementResult else {
      Issue.record("Expected replacement connect to become operational")
      return
    }
    let replacement = snapshot.services
    appState.staleNodeCleanupBackoffUntil.removeAll()

    appState.performStaleNodeCleanup()
    #expect(appState.staleNodeCleanupServiceID == ObjectIdentifier(replacement))
    let current = try #require(appState.staleNodeCleanupTask)
    await old.value
    try await waitForRemoveCommands(2, radio: env.radio)
    #expect(appState.staleNodeCleanupTask?.isCancelled == false)
    #expect(appState.staleNodeCleanupServiceID == ObjectIdentifier(replacement))
    #expect(defaults.double(forKey: AppState.lastStaleCleanupDateKey(for: env.radioID)) == 0)
    await env.radio.releaseReplies(for: .removeContact)
    await current.value
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).isEmpty)
    #expect(appState.staleNodeCleanupTask == nil)
    #expect(defaults.double(forKey: AppState.lastStaleCleanupDateKey(for: env.radioID)) > 0)
  }

  @Test
  func `disabling automatic cleanup cancels its captured threshold without stamping cooldown`() async throws {
    configureAutomaticCleanup()
    let env = try await makeEnvironment()
    defer { env.stop() }
    let appState = AppState(
      modelContainer: env.manager.modelContainer, defaults: defaults, injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    appState.performStaleNodeCleanup()
    try await waitForRemoveCommands(1, radio: env.radio)
    let running = try #require(appState.staleNodeCleanupTask)

    defaults.set(0, forKey: AppStorageKey.autoDeleteStaleNodesDays.rawValue)
    appState.performStaleNodeCleanup(force: true)
    #expect(running.isCancelled)
    #expect(appState.staleNodeCleanupTask == nil)
    await replyOK(on: env.radio)
    await running.value

    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).count == 3)
    #expect(await env.radio.sentCount(for: .removeContact) == 1)
    #expect(defaults.double(forKey: AppState.lastStaleCleanupDateKey(for: env.radioID)) == 0)
  }

  @Test
  func `forcing cleanup on the same services replaces the running task`() async throws {
    configureAutomaticCleanup()
    let env = try await makeEnvironment()
    defer { env.stop() }
    let appState = AppState(
      modelContainer: env.manager.modelContainer, defaults: defaults, injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    appState.performStaleNodeCleanup()
    try await waitForRemoveCommands(1, radio: env.radio)
    let old = try #require(appState.staleNodeCleanupTask)

    appState.performStaleNodeCleanup(force: true)
    #expect(old.isCancelled)
    #expect(appState.staleNodeCleanupTask?.isCancelled == false)
  }

  @Test
  func `completed automatic cleanup stamps cooldown and suppresses another eligible run`() async throws {
    configureAutomaticCleanup()
    let env = try await makeEnvironment()
    defer { env.stop() }
    let appState = AppState(
      modelContainer: env.manager.modelContainer, defaults: defaults, injectedConnectionManager: env.manager
    )
    defer { appState.shutdown() }
    let contact = try #require(try await env.services.dataStore.fetchContact(id: env.contactIDs[0]))
    let startedAt = Date().timeIntervalSinceReferenceDate
    appState.performStaleNodeCleanup()
    let running = try #require(appState.staleNodeCleanupTask)
    for count in 1...3 {
      try await waitForRemoveCommands(count, radio: env.radio)
      await replyOK(on: env.radio)
    }
    await running.value

    let stamp = defaults.double(forKey: AppState.lastStaleCleanupDateKey(for: env.radioID))
    #expect(stamp >= startedAt)
    #expect(stamp <= Date().timeIntervalSinceReferenceDate)
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).isEmpty)
    _ = await env.manager.disconnect(reason: .userInitiated)
    try await env.services.dataStore.saveContact(contact)
    await env.radio.setContact(MeshContact(
      id: contact.id.uuidString,
      publicKey: contact.publicKey,
      type: contact.type,
      flags: ContactFlags(rawValue: contact.flags),
      outPathLength: contact.outPathLength,
      outPath: contact.outPath,
      advertisedName: contact.name,
      lastAdvertisement: Date(timeIntervalSince1970: 0),
      latitude: 0,
      longitude: 0,
      lastModified: Date(timeIntervalSince1970: 0)
    ))
    _ = try await env.manager.connect(to: UUID())
    appState.performStaleNodeCleanup()
    #expect(appState.staleNodeCleanupTask == nil)
    #expect(await env.radio.sentCount(for: .removeContact) == 3)
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).count >= 1)
    #expect(defaults.double(forKey: AppState.lastStaleCleanupDateKey(for: env.radioID)) == stamp)
    #expect(defaults.double(forKey: AppState.lastStaleCleanupDateKey(for: UUID())) == 0)
  }

  func configureAutomaticCleanup() {
    defaults.set(7, forKey: AppStorageKey.autoDeleteStaleNodesDays.rawValue)
    defaults.removeObject(forKey: AppStorageKey.lastStaleCleanupDate.rawValue)
  }
}
