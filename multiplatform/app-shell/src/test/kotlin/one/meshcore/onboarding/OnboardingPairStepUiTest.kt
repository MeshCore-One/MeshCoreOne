package one.meshcore.onboarding

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import one.meshcore.connection.CompanionAssociateResult
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.ConnectionActions
import one.meshcore.connection.PairingTarget
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.StatusPillState
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.ui.ActivityUiHost
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.LocalReduceMotion
import one.meshcore.ui.OnboardingPermission
import one.meshcore.ui.PermissionController
import one.meshcore.ui.PermissionUiState
import one.meshcore.uitesting.InertBleScanController
import one.meshcore.uitesting.InertConnectionActions
import one.meshcore.uitesting.TestLifecycleOwner
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class OnboardingPairStepUiTest {
    @Test
    fun tappingAddDeviceShowsConnectingAndCancelUntilChooserDismisses() = runComposeUiTest {
        val associateStarted = CompletableDeferred<Unit>()
        val associateResult = CompletableDeferred<CompanionAssociateResult>()
        val companion = FakeCompanionDeviceRegistry {
            associateStarted.complete(Unit)
            associateResult.await()
        }
        val vm = viewModel(companion = companion)
        setContent { PairStepHost(vm) }

        onNodeWithText(ADD_DEVICE).assertIsDisplayed().assertIsEnabled().performClick()
        waitUntil { associateStarted.isCompleted }

        onNodeWithText(CONNECTING).assertIsDisplayed().assertIsNotEnabled()
        onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate), useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText(CANCEL).assertIsDisplayed()
        onNodeWithText(CONNECT_VIA_WIFI).assertDoesNotExist()

        associateResult.complete(CompanionAssociateResult.Cancelled)
        waitUntilNoIndeterminateProgress()

        onNodeWithText(ADD_DEVICE).assertIsDisplayed().assertIsEnabled()
        onNodeWithText(CONNECT_VIA_WIFI).assertIsDisplayed()
    }

    @Test
    fun selectingDeviceHandsOffIntoConnectWithoutFlashingAddDevice() = runComposeUiTest {
        val associateResult = CompletableDeferred<CompanionAssociateResult>()
        val connectStarted = CompletableDeferred<Unit>()
        val connectRelease = CompletableDeferred<Unit>()
        val actions = object : ConnectionActions by InertConnectionActions() {
            var disconnectCalls = 0
            override suspend fun connect(target: PairingTarget) {
                connectStarted.complete(Unit)
                connectRelease.await()
                error("abort connect after assertion")
            }

            override suspend fun disconnect() {
                disconnectCalls += 1
            }
        }
        val vm = viewModel(
            actions = actions,
            companion = FakeCompanionDeviceRegistry { associateResult.await() },
        )
        setContent { PairStepHost(vm) }

        onNodeWithText(ADD_DEVICE).performClick()
        onNodeWithText(CONNECTING).assertIsDisplayed().assertIsNotEnabled()

        associateResult.complete(
            CompanionAssociateResult.Associated(CompanionAssociation("AA:BB:CC:DD:EE:FF", "Radio")),
        )
        waitUntil(timeoutMillis = 5_000) { connectStarted.isCompleted }

        onNodeWithText(CONNECTING).assertIsDisplayed().assertIsNotEnabled()
        onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate), useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText(CANCEL).assertIsDisplayed()
        onNodeWithText(ADD_DEVICE).assertDoesNotExist()
        assertEquals(0, actions.disconnectCalls)

        connectRelease.complete(Unit)
        waitUntilNoIndeterminateProgress()
        onNodeWithText(ADD_DEVICE).assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun externalConnectingStateDisablesButtonWithConnectingAndCancel() = runComposeUiTest {
        val connectionState = MutableStateFlow<RadioConnectionState>(
            RadioConnectionState.Connecting(handle = "AA:BB:CC:DD:EE:FF"),
        )
        val vm = viewModel(connectionState = connectionState)
        setContent { PairStepHost(vm) }

        onNodeWithText(CONNECTING).assertIsDisplayed().assertIsNotEnabled()
        onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate), useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText(CANCEL).assertIsDisplayed()

        connectionState.value = RadioConnectionState.Disconnected.Idle
        waitUntilNoIndeterminateProgress()
        onNodeWithText(ADD_DEVICE).assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun pairingShowsConnectingEvenWhileStatusPillReportsWaitingToReconnect() = runComposeUiTest {
        val associateStarted = CompletableDeferred<Unit>()
        val associateResult = CompletableDeferred<CompanionAssociateResult>()
        val statusPill = MutableStateFlow<StatusPillState>(StatusPillState.WaitingToReconnect)
        val vm = viewModel(
            statusPill = statusPill,
            companion = FakeCompanionDeviceRegistry {
                associateStarted.complete(Unit)
                associateResult.await()
            },
        )
        setContent { PairStepHost(vm) }

        onNodeWithText(ADD_DEVICE).performClick()
        waitUntil { associateStarted.isCompleted }

        onNodeWithText(CONNECTING).assertIsDisplayed().assertIsNotEnabled()
        onNodeWithText(WAITING_TO_RECONNECT).assertDoesNotExist()
        associateResult.complete(CompanionAssociateResult.Cancelled)
        waitUntilNoIndeterminateProgress()
    }

    @Test
    fun freshPairTurningReadyBeforeConnectReturnsKeepsBusyReadyWithoutAlreadyPaired() = runComposeUiTest {
        val associateResult = CompletableDeferred<CompanionAssociateResult>()
        val connectStarted = CompletableDeferred<Unit>()
        val connectRelease = CompletableDeferred<Unit>()
        val onboarding = OnboardingStateStore(InMemoryPreferencesStore()).apply {
            seedResume(listOf(OnboardingStep.PERMISSIONS, OnboardingStep.PAIR))
        }
        val connectionState = MutableStateFlow<RadioConnectionState>(RadioConnectionState.Disconnected.Idle)
        val statusPill = MutableStateFlow<StatusPillState>(StatusPillState.Hidden)
        val actions = object : ConnectionActions by InertConnectionActions() {
            override suspend fun connect(target: PairingTarget) {
                connectStarted.complete(Unit)
                connectRelease.await()
            }
        }
        val vm = viewModel(
            onboarding = onboarding,
            actions = actions,
            connectionState = connectionState,
            statusPill = statusPill,
            companion = FakeCompanionDeviceRegistry { associateResult.await() },
        )
        setContent { PairStepHost(vm) }

        onNodeWithText(ADD_DEVICE).performClick()
        associateResult.complete(
            CompanionAssociateResult.Associated(CompanionAssociation("AA:BB:CC:DD:EE:FF", "Radio")),
        )
        waitUntil(timeoutMillis = 5_000) { connectStarted.isCompleted }

        connectionState.value = RadioConnectionState.Ready(handle = "AA:BB:CC:DD:EE:FF")
        statusPill.value = StatusPillState.Hidden
        waitForIdle()

        onNodeWithText(ALREADY_PAIRED).assertDoesNotExist()
        onNodeWithText(READY).assertIsDisplayed().assertIsNotEnabled()
        onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate), useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText(CANCEL).assertDoesNotExist()
        onNodeWithText(CONNECTING).assertDoesNotExist()

        connectRelease.complete(Unit)
        waitUntil { vm.onboarding.currentStep == OnboardingStep.REGION }
    }

    @Test
    fun externalPairCompletionShowsContinueWithoutAlreadyPaired() = runComposeUiTest {
        val connectionState = MutableStateFlow<RadioConnectionState>(RadioConnectionState.Disconnected.Idle)
        val vm = viewModel(connectionState = connectionState)
        setContent { PairStepHost(vm) }

        connectionState.value = RadioConnectionState.Connecting(handle = "AA:BB:CC:DD:EE:FF")
        waitForIdle()
        connectionState.value = RadioConnectionState.Ready(handle = "AA:BB:CC:DD:EE:FF")
        waitForIdle()

        onNodeWithText(ALREADY_PAIRED).assertDoesNotExist()
        onNodeWithText(PAIR_YOUR_DEVICE).assertIsDisplayed()
        onNodeWithText(CONTINUE).assertIsDisplayed()
        onNodeWithText(ADD_DEVICE).assertDoesNotExist()
    }

    @Test
    fun enteringPairStepAlreadyReadyShowsAlreadyPairedMessage() = runComposeUiTest {
        val connectionState = MutableStateFlow<RadioConnectionState>(
            RadioConnectionState.Ready(handle = "AA:BB:CC:DD:EE:FF"),
        )
        val vm = viewModel(connectionState = connectionState)
        setContent { PairStepHost(vm) }

        onNodeWithText(ALREADY_PAIRED).assertIsDisplayed()
        onNodeWithText(CONTINUE).assertIsDisplayed()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.waitUntilNoIndeterminateProgress() {
        waitUntil {
            onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate), useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isEmpty()
        }
    }

    private fun viewModel(
        onboarding: OnboardingStateStore = OnboardingStateStore(InMemoryPreferencesStore()),
        actions: ConnectionActions = InertConnectionActions(),
        connectionState: MutableStateFlow<RadioConnectionState> =
            MutableStateFlow(RadioConnectionState.Disconnected.Idle),
        statusPill: MutableStateFlow<StatusPillState> = MutableStateFlow(StatusPillState.Hidden),
        companion: CompanionDeviceRegistry? = null,
    ): OnboardingViewModel = OnboardingViewModel(
        onboarding = onboarding,
        bleScan = InertBleScanController(),
        actions = actions,
        connectionState = connectionState,
        statusPill = statusPill,
        companionDevices = companion,
    )

    private companion object {
        const val ADD_DEVICE = "Add Device"
        const val CONNECTING = "Connecting"
        const val CONNECT_VIA_WIFI = "Connect via WiFi"
        const val CANCEL = "Cancel"
        const val WAITING_TO_RECONNECT = "Waiting to Reconnect"
        const val ALREADY_PAIRED = "Your device is already paired"
        const val PAIR_YOUR_DEVICE = "Pair your device"
        const val READY = "Ready"
        const val CONTINUE = "Continue"
    }
}

