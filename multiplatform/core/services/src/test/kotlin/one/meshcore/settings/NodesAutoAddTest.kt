package one.meshcore.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import one.meshcore.contact.AutoAddConfigBits
import one.meshcore.contact.AutoAddMode
import one.meshcore.map.LatLng
import one.meshcore.map.LocationAuthorizationStatus
import one.meshcore.map.LocationService
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.rust.RadioCliWireReply
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustDeviceStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration

class ManualCoordinateReconciliationTest {
    @Test
    fun aDeviceGpsAutoUpdateIsTurnedOffBecauseTheWriteTurnedTheGpsOff() {
        val reconciliation = manualCoordinateReconciliation(
            autoUpdateLocation = true,
            gpsSource = GpsSource.DEVICE,
            advertLocationPolicyRaw = AdvertLocationPolicy.SHARE.rawValue,
        )

        assertTrue(reconciliation.disableAutoUpdate)
    }

    @Test
    fun aPhoneSourcedAutoUpdateSurvivesTheManualWrite() {
        val reconciliation = manualCoordinateReconciliation(
            autoUpdateLocation = true,
            gpsSource = GpsSource.PHONE,
            advertLocationPolicyRaw = AdvertLocationPolicy.PREFS.rawValue,
        )

        assertFalse(reconciliation.disableAutoUpdate)
    }

    @Test
    fun aShareLiveFixPolicyIsDemotedToTheStoredCoordinate() {
        val reconciliation = manualCoordinateReconciliation(
            autoUpdateLocation = false,
            gpsSource = GpsSource.PHONE,
            advertLocationPolicyRaw = AdvertLocationPolicy.SHARE.rawValue,
        )

        assertTrue(reconciliation.demoteAdvertPolicy)
    }

    @Test
    fun aStoredCoordinatePolicyIsLeftAlone() {
        assertFalse(
            manualCoordinateReconciliation(
                autoUpdateLocation = false,
                gpsSource = GpsSource.PHONE,
                advertLocationPolicyRaw = AdvertLocationPolicy.PREFS.rawValue,
            ).demoteAdvertPolicy,
        )
        assertFalse(
            manualCoordinateReconciliation(
                autoUpdateLocation = false,
                gpsSource = GpsSource.PHONE,
                advertLocationPolicyRaw = AdvertLocationPolicy.NONE.rawValue,
            ).demoteAdvertPolicy,
        )
    }
}

class NodeConfigUiLogicTest {

    @Test
    fun autoSelectSections_picksOnlyPresentNonZeroSections() {
        val config = MeshCoreNodeConfig(
            name = "Alpha",
            radioSettings = MeshCoreNodeConfig.RadioSettings(
                frequency = 910_525u,
                bandwidth = 62_500u,
                spreadingFactor = 7u,
                codingRate = 5u,
                txPower = 22,
            ),
            positionSettings = MeshCoreNodeConfig.PositionSettings("0", "0"),
            channels = listOf(MeshCoreNodeConfig.ChannelConfig(name = "public", secret = "ab".repeat(16))),
        )
        val sections = autoSelectSections(config)
        assertTrue(sections.nodeIdentity)
        assertTrue(sections.radioSettings)
        assertFalse(sections.positionSettings)
        assertFalse(sections.otherSettings)
        assertTrue(sections.channels)
        assertFalse(sections.contacts)
    }

    @Test
    fun confirmKind_addOnly_whenChannelsWithoutOverwrite() {
        val kind = configImportConfirmKind(
            ConfigSections(channels = true, contacts = true),
            channelsWouldOverwrite = false,
        )
        assertEquals(ConfigImportConfirmKind.ADD, kind)
    }

    @Test
    fun confirmKind_overwrite_whenRadioOnly() {
        val kind = configImportConfirmKind(
            ConfigSections(radioSettings = true),
            channelsWouldOverwrite = false,
        )
        assertEquals(ConfigImportConfirmKind.OVERWRITE, kind)
    }

    @Test
    fun confirmKind_mixed_whenRadioAndContacts() {
        val kind = configImportConfirmKind(
            ConfigSections(radioSettings = true, contacts = true),
            channelsWouldOverwrite = false,
        )
        assertEquals(ConfigImportConfirmKind.MIXED, kind)
    }

