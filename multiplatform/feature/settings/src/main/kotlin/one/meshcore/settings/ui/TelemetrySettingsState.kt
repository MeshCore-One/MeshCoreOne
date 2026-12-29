package one.meshcore.settings.ui

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.contact.displayName
import one.meshcore.core.resources.R
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import one.meshcore.meshcore.OtherParamsIntent
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.settings.TelemetryAudience
import one.meshcore.settings.TelemetryCategory
import one.meshcore.settings.TelemetryModes
import one.meshcore.settings.TelemetryShareEdit
import one.meshcore.suspendRunCatchingException

@Stable
abstract class TelemetryActionState(protected val scope: CoroutineScope) {
    var isSaving by mutableStateOf(false)
        protected set
    var errorMessage by mutableStateOf<String?>(null)
    var isActive by mutableStateOf(false)
        protected set
    var activeGeneration by mutableIntStateOf(0)
        protected set

    open fun activate() {
        activeGeneration += 1
        isActive = true
    }

    open fun deactivate() {
        activeGeneration += 1
        isActive = false
        isSaving = false
    }

    protected fun isCurrentGeneration(generation: Int): Boolean = isActive && activeGeneration == generation

    protected fun finishSavingIfCurrent(generation: Int) {
        if (isCurrentGeneration(generation)) {
            isSaving = false
        }
    }
}

@Immutable
data class LocationEveryoneConfirmation(
    val id: String,
    val generation: Int,
    val radioId: Uuid,
    val baseAudience: TelemetryAudience,
)

@Stable
class TelemetrySettingsHost(
    val writeMode: suspend (OtherParamsIntent) -> Unit = {},
    val fetchContacts: suspend (Uuid) -> List<ContactDto> = { emptyList() },
    val setPermissions: suspend (Uuid, Boolean, Boolean, Boolean) -> ContactDto = { _, _, _, _ ->
        error("No contact service")
    },
    val connectedModes: () -> TelemetryModes? = { null },
    val currentRadioId: () -> Uuid? = { null },
    val isRadioReady: () -> Boolean = { false },
    val errorText: (Throwable) -> String = { it.message.orEmpty() },
)

