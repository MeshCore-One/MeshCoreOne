package one.meshcore.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import one.meshcore.connection.BleMac
import one.meshcore.connection.ConnectionAlert
import one.meshcore.connection.PairingFailureKind
import one.meshcore.connection.PairingTarget
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.ui.ActivityUiHost
import one.meshcore.ui.AppRoot
import one.meshcore.ui.AppRootViewModel
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.OnboardingPermission
import one.meshcore.ui.PermissionController
import one.meshcore.ui.PermissionUiState
import one.meshcore.uitesting.InertBleScanController
import one.meshcore.uitesting.InertConnectionActions
import one.meshcore.uitesting.di.TestMetroHost
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class OnboardingAppRootInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var prefs: InMemoryPreferencesStore
    private lateinit var alert: MutableStateFlow<ConnectionAlert?>

    @Before
    fun setUp() {
        prefs = InMemoryPreferencesStore()
        alert = MutableStateFlow(null)
        compose.mainClock.autoAdvance = false
    }

    @After
    fun tearDown() {
        compose.mainClock.autoAdvance = true
        scope.cancel()
    }

    @Test
    fun welcomeBackAndADeniedPermissionStayOutOfTheShell() {
        val onboarding = OnboardingStateStore(prefs)
        show(onboarding)
        compose.onNodeWithText(GET_STARTED).assertExists()
        compose.onNodeWithText(CHATS).assertDoesNotExist()

        clickText(GET_STARTED)
        assertDeniedPermissionCards()
        clickText(CONTINUE)
        compose.onNodeWithText(PAIR_TITLE).assertExists()
        clickBack()
        assertDeniedPermissionCards()
        clickBack()
        compose.onNodeWithText(GET_STARTED).assertExists()

        compose.runOnIdle {
            assertFalse(onboarding.completed.value)
            assertNull(onboarding.currentStep)
        }
        assertOnboardingUnfinished()
    }

    @Test
    fun aPairingFailureShowsWhileTheShellIsHidden() {
        val onboarding = OnboardingStateStore(prefs)
        onboarding.seedResume(listOf(OnboardingStep.PERMISSIONS, OnboardingStep.PAIR))
        alert.value = ConnectionAlert.Pairing(
            PairingTarget.Ble(BleMac.parse(FAILED_PAIR_HANDLE)),
            PairingFailureKind.PIN_REJECTED,
        )
        show(onboarding)
        compose.onNodeWithText(PAIR_FAILED).assertExists()
        compose.onNodeWithText(PAIR_TITLE).assertExists()
        compose.onNodeWithText(CHATS).assertDoesNotExist()
        compose.runOnIdle { assertFalse(onboarding.completed.value) }
        assertOnboardingUnfinished()
    }

    @Test
    fun aNewViewModelOnTheSameStoreStaysAtWelcome() {
        val first = OnboardingStateStore(prefs)
        val shown = mutableStateOf(first)
        compose.setContent { OnboardingAppRootHost(shown.value) }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText(GET_STARTED).assertExists()
        val restarted = OnboardingStateStore(prefs)
        compose.runOnIdle { shown.value = restarted }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText(GET_STARTED).assertExists()
        compose.onNodeWithText(CHATS).assertDoesNotExist()
        compose.runOnIdle {
            assertFalse(first.completed.value)
            assertFalse(restarted.completed.value)
            assertNull(restarted.currentStep)
        }
        assertOnboardingUnfinished()
    }

    private fun show(onboarding: OnboardingStateStore) {
        compose.setContent { OnboardingAppRootHost(onboarding) }
        compose.mainClock.advanceTimeByFrame()
    }

    @Composable
    private fun OnboardingAppRootHost(onboarding: OnboardingStateStore) {
        val storeOwner = remember(onboarding) {
            object : ViewModelStoreOwner {
                override val viewModelStore = ViewModelStore()
            }
        }
        DisposableEffect(storeOwner) {
            onDispose { storeOwner.viewModelStore.clear() }
        }
        val uiBridge = remember {
            object : ActivityUiHost {
                override val permissions: PermissionController = deniedPermissions()
            }
        }
        CompositionLocalProvider(
            LocalViewModelStoreOwner provides storeOwner,
            LocalActivityUiHost provides uiBridge,
        ) {
            TestMetroHost(
                uiBridge = uiBridge,
                assistedFactories = mapOf(
                    AppRootViewModel::class to {
                        object : ViewModelAssistedFactory {
                            override fun create(extras: CreationExtras): AppRootViewModel = AppRootViewModel(
                                coordinator = NavigationCoordinator(scope),
                                onboarding = onboarding,
                                preferences = InMemoryPreferencesStore(),
                                savedStateHandle = SavedStateHandle(),
                                bleScan = InertBleScanController(),
                                actions = InertConnectionActions(),
                                initialOnboardingComplete = false,
                                connectionAlert = alert,
                            )
                        }
                    },
                    OnboardingViewModel::class to {
                        object : ViewModelAssistedFactory {
                            override fun create(extras: CreationExtras): OnboardingViewModel = OnboardingViewModel(
                                onboarding = onboarding,
                                bleScan = InertBleScanController(),
                                actions = InertConnectionActions(),
                                savedStateHandle = SavedStateHandle(),
                                connectionAlert = alert,
                            )
                        }
                    },
                ),
            ) {
                AppRoot(initialOnboardingComplete = false)
            }
        }
    }

    private fun clickText(label: String) {
        compose.onNodeWithText(label).performClick()
        compose.mainClock.advanceTimeBy(STEP_TRANSITION_MILLIS)
    }

    private fun clickBack() {
        compose.onNodeWithContentDescription(BACK).performClick()
        compose.mainClock.advanceTimeBy(STEP_TRANSITION_MILLIS)
    }

    private fun assertDeniedPermissionCards() =
        compose.onAllNodesWithText(OPEN_SETTINGS).assertCountEquals(DENIED_PERMISSION_COUNT)

    private fun assertOnboardingUnfinished() {
        runBlocking {
            assertNull(prefs.getBoolean(PersistenceKeys.HAS_COMPLETED_ONBOARDING))
        }
    }

    private fun deniedPermissions(): PermissionController = DenyingPermissionController(
        PermissionUiState(
            granted = emptySet(),
            determined = setOf(
                OnboardingPermission.NOTIFICATIONS,
                OnboardingPermission.LOCATION,
                OnboardingPermission.BLUETOOTH,
            ),
        ),
    )

    private class DenyingPermissionController(initial: PermissionUiState) : PermissionController {
        private val current = MutableStateFlow(initial)
        override val state: StateFlow<PermissionUiState> = current

        override fun request(permission: OnboardingPermission) {
            current.value = current.value.copy(determined = current.value.determined + permission)
        }

        override fun refresh() = Unit
    }

    private companion object {
        const val GET_STARTED = "Get Started"
        const val CONTINUE = "Continue"
        const val OPEN_SETTINGS = "Settings"
        const val BACK = "Back"
        const val PAIR_TITLE = "Pair your device"
        const val PAIR_FAILED = "Couldn't Pair"
        const val CHATS = "Chats"
        const val FAILED_PAIR_HANDLE = "AA:BB:CC:DD:EE:01"
        const val DENIED_PERMISSION_COUNT = 3
        const val STEP_TRANSITION_MILLIS = 400L
    }
}