    @Test
    fun confirmKind_channelsOverwriteCountsAsOverwriteBranch() {
        val kind = configImportConfirmKind(
            ConfigSections(channels = true),
            channelsWouldOverwrite = true,
        )
        assertEquals(ConfigImportConfirmKind.MIXED, kind)
    }

    @Test
    fun sanitizeNodeName_stripsUnsafeAndTrimsUnderscores() {
        assertEquals("My_Node", sanitizeNodeNameForFilename("My Node!"))
        assertEquals("unknown", sanitizeNodeNameForFilename("!!!"))
        assertEquals("a-b_c", sanitizeNodeNameForFilename("a-b_c"))
    }

    @Test
    fun exportBasename_usesFallbackAndTimestamp() {
        assertEquals(
            "Alpha_meshcore_config_2026-07-12-153045",
            nodeConfigExportBasename("Alpha", null, "2026-07-12-153045"),
        )
        assertEquals(
            "from_file_meshcore_config_t",
            nodeConfigExportBasename(null, "from file", "t"),
        )
        assertEquals(
            "unknown_meshcore_config_t",
            nodeConfigExportBasename(null, null, "t"),
        )
    }

    @Test
    fun formatRadioSettings_matchesCompanionShape() {
        val radio = MeshCoreNodeConfig.RadioSettings(
            frequency = 910_525u,
            bandwidth = 62_500u,
            spreadingFactor = 7u,
            codingRate = 5u,
            txPower = 22,
        )
        assertEquals(
            "910.525 MHz, BW 62.5 kHz, SF 7, CR 5",
            formatRadioSettingsForDisplay(radio),
        )
    }
}

class NodesAutoAddTest {
    @Test
    fun firmwareVersionGatesAutoAddConfigAtV112() {
        assertFalse(FirmwareVersion.isAtLeast("", major = 1, minor = 12))
        assertFalse(FirmwareVersion.isAtLeast("v1.11.9", major = 1, minor = 12))
        assertTrue(FirmwareVersion.isAtLeast("v1.12.0", major = 1, minor = 12))
        assertTrue(FirmwareVersion.isAtLeast("1.14.0-rc1", major = 1, minor = 12))
        assertTrue(FirmwareVersion.isAtLeast("v2.0", major = 1, minor = 12))
    }

    @Test
    fun snapshotSupportsFlagsFromFirmwareString() {
        val old = NodesAutoAddSnapshot(
            manualAddContacts = true,
            autoAddConfig = 0,
            autoAddMaxHops = 0,
            firmwareVersionString = "v1.11.0",
        )
        assertFalse(old.supportsAutoAddConfig)
        assertFalse(old.supportsAutoAddMaxHops)

        val mid = old.copy(firmwareVersionString = "v1.12.0")
        assertTrue(mid.supportsAutoAddConfig)
        assertFalse(mid.supportsAutoAddMaxHops)

        val new = old.copy(firmwareVersionString = "v1.14.0")
        assertTrue(new.supportsAutoAddConfig)
        assertTrue(new.supportsAutoAddMaxHops)
    }

    @Test
    fun firmwareCodeGatesAutoAddWhenTheDisplayVersionHasNoPair() {
        val named = NodesAutoAddSnapshot(
            manualAddContacts = true,
            autoAddConfig = 0,
            autoAddMaxHops = 0,
            firmwareVersionString = "PowerSaving18",
            firmwareVersion = 8,
        )
        assertFalse(named.supportsAutoAddConfig)
        assertFalse(named.supportsAutoAddMaxHops)

        val code9 = named.copy(firmwareVersion = 9, firmwareVersionString = "")
        assertTrue(code9.supportsAutoAddConfig)
        assertFalse(code9.supportsAutoAddMaxHops)

        val code10 = named.copy(firmwareVersion = 10, firmwareVersionString = "")
        assertTrue(code10.supportsAutoAddConfig)
        assertTrue(code10.supportsAutoAddMaxHops)

        val code14 = named.copy(firmwareVersion = 14, firmwareVersionString = "PowerSaving18")
        assertTrue(code14.supportsAutoAddConfig)
        assertTrue(code14.supportsAutoAddMaxHops)

        val code8AtConfig = named.copy(firmwareVersion = 8, firmwareVersionString = "v1.12.0")
        assertTrue(code8AtConfig.supportsAutoAddConfig)
        assertFalse(code8AtConfig.supportsAutoAddMaxHops)

        val code8Before = named.copy(firmwareVersion = 8, firmwareVersionString = "v1.11.0")
        assertFalse(code8Before.supportsAutoAddConfig)
        assertFalse(code8Before.supportsAutoAddMaxHops)
    }

