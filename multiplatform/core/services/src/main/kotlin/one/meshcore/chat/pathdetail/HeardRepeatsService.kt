package one.meshcore.chat.pathdetail

import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.contactType
import one.meshcore.contact.readContactsOrNull
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.runExceptionFallback
import one.meshcore.tools.RxLogEntry

private const val MS_PER_SECOND: Double = 1000.0

suspend fun loadContacts(contactService: ContactService?, radioId: Uuid?): List<ContactDto> {
    if (contactService == null || radioId == null) return emptyList()
    return contactService.readContactsOrNull(radioId) ?: emptyList()
}

suspend fun loadContacts(contactStore: ContactStore?, radioId: Uuid?): List<ContactDto> {
    if (contactStore == null || radioId == null) return emptyList()
    return runExceptionFallback({ emptyList() }) { contactStore.fetchContacts(radioId) }
}

suspend fun loadRepeaterContacts(contactService: ContactService?, radioId: Uuid?): List<ContactDto> =
    repeaterContacts(loadContacts(contactService, radioId))

suspend fun loadRepeaterContacts(contactStore: ContactStore?, radioId: Uuid?): List<ContactDto> =
    repeaterContacts(loadContacts(contactStore, radioId))

suspend fun loadDiscoveredNodes(
    radioId: Uuid?,
    fetch: suspend (Uuid) -> List<DiscoveredNodeRecord>,
): List<DiscoveredNodeRecord> {
    if (radioId == null) return emptyList()
    return runExceptionFallback({ emptyList() }) { fetch(radioId) }
}

suspend fun loadDiscoveredRepeaters(
    radioId: Uuid?,
    fetch: suspend (Uuid) -> List<DiscoveredNodeRecord>,
): List<DiscoveredNodeRecord> = loadDiscoveredNodes(radioId, fetch).filter { it.contactType == ContactType.REPEATER }

suspend fun loadMessageForPath(fetch: suspend () -> MessageDto?): MessageDto? = runExceptionFallback({ null }, fetch)

fun repeaterContacts(contacts: List<ContactDto>): List<ContactDto> =
    contacts.filter { it.contactType == ContactType.REPEATER }

fun MessagePathArrivals.assemble(entry: RxLogEntry, arrivals: List<RxLogEntry>): List<MessagePathArrival> {
    val combined = if (arrivals.any { it.id == entry.id }) arrivals else arrivals + entry
    return combined.sortedBy { it.receivedAtEpochMs }.map { rxEntry ->
        MessagePathArrival(
            PathArrivalFacts(
                id = rxEntry.id,
                pathNodes = rxEntry.pathNodes,
                pathLength = rxEntry.pathLength,
                snr = rxEntry.snr,
                rssi = rxEntry.rssi,
                receivedAt = rxEntry.receivedAtEpochMs / MS_PER_SECOND,
                isFirst = false,
            ),
        )
    }
}
