package one.meshcore.tools

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import one.meshcore.contact.CONTACT_FLOOD_PATH_SENTINEL
import one.meshcore.contact.ContactFrame
import one.meshcore.contact.addOrUpdateContact
import one.meshcore.map.runDiscoveredNodeAdd
import one.meshcore.meshcore.DiscoverResponse
import one.meshcore.model.toUppercaseHex

internal suspend fun performNodeDiscoveryAdd(
    dependencies: NodeDiscoveryViewModel.Dependencies,
    state: MutableStateFlow<NodeDiscoveryState>,
    namesByKeyHex: MutableMap<String, String>,
    result: NodeDiscoveryResult,
    owner: NodeDiscoveryAddOwner,
) {
    val (service, radioID, owns) = owner
    if (!owns()) return
    val caller = currentCoroutineContext()
    val type = discoveryContactType(result.nodeType) ?: return
    val hex = result.publicKeyHex
    state.update { it.copy(addingPublicKeyHex = hex, addError = null) }
    runDiscoveredNodeAdd(
        maxContacts = dependencies.maxContacts,
        errorText = dependencies.errorText,
        onError = { addError ->
            caller.ensureActive()
            if (owns()) state.update { it.copy(addError = addError) }
        },
    ) {
        service.addOrUpdateContact(
            radioID = radioID,
            radioIDAtInsert = { if (owns()) radioID else null },
            frame = ContactFrame(
                publicKey = result.publicKey,
                type = type,
                flags = 0,
                outPathLength = CONTACT_FLOOD_PATH_SENTINEL,
                outPath = ByteArray(0),
                name = result.name,
                lastAdvertTimestamp = 0,
                latitude = 0.0,
                longitude = 0.0,
                lastModified = NodeDiscoveryViewModel.ADDED_CONTACT_LAST_MODIFIED,
            ),
        )
        currentCoroutineContext().ensureActive()
        if (!owns()) return@runDiscoveredNodeAdd
        namesByKeyHex[hex] = result.name
        state.update { it.copy(addedPublicKeyHexes = it.addedPublicKeyHexes + hex) }
    }
}

internal fun MutableStateFlow<NodeDiscoveryState>.appendNodeDiscoveryResult(
    namesByKeyHex: Map<String, String>,
    response: DiscoverResponse,
    filter: NodeDiscoveryFilter,
    unknownNodeLabel: String,
    receivedAtEpochSeconds: Long,
) {
    val hex = response.publicKey.toUppercaseHex()
    val publicKeyBytes = response.publicKey.toByteArray()
    val row = NodeDiscoveryResult(
        name = namesByKeyHex[hex] ?: unknownDiscoveredNodeName(unknownNodeLabel, publicKeyBytes),
        publicKey = publicKeyBytes,
        nodeType = response.nodeType,
        snr = response.snr,
        snrIn = response.snrIn,
        rssi = response.rssi,
        scanFilter = filter,
        receivedAtEpochSeconds = receivedAtEpochSeconds,
    )
    update { current ->
        val without = current.results.filterNot {
            response.publicKey.contentEquals(it.publicKey) && it.scanFilter == filter
        }
        current.copy(results = without + row)
    }
}