@Composable
private fun PairStepHost(viewModel: OnboardingViewModel) {
    val lifecycleOwner = remember { TestLifecycleOwner() }
    val permissions = remember {
        object : PermissionController {
            override val state = MutableStateFlow(
                PermissionUiState(
                    granted = setOf(OnboardingPermission.BLUETOOTH),
                    determined = setOf(OnboardingPermission.BLUETOOTH),
                ),
            )

            override fun request(permission: OnboardingPermission) = Unit

            override fun refresh() = Unit
        }
    }
    val uiBridge = remember(permissions) {
        object : ActivityUiHost {
            override val permissions: PermissionController = permissions
        }
    }
    CompositionLocalProvider(
        LocalLifecycleOwner provides lifecycleOwner,
        LocalActivityUiHost provides uiBridge,
        LocalReduceMotion provides true,
    ) {
        MaterialTheme {
            PairStep(viewModel)
        }
    }
}

private class FakeCompanionDeviceRegistry(private val onAssociate: suspend () -> CompanionAssociateResult) :
    CompanionDeviceRegistry {
    override val isAvailable: Boolean = true

    override fun associations(): List<CompanionAssociation> = emptyList()

    override suspend fun associate(): CompanionAssociateResult = onAssociate()

    override fun disassociate(handle: String) = Unit
}