    @Test
    fun draftBitmaskCoversSelectedTypesAndOverwrite() {
        val draft = NodesAutoAddDraft(
            mode = AutoAddMode.SELECTED_TYPES,
            autoAddContacts = true,
            autoAddRepeaters = true,
            autoAddRoomServers = false,
            overwriteOldest = true,
            autoAddMaxHops = 2,
        )
        val expected = AutoAddConfigBits.OVERWRITE_OLDEST or
            AutoAddConfigBits.CONTACTS or
            AutoAddConfigBits.REPEATERS
        assertEquals(expected, draft.toAutoAddConfigBitmask())
        assertTrue(draft.manualAddContactsForWire())
    }

    @Test
    fun allModeClearsTypeBitsAndDisablesManualAdd() {
        val draft = NodesAutoAddDraft(
            mode = AutoAddMode.ALL,
            autoAddContacts = true,
            overwriteOldest = true,
        )
        assertEquals(AutoAddConfigBits.OVERWRITE_OLDEST, draft.toAutoAddConfigBitmask())
        assertFalse(draft.manualAddContactsForWire())
    }

    @Test
    fun manualModeClearsTypeBitsKeepsOverwrite() {
        val draft = NodesAutoAddDraft(
            mode = AutoAddMode.MANUAL,
            autoAddContacts = true,
            overwriteOldest = true,
        )
        assertEquals(AutoAddConfigBits.OVERWRITE_OLDEST, draft.toAutoAddConfigBitmask())
        assertTrue(draft.manualAddContactsForWire())
    }

    @Test
    fun toDraftFallsBackToManualOrAllOnOldFirmware() {
        val manual = NodesAutoAddSnapshot(
            manualAddContacts = true,
            autoAddConfig = AutoAddConfigBits.CONTACTS,
            autoAddMaxHops = 3,
            firmwareVersionString = "v1.10.0",
        ).toDraft()
        assertEquals(AutoAddMode.MANUAL, manual.mode)
        assertFalse(manual.autoAddContacts)

        val all = NodesAutoAddSnapshot(
            manualAddContacts = false,
            autoAddConfig = 0,
            autoAddMaxHops = 0,
            firmwareVersionString = "v1.10.0",
        ).toDraft()
        assertEquals(AutoAddMode.ALL, all.mode)
    }

    @Test
    fun settingsModifiedComparesDraftAgainstSnapshot() {
        val snapshot = NodesAutoAddSnapshot(
            manualAddContacts = true,
            autoAddConfig = AutoAddConfigBits.CONTACTS,
            autoAddMaxHops = 3,
            firmwareVersionString = "v1.14.0",
        )
        assertFalse(snapshot.settingsModified(snapshot.toDraft()))
        assertTrue(snapshot.settingsModified(snapshot.toDraft().copy(autoAddMaxHops = 2)))
        assertTrue(snapshot.settingsModified(snapshot.toDraft().copy(mode = AutoAddMode.ALL)))
    }

