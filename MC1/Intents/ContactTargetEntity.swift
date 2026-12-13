import AppIntents
import MC1Services

/// Shadow entity for a single contact of any type (chat, repeater, room), used by
/// intents that act on a contact's out path rather than send to it. Its id is the
/// same radio-scoped composite id `MessageTargetEntity` uses for a contact, so a
/// saved shortcut stays bound to the radio it was made against and a stale or
/// other-radio id resolves to no contact rather than the wrong one.
struct ContactTargetEntity: AppEntity {
  static let typeDisplayRepresentation = TypeDisplayRepresentation(
    name: LocalizedStringResource("intent.entity.contact", table: "Tools")
  )
  static let defaultQuery = ContactTargetQuery()

  let id: String
  let displayName: String
  let subtitle: String

  var displayRepresentation: DisplayRepresentation {
    DisplayRepresentation(
      title: "\(displayName)",
      subtitle: "\(subtitle)",
      image: .init(systemName: "person.crop.circle")
    )
  }

  init(dto: ContactDTO) {
    id = Self.id(for: dto)
    displayName = dto.displayName
    subtitle = dto.publicKeyPrefix.hexString
  }

  static func id(for dto: ContactDTO) -> String {
    formatCompositeID(radioID: dto.radioID, kind: .contact, keyHex: dto.publicKey.hexString)
  }
}

/// Matches saved-shortcut ids against the current radio's contacts. An id for
/// another radio, a channel id, or a malformed id resolves to nothing.
func resolveContactTargets(matching ids: [String], radioID: UUID, in contacts: [ContactDTO]) -> [ContactDTO] {
  let byID = Dictionary(
    contacts.filter { $0.radioID == radioID }.map { (ContactTargetEntity.id(for: $0), $0) },
    uniquingKeysWith: { first, _ in first }
  )
  return ids.compactMap { id in
    guard let parsed = parseCompositeID(id), parsed.kind == .contact, parsed.radioID == radioID else { return nil }
    return byID[id]
  }
}

/// Contacts offered in the picker: blocked contacts are left out, the rest sorted by name.
func suggestedContactTargets(_ contacts: [ContactDTO]) -> [ContactDTO] {
  contacts
    .filter { !$0.isBlocked }
    .sorted { $0.displayName.localizedStandardCompare($1.displayName) == .orderedAscending }
}
