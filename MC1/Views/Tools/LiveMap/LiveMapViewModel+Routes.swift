import CoreLocation
import Foundation
import MC1Services

extension LiveMapViewModel {
  /// Builds the node index for `key`. SwiftUI cancels a superseded build, so the
  /// result installs only when the task is still active and `key` is the latest request.
  func rebuildIndex(for key: LiveMapIndexKey) async {
    requestedIndexKey = key
    guard let radioID = key.radioID else {
      installIndex(.empty, radioID: nil)
      return
    }
    let index: LiveMapNodeIndex
    do {
      guard let fetched = try await fetchIndex(radioID: radioID) else {
        guard !Task.isCancelled, requestedIndexKey == key else { return }
        installIndex(.empty, radioID: nil)
        return
      }
      index = fetched
    } catch is CancellationError {
      return
    } catch {
      logIndexFailure(error)
      return
    }
    guard !Task.isCancelled, requestedIndexKey == key else { return }
    installIndex(index, radioID: radioID)
    frameRepeatersIfNeeded()
  }

  /// Nil while disconnected.
  private func fetchIndex(radioID: UUID) async throws -> LiveMapNodeIndex? {
    if let indexNodeLoader {
      guard let nodes = try await indexNodeLoader(radioID) else { return nil }
      return LiveMapNodeIndex(contacts: nodes.contacts, discoveredNodes: nodes.discovered)
    }
    guard let dataStore else { return nil }
    let directory = try await dataStore.fetchMeshNodeDirectory(radioID: radioID)
    try Task.checkCancellation()
    let contacts = try await dataStore.fetchContacts(radioID: radioID)
    let contactsByKey = Dictionary(uniqueKeysWithValues: contacts.map { ($0.publicKey, $0) })
    return LiveMapNodeIndex(directory: directory, contactsByKey: contactsByKey)
  }

  func installIndex(_ index: LiveMapNodeIndex, radioID: UUID?) {
    nodeIndex = index
    indexRadioID = radioID
    indexVersion += 1
  }

  /// Matches the anchor cached routes terminate on so the radio dot stays aligned when zoomed in.
  func displayRadioLocation(for location: CLLocationCoordinate2D?) -> CLLocationCoordinate2D? {
    guard let location else { return nil }
    return routeCacheKey.updated(indexVersion: indexVersion, location: location).anchor
  }

  /// The route for an arrival, resolved on first use. The cache is valid for one
  /// `LiveMapRouteCacheKey` and clears when the index or rounded anchor changes.
  func route(for entry: RxLogEntryDTO) -> LiveMapRoute {
    let key = routeCacheKey.updated(indexVersion: indexVersion, location: radioLocation)
    if key != routeCacheKey {
      routeCache.removeAll()
      routeCacheKey = key
    }
    if let cached = routeCache[entry.id] {
      return cached
    }
    let route = LiveMapRouteResolver.route(for: entry, index: nodeIndex, radioLocation: key.anchor)
    routeCache[entry.id] = route
    return route
  }
}
