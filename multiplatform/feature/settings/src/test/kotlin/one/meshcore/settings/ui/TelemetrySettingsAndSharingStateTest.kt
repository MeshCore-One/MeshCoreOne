package one.meshcore.settings.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.core.resources.R
import one.meshcore.meshcore.OtherParamsIntent
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.settings.TelemetryAudience
import one.meshcore.settings.TelemetryCategory
import one.meshcore.settings.TelemetryContactFlagBits
import one.meshcore.settings.TelemetryModes
import one.meshcore.testing.testContactDto
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TelemetrySettingsAndSharingStateTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val radioA = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
    private val radioB = Uuid.normalized("B0000000-0000-0000-0000-000000000002")
    private val idA = Uuid.normalized("00000000-0000-0000-0000-000000000001")
    private val idB = Uuid.normalized("00000000-0000-0000-0000-000000000002")

    private fun chatContact(id: Uuid, radioId: Uuid, name: String, flags: Int): ContactDto = testContactDto(
        id = id,
        radioID = radioId,
        publicKey = ByteArray(32) { idx -> ((idx + name.length) and 0xFF).toByte() },
        name = name,
        typeRawValue = ContactType.CHAT.raw,
        flags = flags,
    )

    private fun settingsState(
        scope: CoroutineScope,
        modes: () -> TelemetryModes?,
        radioId: () -> Uuid? = { radioA },
        isReady: () -> Boolean = { true },
        writeMode: suspend (OtherParamsIntent) -> Unit = {},
        fetchContacts: suspend (Uuid) -> List<ContactDto> = { emptyList() },
        setPermissions: suspend (Uuid, Boolean, Boolean, Boolean) -> ContactDto = { id, b, l, e ->
            var flags = 0
            if (b) flags = flags or TelemetryContactFlagBits.BASE
            if (l) flags = flags or TelemetryContactFlagBits.LOCATION
            if (e) flags = flags or TelemetryContactFlagBits.ENVIRONMENT
            chatContact(id, radioA, "Updated", flags)
        },
    ): TelemetrySettingsState = TelemetrySettingsState(
        scope = scope,
        host = TelemetrySettingsHost(
            writeMode = writeMode,
            fetchContacts = fetchContacts,
            setPermissions = setPermissions,
            connectedModes = modes,
            currentRadioId = radioId,
            isRadioReady = isReady,
        ),
    )

    @Test
    fun locationEveryoneConfirmationTokenGuardsCancelStaleRadioAndGeneration() = runTest(UnconfinedTestDispatcher()) {
        var currentRadio = radioA
        var currentModes = TelemetryModes(base = 2, location = 0, environment = 0)
        val writes = mutableListOf<OtherParamsIntent>()
        val state = settingsState(
            scope = backgroundScope,
            modes = { currentModes },
            radioId = { currentRadio },
            writeMode = { writes.add(it) },
        )
        state.activate()

        state.selectAudience(TelemetryAudience.EVERYONE, TelemetryCategory.LOCATION)
        val first = assertNotNull(state.pendingLocationEveryoneConfirmation)
        assertEquals(TelemetryAudience.EVERYONE, first.baseAudience)
        assertTrue(writes.isEmpty())

        state.pendingLocationEveryoneConfirmation = null
        state.cancelLocationEveryone(first)
        state.confirmLocationEveryone(first)
        runCurrent()
        assertTrue(writes.isEmpty())

        state.selectAudience(TelemetryAudience.EVERYONE, TelemetryCategory.LOCATION)
        val expired = assertNotNull(state.pendingLocationEveryoneConfirmation)
        state.deactivate()
        state.activate()
        state.confirmLocationEveryone(expired)
        runCurrent()
        assertTrue(writes.isEmpty())

        state.selectAudience(TelemetryAudience.EVERYONE, TelemetryCategory.LOCATION)
        val staleRadio = assertNotNull(state.pendingLocationEveryoneConfirmation)
        currentRadio = radioB
        state.confirmLocationEveryone(staleRadio)
        runCurrent()
        assertTrue(writes.isEmpty())

        currentRadio = radioA
        currentModes = TelemetryModes(base = 1, location = 0, environment = 0)
        state.selectAudience(TelemetryAudience.EVERYONE, TelemetryCategory.LOCATION)
        val confirm = assertNotNull(state.pendingLocationEveryoneConfirmation)
        assertEquals(TelemetryAudience.CONTACTS, confirm.baseAudience)
        state.confirmLocationEveryone(confirm)
        runCurrent()
        assertEquals(listOf(OtherParamsIntent(telemetryModeLocation = 2)), writes)
        assertFalse(state.isSaving)
    }

    @Test
    fun disappearDuringWriteResetsSavingIgnoresStaleErrorAndRepairsLaggedModes() = runTest(UnconfinedTestDispatcher()) {
        var currentModes = TelemetryModes(base = 2, location = 1, environment = 0)
        val firstWriteGate = CompletableDeferred<Unit>()
        var failFirstWrite = false
        val repaired = mutableListOf<Uuid>()

        val contacts = listOf(
            chatContact(idB, radioA, "Bob", flags = 0x04),
            chatContact(idA, radioA, "Alice", flags = 0x04),
        )
        val state = settingsState(
            scope = backgroundScope,
            modes = { currentModes },
            writeMode = { _ ->
                if (failFirstWrite) {
                    firstWriteGate.await()
                    error("transient")
                }
            },
            fetchContacts = { contacts },
            setPermissions = { id, b, l, e ->
                repaired.add(id)
                if (id == idA) {
                    currentModes = TelemetryModes(base = 1, location = 1, environment = 0)
                }
                var flags = 0
                if (b) flags = flags or TelemetryContactFlagBits.BASE
                if (l) flags = flags or TelemetryContactFlagBits.LOCATION
                if (e) flags = flags or TelemetryContactFlagBits.ENVIRONMENT
                chatContact(id, radioA, "Repaired", flags)
            },
        )

        failFirstWrite = true
        state.activate()
        state.selectAudience(TelemetryAudience.CONTACTS, TelemetryCategory.BASE)
        assertTrue(state.isSaving)
        state.deactivate()
        assertFalse(state.isSaving)

        state.activate()
        firstWriteGate.complete(Unit)
        runCurrent()
        assertNull(state.errorMessage)
        assertFalse(state.isSaving)

        failFirstWrite = false
        state.selectAudience(TelemetryAudience.CONTACTS, TelemetryCategory.BASE)
        runCurrent()
        assertEquals(listOf(idA, idB), repaired)
        assertFalse(state.isSaving)
        assertNull(state.errorMessage)
    }

    @Test
    fun externalDivergenceAndRadioChangeStopRepairMidLoop() = runTest(UnconfinedTestDispatcher()) {
        var currentRadio = radioA
        var currentModes = TelemetryModes(base = 2, location = 1, environment = 0)
        var currentReady = true
        val repaired = mutableListOf<Uuid>()
        val contacts = listOf(
            chatContact(idA, radioA, "Alice", flags = 0x04),
            chatContact(idB, radioA, "Bob", flags = 0x04),
        )
        var onRepairStep: (Uuid) -> Unit = {}

        val state = settingsState(
            scope = backgroundScope,
            modes = { currentModes },
            radioId = { currentRadio },
            isReady = { currentReady },
            writeMode = { intent ->
                currentModes = currentModes.copy(base = intent.telemetryModeBase ?: currentModes.base)
            },
            fetchContacts = { contacts },
            setPermissions = { id, _, _, _ ->
                repaired.add(id)
                onRepairStep(id)
                chatContact(id, radioA, "Repaired", 0x06)
            },
        )

        state.activate()
        onRepairStep = { currentModes = TelemetryModes(base = 2, location = 1, environment = 0) }
        state.selectAudience(TelemetryAudience.CONTACTS, TelemetryCategory.BASE)
        runCurrent()
        assertEquals(listOf(idA), repaired)

        repaired.clear()
        currentModes = TelemetryModes(base = 2, location = 1, environment = 0)
        onRepairStep = { currentRadio = radioB }
        state.selectAudience(TelemetryAudience.CONTACTS, TelemetryCategory.BASE)
        runCurrent()
        assertEquals(listOf(idA), repaired)

        repaired.clear()
        currentRadio = radioA
        currentModes = TelemetryModes(base = 2, location = 1, environment = 0)
        onRepairStep = { currentReady = false }
        state.selectAudience(TelemetryAudience.CONTACTS, TelemetryCategory.BASE)
        runCurrent()
        assertEquals(listOf(idA), repaired)
    }

    @Test
    fun sharingStateHandlesOfflineGatingOptimisticToggleRollbackAndStaleDeactivate() =
        runTest(UnconfinedTestDispatcher()) {
            var stored = chatContact(idA, radioA, "Mara", flags = 0x02)
            var currentModes: TelemetryModes? = null
            var currentRadio: Uuid? = null
            var currentReady = false
            val writeGate = CompletableDeferred<ContactDto>()
            var useGate = false
            var failWrite = false

            val state = TelemetrySharingState(
                contactId = idA,
                scope = backgroundScope,
                host = TelemetrySharingHost(
                    fetchContact = { stored },
                    setPermissions = { id, b, l, e ->
                        if (failWrite) error("Radio failed")
                        if (useGate) return@TelemetrySharingHost writeGate.await()
                        var flags = 0
                        if (b) flags = flags or TelemetryContactFlagBits.BASE
                        if (l) flags = flags or TelemetryContactFlagBits.LOCATION
                        if (e) flags = flags or TelemetryContactFlagBits.ENVIRONMENT
                        stored = chatContact(id, radioA, "Mara", flags)
                        stored
                    },
                    connectedModes = { currentModes },
                    currentRadioId = { currentRadio },
                    isRadioReady = { currentReady },
                    errorText = { it.message ?: "error" },
                ),
            )

            state.activate()
            state.reload()
            runCurrent()
            assertEquals(0x02, state.displayedFlags)
            assertEquals(
                context.getString(R.string.settings_telemetry_sharing_unavailable),
                state.statusText(TelemetryCategory.BASE, context),
            )

            currentRadio = radioA
            currentReady = true
            currentModes = TelemetryModes(base = 1, location = 1, environment = 2)
            assertTrue(state.showsSwitch(TelemetryCategory.BASE))
            assertTrue(state.showsSwitch(TelemetryCategory.LOCATION))
            assertFalse(state.showsSwitch(TelemetryCategory.ENVIRONMENT))
            assertEquals(
                context.getString(R.string.settings_telemetry_sharing_included),
                state.statusText(TelemetryCategory.ENVIRONMENT, context),
            )

            useGate = true
            state.setCategory(TelemetryCategory.LOCATION, granted = true)
            assertTrue(state.isSaving)
            assertEquals(0x06, state.displayedFlags)

            state.deactivate()
            assertFalse(state.isSaving)
            stored = chatContact(idA, radioA, "Mara", flags = 0x0A)
            state.activate()
            state.reload()
            runCurrent()
            assertEquals(0x0A, state.displayedFlags)

            writeGate.complete(chatContact(idA, radioA, "Mara", flags = 0x06))
            runCurrent()
            assertEquals(0x0A, state.displayedFlags)

            useGate = false
            failWrite = true
            state.setCategory(TelemetryCategory.BASE, granted = false)
            runCurrent()
            assertEquals(0x0A, state.displayedFlags)
            assertEquals("Radio failed", state.errorMessage)
            assertFalse(state.isSaving)
        }

    @Test
    fun footerLinesMatchBaseAudienceAndOmitSensorsOff() {
        val limited = TelemetryModes(base = 1, location = 2, environment = 0)
        assertEquals(
            listOf(
                context.getString(R.string.settings_telemetry_requests_contacts),
                context.getString(R.string.settings_telemetry_location_everyone_limited),
            ),
            telemetrySettingsFooterLines(limited, context),
        )
        val openAll = TelemetryModes(base = 2, location = 2, environment = 2)
        assertEquals(
            listOf(
                context.getString(R.string.settings_telemetry_requests_everyone),
                context.getString(R.string.settings_telemetry_location_everyone),
                context.getString(R.string.settings_telemetry_sensors_everyone),
            ),
            telemetrySettingsFooterLines(openAll, context),
        )
    }

    @Test
    fun reloadContactsAndRepairExcludeVirtualLocalCli() = runTest(UnconfinedTestDispatcher()) {
        val virtualCli = chatContact(
            idA,
            radioA,
            "Local CLI",
            flags = TelemetryContactFlagBits.LOCATION,
        ).copy(isVirtualLocalCli = true)
        val normalChat = chatContact(idB, radioA, "Alice", flags = TelemetryContactFlagBits.LOCATION)
        val repairedIds = mutableListOf<Uuid>()
        var currentModes = TelemetryModes(base = 2, location = 1, environment = 0)
        val state = settingsState(
            scope = backgroundScope,
            modes = { currentModes },
            fetchContacts = { listOf(virtualCli, normalChat) },
            writeMode = { currentModes = TelemetryModes(base = 1, location = 1, environment = 0) },
            setPermissions = { id, b, l, e ->
                repairedIds += id
                var flags = 0
                if (b) flags = flags or TelemetryContactFlagBits.BASE
                if (l) flags = flags or TelemetryContactFlagBits.LOCATION
                if (e) flags = flags or TelemetryContactFlagBits.ENVIRONMENT
                chatContact(id, radioA, "Updated", flags)
            },
        )
        state.activate()
        state.reloadContacts()
        runCurrent()

        assertEquals(listOf(idB), state.contacts.map { it.id })
        assertEquals(listOf(idB), state.filteredContacts.map { it.id })

        state.selectAudience(TelemetryAudience.CONTACTS, TelemetryCategory.BASE)
        runCurrent()

        assertEquals(listOf(idB), repairedIds)
    }
}