    @Test
    fun applyNodesAutoAddPreservesSensorsBitThroughRustRuntime() = runBlocking {
        val link = TestMeshLink(
            publicKey = ByteArray(32) { 0x71 },
            nodeName = "SensorAutoAddRadio",
            firmwareVersion = 10,
            firmwareVersionString = "v1.14.0",
            manufacturerName = "SensorAutoAddRadio",
        ).apply {
            manualAddContacts = true
            autoAddConfig = AutoAddConfigBits.SENSORS.toByte()
            autoAddMaxHops = 2
        }
        TestRustRuntime("mc1-nodes-autoadd-sensors-").use { runtime ->
            val radioId = runtime.connectLink(link)
            val deviceStore = RustDeviceStore(RustRuntimeHostProvider { runtime.host })
            val service = SettingsService(
                firmwareVersion = 10,
                engine = runtime.host,
                radioIdProvider = { radioId },
                rustDeviceStore = deviceStore,
            )

            val initial = requireNotNull(service.nodesAutoAddSnapshot())
            assertEquals(AutoAddMode.SELECTED_TYPES, initial.mode)
            assertTrue(initial.autoAddSensors)
            assertFalse(initial.overwriteOldest)

            val updatedDraft = initial.toDraft().copy(overwriteOldest = true)
            service.applyNodesAutoAdd(updatedDraft)

            val expectedMask = AutoAddConfigBits.SENSORS or AutoAddConfigBits.OVERWRITE_OLDEST
            assertEquals(expectedMask, link.autoAddConfig.toInt() and 0xFF)
            val persisted = requireNotNull(service.nodesAutoAddSnapshot())
            assertTrue(persisted.autoAddSensors)
            assertTrue(persisted.overwriteOldest)
            assertEquals(expectedMask, persisted.autoAddConfig)
        }
    }
}

class PresetLocationSessionTest {
    @Test
    fun aLocationMissThatEndsDeniedOpensSettings() = runTest {
        val harness = PresetLocationHarness(afterRequest = LocationAuthorizationStatus.DENIED) {
            throw IllegalStateException("no fix")
        }
        harness.session.useMyLocation(harness.host)

        assertTrue(harness.session.showOpenSettingsAlert.value)
        assertEquals(0, harness.resolves)
        assertFalse(harness.session.isResolving.value)
        assertNull(harness.session.errorMessage.value)
    }

    @Test
    fun aLocationMissThatEndsAuthorizedStillResolves() = runTest {
        val harness = PresetLocationHarness(
            afterRequest = LocationAuthorizationStatus.AUTHORIZED_WHEN_IN_USE,
        ) {
            throw IllegalStateException("no fix")
        }
        harness.session.useMyLocation(harness.host)

        assertEquals(1, harness.resolves)
        assertFalse(harness.session.showOpenSettingsAlert.value)
        assertEquals("miss", harness.session.errorMessage.value)
        assertFalse(harness.session.isResolving.value)
    }

    @Test
    fun anAuthorizedFixResolvesThePreset() = runTest {
        val harness = PresetLocationHarness(
            afterRequest = LocationAuthorizationStatus.AUTHORIZED_WHEN_IN_USE,
        ) {
            LatLng(latitude = 1.0, longitude = 2.0)
        }
        harness.session.useMyLocation(harness.host)

        assertEquals(1, harness.resolves)
        assertFalse(harness.session.showOpenSettingsAlert.value)
        assertFalse(harness.session.isResolving.value)
    }

    @Test
    fun aCancelledPermissionWaitPropagates() = runTest {
        val cancelled = CancellationException("superseded")
        val harness = PresetLocationHarness(afterRequest = LocationAuthorizationStatus.DENIED) {
            throw cancelled
        }

        val thrown = assertFailsWith<CancellationException> {
            harness.session.useMyLocation(harness.host)
        }

        assertSame(cancelled, thrown)
        assertFalse(harness.session.showOpenSettingsAlert.value)
        assertEquals(0, harness.resolves)
        assertFalse(harness.session.isResolving.value)
    }
}

private class PresetLocationHarness(
    private val afterRequest: LocationAuthorizationStatus,
    private val request: suspend () -> LatLng,
) {
    val session = PresetLocationSession()
    var resolves = 0
    val host: PresetLocationHost

    init {
        val status = MutableStateFlow(LocationAuthorizationStatus.NOT_DETERMINED)
        val service = object : LocationService {
            override val authorizationStatus = status
            override val currentLocation = MutableStateFlow<LatLng?>(null)
            override val currentAltitudeMeters = MutableStateFlow<Double?>(null)
            override val isRequestingLocation = MutableStateFlow(false)

            override fun requestPermissionIfNeeded() = Unit

            override fun requestLocation() = Unit

            override suspend fun requestCurrentLocation(timeout: Duration): LatLng {
                status.value = afterRequest
                return request()
            }
        }
        host = PresetLocationHost(
            locationService = service,
            current = { null },
            setSelection = {},
            resolve = {
                resolves += 1
                null
            },
            lookupMissMessage = "miss",
        )
    }
}

