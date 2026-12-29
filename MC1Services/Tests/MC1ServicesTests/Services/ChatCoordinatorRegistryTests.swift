import Foundation
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("ChatCoordinatorRegistry")
@MainActor
struct ChatCoordinatorRegistryTests {
  private func makeRegistry(capacity: Int = ChatCoordinatorRegistry.defaultCapacity) throws -> (TestRustRuntime, ChatCoordinatorRegistry) {
    let runtime = try TestRustRuntime()
    let dataStore = RustDataStore(host: runtime.host)
    return (runtime, ChatCoordinatorRegistry(dataStore: dataStore, capacity: capacity))
  }

  @Test
  func `coordinator(for:) returns the same instance on repeat calls`() throws {
    let (runtime, registry) = try makeRegistry()
    defer { runtime.shutdown() }
    let id = ChatConversationID.dm(radioID: UUID(), contactID: UUID())

    let first = registry.coordinator(for: id)
    let second = registry.coordinator(for: id)

    #expect(first === second)
  }

  @Test
  func `Distinct conversation IDs yield distinct coordinators`() throws {
    let (runtime, registry) = try makeRegistry()
    defer { runtime.shutdown() }
    let radioID = UUID()
    let dmID = ChatConversationID.dm(radioID: radioID, contactID: UUID())
    let channelID = ChatConversationID.channel(radioID: radioID, channelID: UUID())

    let dm = registry.coordinator(for: dmID)
    let channel = registry.coordinator(for: channelID)

    #expect(dm !== channel)
  }

  @Test func `coordinator exceeding cap evicts least recently used`() throws {
    let (runtime, registry) = try makeRegistry(capacity: 2)
    defer { runtime.shutdown() }
    let radioID = UUID()

    let idA = ChatConversationID.dm(radioID: radioID, contactID: UUID())
    let idB = ChatConversationID.dm(radioID: radioID, contactID: UUID())
    let idC = ChatConversationID.dm(radioID: radioID, contactID: UUID())

    let firstA = registry.coordinator(for: idA)
    _ = registry.coordinator(for: idB)
    _ = registry.coordinator(for: idC) // evicts A

    let secondA = registry.coordinator(for: idA)
    #expect(firstA !== secondA, "Evicted entry should be reconstructed")
  }

  @Test func `coordinator touching entry promotes it to most recently used`() throws {
    let (runtime, registry) = try makeRegistry(capacity: 2)
    defer { runtime.shutdown() }
    let radioID = UUID()

    let idA = ChatConversationID.dm(radioID: radioID, contactID: UUID())
    let idB = ChatConversationID.dm(radioID: radioID, contactID: UUID())
    let idC = ChatConversationID.dm(radioID: radioID, contactID: UUID())

    let firstA = registry.coordinator(for: idA)
    _ = registry.coordinator(for: idB)
    _ = registry.coordinator(for: idA) // touch — promotes A
    _ = registry.coordinator(for: idC) // evicts B, not A

    let secondA = registry.coordinator(for: idA)
    #expect(firstA === secondA, "Touched entry should survive eviction")
  }

  @Test func `remove(for:) evicts only that conversation so the next lookup starts fresh`() throws {
    let (runtime, registry) = try makeRegistry()
    defer { runtime.shutdown() }
    let radioID = UUID()
    let channelID = ChatConversationID.channel(radioID: radioID, channelID: UUID())
    let dmID = ChatConversationID.dm(radioID: radioID, contactID: UUID())

    let staleChannel = registry.coordinator(for: channelID)
    let dm = registry.coordinator(for: dmID)

    registry.remove(for: channelID)
    registry.remove(for: .channel(radioID: radioID, channelID: UUID())) // absent: no-op

    #expect(registry.coordinator(for: channelID) !== staleChannel)
    #expect(registry.coordinator(for: dmID) === dm)
  }
}
