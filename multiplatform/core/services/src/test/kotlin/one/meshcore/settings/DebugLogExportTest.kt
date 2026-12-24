package one.meshcore.settings

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustDebugLogStore
import one.meshcore.testing.settings.enableDebugLogCollectionForTest
import one.meshcore.testing.settings.resetDebugLogCollectionAfterTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdvertLocationPolicyTest {
    @Test
    fun fromSharePubliclyMapsIosSemantics() {
        assertEquals(AdvertLocationPolicy.PREFS, AdvertLocationPolicy.fromSharePublicly(true))
        assertEquals(AdvertLocationPolicy.NONE, AdvertLocationPolicy.fromSharePublicly(false))
    }

    @Test
    fun isEnabledForShareAndPrefs() {
        assertFalse(AdvertLocationPolicy.NONE.isEnabled)
        assertTrue(AdvertLocationPolicy.SHARE.isEnabled)
        assertTrue(AdvertLocationPolicy.PREFS.isEnabled)
    }

    @Test
    fun sharesTheLiveFixOnlyWhenTheNodesOwnGpsFeedsIt() {
        assertEquals(
            AdvertLocationPolicy.SHARE,
            AdvertLocationPolicy.forSharePublicly(
                share = true,
                autoUpdateLocation = true,
                deviceHasGps = true,
                gpsSource = GpsSource.DEVICE,
            ),
        )
    }

    @Test
    fun sharesTheStoredCoordinateForEveryOtherConfiguration() {
        assertEquals(
            AdvertLocationPolicy.PREFS,
            AdvertLocationPolicy.forSharePublicly(
                share = true,
                autoUpdateLocation = true,
                deviceHasGps = true,
                gpsSource = GpsSource.PHONE,
            ),
        )
        assertEquals(
            AdvertLocationPolicy.PREFS,
            AdvertLocationPolicy.forSharePublicly(
                share = true,
                autoUpdateLocation = false,
                deviceHasGps = true,
                gpsSource = GpsSource.DEVICE,
            ),
        )
        assertEquals(
            AdvertLocationPolicy.PREFS,
            AdvertLocationPolicy.forSharePublicly(
                share = true,
                autoUpdateLocation = true,
                deviceHasGps = false,
                gpsSource = GpsSource.DEVICE,
            ),
        )
    }

    @Test
    fun sharingOffAlwaysWins() {
        assertEquals(
            AdvertLocationPolicy.NONE,
            AdvertLocationPolicy.forSharePublicly(
                share = false,
                autoUpdateLocation = true,
                deviceHasGps = true,
                gpsSource = GpsSource.DEVICE,
            ),
        )
    }

    @Test
    fun snapshotSharePubliclyUsesPolicy() {
        val off = LocationSettingsSnapshot(0.0, 0.0, AdvertLocationPolicy.NONE.rawValue)
        assertFalse(off.shareLocationPublicly)
        assertFalse(off.hasLocation)
        val on = LocationSettingsSnapshot(37.5, -122.1, AdvertLocationPolicy.PREFS.rawValue)
        assertTrue(on.shareLocationPublicly)
        assertTrue(on.hasLocation)
    }

    @Test
    fun anUnmodeledPolicyByteStillCountsAsSharing() {
        val unmodeled = LocationSettingsSnapshot(37.5, -122.1, UNMODELED_POLICY_RAW)
        assertTrue(unmodeled.shareLocationPublicly)
    }

    private companion object {
        const val UNMODELED_POLICY_RAW = 3
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChatDisplayPreferencesTest {
    @Test
    fun defaultsWhenEmpty() = runTest {
        val store = InMemoryPreferencesStore()
        val prefs = store.loadChatDisplayPreferences()
        assertFalse(prefs.showIncomingPath)
        assertFalse(prefs.showIncomingHopCount)
        assertFalse(prefs.showIncomingRegion)
        assertFalse(prefs.showIncomingHeardCount)
        assertFalse(prefs.showIncomingSendTime)
        assertFalse(prefs.replyWithQuote)
        assertFalse(prefs.linkPreviewsEnabled)
        assertTrue(prefs.linkPreviewsAutoResolveDM)
        assertTrue(prefs.linkPreviewsAutoResolveChannels)
        assertTrue(prefs.autoPlayGIFs)
        assertTrue(prefs.showMapPreviewThumbnails)
        assertTrue(prefs.pixelPaintShowsGrid)
    }

    @Test
    fun linkPreviewScopeTogglesRoundTripUnderTheSwiftKeys() = runTest {
        val store = InMemoryPreferencesStore()
        store.setLinkPreviewsAutoResolveDM(false)
        store.setLinkPreviewsAutoResolveChannels(false)
        val prefs = store.loadChatDisplayPreferences()
        assertFalse(prefs.linkPreviewsAutoResolveDM)
        assertFalse(prefs.linkPreviewsAutoResolveChannels)
        assertEquals(false, store.getBoolean("linkPreviewsAutoResolveDM"))
        assertEquals(false, store.getBoolean("linkPreviewsAutoResolveChannels"))
    }

    @Test
    fun autoPlayGifsRoundTrips() = runTest {
        val store = InMemoryPreferencesStore()
        store.setAutoPlayGIFs(false)
        assertFalse(store.loadChatDisplayPreferences().autoPlayGIFs)
        assertEquals(false, store.getBoolean(PersistenceKeys.AUTO_PLAY_GIFS))
    }

    @Test
    fun replyWithQuoteRoundTrips() = runTest {
        val store = InMemoryPreferencesStore()
        store.setReplyWithQuote(true)
        assertTrue(store.loadChatDisplayPreferences().replyWithQuote)
        assertEquals(true, store.getBoolean(PersistenceKeys.REPLY_WITH_QUOTE))
    }

    @Test
    fun roundTripWrites() = runTest {
        val store = InMemoryPreferencesStore()
        store.setShowIncomingPath(true)
        store.setShowIncomingHopCount(true)
        store.setShowIncomingRegion(true)
        store.setShowIncomingHeardCount(true)
        store.setShowIncomingSendTime(true)
        store.setLinkPreviewsEnabled(true)
        store.setShowMapPreviewThumbnails(false)
        val prefs = store.loadChatDisplayPreferences()
        assertTrue(prefs.showIncomingPath)
        assertTrue(prefs.showIncomingHopCount)
        assertTrue(prefs.showIncomingRegion)
        assertTrue(prefs.showIncomingHeardCount)
        assertTrue(prefs.showIncomingSendTime)
        assertTrue(prefs.linkPreviewsEnabled)
        assertFalse(prefs.showMapPreviewThumbnails)
        assertEquals(true, store.getBoolean(PersistenceKeys.SHOW_INCOMING_PATH))
        assertEquals(true, store.getBoolean(PersistenceKeys.SHOW_INCOMING_REGION))
        assertEquals(true, store.getBoolean(PersistenceKeys.SHOW_INCOMING_HEARD_COUNT))
        assertEquals(true, store.getBoolean(PersistenceKeys.SHOW_INCOMING_SEND_TIME))
        assertEquals(true, store.getBoolean(PersistenceKeys.LINK_PREVIEWS_ENABLED))
        assertEquals(false, store.getBoolean(PersistenceKeys.SHOW_MAP_PREVIEW_THUMBNAILS))
    }

    @Test
    fun storeRoundTripsAllDisplayToggles() = runTest {
        val cases: List<Pair<String, (ChatDisplayPreferencesStore, Boolean) -> Unit>> = listOf(
            PersistenceKeys.SHOW_INCOMING_PATH to { s, v -> s.setShowIncomingPath(v) },
            PersistenceKeys.SHOW_INCOMING_HOP_COUNT to { s, v -> s.setShowIncomingHopCount(v) },
            PersistenceKeys.SHOW_INCOMING_REGION to { s, v -> s.setShowIncomingRegion(v) },
            PersistenceKeys.SHOW_INCOMING_HEARD_COUNT to { s, v -> s.setShowIncomingHeardCount(v) },
            PersistenceKeys.SHOW_INCOMING_SEND_TIME to { s, v -> s.setShowIncomingSendTime(v) },
            PersistenceKeys.REPLY_WITH_QUOTE to { s, v -> s.setReplyWithQuote(v) },
            PersistenceKeys.PIXEL_PAINT_SHOWS_GRID to { s, v -> s.setPixelPaintShowsGrid(v) },
        )

        cases.forEach { (key, setter) ->
            val prefs = InMemoryPreferencesStore()
            val store = ChatDisplayPreferencesStore(prefs, backgroundScope)
            runCurrent()
            setter(store, true)
            runCurrent()
            assertEquals(mapOf(key to true), prefs.snapshot())
            setter(store, false)
            runCurrent()
            assertEquals(mapOf(key to false), prefs.snapshot())
        }
    }

    @Test
    fun togglingPixelPaintShowsGridPersistsWithoutTouchOtherKeys() = runTest {
        val prefs = InMemoryPreferencesStore()
        val store = ChatDisplayPreferencesStore(prefs, backgroundScope)
        assertTrue(store.state.value.pixelPaintShowsGrid)

        store.setPixelPaintShowsGrid(false)
        assertFalse(store.state.value.pixelPaintShowsGrid)
        runCurrent()

        assertEquals(false, prefs.getBoolean(PersistenceKeys.PIXEL_PAINT_SHOWS_GRID))
        assertFalse(prefs.loadChatDisplayPreferences().pixelPaintShowsGrid)
    }
}

class DebugLogExportTest {
    @BeforeTest
    fun turnCollectionOn() = runBlocking { enableDebugLogCollectionForTest() }

    @AfterTest
    fun turnCollectionOff() = runBlocking { resetDebugLogCollectionAfterTest() }

    @Test
    fun emptyEntriesStillProducesHeader() {
        val text = DebugLogExport.format(emptyList(), connection = null)
        assertTrue(text.isNotBlank())
        assertContains(text, "=== MeshCore One Debug Export ===")
        assertContains(text, "=== Logs (Last 7 Days) ===")
        assertContains(text, "(No logs found)")
    }

    @Test
    fun aLongNonPasswordLineSurvivesExport() {
        val message = "connectionState=READY intent=wantsConnection " +
            "lastDisconnect=1000.0 source=disconnect reason=linkLoss"
        assertTrue(message.length > 40)
        val entry = DebugLogEntryDto.of(
            id = Uuid.normalized("E0000000-0000-0000-0000-000000000001"),
            timestamp = 1L,
            level = DebugLogLevel.INFO,
            source = DebugLogSource("test", "Connection"),
            message = message,
        )
        val text = DebugLogExport.format(listOf(entry), connection = null)
        assertContains(text, message)
        assertFalse(text.contains("..."))
    }

    @Test
    fun anAlreadyRedactedCliLineIsNotTruncated() {
        val message =
            "→ repeater CLI to=aabbccddeeff cmd=\"password ${LogRedaction.PASSWORD_PLACEHOLDER}\""
        assertTrue(message.length > 40)
        val entry = DebugLogEntryDto.of(
            id = Uuid.normalized("E0000000-0000-0000-0000-000000000003"),
            timestamp = 3L,
            level = DebugLogLevel.INFO,
            source = DebugLogSource("test", "CLI"),
            message = message,
        )
        val text = DebugLogExport.format(listOf(entry), connection = null)
        assertContains(text, message)
    }

    @Test
    fun keepsNonSensitiveMessages() {
        val entry = DebugLogEntryDto.of(
            id = Uuid.normalized("E0000000-0000-0000-0000-000000000002"),
            timestamp = 2L,
            level = DebugLogLevel.INFO,
            source = DebugLogSource("test", "App"),
            message = "hello",
        )
        val text = DebugLogExport.format(listOf(entry), connection = null)
        assertContains(text, "hello")
        assertContains(text, "1970-01-01 00:00:00.002 [INFO] App: hello")
        assertContains(text, "Total entries: 1")
    }

    @Test
    fun utcLogTimestampMatchesKnownUnixVector() {
        assertEquals("2001-09-09 01:46:40.000", formatUtcLogTimestamp(1_000_000_000_000L))
        assertEquals("1970-01-01 00:00:00.000", formatUtcLogTimestamp(0L))
        assertEquals("2001-09-09T01:46:40Z", formatUtcIso8601(1_000_000_000L))
        assertEquals("1970-01-01T00:16:40Z", formatUtcIso8601(1_000L))
    }

    @Test
    fun platformHeaderCarriesBuildAndHost() {
        val text = DebugLogExport.format(
            entries = emptyList(),
            connection = null,
            platform = PlatformDiagnostics(
                appVersion = "1.4.0",
                buildNumber = "42",
                deviceModel = "Pixel 9",
                osName = "Android",
                osVersion = "16",
                exportedAtEpochMillis = 1_000_000_000_000L,
            ),
        )
        assertContains(text, "=== MeshCore One Debug Export ===")
        assertContains(text, "Exported: 2001-09-09T01:46:40Z")
        assertContains(text, "App Version: 1.4.0 (42)")
        assertContains(text, "Device: Pixel 9, Android 16")
    }

    @Test
    fun theConnectionSectionOpensTheExport() {
        val text = DebugLogExport.format(
            entries = emptyList(),
            connection = ConnectionDiagnostics(
                state = "disconnected",
                intent = "wantsConnection",
                lastDisconnectDiagnostic = "1000.0 source=disconnect, reason=userInitiated",
                deviceName = "MeshCore-F19",
                deviceId = "A0000000-0000-0000-0000-000000000042",
                lastConnectedEpochSeconds = 1_000.0,
            ),
        )
        assertContains(text, "=== Connection ===")
        assertContains(text, "State: disconnected")
        assertContains(text, "Intent: wantsConnection")
        assertContains(text, "Last Disconnect Diagnostic: 1000.0 source=disconnect, reason=userInitiated")
        assertContains(text, "Mes***")
        assertFalse(text.contains("MeshCore-F19"))
        assertContains(text, "A0000000")
        assertFalse(text.contains("A0000000-0000-0000-0000-000000000042"))
        assertContains(text, "Last Connected: 1970-01-01T00:16:40Z")
    }

    @Test
    fun aMissingDisconnectDiagnosticSaysSoRatherThanGoingQuiet() {
        val text = DebugLogExport.format(
            entries = emptyList(),
            connection = ConnectionDiagnostics(
                state = "ready",
                intent = "wantsConnection",
                lastDisconnectDiagnostic = null,
                deviceName = null,
                deviceId = null,
                lastConnectedEpochSeconds = null,
            ),
        )
        assertContains(text, "Last Disconnect Diagnostic: Unavailable")
        assertFalse(text.contains("Device:"))
    }

    @Test
    fun theDeviceAndBatterySectionsFollowTheConnection() {
        val text = DebugLogExport.format(
            entries = emptyList(),
            connection = ConnectionDiagnostics(
                state = "ready",
                intent = "wantsConnection",
                lastDisconnectDiagnostic = "ok",
                deviceName = "MeshCore-F19",
                deviceId = "A0000000-0000-0000-0000-000000000042",
                lastConnectedEpochSeconds = 1_000.0,
                bleSummary = "BLE: transport=bluetooth, state=READY, sessionPresent=true",
            ),
            device = DeviceDiagnostics(
                isConnected = true,
                name = "MeshCore-F19",
                firmwareVersionString = "1.9.0",
                firmwareVersion = 19,
                manufacturerName = "Heltec",
                buildDate = "2026-01-01",
                frequencyKHz = 869_618,
                bandwidthHz = 62_500,
                spreadingFactor = 11,
                codingRate = 5,
                txPower = 22,
                maxTxPower = 22,
                maxContacts = 350,
                maxChannels = 40,
                manualAddContacts = false,
                multiAcks = 0,
            ),
            battery = BatteryDiagnostics(percentage = 84, voltage = 4.05, millivolts = 4050),
        )
        assertContains(text, "=== Device Info ===")
        assertContains(text, "Name: Mes***")
        assertFalse(text.contains("MeshCore-F19"))
        assertContains(text, "Firmware: 1.9.0 (v19)")
        assertContains(text, "Radio: 869.618 MHz, BW 62.5 kHz, SF11, CR5")
        assertFalse(text.contains("62500 kHz"))
        assertContains(text, "=== Battery ===")
        assertContains(text, "Level: 84%")
        assertContains(text, "Voltage: 4.05 V")
        assertContains(text, "Raw: 4050 mV")
        assertContains(text, "BLE: transport=bluetooth")
        assertContains(text, "=== Logs (Last 7 Days) ===")
        assertContains(text, "(No logs found)")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun exportFlushesThenDropsRowsOutsideTheRetentionWindow() = runTest {
        TestRustRuntime("mc1-dbg-export-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            val now = DebugLogRetention.WINDOW_MS + 5_000L
            val store = RustDebugLogStore(runtime.hostProvider)
            val buffer = DebugLogBuffer(store, backgroundScope, now = { now })
            store.saveDebugLogEntries(
                listOf(
                    logEntry(idSuffix = "000000000011", timestamp = 1L, message = "stale"),
                    logEntry(idSuffix = "000000000012", timestamp = now - 1_000L, message = "kept"),
                ),
            )
            buffer.append(logEntry(idSuffix = "000000000013", timestamp = now, message = "buffered"))

            val text = exportRetainedDebugLog(
                buffer = buffer,
                store = store,
                nowMillis = now,
            ) { entries ->
                DebugLogExport.format(entries, connection = null)
            }

            assertContains(text, "kept")
            assertContains(text, "buffered")
            assertFalse(text.contains("stale"))
            assertEquals(2, store.countDebugLogEntries())
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun persistentLoggerAndExportRedactSecretsMaskNamesAndFormatBandwidth() = runTest {
        val secretUri = "meshcore://channel?name=ops&secret=deadbeef01234567"
        val privateKeyHex = "ab".repeat(32)
        val channelPskHex = "0123456789abcdef0123456789abcdef"
        val captured = mutableListOf<DebugLogEntryDto>()
        val logger = PersistentLogger(
            scope = backgroundScope,
            category = "Privacy",
            now = { 1_000L },
            newId = { Uuid.normalized("E0000000-0000-0000-0000-000000000099") },
            isEnabled = { true },
            record = { captured += it },
        )
        logger.warning("uri=$secretUri psk=$channelPskHex secret: topsecret1 password: pw1 key=$privateKeyHex")
        runCurrent()
        assertEquals(1, captured.size)
        val persisted = captured.single().message
        assertFalse(persisted.contains("deadbeef01234567"))
        assertFalse(persisted.contains(channelPskHex))
        assertFalse(persisted.contains(privateKeyHex))
        assertFalse(persisted.contains("topsecret1"))
        assertFalse(persisted.contains("pw1"))

        val rawEntry = DebugLogEntryDto.of(
            id = Uuid.normalized("E0000000-0000-0000-0000-000000000098"),
            timestamp = 2_000L,
            level = DebugLogLevel.INFO,
            source = DebugLogSource("test", "Raw"),
            message = "leak $secretUri $privateKeyHex",
        )
        val exported = DebugLogExport.format(
            entries = listOf(rawEntry),
            connection = ConnectionDiagnostics(
                state = "ready",
                intent = "wantsConnection",
                lastDisconnectDiagnostic = null,
                deviceName = "BobNode",
                deviceId = "B0000000-0000-0000-0000-000000000001",
                lastConnectedEpochSeconds = null,
            ),
            device = DeviceDiagnostics(
                isConnected = true,
                name = "AliceHome",
                firmwareVersionString = "1.12.0",
                firmwareVersion = 12,
                manufacturerName = "Heltec",
                buildDate = "2026-01-01",
                frequencyKHz = 910_525,
                bandwidthHz = 62_500,
                spreadingFactor = 11,
                codingRate = 5,
                txPower = 22,
                maxTxPower = 22,
                maxContacts = 350,
                maxChannels = 40,
                manualAddContacts = false,
                multiAcks = 0,
            ),
        )
        assertFalse(exported.contains("deadbeef01234567"))
        assertFalse(exported.contains(privateKeyHex))
        assertFalse(exported.contains("AliceHome"))
        assertFalse(exported.contains("BobNode"))
        assertContains(exported, "Name: Ali***")
        assertContains(exported, "Device: Bob*** (B0000000...)")
        assertContains(exported, "BW 62.5 kHz")
        assertFalse(exported.contains("62500 kHz"))

        val multiParamUri = "meshcore://channel?key=deadbeef01234567&psk=cafebabe99887766"
        val redactedMultiParam = LogRedaction.redactText("share $multiParamUri")
        assertFalse(redactedMultiParam.contains("deadbeef01234567"))
        assertFalse(redactedMultiParam.contains("cafebabe99887766"))
        assertEquals("share meshcore://channel?key=[REDACTED]&psk=[REDACTED]", redactedMultiParam)

        val threeParamUri =
            "meshcore://channel?name=ops&secret=1122334455667788&key=aabbccddeeff0011&psk=9988776655443322"
        val redactedThreeParam = LogRedaction.redactText(threeParamUri)
        assertEquals(
            "meshcore://channel?name=ops&secret=[REDACTED]&key=[REDACTED]&psk=[REDACTED]",
            redactedThreeParam,
        )

        val fragmentUri = "meshcore://channel#key=deadbeef01234567&psk=cafebabe99887766"
        assertEquals(
            "meshcore://channel#key=[REDACTED]&psk=[REDACTED]",
            LogRedaction.redactText(fragmentUri),
        )
        assertEquals(
            "(meshcore://channel?key=[REDACTED])",
            LogRedaction.redactText("(meshcore://channel?key=secret)"),
        )
        assertEquals(
            "\"meshcore://channel?key=[REDACTED]\"",
            LogRedaction.redactText("\"meshcore://channel?key=secret\""),
        )
        assertEquals(
            "Channel(uri=meshcore://channel?name=ops,password=[REDACTED])",
            LogRedaction.redactText("Channel(uri=meshcore://channel?name=ops,password=hunter2)"),
        )
        assertEquals(
            "Channel(uri=meshcore://channel?name=ops,password=[REDACTED])",
            LogRedaction.redactText("Channel(uri=meshcore://channel?name=ops,password=\"hunter2\")"),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun bufferClearDropsBufferedAndPendingEntriesBeforeFlush() = runTest {
        TestRustRuntime("mc1-dbg-clear-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            DebugLogBuffer.setShared(null)
            val store = RustDebugLogStore(runtime.hostProvider)
            val buffer = DebugLogBuffer(store, backgroundScope, now = { 10_000L })
            DebugLogBuffer.setShared(buffer)
            try {
                store.saveDebugLogEntries(
                    listOf(logEntry(idSuffix = "000000000020", timestamp = 500L, message = "persisted")),
                )
                assertEquals(1, store.countDebugLogEntries())
                buffer.append(logEntry(idSuffix = "000000000021", timestamp = 1_000L, message = "queued-in-buffer"))
                DebugLogBuffer.record(
                    logEntry(idSuffix = "000000000022", timestamp = 2_000L, message = "queued-in-pending"),
                )
                runCurrent()
                buffer.clear()
                store.clearDebugLogEntries()
                runtime.host.clearDiagnosticsLogRing()
                buffer.flush()
                runCurrent()
                assertEquals(0, store.countDebugLogEntries())
            } finally {
                DebugLogBuffer.setShared(null)
            }
            runtime.host.close()
            runtime.host.clearDiagnosticsLogRing()
        }
    }

    private fun logEntry(idSuffix: String, timestamp: Long, message: String) = DebugLogEntryDto.of(
        id = Uuid.normalized("E0000000-0000-0000-0000-$idSuffix"),
        timestamp = timestamp,
        level = DebugLogLevel.INFO,
        source = DebugLogSource("test", "App"),
        message = message,
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
class DemoModeStoreTest {
    @Test
    fun threeTapsUnlockAndEnableAndResetClearsTapCount() = runTest(UnconfinedTestDispatcher()) {
        val prefs = InMemoryPreferencesStore()
        val store = DemoModeStore(prefs, backgroundScope)
        assertFalse(store.registerUnlockTap())
        assertFalse(store.registerUnlockTap())
        store.resetUnlockTaps()
        assertFalse(store.registerUnlockTap())
        assertFalse(store.registerUnlockTap())
        assertTrue(store.registerUnlockTap())
        assertTrue(store.isUnlocked.value)
        assertTrue(store.isEnabled.value)
        assertEquals(true, prefs.getBoolean(PersistenceKeys.IS_DEMO_MODE_UNLOCKED))
        assertEquals(true, prefs.getBoolean(PersistenceKeys.IS_DEMO_MODE_ENABLED))
    }

    @Test
    fun cannotEnableDemoOrScreenshotModeWhenLocked() = runTest(UnconfinedTestDispatcher()) {
        val prefs = InMemoryPreferencesStore()
        val store = DemoModeStore(prefs, backgroundScope)
        store.setEnabled(true)
        store.setScreenshotModeEnabled(true)
        assertFalse(store.isEnabled.value)
        assertFalse(store.isScreenshotModeEnabled.value)
        assertEquals(emptyMap(), prefs.snapshot())
    }

    @Test
    fun unlockWritesOnlyTheDemoFlags() = runTest(UnconfinedTestDispatcher()) {
        val prefs = InMemoryPreferencesStore()
        DemoModeStore(prefs, backgroundScope).unlock()

        assertEquals(
            setOf(PersistenceKeys.IS_DEMO_MODE_UNLOCKED, PersistenceKeys.IS_DEMO_MODE_ENABLED),
            prefs.snapshot().keys,
        )
    }

    @Test
    fun loadRestoresFlags() = runTest(UnconfinedTestDispatcher()) {
        val prefs = InMemoryPreferencesStore(
            mapOf(
                PersistenceKeys.IS_DEMO_MODE_UNLOCKED to true,
                PersistenceKeys.IS_DEMO_MODE_ENABLED to true,
            ),
        )
        val store = DemoModeStore(prefs, backgroundScope)
        assertTrue(store.isUnlocked.value)
        assertTrue(store.isEnabled.value)
    }
}

private const val DEVICE_A = "8C4A1E2F-0000-4000-8000-000000000001"
private const val DEVICE_B = "8C4A1E2F-0000-4000-8000-000000000002"

class DeviceLocationPreferencesTest {
    @Test
    fun defaultsToManualPositionFromThePhone() = runTest {
        val prefs = DeviceLocationPreferences(InMemoryPreferencesStore())
        assertFalse(prefs.isAutoUpdateLocationEnabled(DEVICE_A))
        assertEquals(GpsSource.PHONE, prefs.gpsSource(DEVICE_A))
        assertFalse(prefs.hasSetGpsSource(DEVICE_A))
    }

    @Test
    fun scopesEachSettingToItsOwnRadio() = runTest {
        val prefs = DeviceLocationPreferences(InMemoryPreferencesStore())
        prefs.setAutoUpdateLocationEnabled(true, DEVICE_A)
        prefs.setGpsSource(GpsSource.DEVICE, DEVICE_A)

        assertTrue(prefs.isAutoUpdateLocationEnabled(DEVICE_A))
        assertEquals(GpsSource.DEVICE, prefs.gpsSource(DEVICE_A))
        assertFalse(prefs.isAutoUpdateLocationEnabled(DEVICE_B))
        assertEquals(GpsSource.PHONE, prefs.gpsSource(DEVICE_B))
    }

    @Test
    fun usesTheSameKeyStringsAsTheSwiftStore() = runTest {
        val store = InMemoryPreferencesStore()
        val prefs = DeviceLocationPreferences(store)
        prefs.setAutoUpdateLocationEnabled(true, DEVICE_A)
        prefs.setGpsSource(GpsSource.DEVICE, DEVICE_A)

        assertEquals(true, store.snapshot()["device.$DEVICE_A.autoUpdateLocation"])
        assertEquals("device", store.snapshot()["device.$DEVICE_A.gpsSource"])
    }

    @Test
    fun distinguishesAnExplicitPhoneChoiceFromNoChoice() = runTest {
        val prefs = DeviceLocationPreferences(InMemoryPreferencesStore())
        prefs.setGpsSource(GpsSource.PHONE, DEVICE_A)
        assertTrue(prefs.hasSetGpsSource(DEVICE_A))
        assertEquals(GpsSource.PHONE, prefs.gpsSource(DEVICE_A))
    }

    @Test
    fun clearRemovesOnlyTheRequestedRadioKeys() = runTest {
        val store = InMemoryPreferencesStore()
        val prefs = DeviceLocationPreferences(store)
        prefs.setAutoUpdateLocationEnabled(true, DEVICE_A)
        prefs.setGpsSource(GpsSource.DEVICE, DEVICE_A)
        prefs.setAutoUpdateLocationEnabled(true, DEVICE_B)
        prefs.setGpsSource(GpsSource.DEVICE, DEVICE_B)

        prefs.clear(DEVICE_A)

        assertFalse(prefs.isAutoUpdateLocationEnabled(DEVICE_A))
        assertEquals(GpsSource.PHONE, prefs.gpsSource(DEVICE_A))
        assertFalse(prefs.hasSetGpsSource(DEVICE_A))
        assertTrue(prefs.isAutoUpdateLocationEnabled(DEVICE_B))
        assertEquals(GpsSource.DEVICE, prefs.gpsSource(DEVICE_B))
        assertTrue(prefs.hasSetGpsSource(DEVICE_B))
        val snap = store.snapshot()
        assertEquals(null, snap["device.$DEVICE_A.autoUpdateLocation"])
        assertEquals(null, snap["device.$DEVICE_A.gpsSource"])
        assertEquals(true, snap["device.$DEVICE_B.autoUpdateLocation"])
        assertEquals("device", snap["device.$DEVICE_B.gpsSource"])
    }
}

private val VALID_EXPANDED_KEY_HEX = "f8" + "11".repeat(30) + "40" + "22".repeat(32)

class IdentityKeyHexTest {
    @Test
    fun `valid 128 hex chars parse to a clamped 64-byte expanded key`() {
        val bytes = parsePrivateKeyHex(VALID_EXPANDED_KEY_HEX)
        assertTrue(bytes != null && bytes.size == 64)
        assertEquals(0xF8.toByte(), bytes!![0])
        assertEquals(0x40.toByte(), bytes[31])
    }

    @Test
    fun groupedPasteKeepsOnlyUppercaseHexDigits() {
        val grouped = VALID_EXPANDED_KEY_HEX.chunked(2).joinToString(":")
        val sanitized = sanitizePrivateKeyHexInput(grouped)
        assertEquals(VALID_EXPANDED_KEY_HEX.uppercase(), sanitized)
        assertTrue(parsePrivateKeyHex(sanitized) != null)
    }

    @Test
    fun `0x prefix and whitespace are accepted`() {
        val hex = "0x$VALID_EXPANDED_KEY_HEX"
        assertTrue(parsePrivateKeyHex("  $hex  ") != null)
    }

    @Test
    fun `wrong length is rejected`() {
        assertNull(parsePrivateKeyHex("aabb"))
        assertNull(parsePrivateKeyHex("11".repeat(32)))
        assertNull(parsePrivateKeyHex(VALID_EXPANDED_KEY_HEX.dropLast(2)))
    }

    @Test
    fun `non-hex is rejected`() {
        assertNull(parsePrivateKeyHex("zz".repeat(64)))
    }

    @Test
    fun `unclamped scalar is rejected despite correct length`() {
        val unclamped = "07" + VALID_EXPANDED_KEY_HEX.drop(2)
        assertNull(parsePrivateKeyHex(unclamped))
    }
}
