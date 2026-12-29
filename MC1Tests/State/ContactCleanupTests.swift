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
  func `bulk cleanup waits for each ACK and deletes local messages`() async throws {
    let env = try await makeEnvironment()
    defer { env.stop() }
    let task = Task { try await env.manager.removeUnfavoritedNodes() }

    for count in 1...3 {
      try await waitForRemoveCommands(count, radio: env.radio)
      #expect(await env.radio.sentCount(for: .removeContact) == count)
      #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).count == 4 - count)
      await replyOK(on: env.radio)
    }
    let result = try await task.value

    #expect(result.removed == 3)
    try await waitUntil("sync coordinator should publish contact and conversation updates") {
      env.contactsChangedCount > 0 && env.conversationsChangedCount > 0
    }
    for id in env.contactIDs {
      #expect(try await env.services.dataStore.fetchMessages(radioID: env.radioID, contactID: id, limit: 10).isEmpty)
    }
  }

  @Test
  func `failed radio removal preserves local data and flushes completed deletions`() async throws {
    let env = try await makeEnvironment()
    defer { env.stop() }
    let task = Task { try await env.manager.removeUnfavoritedNodes() }
    try await waitForRemoveCommands(1, radio: env.radio)
    await replyOK(on: env.radio)
    try await waitForRemoveCommands(2, radio: env.radio)
    await replyError(code: ErrorCode.illegalArgument.rawValue, on: env.radio)
    let result = try await task.value

    #expect(result.removed == 1)
    #expect(result.total == 3)
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).count == 2)
    try await waitUntil("sync coordinator should publish contact and conversation updates") {
      env.contactsChangedCount > 0 && env.conversationsChangedCount > 0
    }
  }

  @Test
  func `cancellation flushes confirmed deletions and allows subsequent commands`() async throws {
    let env = try await makeEnvironment()
    defer { env.stop() }
    let task = Task { try await env.manager.removeUnfavoritedNodes() }
    try await waitForRemoveCommands(1, radio: env.radio)
    await replyOK(on: env.radio)
    try await waitForRemoveCommands(2, radio: env.radio)
    task.cancel()
    await #expect(throws: CancellationError.self) { try await task.value }

    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).count == 2)
    try await waitUntil("sync coordinator should publish updates after cancellation") {
      env.contactsChangedCount > 0 && env.conversationsChangedCount > 0
    }
    await replyOK(on: env.radio)
    try await env.services.settingsService.setNodeNameVerified("Updated")
    #expect(await env.radio.sentCount(for: .setName) == 1)
  }

  @Test
  func `connection replacement stops further radio removals`() async throws {
    let env = try await makeEnvironment()
    defer { env.stop() }
    let task = Task { try await env.manager.removeUnfavoritedNodes() }
    try await waitForRemoveCommands(1, radio: env.radio)
    await replyOK(on: env.radio)
    _ = await env.manager.disconnect(reason: .userInitiated)
    let result = try await task.value

    #expect(result.removed >= 1)
    #expect(result.removed < 3)
    #expect(result.total == 3)
    try await waitUntil("sync coordinator should publish contact updates") {
      env.contactsChangedCount > 0
    }
  }

  @Test
  func `bulk cleanup rechecks favorites before removing the next contact`() async throws {
    let env = try await makeEnvironment()
    defer { env.stop() }
    let task = Task { try await env.manager.removeUnfavoritedNodes() }
    try await waitForRemoveCommands(1, radio: env.radio)
    let contacts = try await env.services.dataStore.fetchContacts(radioID: env.radioID)
    for contact in contacts {
      try await env.services.dataStore.updateContactLocalPreferences(
        contactID: contact.id,
        nickname: .unchanged,
        isBlocked: nil,
        isFavorite: true,
        clearRemoteCLI: false
      )
    }
    await replyOK(on: env.radio)
    let result = try await task.value

    #expect(result.removed == 1)
    #expect(result.total == 1)
    #expect(await env.radio.sentCount(for: .removeContact) == 1)
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).allSatisfy(\.isFavorite))
  }

  @Test
  func `disconnected link reports partial removal instead of user cancellation`() async throws {
    let env = try await makeEnvironment()
    defer { env.stop() }
    let task = Task { try await env.manager.removeUnfavoritedNodes() }
    try await waitForRemoveCommands(1, radio: env.radio)
    await replyOK(on: env.radio)
    try await waitForRemoveCommands(2, radio: env.radio)
    await env.radio.simulateRemoteLoss()
    let result = try await task.value

    #expect(result.removed == 1)
    #expect(result.total == 3)
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).count == 2)
    try await waitUntil("sync coordinator should publish contact and conversation updates") {
      env.contactsChangedCount > 0 && env.conversationsChangedCount > 0
    }
  }

  @Test
  func `radio not found deletes locally and continues the batch`() async throws {
    let env = try await makeEnvironment()
    defer { env.stop() }
    let task = Task { try await env.manager.removeUnfavoritedNodes() }
    try await waitForRemoveCommands(1, radio: env.radio)
    await replyOK(on: env.radio)
    try await waitForRemoveCommands(2, radio: env.radio)
    await replyError(code: ErrorCode.notFound.rawValue, on: env.radio)
    try await waitForRemoveCommands(3, radio: env.radio)
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).count == 1)
    await replyOK(on: env.radio)
    let result = try await task.value

    #expect(result.removed == 3)
    #expect(result.total == 3)
    #expect(try await env.services.dataStore.fetchContacts(radioID: env.radioID).isEmpty)
    try await waitUntil("sync coordinator should publish contact and conversation updates") {
      env.contactsChangedCount > 0 && env.conversationsChangedCount > 0
    }
  }
}
