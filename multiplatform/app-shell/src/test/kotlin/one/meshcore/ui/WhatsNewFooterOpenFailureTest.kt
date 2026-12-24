package one.meshcore.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.adaptive.Posture
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import androidx.window.core.layout.WindowSizeClass
import androidx.window.core.layout.computeWindowSizeClass
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import one.meshcore.chat.ui.ConversationListScreenViewModel
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.ui.ContactListScreenViewModel
import one.meshcore.layout.SidebarLayout
import one.meshcore.model.Uuid
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.selectTab
import one.meshcore.onboarding.OnboardingStateStore
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.settings.ui.SettingsHubScreenViewModel
import one.meshcore.tools.NoiseFloorReading
import one.meshcore.tools.NoiseFloorViewModel
import one.meshcore.tools.ui.NoiseFloorScreen
import one.meshcore.tools.ui.ToolsHubScreenViewModel
import one.meshcore.uitesting.InertBleScanController
import one.meshcore.uitesting.InertConnectionActions
import one.meshcore.uitesting.TestLifecycleOwner
import one.meshcore.uitesting.di.TestMetroHost
import one.meshcore.whatsnew.LAST_SHOWN_WHATS_NEW_VERSION
import one.meshcore.whatsnew.WhatsNewStore
import one.meshcore.whatsnew.WhatsNewVersion
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class TabLifecycleTest {
    @Test
    fun effectiveTabLifecycleStateClampsHiddenTabsToCreated() {
        for (state in Lifecycle.State.entries) {
            assertEquals(state, effectiveTabLifecycleState(state, visible = true))
        }
        assertEquals(Lifecycle.State.DESTROYED, effectiveTabLifecycleState(Lifecycle.State.DESTROYED, visible = false))
        assertEquals(
            Lifecycle.State.INITIALIZED,
            effectiveTabLifecycleState(Lifecycle.State.INITIALIZED, visible = false),
        )
        assertEquals(Lifecycle.State.CREATED, effectiveTabLifecycleState(Lifecycle.State.CREATED, visible = false))
        assertEquals(Lifecycle.State.CREATED, effectiveTabLifecycleState(Lifecycle.State.STARTED, visible = false))
        assertEquals(Lifecycle.State.CREATED, effectiveTabLifecycleState(Lifecycle.State.RESUMED, visible = false))
    }

    @Test
    fun provideTabLifecycleStopsNoiseFloorPollingImmediatelyWhenHidden() {
        val modelScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val radioId = Uuid.random()
        val owner = Any()
        val fetchCalls = MutableStateFlow(0)
        val fetch: suspend () -> NoiseFloorReading = {
            fetchCalls.update { it + 1 }
            NoiseFloorReading(
                id = Uuid.random(),
                timestampEpochMs = TEST_TIMESTAMP_MS,
                noiseFloor = TEST_NOISE_FLOOR_DBM,
                lastRssi = TEST_RSSI_DBM,
                lastSnr = TEST_SNR_DB,
            )
        }
        val model = NoiseFloorViewModel(
            parentScope = modelScope,
            dependencies = NoiseFloorViewModel.Dependencies(
                fetchReading = { fetch },
                sessionOwner = { owner },
                radioId = { radioId },
            ),
        )
        var visible by mutableStateOf(false)

        try {
            runComposeUiTest {
                setContent {
                    val lifecycleOwner = remember { ResumedTestLifecycleOwner() }
                    CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                        ProvideTabLifecycle(visible = visible) {
                            NoiseFloorScreen(
                                fetchReading = fetch,
                                sessionOwner = owner,
                                radioId = radioId,
                                workspace = model,
                            )
                        }
                    }
                }
                waitForIdle()
                assertEquals(0, fetchCalls.value)
                assertFalse(model.state.value.isPolling)

                visible = true
                waitForIdle()
                waitUntil(timeoutMillis = TIMEOUT_MS) { fetchCalls.value >= 1 && model.state.value.isPolling }

                visible = false
                waitForIdle()
                assertFalse(model.state.value.isPolling)
            }
        } finally {
            model.close()
            modelScope.cancel()
        }
    }

    @Test
    fun wideShellPausesNoiseFloorPollingWhenToolsTabMovesOffScreen() {
        val navScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val modelScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val coordinator = NavigationCoordinator(navScope)
        val radioId = Uuid.random()
        val owner = Any()
        val fetchCalls = MutableStateFlow(0)
        val fetch: suspend () -> NoiseFloorReading = {
            fetchCalls.update { it + 1 }
            NoiseFloorReading(
                id = Uuid.random(),
                timestampEpochMs = TEST_TIMESTAMP_MS,
                noiseFloor = TEST_NOISE_FLOOR_DBM,
                lastRssi = TEST_RSSI_DBM,
                lastSnr = TEST_SNR_DB,
            )
        }
        val model = NoiseFloorViewModel(
            parentScope = modelScope,
            dependencies = NoiseFloorViewModel.Dependencies(
                fetchReading = { fetch },
                sessionOwner = { owner },
                radioId = { radioId },
            ),
        )
        try {
            runComposeUiTest {
                setContent {
                    val lifecycleOwner = remember { ResumedTestLifecycleOwner() }
                    val navigationOwner = rememberNavigationEventDispatcherOwner()
                    CompositionLocalProvider(
                        LocalLifecycleOwner provides lifecycleOwner,
                        LocalNavigationEventDispatcherOwner provides navigationOwner,
                    ) {
                        AppShell(
                            coordinator = coordinator,
                            modifier = Modifier.size(WIDE_WIDTH, WINDOW_HEIGHT),
                            windowAdaptiveInfo = WindowAdaptiveInfo(
                                windowSizeClass = WindowSizeClass.BREAKPOINTS_V2.computeWindowSizeClass(
                                    widthDp = WIDE_WIDTH.value,
                                    heightDp = WINDOW_HEIGHT.value,
                                ),
                                windowPosture = Posture(),
                            ),
                            chatsContent = { Box(Modifier.fillMaxSize()) },
                            toolsContent = {
                                NoiseFloorScreen(
                                    fetchReading = fetch,
                                    sessionOwner = owner,
                                    radioId = radioId,
                                    workspace = model,
                                )
                            },
                        )
                    }
                }
                waitForIdle()
                assertEquals(0, fetchCalls.value)
                assertFalse(model.state.value.isPolling)

                coordinator.selectTab(AppTab.TOOLS)
                waitUntil(timeoutMillis = TIMEOUT_MS) { fetchCalls.value >= 1 && model.state.value.isPolling }
                assertTrue(model.state.value.isPolling)

                coordinator.selectTab(AppTab.CHATS)
                waitForIdle()
                assertFalse(model.state.value.isPolling)
            }
        } finally {
            model.close()
            modelScope.cancel()
            navScope.cancel()
        }
    }

    private class ResumedTestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle = registry

        init {
            registry.currentState = Lifecycle.State.RESUMED
        }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val TEST_TIMESTAMP_MS = 1_700_000_000_000L
        const val TEST_NOISE_FLOOR_DBM = -102
        const val TEST_RSSI_DBM = -70
        const val TEST_SNR_DB = 5.0
        val WIDE_WIDTH = SidebarLayout.SIDEBAR_TILEABLE_MIN_WIDTH_DP.dp
        val WINDOW_HEIGHT = 800.dp
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class WhatsNewFooterOpenFailureTest {
    @Test
    fun failedNotesShowsErrorAndKeepsPendingBaseline() = checkFooter(NOTES, NOTES_URL, fails = true)

    @Test
    fun failedSupportShowsErrorAndKeepsPendingBaseline() = checkFooter(SUPPORT, SUPPORT_URL, fails = true)

    @Test
    fun successfulNotesOpensExactUrlAndKeepsPendingBaseline() = checkFooter(NOTES, NOTES_URL, fails = false)

    @Test
    fun successfulSupportOpensExactUrlAndMarksShown() = checkFooter(SUPPORT, SUPPORT_URL, fails = false)

    private fun checkFooter(label: String, expectedUri: String, fails: Boolean) = runComposeUiTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val initial = mapOf(
            LAST_SHOWN_WHATS_NEW_VERSION to BASELINE,
            PersistenceKeys.HAS_COMPLETED_ONBOARDING to true,
            PersistenceKeys.IS_SCREENSHOT_MODE_ENABLED to false,
        )
        val prefs = InMemoryPreferencesStore(initial)
        val store = WhatsNewStore(prefs, scope)
        val coordinator = NavigationCoordinator(scope)
        val attemptedUris = mutableListOf<String>()
        var shouldFail = fails
        val handler = object : UriHandler {
            override fun openUri(uri: String) {
                attemptedUris += uri
                if (shouldFail) throw IllegalArgumentException(NO_HANDLER)
            }
        }
        try {
            store.evaluateStoredInstallState()
            assertEquals(WhatsNewVersion(1, 9), store.pendingRelease.value?.version)
            val connectionState = MutableStateFlow<RadioConnectionState>(RadioConnectionState.Disconnected.Idle)
            setContent {
                TestMetroHost(
                    viewModelProviders = mapOf(
                        SettingsHubScreenViewModel::class to { SettingsHubScreenViewModel() },
                        ToolsHubScreenViewModel::class to { ToolsHubScreenViewModel() },
                    ),
                    assistedFactories = mapOf(
                        ConversationListScreenViewModel::class to {
                            ConversationListScreenViewModel.Factory { handle ->
                                ConversationListScreenViewModel(
                                    savedStateHandle = handle,
                                    connectionState = connectionState,
                                )
                            }
                        },
                        ContactListScreenViewModel::class to {
                            ContactListScreenViewModel.Factory { handle ->
                                ContactListScreenViewModel(
                                    savedStateHandle = handle,
                                    connectionState = connectionState,
                                )
                            }
                        },
                        AppRootViewModel::class to {
                            AppRootViewModel.Factory { handle ->
                                AppRootViewModel(
                                    coordinator = coordinator,
                                    onboarding = OnboardingStateStore(prefs),
                                    preferences = prefs,
                                    savedStateHandle = handle,
                                    bleScan = InertBleScanController(),
                                    actions = InertConnectionActions(),
                                    initialOnboardingComplete = true,
                                    whatsNewStore = store,
                                )
                            }
                        },
                    ),
                ) {
                    FooterHost(handler) {
                        AppRoot(
                            initialOnboardingComplete = true,
                            modifier = Modifier.size(WINDOW_WIDTH, WINDOW_HEIGHT),
                        )
                    }
                }
            }
            waitUntil(timeoutMillis = WAIT_MILLIS) {
                onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText(V19_ITEM_TITLE).assertIsDisplayed()
            assertTrue(onAllNodesWithText(V19_SPRUCE_TITLE).fetchSemanticsNodes().isNotEmpty())
            onNodeWithText(label).performScrollTo().performClick()
            waitForIdle()
            assertEquals(listOf(expectedUri), attemptedUris)
            if (fails) {
                waitUntil(timeoutMillis = WAIT_MILLIS) {
                    onAllNodesWithText(OPEN_ERROR).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText(OPEN_ERROR).assertIsDisplayed()
                assertEquals(WhatsNewVersion(1, 9), store.pendingRelease.value?.version)
                assertEquals(initial, runBlocking { prefs.snapshot() })
                onNodeWithText(OK).performClick()
                waitUntil(timeoutMillis = WAIT_MILLIS) {
                    onAllNodesWithText(OPEN_ERROR).fetchSemanticsNodes().isEmpty()
                }
                onNodeWithText(label).assertIsDisplayed()
                assertEquals(listOf(expectedUri), attemptedUris)
                assertEquals(initial, runBlocking { prefs.snapshot() })
                shouldFail = false
                onNodeWithText(label).performScrollTo().performClick()
                waitForIdle()
                assertEquals(listOf(expectedUri, expectedUri), attemptedUris)
            }
            if (label == SUPPORT) {
                assertNull(store.pendingRelease.value)
                assertEquals(
                    initial + (LAST_SHOWN_WHATS_NEW_VERSION to CURRENT),
                    runBlocking { prefs.snapshot() },
                )
            } else {
                assertEquals(WhatsNewVersion(1, 9), store.pendingRelease.value?.version)
                assertEquals(initial, runBlocking { prefs.snapshot() })
            }
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val NOTES = "See all new changes"
        const val SUPPORT = "Support MeshCore One"
        const val NOTES_URL = "https://github.com/MeshCore-One/MeshCoreOne/releases/tag/v1.9.0"
        const val SUPPORT_URL = "https://github.com/sponsors/Avi0n"
        const val OPEN_ERROR = "Couldn't open this link."
        const val OK = "OK"
        const val NO_HANDLER = "Controlled URI handler has no receiver"
        const val BASELINE = "1.8"
        const val CURRENT = "1.9"
        const val V19_ITEM_TITLE = "Message search"
        const val V19_SPRUCE_TITLE = "Spruce"
        const val WAIT_MILLIS = 5_000L
        val WINDOW_WIDTH = 400.dp
        val WINDOW_HEIGHT = 800.dp
    }
}

@Composable
private fun FooterHost(handler: UriHandler, content: @Composable () -> Unit) {
    val lifecycleOwner = remember { TestLifecycleOwner() }
    val navigationOwner = rememberNavigationEventDispatcherOwner()
    CompositionLocalProvider(
        LocalLifecycleOwner provides lifecycleOwner,
        LocalNavigationEventDispatcherOwner provides navigationOwner,
        LocalUriHandler provides handler,
    ) {
        content()
    }
}
