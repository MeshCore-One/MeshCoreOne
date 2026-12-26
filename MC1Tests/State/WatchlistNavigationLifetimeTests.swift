import Foundation
@testable import MC1
@testable import MC1Services
import Testing

@Suite("Watchlist board lifetime")
@MainActor
struct WatchlistNavigationLifetimeTests {
  @Test
  func `a missing board child returns to the board and a live child stays`() async throws {
    let radioID = UUID()
    let appState = try await makeAppState(radioID: radioID)
    defer { appState.shutdown() }
    let services = try #require(appState.services)
    let repeater = makeRepeater(radioID: radioID, name: "Ridge")
    let routes = NodesNavigationState(presentation: .compact)
    appState.navigation.navigateToWatchlist(radioID: radioID)
    routes.openContact(repeater, in: appState.navigation)
    let root = try #require(NodesNavigationState.root(in: appState.navigation))

    await appState.invalidateMissingNodesContact(from: ObjectIdentifier(services)) { _ in true }
    #expect(appState.navigation.nodesSelection?.contact?.id == repeater.id)

    await appState.invalidateMissingNodesContact(from: ObjectIdentifier(services)) { _ in false }
    #expect(appState.navigation.nodesSelection?.contact == nil)
    #expect(routes.compactPath(in: appState.navigation) == [root])
  }

  private func makeAppState(radioID: UUID) async throws -> AppState {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let appState = AppState(modelContainer: container, isPlaceholder: true)
    appState.connectionManager.persistConnection(deviceID: UUID(), radioID: radioID, deviceName: "Fixture")
    let services = try ServiceContainer.forTesting(
      host: container.host,
      dataStore: appState.connectionManager.persistenceStore,
      radioID: radioID
    )
    appState.connectionManager.setTestState(connectionState: .disconnected, services: services)
    return appState
  }

  private func makeRepeater(radioID: UUID, name: String) -> ContactDTO {
    ContactDTO(
      id: UUID(),
      radioID: radioID,
      publicKey: Data(repeating: 0x44, count: ProtocolLimits.publicKeySize),
      name: name,
      typeRawValue: ContactType.repeater.rawValue,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: 0,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0,
      isMyNode: true
    )
  }
}