class RadioCliSettingsServiceTest {
    @Test
    fun replyGrammarRemovesOnlyTrailingLineEndings() {
        val values = mapOf(
            "> -7\r\n" to "-7",
            "> " to "",
            ">  my net \r\n" to " my net ",
            "> 漢字 🛰️\r\n\r" to "漢字 🛰️",
        )
        values.forEach { (reply, value) -> assertEquals(RadioCliReply.Value(value), RadioCliReply.parse(reply)) }
        listOf("Error, range", "ERROR: no", "ERR no").forEach {
            assertEquals(RadioCliReply.Error(it), RadioCliReply.parse(it + "\r\n"))
        }
        assertEquals(RadioCliReply.UnknownCommand, RadioCliReply.parse("Unknown command\r\n"))
        assertEquals(RadioCliReply.Ok("OK now"), RadioCliReply.parse("OK now\r\n"))
        assertEquals(RadioCliReply.Other(""), RadioCliReply.parse("\r\n"))
        assertEquals(RadioCliReply.Other(" Unknown command "), RadioCliReply.parse(" Unknown command "))
    }

    @Test
    fun runCliCommandForwardsRawCommandsAndPreservesErrorsAndCancellation() = runBlocking {
        var firmwareErrorCode: Int? = 0x05
        var cliStarted: CompletableDeferred<Unit>? = null
        var cliGate: CompletableDeferred<Unit>? = null
        var reply = "> saved"
        val link = v14RadioCliLink {
            cliStarted?.complete(Unit)
            cliGate?.await()
            firmwareErrorCode?.let { RadioCliWireReply.DeviceError(it) } ?: RadioCliWireReply.Reply(reply)
        }
        TestRustRuntime("mc1-radio-cli-err-").use { runtime ->
            runtime.connectLink(link)
            val service = SettingsService(firmwareVersion = 14, engine = runtime.host, rebootRadio = {})
            val error = assertFailsWith<SettingsServiceError.SessionError> {
                service.runCliCommand("get wifi.enabled")
            }
            val cause = error.cause as MeshBridgeException
            assertEquals(BridgeErrorCode.DEVICE_ERROR, cause.code)
            assertEquals(5, cause.firmwareErrorCode)

            firmwareErrorCode = null
            assertEquals("> saved", service.runCliCommand("  set wifi.enabled 1\r\n"))

            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            cliStarted = entered
            cliGate = gate
            val job = async { service.runCliCommand("set wifi.enabled 1") }
            entered.await()
            job.cancelAndJoin()
            gate.complete(Unit)
            assertTrue(job.isCancelled)
            assertFalse(service.radioWifiRebootPending)
        }
    }

    @Test
    fun firmwareCapabilityAndRebootRemainBoundToTheConstructedService() = runBlocking {
        TestRustRuntime("mc1-radio-cli-cap-").use { runtime ->
            var first = 0
            var second = 0
            val old = SettingsService(firmwareVersion = 13, engine = runtime.host, rebootRadio = { first++ })
            val current = SettingsService(firmwareVersion = 14, engine = runtime.host, rebootRadio = { second++ })
            assertFalse(old.supportsRadioCli)
            assertTrue(current.supportsRadioCli)
            old.reboot()
            assertEquals(1, first)
            assertEquals(0, second)
        }
    }

    private fun v14RadioCliLink(handler: suspend (String) -> RadioCliWireReply): TestMeshLink = TestMeshLink(
        publicKey = ByteArray(32) { 0x61 },
        nodeName = "CliV14Radio",
        firmwareVersion = 14,
        firmwareVersionString = "1.14.0",
        manufacturerName = "CliV14Radio",
    ).apply {
        onRadioCli = handler
    }
}
