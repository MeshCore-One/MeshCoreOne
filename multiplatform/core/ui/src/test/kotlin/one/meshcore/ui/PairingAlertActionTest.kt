package one.meshcore.ui

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import one.meshcore.connection.BleMac
import one.meshcore.connection.ConnectionActions
import one.meshcore.connection.ConnectionAlert
import one.meshcore.connection.PairingFailureKind
import one.meshcore.connection.PairingTarget
import one.meshcore.core.resources.R
import one.meshcore.navigation.SendAdvertShortcutOutcome
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@OptIn(ExperimentalTestApi::class)
class PairingAlertActionTest {
    @Test
    fun removeAndTryAgainRunsSingleFlightThenOpensPicker() = runComposeUiTest {
        val gate = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val actions = object : ConnectionActions {
            override suspend fun connect(target: PairingTarget) = Unit

            override suspend fun connectViaWiFi(host: String, port: Int) = Unit

            override suspend fun connectSimulator() = Unit

            override suspend fun disconnect() = Unit

            override suspend fun sendAdvert(flood: Boolean) = SendAdvertShortcutOutcome.Sent

            override fun dismissAlert() = Unit

            override suspend fun removePairingForRetry(target: PairingTarget) {
                events += "remove:$target"
                gate.await()
            }

            override fun requestConnectPicker() {
                events += "picker"
            }
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val removeLabel = context.getString(R.string.localizable_alert_connection_failed_remove_and_retry)

        val target = PairingTarget.Ble(BleMac.parse("aa:bb:cc:dd:ee:ff"))
        setContent {
            MaterialTheme {
                ConnectionAlertContent(
                    alert = ConnectionAlert.Pairing(target, PairingFailureKind.AUTHENTICATION),
                    actions = actions,
                    onDismiss = { events += "dismiss" },
                )
            }
        }

        onNodeWithText(removeLabel).performClick()
        waitForIdle()
        onNodeWithText(removeLabel).performClick()
        assertEquals(listOf("remove:$target"), events)

        gate.complete(Unit)
        waitForIdle()
        assertEquals(listOf("remove:$target", "picker", "dismiss"), events)
    }

    @Test
    fun tryAgainDismissesBeforeLaunchingConnection() = runComposeUiTest {
        val events = mutableListOf<String>()
        val actions = object : ConnectionActions {
            override suspend fun connect(target: PairingTarget) {
                events += "connect:$target"
            }

            override suspend fun connectViaWiFi(host: String, port: Int) = Unit

            override suspend fun connectSimulator() = Unit

            override suspend fun disconnect() = Unit

            override suspend fun sendAdvert(flood: Boolean) = SendAdvertShortcutOutcome.Sent

            override fun dismissAlert() = Unit

            override fun launchConnection(work: suspend () -> Unit) {
                events += "launch"
            }
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tryAgainLabel = context.getString(R.string.localizable_common_try_again)

        setContent {
            MaterialTheme {
                ConnectionAlertContent(
                    alert = ConnectionAlert.Pairing(
                        PairingTarget.Ble(BleMac.parse("AA:BB:CC:DD:EE:FF")),
                        PairingFailureKind.TRANSIENT,
                    ),
                    actions = actions,
                    onDismiss = { events += "dismiss" },
                )
            }
        }

        onNodeWithText(tryAgainLabel).performClick()
        waitForIdle()
        assertEquals(listOf("dismiss", "launch"), events)
    }
}
