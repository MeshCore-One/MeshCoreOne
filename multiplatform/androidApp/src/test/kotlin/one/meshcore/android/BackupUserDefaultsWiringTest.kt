package one.meshcore.android

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutManager
import android.os.Looper
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import dev.zacsweers.metro.createGraphFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import one.meshcore.android.di.AndroidAppBindings
import one.meshcore.android.di.AndroidAppGraph
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.RegionSelection
import one.meshcore.backup.RegionSource
import one.meshcore.backup.backupUserDefaultsDto
import one.meshcore.backup.backupUserDefaultsSnapshot
import one.meshcore.backup.restoreInto
import one.meshcore.backup.toDomain
import one.meshcore.backup.toFfi
import one.meshcore.billing.BillingClient
import one.meshcore.billing.EntitlementCache
import one.meshcore.billing.EntitlementStore
import one.meshcore.chat.reactions.RecentEmojisStore
import one.meshcore.connection.persistLastConnection
import one.meshcore.contact.NodeSortOrder
import one.meshcore.model.Uuid
import one.meshcore.notification.DirectMessageNotification
import one.meshcore.notification.NotificationChannelKey
import one.meshcore.notification.NotificationPreferenceKeys
import one.meshcore.notification.RoomMessageNotification
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.quickreplies.QuickRepliesPreferences
import one.meshcore.quickreplies.QuickReplyPathFormat
import one.meshcore.quickreplies.QuickReplyPathSeparator
import one.meshcore.quickreplies.QuickReplySegment
import one.meshcore.quickreplies.QuickReplyTemplate
import one.meshcore.quickreplies.QuickReplyTemplateKind
import one.meshcore.quickreplies.QuickReplyToken
import one.meshcore.quickreplies.QuickReplyZeroHopStyle
import one.meshcore.rust.stageAndCommitBackupJsonViaRust
import one.meshcore.rust.toFixtureJsonObject
import one.meshcore.settings.LinkPreviewScope
import one.meshcore.settings.RegionSelectionStore
import one.meshcore.testing.backup.BACKUP_FORMAT_CURRENT_VERSION
import one.meshcore.testing.backup.buildBackupFixtureJson
import one.meshcore.testing.testDeviceDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import kotlin.time.Duration.Companion.seconds
import one.meshcore.core.resources.R as CoreR

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AndroidPlatformHardeningTest {
    @Test
    fun wakeLockGuardCoalescesAcquiresWhileHalfLeaseRemainsAndReacquiresAfter() {
        val app = RuntimeEnvironment.getApplication()
        var nowMs = 1_000L
        val guard = AndroidWakeLockGuard(app, elapsedMillis = { nowMs })
        val tag = "meshcore:test-rx"

        guard.acquireLease(tag, 5.seconds)
        val wakeLock = ShadowPowerManager.getLatestWakeLock()
        assertNotNull(wakeLock)
        val shadowLock = shadowOf(wakeLock)
        assertEquals(1, shadowLock.timesHeld)

        nowMs = 2_000L
        guard.acquireLease(tag, 5.seconds)
        assertEquals(1, shadowLock.timesHeld)

        nowMs = 4_000L
        guard.acquireLease(tag, 5.seconds)
        assertEquals(2, shadowLock.timesHeld)
        assertTrue(wakeLock.isHeld)
    }

    @Test
    fun postDirectAndPostRoomTagShortcutsWithRadioIdSoForgetPurgesThem() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val removed = mutableListOf<String>()
            val shortcuts = DynamicShortcutCoordinator(
                context = app,
                maxPerActivity = { 15 },
                manifestShortcutCount = { 3 },
                removeLongLived = { ids -> removed += ids },
            )
            val host = AndroidNotificationHost(
                context = app,
                scope = scope,
                shortcutCoordinator = shortcuts,
            )
            val posts = AndroidNotificationPosts(host)
            val radioA = Uuid.normalized("A1000000-0000-0000-0000-000000000001")
            val radioB = Uuid.normalized("B2000000-0000-0000-0000-000000000002")
            val contactA = Uuid.normalized("C1000000-0000-0000-0000-000000000001")
            val roomB = Uuid.normalized("E1000000-0000-0000-0000-000000000001")

            posts.postDirect(
                DirectMessageNotification(
                    contactID = contactA,
                    messageID = Uuid.normalized("D1000000-0000-0000-0000-000000000001"),
                    title = "Alice",
                    body = "Hello",
                    playSound = false,
                    channelKey = NotificationChannelKey.MESSAGES,
                    timestampEpochMs = 1_000L,
                    radioID = radioA,
                ),
            )
            posts.postRoom(
                RoomMessageNotification(
                    roomName = "Ops Room",
                    sessionID = roomB,
                    senderName = "Bob",
                    messageText = "Status",
                    messageID = Uuid.normalized("D2000000-0000-0000-0000-000000000002"),
                    playSound = false,
                    timestampEpochMs = 2_000L,
                    radioID = radioB,
                ),
            )

            val manager = app.getSystemService(ShortcutManager::class.java)
            val dynamic = manager.dynamicShortcuts
            assertEquals(2, dynamic.size)
            assertEquals(
                mapOf(
                    one.meshcore.notification.ConversationKey.direct(contactA).value to radioA.value,
                    one.meshcore.notification.ConversationKey.room(roomB).value to radioB.value,
                ),
                dynamic.associate { it.id to it.extras?.getString(DynamicShortcutCoordinator.EXTRA_RADIO_ID) },
            )

            shortcuts.removeLongLivedShortcutsForRadio(radioA)
            assertEquals(listOf(one.meshcore.notification.ConversationKey.direct(contactA).value), removed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun entitlementReconcilerHydrateFromCacheDoesNotInitializeLazyBillingClient() = runBlocking {
        var billingCreated = false
        val lazyBilling = lazy<BillingClient> {
            billingCreated = true
            error("BillingClient should stay uninitialized during cache hydration")
        }
        val cache = object : EntitlementCache {
            override suspend fun read(): Set<String> = setOf("theme_bundle")

            override suspend fun write(products: Set<String>) = Unit
        }
        val bindings = object : AndroidAppBindings {}
        val store = EntitlementStore()
        val reconciler = bindings.provideEntitlementReconciler(store, lazyBilling, cache)

        reconciler.hydrateFromCache()

        assertFalse(billingCreated)
        assertTrue(store.ownsThemeBundle())
    }
}

class BackupUserDefaultsWiringTest {
    @Test
    fun snapshotCarriesPreferencesAndLeavesUnwrittenKeysNull() = runTest {
        val store = InMemoryPreferencesStore(
            mapOf(
                PersistenceKeys.HAS_COMPLETED_ONBOARDING to true,
                PersistenceKeys.REGION_SELECTION to REGION_JSON,
                PersistenceKeys.AUTO_DELETE_STALE_NODES_DAYS to STALE_DAYS,
                PersistenceKeys.SELECTED_THEME_ID to THEME_ID,
                NodeSortOrder.SORT_ORDER_PREFERENCE_KEY to SORT_ORDER,
                NodeSortOrder.DISCOVERY_SORT_ORDER_PREFERENCE_KEY to DISCOVERY_SORT_ORDER,
                LinkPreviewScope.AUTO_RESOLVE_DM_KEY to false,
                LinkPreviewScope.AUTO_RESOLVE_CHANNELS_KEY to false,
                NotificationPreferenceKeys.CONTACT_MESSAGES to false,
                NotificationPreferenceKeys.SOUND to false,
                RecentEmojisStore.PREFS_KEY to RecentEmojisStore.encode(EMOJIS),
            ),
        )

        val snapshot = store.backupUserDefaultsSnapshot()

        assertEquals(true, snapshot.hasCompletedOnboarding)
        assertEquals(RegionSelection(COUNTRY_CODE, source = RegionSource.MANUAL), snapshot.regionSelection?.toDomain())
        assertEquals(STALE_DAYS.toLong(), snapshot.autoDeleteStaleNodesDays)
        assertEquals(THEME_ID, snapshot.selectedThemeId)
        assertEquals(SORT_ORDER, snapshot.nodesSortOrder)
        assertEquals(DISCOVERY_SORT_ORDER, snapshot.discoverySortOrder)
        assertEquals(false, snapshot.linkPreviewsAutoResolveDm)
        assertEquals(false, snapshot.linkPreviewsAutoResolveChannels)
        assertEquals(false, snapshot.notifyContactMessages)
        assertEquals(false, snapshot.notificationSoundEnabled)
        assertEquals(EMOJIS, snapshot.recentEmojis)

        val emptySnapshot = InMemoryPreferencesStore().backupUserDefaultsSnapshot()
        assertNull(emptySnapshot.hasCompletedOnboarding)
        assertNull(emptySnapshot.regionSelection)
        assertNull(emptySnapshot.recentEmojis)
        assertNull(emptySnapshot.notifyContactMessages)
        assertNull(emptySnapshot.autoDeleteStaleNodesDays)
    }

    @Test
    fun restoreWritesEveryAbsentKey() = runTest {
        val store = InMemoryPreferencesStore()
        val envelope = backupUserDefaultsDto(
            hasCompletedOnboarding = true,
            selectedThemeId = THEME_ID,
            autoDeleteStaleNodesDays = STALE_DAYS.toLong(),
            nodesSortOrder = SORT_ORDER,
            discoverySortOrder = DISCOVERY_SORT_ORDER,
            linkPreviewsAutoResolveDm = false,
            linkPreviewsAutoResolveChannels = false,
            notifyContactMessages = false,
            recentEmojis = EMOJIS,
        )

        val written = envelope.restoreInto(store) {}

        assertEquals(true, store.getBoolean(PersistenceKeys.HAS_COMPLETED_ONBOARDING))
        assertEquals(THEME_ID, store.getString(PersistenceKeys.SELECTED_THEME_ID))
        assertEquals(STALE_DAYS, store.getInt(PersistenceKeys.AUTO_DELETE_STALE_NODES_DAYS))
        assertEquals(SORT_ORDER, store.getString(NodeSortOrder.SORT_ORDER_PREFERENCE_KEY))
        assertEquals(DISCOVERY_SORT_ORDER, store.getString(NodeSortOrder.DISCOVERY_SORT_ORDER_PREFERENCE_KEY))
        assertEquals(false, store.getBoolean(LinkPreviewScope.AUTO_RESOLVE_DM_KEY))
        assertEquals(false, store.getBoolean(LinkPreviewScope.AUTO_RESOLVE_CHANNELS_KEY))
        assertEquals(false, store.getBoolean(NotificationPreferenceKeys.CONTACT_MESSAGES))
        assertEquals(EMOJIS, RecentEmojisStore.decode(store.getString(RecentEmojisStore.PREFS_KEY)))
        assertTrue(
            "every carried preference must be written: $written",
            written.containsAll(
                listOf(
                    PersistenceKeys.HAS_COMPLETED_ONBOARDING,
                    NotificationPreferenceKeys.CONTACT_MESSAGES,
                    PersistenceKeys.SELECTED_THEME_ID,
                    NodeSortOrder.SORT_ORDER_PREFERENCE_KEY,
                    NodeSortOrder.DISCOVERY_SORT_ORDER_PREFERENCE_KEY,
                    LinkPreviewScope.AUTO_RESOLVE_DM_KEY,
                    LinkPreviewScope.AUTO_RESOLVE_CHANNELS_KEY,
                    RecentEmojisStore.PREFS_KEY,
                    PersistenceKeys.AUTO_DELETE_STALE_NODES_DAYS,
                ),
            ),
        )
    }

    @Test
    fun restoreNeverOverwritesALocallyChosenValue() = runTest {
        val store = InMemoryPreferencesStore(
            mapOf(
                PersistenceKeys.SELECTED_THEME_ID to THEME_ID,
                NotificationPreferenceKeys.CONTACT_MESSAGES to false,
                PersistenceKeys.AUTO_DELETE_STALE_NODES_DAYS to STALE_DAYS,
                PersistenceKeys.REGION_SELECTION to REGION_JSON,
            ),
        )
        val envelope = backupUserDefaultsDto(
            selectedThemeId = "foreign",
            notifyContactMessages = true,
            autoDeleteStaleNodesDays = (STALE_DAYS + 1).toLong(),
            regionSelection = RegionSelection("US", source = RegionSource.LOCATION).toFfi(),
        )

        val written = envelope.restoreInto(store) {}

        assertEquals(THEME_ID, store.getString(PersistenceKeys.SELECTED_THEME_ID))
        assertEquals(false, store.getBoolean(NotificationPreferenceKeys.CONTACT_MESSAGES))
        assertEquals(STALE_DAYS, store.getInt(PersistenceKeys.AUTO_DELETE_STALE_NODES_DAYS))
        assertEquals(
            RegionSelection(COUNTRY_CODE, source = RegionSource.MANUAL),
            RegionSelectionStore.load(store),
        )
        assertTrue("nothing should have been written: $written", written.isEmpty())
    }

    @Test
    fun restoreIgnoresKeysTheEnvelopeDoesNotCarry() = runTest {
        val store = InMemoryPreferencesStore()

        val written = backupUserDefaultsDto().restoreInto(store) {}

        assertTrue(written.isEmpty())
        assertTrue(store.snapshot().isEmpty())
    }

    @Test
    fun exportedSnapshotRestoresOntoAFreshDevice() = runTest {
        val source = InMemoryPreferencesStore(
            mapOf(
                PersistenceKeys.HAS_COMPLETED_ONBOARDING to true,
                PersistenceKeys.MAP_STYLE_SELECTION to MAP_STYLE,
                PersistenceKeys.SHOW_DISCOVERED_NODES_ON_MAP to true,
                PersistenceKeys.MAP_COLOR_SCHEME_PREFERENCE to COLOR_SCHEME,
                NotificationPreferenceKeys.LOW_BATTERY to false,
                RecentEmojisStore.PREFS_KEY to RecentEmojisStore.encode(EMOJIS),
            ),
        )
        val target = InMemoryPreferencesStore()

        source.backupUserDefaultsSnapshot().restoreInto(target) {}

        assertEquals(source.backupUserDefaultsSnapshot(), target.backupUserDefaultsSnapshot())
        assertFalse(target.snapshot().isEmpty())
    }

    @Test
    fun mapShowGridAndRawLowBatteryThresholdRoundTripVerbatimAndDecodeLegacyJson() = runTest {
        val emptyCounts = """
            "deviceCount":0,"contactCount":0,"channelCount":0,"messageCount":0,
            "messageRepeatCount":0,"reactionCount":0,"roomMessageCount":0,
            "remoteNodeSessionCount":0,"savedTracePathCount":0,"blockedChannelSenderCount":0,
            "nodeStatusSnapshotCount":0
        """.trimIndent()
        val legacyJson = """
            {"version":1,"exportDate":1700000000,"appVersion":"1.0","appBuild":"1",
            "manifest":{$emptyCounts},"devices":[],"contacts":[],"channels":[],"messages":[],
            "messageRepeats":[],"reactions":[],"roomMessages":[],"remoteNodeSessions":[],
            "savedTracePaths":[],"blockedChannelSenders":[],"nodeStatusSnapshots":[],
            "userDefaults":{"hasCompletedOnboarding":true,"lowBatteryThreshold":null}}
        """.trimIndent()
        val legacy = stageAndCommitBackupJsonViaRust(
            legacyJson,
            localUserDefaults = backupUserDefaultsDto(),
        ).restoredUserDefaults
        assertNotNull(legacy)
        assertNull(legacy?.mapShowGrid)
        assertNull(legacy?.lowBatteryThreshold)

        for (rawThreshold in listOf(7, 99)) {
            val source = InMemoryPreferencesStore(
                mapOf(
                    PersistenceKeys.MAP_SHOW_GRID to false,
                    NotificationPreferenceKeys.LOW_BATTERY_THRESHOLD to rawThreshold,
                ),
            )
            val snapshot = source.backupUserDefaultsSnapshot()
            assertEquals(false, snapshot.mapShowGrid)
            assertEquals(rawThreshold.toLong(), snapshot.lowBatteryThreshold)

            val encoded = buildBackupFixtureJson(
                version = BACKUP_FORMAT_CURRENT_VERSION,
                appVersion = "1.0.0",
                appBuild = "1",
                exportDate = 1_700_000_000.0,
                userDefaults = snapshot.toFixtureJsonObject(),
            )
            val decoded = stageAndCommitBackupJsonViaRust(
                encoded,
                localUserDefaults = backupUserDefaultsDto(),
            ).restoredUserDefaults
            assertNotNull(decoded)
            assertEquals(false, decoded?.mapShowGrid)
            assertEquals(rawThreshold.toLong(), decoded?.lowBatteryThreshold)

            val fresh = InMemoryPreferencesStore()
            val written = decoded!!.restoreInto(fresh) {}
            assertEquals(false, fresh.getBoolean(PersistenceKeys.MAP_SHOW_GRID))
            assertEquals(rawThreshold, fresh.getInt(NotificationPreferenceKeys.LOW_BATTERY_THRESHOLD))
            assertTrue(PersistenceKeys.MAP_SHOW_GRID in written)
            assertTrue(NotificationPreferenceKeys.LOW_BATTERY_THRESHOLD in written)
        }

        val existing = InMemoryPreferencesStore(
            mapOf(
                PersistenceKeys.MAP_SHOW_GRID to true,
                NotificationPreferenceKeys.LOW_BATTERY_THRESHOLD to 15,
            ),
        )
        val foreign = backupUserDefaultsDto(mapShowGrid = false, lowBatteryThreshold = 99L)
        assertTrue(foreign.restoreInto(existing) {}.isEmpty())
        assertEquals(true, existing.getBoolean(PersistenceKeys.MAP_SHOW_GRID))
        assertEquals(15, existing.getInt(NotificationPreferenceKeys.LOW_BATTERY_THRESHOLD))
    }

    @Test
    fun quickRepliesPreferencesRoundTripRustFixtureAndPreserveLocalState() = runTest {
        val customPreferences = QuickRepliesPreferences(
            templates = listOf(
                QuickReplyTemplate(
                    id = Uuid.normalized("11111111-1111-1111-1111-111111111111"),
                    kind = QuickReplyTemplateKind.MESSAGE_REPLY,
                    segments = listOf(
                        QuickReplySegment.Text("ack "),
                        QuickReplySegment.Token(QuickReplyToken.PATH),
                    ),
                ),
                QuickReplyTemplate(
                    id = Uuid.normalized("22222222-2222-2222-2222-222222222222"),
                    kind = QuickReplyTemplateKind.QUICK_MESSAGE,
                    segments = listOf(
                        QuickReplySegment.Token(QuickReplyToken.GRID),
                        QuickReplySegment.Text(" "),
                        QuickReplySegment.Token(QuickReplyToken.ALTITUDE),
                    ),
                ),
            ),
            pathFormat = QuickReplyPathFormat(
                separator = QuickReplyPathSeparator.ARROW,
                uppercaseHex = false,
                zeroHopStyle = QuickReplyZeroHopStyle.ZERO_HOP,
            ),
        )
        val source = InMemoryPreferencesStore(
            mapOf(PersistenceKeys.QUICK_REPLIES_PREFERENCES to customPreferences.encodeJson()),
        )
        val snapshot = source.backupUserDefaultsSnapshot()
        assertEquals(customPreferences, snapshot.quickRepliesPreferences?.toDomain())

        val encoded = buildBackupFixtureJson(
            version = BACKUP_FORMAT_CURRENT_VERSION,
            appVersion = "1.0.0",
            appBuild = "1",
            exportDate = 1_700_000_000.0,
            userDefaults = snapshot.toFixtureJsonObject(),
        )
        val decoded = stageAndCommitBackupJsonViaRust(
            encoded,
            localUserDefaults = backupUserDefaultsDto(),
        ).restoredUserDefaults
        assertEquals(customPreferences, decoded?.quickRepliesPreferences?.toDomain())

        val fresh = InMemoryPreferencesStore()
        val written = decoded!!.restoreInto(fresh) {}
        assertTrue(PersistenceKeys.QUICK_REPLIES_PREFERENCES in written)
        assertEquals(customPreferences, fresh.backupUserDefaultsSnapshot().quickRepliesPreferences?.toDomain())

        val localCustom = QuickRepliesPreferences(
            templates = listOf(
                QuickReplyTemplate(
                    id = Uuid.normalized("33333333-3333-3333-3333-333333333333"),
                    kind = QuickReplyTemplateKind.QUICK_MESSAGE,
                    segments = listOf(QuickReplySegment.Text("keep local")),
                ),
            ),
            pathFormat = QuickReplyPathFormat.DEFAULT,
        )
        val existingStore = InMemoryPreferencesStore(
            mapOf(PersistenceKeys.QUICK_REPLIES_PREFERENCES to localCustom.encodeJson()),
        )
        assertTrue(decoded.restoreInto(existingStore) {}.isEmpty())
        assertEquals(localCustom, existingStore.backupUserDefaultsSnapshot().quickRepliesPreferences?.toDomain())

        val emptyCounts = """
            "deviceCount":0,"contactCount":0,"channelCount":0,"messageCount":0,
            "messageRepeatCount":0,"reactionCount":0,"roomMessageCount":0,
            "remoteNodeSessionCount":0,"savedTracePathCount":0,"blockedChannelSenderCount":0,
            "nodeStatusSnapshotCount":0
        """.trimIndent()
        val rustWireEnvelopeJson = """
            {"version":1,"exportDate":1700000000,"appVersion":"1.0","appBuild":"1",
            "manifest":{$emptyCounts},"devices":[],"contacts":[],"channels":[],"messages":[],
            "messageRepeats":[],"reactions":[],"roomMessages":[],"remoteNodeSessions":[],
            "savedTracePaths":[],"blockedChannelSenders":[],"nodeStatusSnapshots":[],
            "userDefaults":{"quickRepliesPreferences":{
              "pathFormat":{"separator":"arrow","uppercaseHex":false,"zeroHopStyle":"zeroHop"},
              "templates":[{
                "id":"A1E0B4C2-1002-4D8E-9A11-000000000002",
                "kind":"messageReply",
                "segments":[
                  {"type":"text","value":"ack "},
                  {"type":"token","value":"path"},
                  {"type":"text","value":" ("},
                  {"type":"token","value":"hops"},
                  {"type":"text","value":", "},
                  {"type":"token","value":"snr"},
                  {"type":"text","value":")"}
                ]
              }]
            }}}
        """.trimIndent()
        val rustDecoded = stageAndCommitBackupJsonViaRust(
            rustWireEnvelopeJson,
            localUserDefaults = backupUserDefaultsDto(),
        ).restoredUserDefaults?.quickRepliesPreferences?.toDomain()
        assertNotNull(rustDecoded)
        assertEquals(QuickReplyPathSeparator.ARROW, rustDecoded?.pathFormat?.separator)
        assertEquals(false, rustDecoded?.pathFormat?.uppercaseHex)
        assertEquals(QuickReplyZeroHopStyle.ZERO_HOP, rustDecoded?.pathFormat?.zeroHopStyle)
        assertEquals(
            QuickRepliesPreferences.LEGACY_ACK_SIGNAL_SEGMENTS,
            rustDecoded?.templates?.singleOrNull()?.segments,
        )
    }

    private companion object {
        const val COUNTRY_CODE = "DE"
        const val REGION_JSON = """{"countryCode":"DE","source":"manual"}"""
        const val STALE_DAYS = 14
        const val THEME_ID = "local-theme"
        const val SORT_ORDER = "name"
        const val DISCOVERY_SORT_ORDER = "lastHeard"
        const val MAP_STYLE = "satellite"
        const val COLOR_SCHEME = "dark"
        val EMOJIS = listOf("🔥", "🎉")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BootCompletedReceiverFgsGateTest {
    @Test
    fun api35BootCompletedRemainsPermittedWhilePackageReplacedRequiresExemption() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val graph = createGraphFactory<AndroidAppGraph.Factory>().create(app)
        try {
            val powerManager = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            shadowOf(powerManager).setIgnoringBatteryOptimizations(app.packageName, false)

            assertTrue(canStartForegroundAfterAction(app, graph, ACTION_BOOT_COMPLETED))
            assertFalse(canStartForegroundAfterAction(app, graph, ACTION_MY_PACKAGE_REPLACED))

            shadowOf(powerManager).setIgnoringBatteryOptimizations(app.packageName, true)
            assertTrue(canStartForegroundAfterAction(app, graph, ACTION_BOOT_COMPLETED))
            assertTrue(canStartForegroundAfterAction(app, graph, ACTION_MY_PACKAGE_REPLACED))
        } finally {
            graph.appScope.cancel()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    application = MeshCoreApplication::class,
    instrumentedPackages = ["org.maplibre.android"],
    shadows = [ShadowMapLibre::class],
)
class ConnectionServiceBootRetireTest {
    @Test
    fun bootReconnectWithUnconnectableSavedDeviceLoadsTextRulesWithoutSelfStartAndRetires() {
        val app = RuntimeEnvironment.getApplication() as MeshCoreApplication
        val graph = app.appGraph
        var controller: ServiceController<ConnectionService>? = null
        try {
            runBlocking {
                graph.seedRustStore(devices = listOf(unconnectableDevice()))
                val saved = checkNotNull(graph.deviceStore.fetchDeviceByRadioId(RADIO_ID))
                graph.preferencesStore.persistLastConnection(saved.id, RADIO_ID, "Unconnectable", "")
            }
            assertNull(graph.textRulesStore.state.value)
            val shadowApp = shadowOf(app)
            shadowApp.clearStartedServices()

            controller = Robolectric.buildService(
                ConnectionService::class.java,
                Intent(app, ConnectionService::class.java).setAction(ACTION_BOOT_RECONNECT),
            )
            val service = controller.create().get()
            controller.startCommand(0, 1)

            runBlocking {
                withTimeout(RETIRE_WAIT_MS) {
                    while (!shadowOf(service).isStoppedBySelf) {
                        shadowOf(Looper.getMainLooper()).idle()
                        delay(RETIRE_POLL_MS)
                    }
                }
            }

            assertNotNull(graph.textRulesStore.state.value)
            assertNull(shadowApp.nextStartedService)
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            controller?.destroy()
            graph.appScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun unconnectableDevice(): DeviceDto = testDeviceDto(
        id = DEVICE_ID,
        radioID = RADIO_ID,
        publicKey = ByteArray(PUBLIC_KEY_BYTES),
        nodeName = "Unconnectable",
        firmwareVersion = 1,
        firmwareVersionString = "1.0",
        manufacturerName = "Test",
        buildDate = "2026-01-01",
        maxContacts = 100,
        maxChannels = 8,
        frequency = 915_000,
        bandwidth = 250_000,
        spreadingFactor = 11,
        codingRate = 5,
        txPower = 22,
        maxTxPower = 22,
        isActive = false,
    )

    private companion object {
        const val PUBLIC_KEY_BYTES = 32
        val DEVICE_ID = Uuid.normalized("B1000000-0000-0000-0000-000000000001")
        val RADIO_ID = Uuid.normalized("B1000000-0000-0000-0000-000000000002")
        const val RETIRE_WAIT_MS = 5_000L
        const val RETIRE_POLL_MS = 10L
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ConnectionServiceLifecycleTest {
    @Test
    fun stopUsesStopServiceInsteadOfStartService() {
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = shadowOf(app)

        ConnectionService.stop(app)

        val stopped = shadowApp.nextStoppedService
        assertEquals(ConnectionService::class.java.name, stopped.component?.className)
        assertNull(shadowApp.nextStartedService)
    }

    @Test
    fun bootCompletedReceiverSkipsNonBootActions() {
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = shadowOf(app)

        BootCompletedReceiver().onReceive(app, Intent("com.example.UNRELATED_ACTION"))

        assertNull(shadowApp.nextStartedService)
    }

    @Test
    fun connectionNotificationChannelIsLowImportanceWithConnectionStatusTitle() {
        val app = RuntimeEnvironment.getApplication()
        ConnectionNotification.ensureChannel(app)

        val channel = app.getSystemService(NotificationManager::class.java)
            .getNotificationChannel(ConnectionNotification.CHANNEL_ID)
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel?.importance)
        assertEquals(app.getString(CoreR.string.android_notification_channel_connection_status), channel?.name)
        assertFalse(channel?.canShowBadge() == true)

        MessageNotificationChannels.ensureChannels(app)
        assertNull(
            app.getSystemService(NotificationManager::class.java)
                .getNotificationChannel("connection_status"),
        )
        val alertsChannel = app.getSystemService(NotificationManager::class.java)
            .getNotificationChannel(MessageNotificationChannels.CONNECTION_ALERTS_CHANNEL_ID)
        assertNotNull(alertsChannel)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, alertsChannel?.importance)
        assertFalse(alertsChannel?.canShowBadge() == true)
    }

    @Test
    fun reconnectPromptPostsNotificationWhenAuthorized() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(NotificationManager::class.java)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        postReconnectPromptNotification(app)

        assertTrue(
            shadowOf(manager).allNotifications.any {
                it.channelId == MessageNotificationChannels.CONNECTION_ALERTS_CHANNEL_ID &&
                    it.extras.getString(android.app.Notification.EXTRA_TEXT) ==
                    app.getString(CoreR.string.android_boot_reconnect_body)
            },
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = MeshCoreApplication::class,
    instrumentedPackages = ["org.maplibre.android"],
    shadows = [ShadowMapLibre::class],
)
class ConnectionServiceRaceAndConfigTest {
    @org.junit.After
    fun resetServiceState() {
        ConnectionService.coordinator = ConnectionServiceCoordinator()
    }

    @Test
    fun rapidStartThenStopDefersStopServiceUntilOnStartCommandPromotesAndRetires() {
        val app = RuntimeEnvironment.getApplication() as MeshCoreApplication
        val shadowApp = shadowOf(app)
        var controller: ServiceController<ConnectionService>? = null
        try {
            assertTrue(ConnectionService.start(app))
            assertEquals(Triple(1, false, false), ConnectionService.coordinator.snapshot)

            ConnectionService.stop(app)
            assertNull(shadowApp.nextStoppedService)
            assertEquals(Triple(1, true, false), ConnectionService.coordinator.snapshot)

            controller = Robolectric.buildService(ConnectionService::class.java)
            val service = controller.create().get()
            controller.startCommand(0, 1)

            assertTrue(shadowOf(service).isStoppedBySelf)
            assertEquals(Triple(0, false, false), ConnectionService.coordinator.snapshot)
        } finally {
            controller?.destroy()
            app.appGraph.appScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun oldInstanceOnDestroyDoesNotClearNewerRunningInstance() {
        val app = RuntimeEnvironment.getApplication() as MeshCoreApplication
        var oldController: ServiceController<ConnectionService>? = null
        var newController: ServiceController<ConnectionService>? = null
        try {
            oldController = Robolectric.buildService(ConnectionService::class.java)
            oldController.create().startCommand(0, 1)
            assertEquals(Triple(0, false, true), ConnectionService.coordinator.snapshot)

            newController = Robolectric.buildService(ConnectionService::class.java)
            newController.create().startCommand(0, 2)
            assertEquals(Triple(0, false, true), ConnectionService.coordinator.snapshot)

            oldController.destroy()
            oldController = null
            assertTrue(ConnectionService.coordinator.snapshot.third)
        } finally {
            oldController?.destroy()
            newController?.destroy()
            app.appGraph.appScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun onConfigurationChangedRefreshesNotificationChannelsAndLocaleGeneration() {
        val app = RuntimeEnvironment.getApplication() as MeshCoreApplication
        var controller: ServiceController<ConnectionService>? = null
        try {
            controller = Robolectric.buildService(ConnectionService::class.java)
            val service = controller.create().get()
            val manager = app.getSystemService(NotificationManager::class.java)
            manager.deleteNotificationChannel(ConnectionNotification.CHANNEL_ID)
            val initialGen = service.localeGeneration.value

            service.onConfigurationChanged(android.content.res.Configuration(app.resources.configuration))

            assertNotNull(manager.getNotificationChannel(ConnectionNotification.CHANNEL_ID))
            assertEquals(initialGen + 1, service.localeGeneration.value)
        } finally {
            controller?.destroy()
            app.appGraph.appScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun blockedStartForegroundServiceRollsBackPendingStartCount() {
        val throwingContext = object : android.content.ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun startForegroundService(service: Intent?): android.content.ComponentName? =
                throw SecurityException("background start blocked")
        }

        assertFalse(ConnectionService.start(throwingContext))
        assertEquals(Triple(0, false, false), ConnectionService.coordinator.snapshot)
    }

    private class RejectedStartForegroundConnectionService : ConnectionService() {
        override fun startForegroundCompat(notification: android.app.Notification, preferredType: Int): Unit =
            throw SecurityException("FGS type not allowed")
    }

    @Test
    fun rejectedPromoteToForegroundDecrementsPendingStartsWithoutStallingFutureStops() {
        val app = RuntimeEnvironment.getApplication() as MeshCoreApplication
        val shadowApp = shadowOf(app)
        var controller: ServiceController<RejectedStartForegroundConnectionService>? = null
        try {
            assertTrue(ConnectionService.start(app))
            ConnectionService.stop(app)
            assertEquals(Triple(1, true, false), ConnectionService.coordinator.snapshot)

            controller = Robolectric.buildService(RejectedStartForegroundConnectionService::class.java)
            val service = controller.create().get()
            controller.startCommand(0, 1)

            assertTrue(shadowOf(service).isStoppedBySelf)
            assertEquals(Triple(0, false, false), ConnectionService.coordinator.snapshot)

            ConnectionService.stop(app)
            assertNotNull(shadowApp.nextStoppedService)
        } finally {
            controller?.destroy()
            app.appGraph.appScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun startThenStopWhileRunningResetsPendingStartsSoSubsequentStopIsNotWedged() {
        val app = RuntimeEnvironment.getApplication() as MeshCoreApplication
        val shadowApp = shadowOf(app)
        var controller: ServiceController<ConnectionService>? = null
        try {
            controller = Robolectric.buildService(ConnectionService::class.java)
            controller.create().startCommand(0, 1)
            assertEquals(Triple(0, false, true), ConnectionService.coordinator.snapshot)

            assertTrue(ConnectionService.start(app))
            assertEquals(Triple(1, false, true), ConnectionService.coordinator.snapshot)

            ConnectionService.stop(app)
            assertNotNull(shadowApp.nextStoppedService)
            assertEquals(Triple(0, false, false), ConnectionService.coordinator.snapshot)

            controller.destroy()
            controller = null
            assertEquals(Triple(0, false, false), ConnectionService.coordinator.snapshot)

            ConnectionService.stop(app)
            assertNotNull(shadowApp.nextStoppedService)
        } finally {
            controller?.destroy()
            app.appGraph.appScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun retiringOldInstanceOnDestroyPreservesPendingStartsForNewStart() {
        val app = RuntimeEnvironment.getApplication() as MeshCoreApplication
        val shadowApp = shadowOf(app)
        var oldController: ServiceController<ConnectionService>? = null
        try {
            assertTrue(ConnectionService.start(app))
            oldController = Robolectric.buildService(ConnectionService::class.java)
            oldController.create().startCommand(0, 1)
            assertEquals(Triple(0, false, true), ConnectionService.coordinator.snapshot)

            ConnectionService.stop(app)
            assertNotNull(shadowApp.nextStoppedService)
            assertEquals(Triple(0, false, false), ConnectionService.coordinator.snapshot)

            assertTrue(ConnectionService.start(app))
            assertEquals(Triple(1, false, false), ConnectionService.coordinator.snapshot)

            oldController.destroy()
            oldController = null
            assertEquals(Triple(1, false, false), ConnectionService.coordinator.snapshot)
        } finally {
            oldController?.destroy()
            app.appGraph.appScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}

class DemoFixtureActivationTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun switchingBetweenActiveModesDoesNotReseedFixtures() = runTest {
        val demo = MutableStateFlow(false)
        val screenshot = MutableStateFlow(false)
        val activations = mutableListOf<Boolean>()
        backgroundScope.launch { demoFixtureActivation(demo, screenshot).collect(activations::add) }
        runCurrent()

        demo.value = true
        runCurrent()
        screenshot.value = true
        runCurrent()
        demo.value = false
        runCurrent()
        screenshot.value = false
        runCurrent()

        assertEquals(listOf(false, true, false), activations)
    }
}
