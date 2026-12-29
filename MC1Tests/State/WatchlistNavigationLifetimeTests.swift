import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Watchlist board lifetime")
@MainActor
struct WatchlistNavigationLifetimeTests {
  @Test
  func `a missing board child returns to the board and a live child stays`() async throws {
    let radioID = UUID()
    let harness = try await ConnectedAppTestHarness(preSeededRadioID: radioID)
    defer { Task { await harness.close() } }
    let snapshot = try await harness.connect()
    let appState = harness.appState
    let services = snapshot.services
    let repeater = makeRepeater(radioID: radioID, name: "Ridge")
    let routes = NodesNavigationState(containerMode: .compactStack)
    appState.navigation.navigateToWatchlist(radioID: radioID)
    routes.openContact(repeater, in: appState.navigation)
    let root = try #require(NodesNavigationState.root(in: appState.navigation))

    await appState.invalidateMissingNodesContact(from: ObjectIdentifier(services)) { _ in true }
    #expect(appState.navigation.nodesSelection?.contact?.id == repeater.id)

    await appState.invalidateMissingNodesContact(from: ObjectIdentifier(services)) { _ in false }
    #expect(appState.navigation.nodesSelection?.contact == nil)
    #expect(routes.compactPath(in: appState.navigation) == [root])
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