@Stable
class TelemetrySettingsState(
    scope: CoroutineScope,
    private var host: TelemetrySettingsHost = TelemetrySettingsHost(),
) : TelemetryActionState(scope) {
    var contacts by mutableStateOf<List<ContactDto>>(emptyList())
        private set
    var searchText by mutableStateOf("")
    var showFavoritesOnly by mutableStateOf(false)
    val retryAlert = RetryAlertState()
    var pendingLocationEveryoneConfirmation by mutableStateOf<LocationEveryoneConfirmation?>(null)

    private var armedLocationEveryoneConfirmationId: String? = null

    val displayedModes: TelemetryModes
        get() = host.connectedModes() ?: TelemetryModes()

    val showsContactsSection: Boolean
        get() {
            if (host.connectedModes() == null) return false
            if (audience(TelemetryCategory.BASE) == TelemetryAudience.OFF) return false
            return TelemetryCategory.entries.any { audience(it) == TelemetryAudience.CONTACTS }
        }

    val filteredContacts: List<ContactDto>
        get() {
            var result = contacts.filter { !it.isVirtualLocalCli }
            if (showFavoritesOnly) {
                result = result.filter { it.isFavorite }
            }
            val query = searchText.trim()
            if (query.isNotEmpty()) {
                result = result.filter { it.displayName.containsIgnoringCaseAndDiacritics(query) }
            }
            return result.sortedWith(
                compareByDescending<ContactDto> { it.isFavorite }
                    .thenBy { it.displayName.lowercase() }
                    .thenBy { it.id.value },
            )
        }

    fun updateHost(next: TelemetrySettingsHost) {
        host = next
    }

    override fun deactivate() {
        super.deactivate()
        armedLocationEveryoneConfirmationId = null
        pendingLocationEveryoneConfirmation = null
    }

    fun audience(category: TelemetryCategory): TelemetryAudience = displayedModes.audience(category)

    fun selectAudience(
        newAudience: TelemetryAudience,
        category: TelemetryCategory,
        onMaxRetriesExceeded: () -> Unit = {},
    ) {
        val radioId = host.currentRadioId() ?: return
        val modes = host.connectedModes() ?: return
        if (isSaving || !host.isRadioReady()) return
        if (category != TelemetryCategory.BASE && audience(TelemetryCategory.BASE) == TelemetryAudience.OFF) return
        if (newAudience == modes.audience(category)) return

        if (category == TelemetryCategory.LOCATION && newAudience == TelemetryAudience.EVERYONE) {
            val confirmation = LocationEveryoneConfirmation(
                id = Uuid.random().value,
                generation = activeGeneration,
                radioId = radioId,
                baseAudience = modes.audience(TelemetryCategory.BASE),
            )
            armedLocationEveryoneConfirmationId = confirmation.id
            pendingLocationEveryoneConfirmation = confirmation
            return
        }

        armedLocationEveryoneConfirmationId = null
        pendingLocationEveryoneConfirmation = null
        startModeWrite(category, newAudience, onMaxRetriesExceeded)
    }

    fun confirmLocationEveryone(confirmation: LocationEveryoneConfirmation, onMaxRetriesExceeded: () -> Unit = {}) {
        if (armedLocationEveryoneConfirmationId != confirmation.id) return
        armedLocationEveryoneConfirmationId = null
        pendingLocationEveryoneConfirmation = null
        if (!canConfirmLocationEveryone(confirmation)) return
        startModeWrite(TelemetryCategory.LOCATION, TelemetryAudience.EVERYONE, onMaxRetriesExceeded)
    }

    private fun canConfirmLocationEveryone(confirmation: LocationEveryoneConfirmation): Boolean {
        if (!isActive || activeGeneration != confirmation.generation) return false
        if (isSaving || !host.isRadioReady()) return false
        return host.currentRadioId() == confirmation.radioId
    }

    fun cancelLocationEveryone(confirmation: LocationEveryoneConfirmation) {
        if (armedLocationEveryoneConfirmationId == confirmation.id) {
            armedLocationEveryoneConfirmationId = null
        }
        if (pendingLocationEveryoneConfirmation?.id == confirmation.id) {
            pendingLocationEveryoneConfirmation = null
        }
    }

    suspend fun reloadContacts() {
        val generation = activeGeneration
        val radioId = host.currentRadioId()
        if (radioId == null) {
            if (isActive && activeGeneration == generation) {
                contacts = emptyList()
            }
            return
        }
        val loaded = suspendRunCatchingException {
            host.fetchContacts(radioId).filter { it.type == ContactType.CHAT && !it.isVirtualLocalCli }
        }.getOrNull() ?: return
        if (isActive && activeGeneration == generation && host.currentRadioId() == radioId) {
            contacts = loaded
        }
    }

    private fun startModeWrite(
        category: TelemetryCategory,
        audience: TelemetryAudience,
        onMaxRetriesExceeded: () -> Unit,
    ) {
        val radioId = host.currentRadioId() ?: return
        val preWriteModes = host.connectedModes() ?: return
        val generation = activeGeneration
        val targetModes = preWriteModes.updating(category, audience)
        val intent = category.intentFor(audience)

        isSaving = true
        errorMessage = null

        scope.launch {
            suspendRunCatchingException {
                host.writeMode(intent)
            }.onFailure { error ->
                if (isActive && activeGeneration == generation) {
                    isSaving = false
                    if (error.isRetryableSettingsError()) {
                        retryAlert.show(
                            message = host.errorText(error),
                            onRetry = { startModeWrite(category, audience, onMaxRetriesExceeded) },
                            onMaxRetriesExceeded = onMaxRetriesExceeded,
                        )
                    } else {
                        errorMessage = host.errorText(error)
                    }
                }
                return@launch
            }

            if (isActive && activeGeneration == generation) {
                retryAlert.reset()
            }

            runRepairIfNeeded(
                generation = generation,
                capturedRadioId = radioId,
                preWriteModes = preWriteModes,
                targetModes = targetModes,
            )
        }
    }

    private suspend fun runRepairIfNeeded(
        generation: Int,
        capturedRadioId: Uuid,
        preWriteModes: TelemetryModes,
        targetModes: TelemetryModes,
    ) {
        if (targetModes.audience(TelemetryCategory.BASE) != TelemetryAudience.CONTACTS) {
            finishSavingIfCurrent(generation)
            return
        }

        val guard = RepairSessionGuard(generation, capturedRadioId, preWriteModes, targetModes)
        if (!guard.canContinue()) {
            finishSavingIfCurrent(generation)
            return
        }

        suspendRunCatchingException {
            val chatContacts = host.fetchContacts(capturedRadioId)
                .filter { it.type == ContactType.CHAT && !it.isVirtualLocalCli }
            val candidates = chatContacts
                .filter { TelemetryShareEdit.needsBaseGrant(it.flags, targetModes) }
                .sortedBy { it.id.value }

            for (contact in candidates) {
                if (!guard.canContinue()) {
                    finishSavingIfCurrent(generation)
                    return
                }
                repairSingleContact(contact, generation)
            }

            finishSavingIfCurrent(generation)
            refreshContactsAfterRepair(capturedRadioId, generation)
        }.onFailure { error ->
            if (isCurrentGeneration(generation)) {
                errorMessage = host.errorText(error)
                isSaving = false
            }
        }
    }

    private suspend fun repairSingleContact(contact: ContactDto, generation: Int) {
        val updated = host.setPermissions(
            contact.id,
            true,
            TelemetryShareEdit.shareLocation(contact.flags),
            TelemetryShareEdit.shareEnvironment(contact.flags),
        )
        if (!isCurrentGeneration(generation)) return
        val idx = contacts.indexOfFirst { it.id == updated.id }
        if (idx >= 0) {
            contacts = contacts.toMutableList().apply { set(idx, updated) }
        }
    }

    private suspend fun refreshContactsAfterRepair(capturedRadioId: Uuid, generation: Int) {
        if (!isCurrentGeneration(generation)) return
        val refreshed = suspendRunCatchingException {
            host.fetchContacts(capturedRadioId).filter { it.type == ContactType.CHAT && !it.isVirtualLocalCli }
        }.getOrNull() ?: return
        if (isCurrentGeneration(generation)) {
            contacts = refreshed
        }
    }

    private inner class RepairSessionGuard(
        private val generation: Int,
        private val capturedRadioId: Uuid,
        private val preWriteModes: TelemetryModes,
        private val targetModes: TelemetryModes,
    ) {
        private var observedTargetModes = false

        fun canContinue(): Boolean {
            if (!isCurrentGeneration(generation)) return false
            if (!host.isRadioReady() || host.currentRadioId() != capturedRadioId) return false
            val currentModes = host.connectedModes() ?: return false
            if (currentModes == targetModes) {
                observedTargetModes = true
                return true
            }
            return !observedTargetModes && currentModes == preWriteModes
        }
    }
}

