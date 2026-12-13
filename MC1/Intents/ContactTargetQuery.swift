import AppIntents
import MC1Services

/// Resolves `ContactTargetEntity` values for the current radio. A `nil` current
/// radio yields an empty result, never an error, matching `MessageTargetQuery`.
struct ContactTargetQuery: EntityQuery {
  @Dependency private var bridge: IntentBridge

  func entities(for identifiers: [ContactTargetEntity.ID]) async throws -> [ContactTargetEntity] {
    guard !identifiers.isEmpty else { return [] }
    guard let fetched = try await fetchContacts() else { return [] }
    return resolveContactTargets(matching: identifiers, radioID: fetched.radioID, in: fetched.contacts)
      .map(ContactTargetEntity.init(dto:))
  }

  func suggestedEntities() async throws -> [ContactTargetEntity] {
    guard let fetched = try await fetchContacts() else { return [] }
    return suggestedContactTargets(fetched.contacts).map(ContactTargetEntity.init(dto:))
  }

  @MainActor
  func fetchContacts() async throws -> (radioID: UUID, contacts: [ContactDTO])? {
    guard let scope = currentRadioScope(bridge) else { return nil }
    return try await (scope.radioID, scope.store.fetchContacts(radioID: scope.radioID))
  }
}

extension ContactTargetQuery: EntityStringQuery {
  func entities(matching string: String) async throws -> [ContactTargetEntity] {
    let needle = string.lowercased()
    guard let fetched = try await fetchContacts() else { return [] }
    return suggestedContactTargets(fetched.contacts)
      .filter { $0.displayName.lowercased().contains(needle) }
      .map(ContactTargetEntity.init(dto:))
  }
}
