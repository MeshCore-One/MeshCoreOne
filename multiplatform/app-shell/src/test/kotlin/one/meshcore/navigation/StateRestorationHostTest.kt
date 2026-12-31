package one.meshcore.navigation

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.ConnectionIntentStore
import one.meshcore.connection.ConnectionUiState
import one.meshcore.connection.MutableActiveSessionProvider
import one.meshcore.connection.meshLinkFactory
import one.meshcore.di.AppLoggers
import one.meshcore.model.ContactType
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.Uuid
import one.meshcore.onboarding.OnboardingStateStore
import one.meshcore.pathedit.PathManagementViewModel
import one.meshcore.pathedit.RecentHopsStore
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.remotenode.InMemoryNodePasswordStore
import one.meshcore.rust.TestRustRuntime
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.testing.testContactDto
import one.meshcore.ui.AppRootViewModel
import one.meshcore.ui.AppShell
import one.meshcore.uitesting.InertBleScanController
import one.meshcore.uitesting.InertConnectionActions
import one.meshcore.uitesting.di.TestMetroHost
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class StateRestorationHostTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val testDispatcher = StandardTestDispatcher()

    @Test
    fun navDisplaySaveableStateAndBackStackSurviveStateRestorationTester() {
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000011")
        val handle = SavedStateHandle()
        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var activeCoordinator = NavigationCoordinator(firstScope)
        val restorationTester = StateRestorationTester(composeRule)

        restorationTester.setContent {
            TestMetroHost {
                AppShell(
                    coordinator = activeCoordinator,
                    chatsContent = {
                        var rootCounter by rememberSaveable { mutableIntStateOf(7) }
                        Text("chats-root-$rootCounter")
                    },
                    chatDetailContent = { route ->
                        var detailDraft by rememberSaveable(route.conversationId) {
                            mutableStateOf("draft-${route.conversationId}")
                        }
                        Column {
                            Text("detail-${route.conversationId}")
                            Text(detailDraft)
                        }
                    },
                )
            }
        }

        val firstVm = AppRootViewModel(
            savedStateHandle = handle,
            coordinator = activeCoordinator,
            onboarding = OnboardingStateStore(InMemoryPreferencesStore()),
            preferences = InMemoryPreferencesStore(),
            bleScan = InertBleScanController(),
            actions = InertConnectionActions(),
            initialOnboardingComplete = true,
        )
        val aliceId = Uuid.normalized("B0000000-0000-0000-0000-0000000000A1")
        val aliceRoute = ChatRoute.Direct(ContactRef.ById(aliceId))
        runBlocking {
            firstVm.coordinator.restoreNavigationState(radioId, isConnected = true)
        }
        firstVm.coordinator.push(AppTab.CHATS, NavKey.ChatDetail(aliceRoute))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("detail-${aliceRoute.conversationId}").assertIsDisplayed()
        composeRule.onNodeWithText("draft-${aliceRoute.conversationId}").assertIsDisplayed()

        firstScope.cancel()
        val restoredScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            activeCoordinator = NavigationCoordinator(restoredScope)
            val restoredVm = AppRootViewModel(
                savedStateHandle = handle,
                coordinator = activeCoordinator,
                onboarding = OnboardingStateStore(InMemoryPreferencesStore()),
                preferences = InMemoryPreferencesStore(),
                bleScan = InertBleScanController(),
                actions = InertConnectionActions(),
                initialOnboardingComplete = true,
            )
            runBlocking {
                restoredVm.coordinator.restoreNavigationState(radioId, isConnected = false)
            }

            restorationTester.emulateSavedInstanceStateRestore()
            composeRule.waitForIdle()

            assertEquals(AppTab.CHATS, restoredVm.coordinator.selectedTab.value)
            assertEquals(
                aliceRoute,
                restoredVm.coordinator.backStackOf(AppTab.CHATS)
                    .filterIsInstance<NavKey.ChatDetail>()
                    .lastOrNull()
                    ?.route,
            )
            composeRule.onNodeWithText("detail-${aliceRoute.conversationId}").assertIsDisplayed()
            composeRule.onNodeWithText("draft-${aliceRoute.conversationId}").assertIsDisplayed()
        } finally {
            restoredScope.cancel()
        }
    }

    @Test
    fun toolSheetWatchlistAndSupportDestinationsSurviveSavedStateRestoration() {
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000012")
        val handle = SavedStateHandle()
        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var activeCoordinator = NavigationCoordinator(firstScope)
        val restorationTester = StateRestorationTester(composeRule)

        restorationTester.setContent {
            TestMetroHost {
                AppShell(
                    coordinator = activeCoordinator,
                    toolDetailContent = { tool -> Text("tool-${tool.name}") },
                )
            }
        }

        val firstVm = AppRootViewModel(
            savedStateHandle = handle,
            coordinator = activeCoordinator,
            onboarding = OnboardingStateStore(InMemoryPreferencesStore()),
            preferences = InMemoryPreferencesStore(),
            bleScan = InertBleScanController(),
            actions = InertConnectionActions(),
            initialOnboardingComplete = true,
        )
        runBlocking {
            firstVm.coordinator.restoreNavigationState(radioId, isConnected = false)
        }
        firstVm.coordinator.navigateToWatchlist()
        firstVm.coordinator.selectTab(AppTab.SETTINGS)
        firstVm.coordinator.selectSetting(SettingsDestination.App.Support, isDeviceConnected = false)
        firstVm.coordinator.selectTab(AppTab.TOOLS)
        firstVm.coordinator.selectTool(ToolSelection.LINE_OF_SIGHT)
        composeRule.waitForIdle()
        assertFalse(firstVm.coordinator.tabBarVisible.value)

        firstScope.cancel()
        val restoredScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            activeCoordinator = NavigationCoordinator(restoredScope)
            val restoredVm = AppRootViewModel(
                savedStateHandle = handle,
                coordinator = activeCoordinator,
                onboarding = OnboardingStateStore(InMemoryPreferencesStore()),
                preferences = InMemoryPreferencesStore(),
                bleScan = InertBleScanController(),
                actions = InertConnectionActions(),
                initialOnboardingComplete = true,
            )
            runBlocking {
                restoredVm.coordinator.restoreNavigationState(radioId, isConnected = false)
            }

            restorationTester.emulateSavedInstanceStateRestore()
            composeRule.waitForIdle()

            assertEquals(AppTab.TOOLS, restoredVm.coordinator.selectedTab.value)
            assertFalse(restoredVm.coordinator.tabBarVisible.value)
            assertEquals(
                listOf(NavKey.ToolDetail(ToolSelection.LINE_OF_SIGHT)),
                restoredVm.coordinator.backStackOf(AppTab.TOOLS),
            )
            assertEquals(listOf(NavKey.Watchlist), restoredVm.coordinator.backStackOf(AppTab.NODES))
            assertEquals(
                listOf(NavKey.SettingDetail(SettingsDestination.App.Support)),
                restoredVm.coordinator.backStackOf(AppTab.SETTINGS),
            )
            composeRule.onNodeWithText("tool-LINE_OF_SIGHT").assertIsDisplayed()
        } finally {
            restoredScope.cancel()
        }
    }

    @Test
    fun overlayViewModelsRetainChildModelsAcrossRecreatedOwnersWithoutLeakingActivity() {
        Dispatchers.setMain(testDispatcher)
        try {
            runTest(testDispatcher) {
                val appContext = ApplicationProvider.getApplicationContext<Context>()
                val scope = CoroutineScope(SupervisorJob() + testDispatcher)
                val runtime = TestRustRuntime("state-restoration-host-")
                val store = ViewModelStore()
                try {
                    val owner = object : ViewModelStoreOwner {
                        override val viewModelStore: ViewModelStore = store
                    }
                    val prefs = InMemoryPreferencesStore()
                    val activeSession = MutableActiveSessionProvider()
                    val activeDeviceSettings = one.meshcore.settings.ActiveDeviceSettings(
                        scope = scope,
                        deviceStore = runtime.deviceStore,
                        activeSession = activeSession,
                        preferences = prefs,
                    )
                    val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000022")
                    val tracker = ActivePartitionTracker(
                        rustHostProvider = runtime.hostProvider,
                        scope = scope,
                        preferences = prefs,
                        liveRadioId = { radioId },
                    )
                    val contactStore = runtime.contactStore
                    val discoveredNodes = runtime.discoveredNodeStore
                    val appLoggers = AppLoggers(scope)
                    val contact = testContactDto(
                        id = Uuid.normalized("B0000000-0000-0000-0000-000000000033"),
                        radioID = radioId,
                        publicKey = ByteArray(32) { 0x22 },
                        name = "Alpine Repeater",
                        typeRawValue = ContactType.REPEATER.raw,
                    )
                    val radioTransport = AndroidRadioTransport(
                        scope = scope,
                        links = meshLinkFactory(ble = { _ -> error("unused") }),
                        nowEpochSeconds = { 2_000.0 },
                        rustHostProvider = runtime.hostProvider,
                        rustBridgeProvider = runtime.bridgeProvider,
                    )
                    val appSessionCoordinator = AppSessionCoordinator(
                        radioTransport = radioTransport,
                        intentStore = ConnectionIntentStore(prefs),
                        prefs = prefs,
                        scope = scope,
                        connectionUi = ConnectionUiState(scope),
                        navigation = NavigationCoordinator(scope),
                        deviceStore = runtime.deviceStore,
                        contactStore = runtime.contactStore,
                    )
                    val factory = object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>): T = when (modelClass) {
                            PathManagementViewModel::class.java -> PathManagementViewModel(
                                contactId = contact.id.value,
                                appContext = appContext,
                                activeSession = activeSession,
                                activePartition = tracker,
                                contactStore = contactStore,
                                activeDeviceSettings = activeDeviceSettings,
                                discoveredNodeStore = discoveredNodes,
                                recentHopsStore = RecentHopsStore(prefs),
                                appLoggers = appLoggers,
                            ) as T
                            AppRootViewModel::class.java -> AppRootViewModel(
                                appContext = appContext,
                                coordinator = NavigationCoordinator(scope),
                                onboarding = one.meshcore.onboarding.OnboardingStateStore(prefs),
                                preferences = prefs,
                                bleScan = InertBleScanController(),
                                actions = appSessionCoordinator,
                                activeSession = activeSession,
                                activePartition = tracker,
                                contactStore = contactStore,
                                nodePasswordStore = InMemoryNodePasswordStore(),
                                discoveredNodeStore = discoveredNodes,
                                locationService = null,
                                activeDeviceSettings = activeDeviceSettings,
                            ) as T
                            else -> error("Unexpected ViewModel class: ${modelClass.name}")
                        }
                    }

                    val pathBefore = ViewModelProvider(owner, factory)[PathManagementViewModel::class.java]
                    val rootBefore = ViewModelProvider(owner, factory)[AppRootViewModel::class.java]
                    val authModelBefore = rootBefore.authViewModelFor(contact, RemoteNodeRole.REPEATER)
                    authModelBefore.authenticate {}
                    advanceUntilIdle()

                    val recreatedOwner = object : ViewModelStoreOwner {
                        override val viewModelStore: ViewModelStore = store
                    }
                    val pathAfter = ViewModelProvider(recreatedOwner, factory)[PathManagementViewModel::class.java]
                    val rootAfter = ViewModelProvider(recreatedOwner, factory)[AppRootViewModel::class.java]

                    assertSame(pathBefore, pathAfter)
                    assertSame(rootBefore, rootAfter)
                    assertSame(authModelBefore, rootAfter.authViewModelFor(contact, RemoteNodeRole.REPEATER))
                } finally {
                    store.clear()
                    scope.cancel()
                    advanceUntilIdle()
                    runtime.close()
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun chatsTabRootKeyCanBeSaved() {
        val coordinator = NavigationCoordinator(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val error = runCatching {
            activity.runOnUiThread {
                activity.setContent {
                    AppShell(
                        coordinator = coordinator,
                        chatsContent = { Text("Chats") },
                    )
                }
            }
        }.exceptionOrNull()
        val message = error?.message.orEmpty()
        assertTrue(
            error == null,
            "tab root key saveable=false message=$message",
        )
    }

    @Test
    fun navigationStateSurvivesProcessDeathWhileOmittingEphemeralSecretModals() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(testDispatcher)
        try {
            val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
            val handle = SavedStateHandle()
            val firstCoordScope = CoroutineScope(SupervisorJob() + testDispatcher)
            val firstCoordinator = NavigationCoordinator(firstCoordScope)
            val firstVm = savedStateAppRootViewModel(handle, firstCoordinator)
            firstCoordinator.restoreNavigationState(radioId, isConnected = true)
            advanceUntilIdle()

            val channelId = Uuid.normalized("C0000000-0000-0000-0000-000000000004")
            val channelRoute = ChatRoute.Channel(ChannelRef.ById(channelId))
            firstCoordinator.push(AppTab.CHATS, NavKey.ChatDetail(channelRoute))
            firstCoordinator.navigateToSettings(SettingsDestination.Preferences.Appearance)
            firstCoordinator.pushModal(ShellSheetRoute.JoinHashtagFromMessage("ops"))
            firstCoordinator.stageChannelLink(
                MeshCoreDeepLink.Channel(name = "#secret", secret = ByteArray(16) { 0x42 }),
            )
            firstCoordinator.stageSharedText("unbounded clipboard payload")
            firstCoordinator.selectTab(AppTab.TOOLS)
            firstCoordinator.pushModal(ShellOverlayRoute.AddContact)
            firstCoordinator.pushModal(ShellOverlayRoute.RoomAuth("room-1"))
            advanceUntilIdle()
            firstCoordScope.cancel()
            assertEquals(AppTab.TOOLS, firstVm.coordinator.selectedTab.value)
            val connectedHandle = SavedStateHandle(handle.keys().associateWith { handle.get<Any?>(it) })

            val restoredCoordScope = CoroutineScope(SupervisorJob() + testDispatcher)
            val restoredCoordinator = NavigationCoordinator(restoredCoordScope)
            val restoredVm = savedStateAppRootViewModel(handle, restoredCoordinator)
            restoredCoordinator.restoreNavigationState(radioId, isConnected = false)
            advanceUntilIdle()

            assertEquals(AppTab.TOOLS, restoredVm.coordinator.selectedTab.value)
            assertEquals(
                channelRoute,
                restoredCoordinator.backStackOf(AppTab.CHATS)
                    .filterIsInstance<NavKey.ChatDetail>()
                    .lastOrNull()
                    ?.route,
            )
            assertEquals(
                SettingsDestination.Preferences.Appearance,
                restoredCoordinator.selectedSetting.value,
            )
            val restoredModals = restoredCoordinator.modalStack.value
            assertFalse(restoredModals.contains(ShellSheetRoute.JoinHashtagFromMessage("ops")))
            assertFalse(restoredModals.any { it is ShellSheetRoute.JoinChannelLink })
            assertFalse(restoredModals.any { it is ShellSheetRoute.ShareTextPicker })
            assertTrue(restoredModals.contains(ShellOverlayRoute.AddContact))
            assertFalse(restoredModals.contains(ShellOverlayRoute.RoomAuth("room-1")))
            restoredCoordScope.cancel()

            val connectedCoordScope = CoroutineScope(SupervisorJob() + testDispatcher)
            val connectedCoordinator = NavigationCoordinator(connectedCoordScope)
            savedStateAppRootViewModel(connectedHandle, connectedCoordinator)
            connectedCoordinator.restoreNavigationState(radioId, isConnected = true)
            advanceUntilIdle()
            val connectedModals = connectedCoordinator.modalStack.value
            assertTrue(connectedModals.contains(ShellSheetRoute.JoinHashtagFromMessage("ops")))
            assertFalse(connectedModals.any { it is ShellSheetRoute.JoinChannelLink })
            assertFalse(connectedModals.any { it is ShellSheetRoute.ShareTextPicker })
            assertTrue(connectedModals.contains(ShellOverlayRoute.AddContact))
            assertTrue(connectedModals.contains(ShellOverlayRoute.RoomAuth("room-1")))
            connectedCoordScope.cancel()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun savedStateAppRootViewModel(savedStateHandle: SavedStateHandle, coordinator: NavigationCoordinator) =
        AppRootViewModel(
            savedStateHandle = savedStateHandle,
            coordinator = coordinator,
            onboarding = OnboardingStateStore(InMemoryPreferencesStore()),
            preferences = InMemoryPreferencesStore(),
            bleScan = InertBleScanController(),
            actions = InertConnectionActions(),
            initialOnboardingComplete = true,
        )
}
