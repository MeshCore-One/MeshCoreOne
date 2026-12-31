import Foundation
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Contact cleanup", .serialized)
@MainActor
struct ContactCleanupTests {
  let preferences = IsolatedUserDefaults()

  var defaults: UserDefaults {
    preferences.defaults
  }

  @Test
  func `bulk cleanup deletes contacts and messages atomically and queues radio removals`() async throws {
    let env = try await makeEnvironment()
    defer { env.stop() }

    let result = try await env.manager.removeUnfavoritedNodes()

    #expect(result.removed == 3)
    #expect(result.total == 3)
    #expect(result.deferredCount == 0)
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).isEmpty)
    for id in env.contactIDs {
      #expect(try await env.services.dataStore.fetchMessages(radioID: env.radioID, contactID: id, limit: 10).isEmpty)
    }
    for count in 1...3 {
      try await waitForRemoveCommands(count, radio: env.radio)
      await replyOK(on: env.radio)
    }
    #expect(await env.radio.sentCount(for: .removeContact) == 3)
    try await waitUntil("sync coordinator should publish contact and conversation updates") {
      env.contactsChangedCount > 0 && env.conversationsChangedCount > 0
    }
  }

  @Test
  func `batch removeContacts reports removed and skipped IDs and preserves favorites`() async throws {
    let env = try await makeEnvironment()
    defer { env.stop() }
    let favoriteID = env.contactIDs[0]
    try await env.services.dataStore.updateContactLocalPreferences(
      contactID: favoriteID,
      nickname: .unchanged,
      isBlocked: nil,
      isFavorite: true,
      clearRemoteCLI: false
    )
    let missingID = UUID()

    let batch = try await env.services.dataStore.removeContacts(
      radioID: env.radioID,
      contactIDs: [env.contactIDs[1], missingID]
    )
    #expect(batch.removedIDs == [env.contactIDs[1]])
    #expect(batch.skippedIDs == [missingID])
    #expect(batch.radioRemovalsQueued == 1)
    try await waitForRemoveCommands(1, radio: env.radio)
    await replyOK(on: env.radio)

    let result = try await env.manager.removeUnfavoritedNodes()
    #expect(result.removed == 1)
    #expect(result.total == 1)
    try await waitForRemoveCommands(2, radio: env.radio)
    await replyOK(on: env.radio)

    let remaining = try await env.services.dataStore.fetchContacts(radioID: env.radioID)
    #expect(remaining.map(\.id) == [favoriteID])
    #expect(remaining.allSatisfy { $0.isFavorite })

    let noop = try await env.manager.removeUnfavoritedNodes()
    #expect(noop.removed == 0)
    #expect(noop.total == 0)
    #expect(await env.radio.sentCount(for: .removeContact) == 2)
  }

  @Test
  func `disconnected link does not delete local contacts`() async throws {
    let env = try await makeEnvironment()
    defer { env.stop() }
    _ = await env.manager.disconnect(reason: .userInitiated)

    await #expect {
      _ = try await env.manager.removeUnfavoritedNodes()
    } throws: { error in
      if case ConnectionError.notConnected = error { return true }
      return false
    }
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).count == 3)
    #expect(await env.radio.sentCount(for: .removeContact) == 0)
  }

  @Test
  func `radio error on best-effort removal keeps atomic local deletions intact`() async throws {
    let env = try await makeEnvironment()
    defer { env.stop() }

    let result = try await env.manager.removeUnfavoritedNodes()

    #expect(result.removed == 3)
    #expect(result.total == 3)
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).isEmpty)
    try await waitForRemoveCommands(1, radio: env.radio)
    await replyError(code: ErrorCode.illegalArgument.rawValue, on: env.radio)
    await replyOK(on: env.radio)
    await replyOK(on: env.radio)
    try await waitUntil("sync coordinator should publish contact and conversation updates") {
      env.contactsChangedCount > 0 && env.conversationsChangedCount > 0
    }
  }

  @Test
  func `radio not found on best-effort removal leaves atomic batch deleted`() async throws {
    let env = try await makeEnvironment()
    defer { env.stop() }

    let result = try await env.manager.removeUnfavoritedNodes()

    #expect(result.removed == 3)
    #expect(result.total == 3)
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).isEmpty)
    try await waitForRemoveCommands(1, radio: env.radio)
    await replyError(code: ErrorCode.notFound.rawValue, on: env.radio)
    await replyOK(on: env.radio)
    await replyOK(on: env.radio)
    try await waitUntil("sync coordinator should publish contact and conversation updates") {
      env.contactsChangedCount > 0 && env.conversationsChangedCount > 0
    }
  }
}