@Stable
class TelemetrySharingHost(
    val fetchContact: suspend (Uuid) -> ContactDto? = { null },
    val setPermissions: suspend (Uuid, Boolean, Boolean, Boolean) -> ContactDto = { _, _, _, _ ->
        error("No contact service")
    },
    val connectedModes: () -> TelemetryModes? = { null },
    val currentRadioId: () -> Uuid? = { null },
    val isRadioReady: () -> Boolean = { false },
    val errorText: (Throwable) -> String = { it.message.orEmpty() },
)

@Stable
class TelemetrySharingState(
    val contactId: Uuid,
    scope: CoroutineScope,
    private var host: TelemetrySharingHost = TelemetrySharingHost(),
) : TelemetryActionState(scope) {
    var contact by mutableStateOf<ContactDto?>(null)
        private set
    var displayedFlags by mutableIntStateOf(0)

    private var latestEditId: String = Uuid.random().value

    val matchingDeviceModes: TelemetryModes?
        get() {
            val loaded = contact ?: return null
            val radioId = host.currentRadioId() ?: return null
            if (loaded.radioID != radioId) return null
            return host.connectedModes()
        }

    fun updateHost(next: TelemetrySharingHost) {
        host = next
    }

    fun showsSwitch(category: TelemetryCategory): Boolean {
        val modes = matchingDeviceModes ?: return false
        if (modes.audience(TelemetryCategory.BASE) == TelemetryAudience.OFF) return false
        return modes.audience(category) == TelemetryAudience.CONTACTS
    }

    fun isGranted(category: TelemetryCategory): Boolean = (displayedFlags and category.flagBit) != 0

    fun statusText(category: TelemetryCategory, context: Context): String {
        val modes = matchingDeviceModes
            ?: return context.getString(R.string.settings_telemetry_sharing_unavailable)
        val baseAudience = modes.audience(TelemetryCategory.BASE)
        if (baseAudience == TelemetryAudience.OFF) {
            return TelemetryAudience.OFF.localizedTitle(context)
        }
        val audience = modes.audience(category)
        if (baseAudience == TelemetryAudience.CONTACTS &&
            category != TelemetryCategory.BASE &&
            audience == TelemetryAudience.EVERYONE
        ) {
            return if (isGranted(TelemetryCategory.BASE)) {
                context.getString(R.string.settings_telemetry_sharing_included)
            } else {
                context.getString(R.string.settings_telemetry_sharing_requires_battery)
            }
        }
        return audience.localizedTitle(context)
    }

    suspend fun reload() {
        if (isSaving) return
        val generation = activeGeneration
        val fetched = suspendRunCatchingException { host.fetchContact(contactId) }.getOrNull() ?: return
        if (isCurrentGeneration(generation) && !isSaving) {
            contact = fetched
            displayedFlags = fetched.flags
        }
    }

    fun setCategory(category: TelemetryCategory, granted: Boolean) {
        if (isSaving || !host.isRadioReady()) return
        val modes = matchingDeviceModes ?: return
        if (modes.audience(TelemetryCategory.BASE) == TelemetryAudience.OFF) return
        if (modes.audience(category) != TelemetryAudience.CONTACTS) return

        val previousFlags = displayedFlags
        val nextFlags = TelemetryShareEdit.flags(
            applying = category,
            granted = granted,
            modes = modes,
            to = previousFlags,
        )
        if (nextFlags == previousFlags) return

        val generation = activeGeneration
        val editId = Uuid.random().value
        latestEditId = editId
        displayedFlags = nextFlags
        isSaving = true
        errorMessage = null

        scope.launch {
            suspendRunCatchingException {
                host.setPermissions(
                    contactId,
                    TelemetryShareEdit.shareBase(nextFlags),
                    TelemetryShareEdit.shareLocation(nextFlags),
                    TelemetryShareEdit.shareEnvironment(nextFlags),
                )
            }.onSuccess { updated ->
                if (isCurrentGeneration(generation) && latestEditId == editId) {
                    contact = updated
                    displayedFlags = updated.flags
                    isSaving = false
                }
            }.onFailure { error ->
                if (isCurrentGeneration(generation) && latestEditId == editId) {
                    displayedFlags = previousFlags
                    isSaving = false
                    errorMessage = host.errorText(error)
                }
            }
        }
    }
}

private fun TelemetryCategory.intentFor(audience: TelemetryAudience): OtherParamsIntent = when (this) {
    TelemetryCategory.BASE -> OtherParamsIntent(telemetryModeBase = audience.rawValue)
    TelemetryCategory.LOCATION -> OtherParamsIntent(telemetryModeLocation = audience.rawValue)
    TelemetryCategory.ENVIRONMENT -> OtherParamsIntent(telemetryModeEnvironment = audience.rawValue)
}
