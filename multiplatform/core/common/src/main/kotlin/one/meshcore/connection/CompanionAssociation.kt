package one.meshcore.connection

import one.meshcore.model.Uuid
import java.util.Locale

data class CompanionAssociation(val handle: String, val name: String)

fun normalizeBleHandle(handle: String): String = handle.trim().uppercase(Locale.ROOT)

fun companionHandleMatches(left: String, right: String): Boolean {
    val a = normalizeBleHandle(left)
    val b = normalizeBleHandle(right)
    return a.isNotEmpty() && a == b
}

fun leftoverCompanionAssociations(
    associations: List<CompanionAssociation>,
    savedBleHandles: Collection<String>,
    protectedHandles: Collection<String> = emptyList(),
): List<CompanionAssociation> = associations.filter { association ->
    val handle = association.handle.trim()
    handle.isNotEmpty() &&
        savedBleHandles.none { companionHandleMatches(handle, it) } &&
        protectedHandles.none { companionHandleMatches(handle, it) }
}

fun leftoverCompanionAssociationsForPairing(
    associations: List<CompanionAssociation>,
    savedDevices: List<SavedRadioDevice>,
    connectionState: RadioConnectionState,
    lastConnectedRadioId: Uuid?,
): List<CompanionAssociation> = leftoverCompanionAssociations(
    associations = associations,
    savedBleHandles = savedDevices.mapNotNull { it.bleHandle },
    protectedHandles = leftoverProtectedHandles(savedDevices, connectionState, lastConnectedRadioId),
)

fun leftoverProtectedHandles(
    savedDevices: List<SavedRadioDevice>,
    connectionState: RadioConnectionState,
    lastConnectedRadioId: Uuid?,
): List<String> {
    if (!connectionState.isRadioLinked) return emptyList()
    return savedDevices.filter { it.radioId == lastConnectedRadioId }.mapNotNull { it.bleHandle }
}

fun clearStaleCompanionPairings(associations: List<CompanionAssociation>, disassociate: (String) -> Unit) {
    associations.forEach { association ->
        val handle = association.handle.trim()
        if (handle.isNotEmpty()) disassociate(handle)
    }
}

fun troubleshootingFactoryResetEnabled(pairingCount: Int): Boolean = pairingCount > 0

fun companionAssociationRemovals(
    previous: List<CompanionAssociation>,
    current: List<CompanionAssociation>,
): List<CompanionAssociation> = previous.filter { prior ->
    current.none { companionHandleMatches(prior.handle, it.handle) }
}

const val COMPANION_REMOVE_BOND_MIN_SDK = 36

fun companionDeviceManagerCanRemoveBond(sdkInt: Int): Boolean = sdkInt >= COMPANION_REMOVE_BOND_MIN_SDK

const val COMPANION_PRESENCE_MIN_SDK = 31

fun companionDeviceManagerCanObservePresence(sdkInt: Int): Boolean = sdkInt >= COMPANION_PRESENCE_MIN_SDK

fun savedDeviceMatchingCompanionHandle(devices: List<SavedRadioDevice>, handle: String): SavedRadioDevice? =
    devices.firstOrNull { device ->
        device.bleHandle?.let { companionHandleMatches(handle, it) } == true
    }

interface ConnectionActions :
    ConnectionSessionActions,
    ConnectionSavedDeviceActions

sealed interface ConnectionAlert {
    data object BluetoothUnauthorized : ConnectionAlert

    data class Generic(val message: String?) : ConnectionAlert

    data class Pairing(val target: PairingTarget, val kind: PairingFailureKind) : ConnectionAlert
}
