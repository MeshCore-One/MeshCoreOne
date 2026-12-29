package one.meshcore.ui

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.model.Uuid
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.ChannelRef
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.MeshCoreDeepLink
import one.meshcore.navigation.NavKey
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.SettingsDestination
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.navigation.ShellSheetRoute
import one.meshcore.navigation.backStackOf
import one.meshcore.navigation.navigateToSettings
import one.meshcore.navigation.push
import one.meshcore.navigation.pushModal
import one.meshcore.navigation.restoreNavigationState
import one.meshcore.navigation.selectTab
import one.meshcore.navigation.stageChannelLink
import one.meshcore.navigation.stageSharedText
import one.meshcore.onboarding.OnboardingStateStore
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.uitesting.InertBleScanController
import one.meshcore.uitesting.InertConnectionActions
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AppRootViewModelSavedStateTest {
    private val testDispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun navigationStateSurvivesProcessDeathWhileOmittingEphemeralSecretModals() = runTest(testDispatcher) {
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
        val handle = SavedStateHandle()
        val firstCoordScope = CoroutineScope(SupervisorJob() + testDispatcher)
        val firstCoordinator = NavigationCoordinator(firstCoordScope)
        val firstVm = appRootViewModel(handle, firstCoordinator)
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
        val restoredVm = appRootViewModel(handle, restoredCoordinator)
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
        appRootViewModel(connectedHandle, connectedCoordinator)
        connectedCoordinator.restoreNavigationState(radioId, isConnected = true)
        advanceUntilIdle()
        val connectedModals = connectedCoordinator.modalStack.value
        assertTrue(connectedModals.contains(ShellSheetRoute.JoinHashtagFromMessage("ops")))
        assertFalse(connectedModals.any { it is ShellSheetRoute.JoinChannelLink })
        assertFalse(connectedModals.any { it is ShellSheetRoute.ShareTextPicker })
        assertTrue(connectedModals.contains(ShellOverlayRoute.AddContact))
        assertTrue(connectedModals.contains(ShellOverlayRoute.RoomAuth("room-1")))
        connectedCoordScope.cancel()
    }

    private fun appRootViewModel(savedStateHandle: SavedStateHandle, coordinator: NavigationCoordinator) =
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
