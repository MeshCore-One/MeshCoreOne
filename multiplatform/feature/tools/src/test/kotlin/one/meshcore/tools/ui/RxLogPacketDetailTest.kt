package one.meshcore.tools.ui

import android.content.ClipboardManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import one.meshcore.chat.ui.TimestampFormatting
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.model.ContactType
import one.meshcore.model.RouteType
import one.meshcore.model.Uuid
import one.meshcore.testing.testContactDto
import one.meshcore.tools.DecryptStatus
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.RxLogPathFraming
import one.meshcore.tools.RxLogPayloadType
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class RxLogPacketDetailTest {
    @Test
    fun traversedArrivalsSelectRoutesAndExpandFullMap() = runComposeUiTest {
        val radioId = Uuid.normalized("B0000000-0000-0000-0000-000000000201")
        val repeaterKey = ByteArray(32) { 0x1A }
        val secondRepeaterKey = ByteArray(32) { 0x2B }
        val repeater = testContactDto(
            id = Uuid.normalized("C0000000-0000-0000-0000-000000000201"),
            radioID = radioId,
            publicKey = repeaterKey,
            name = "Ridge Repeater",
            typeRawValue = ContactType.REPEATER.raw,
            latitude = 37.78,
            longitude = -122.42,
        )
        val secondRepeater = repeater.copy(
            id = Uuid.normalized("C0000000-0000-0000-0000-000000000202"),
            publicKey = secondRepeaterKey,
            name = "Summit Repeater",
            latitude = 37.79,
            longitude = -122.43,
        )
        val first = RxLogEntry(
            id = Uuid.normalized("A0000000-0000-0000-0000-000000000201"),
            radioID = radioId,
            receivedAtEpochMs = 1_000L,
            snr = 4.0,
            rssi = -80,
            routeType = RouteType.FLOOD.raw,
            payloadType = RxLogPayloadType.GROUP_TEXT,
            pathLength = 1,
            pathNodes = byteArrayOf(0x1A),
            packetHash = "AABBCCDD",
            packetPayloadSize = 6,
            decryptStatus = DecryptStatus.SUCCESS,
            channelID = Uuid.normalized("C0000000-0000-0000-0000-000000000001"),
            channelName = "Ops",
            decodedText = "Alice: Look at ridge",
        )
        val second = first.copy(
            id = Uuid.normalized("A0000000-0000-0000-0000-000000000202"),
            receivedAtEpochMs = 4_000L,
            snr = 7.5,
            rssi = -70,
            pathLength = 2,
            pathNodes = byteArrayOf(0x1A, 0x2B),
        )
        var selectedID by mutableStateOf<Uuid?>(first.id)
        var expandedMap = false
        var viewMapLabel = ""
        var offsetChip = ""

        setContent {
            viewMapLabel = stringResource(R.string.chats_path_accessibility_view_on_map)
            offsetChip = stringResource(R.string.chats_path_arrival_offset, "3s")
            MaterialTheme {
                TimestampFormatting {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        RxLogPacketDetail(
                            entry = first,
                            labels = RxLogHopLabels(null, emptyMap(), "You"),
                            arrivals = listOf(first, second),
                            selectedID = selectedID,
                            onSelectID = { selectedID = it },
                            place = RxLogDetailPlace(
                                radioId = radioId,
                                localNodeName = "Base",
                                nodeCoordinate = LatLng(37.77, -122.41),
                                unknownHopLabel = "<unknown>",
                                youLabel = "You",
                            ),
                            resolved = RxLogResolvedContacts(
                                contacts = listOf(repeater, secondRepeater),
                                repeaters = listOf(repeater, secondRepeater),
                            ),
                            onShowFullMap = { expandedMap = true },
                        )
                    }
                }
            }
        }

        onNodeWithText("Look at ridge", useUnmergedTree = true).assertExists()
        onNodeWithText("Ridge Repeater", useUnmergedTree = true).assertExists()
        onNodeWithText(offsetChip, useUnmergedTree = true).performClick()
        waitForIdle()
        onNodeWithText("Summit Repeater", useUnmergedTree = true).assertExists()
        onNodeWithContentDescription(viewMapLabel, useUnmergedTree = true).performClick()
        assertTrue(expandedMap)
    }

    @Test
    fun remainingShowsStillToRelaySectionAndDirectTitle() = runComposeUiTest {
        val radioId = Uuid.normalized("B0000000-0000-0000-0000-000000000202")
        val entry = RxLogEntry(
            id = Uuid.normalized("A0000000-0000-0000-0000-000000000203"),
            radioID = radioId,
            receivedAtEpochMs = 2_000L,
            snr = 5.0,
            rssi = -76,
            routeType = RouteType.DIRECT.raw,
            payloadType = RxLogPayloadType.TEXT_MESSAGE,
            pathLength = 2,
            pathNodes = byteArrayOf(0x33, 0x44),
            packetHash = "112233",
            packetPayloadSize = 4,
            packetPayload = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0x01, 0x02),
            summary = one.meshcore.tools.RxLogPacketSummary(
                pathHashSize = 1,
                hopCount = 2,
                senderPrefix = byteArrayOf(0xBB.toByte()),
                recipientPrefix = byteArrayOf(0xAA.toByte()),
            ),
        )
        var stillToRelayTitle = ""

        setContent {
            stillToRelayTitle = stringResource(R.string.tools_rx_log_still_to_relay)
            MaterialTheme {
                TimestampFormatting {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        RxLogPacketDetail(
                            entry = entry,
                            labels = RxLogHopLabels(
                                localPublicKeyPrefix = null,
                                nodeNames = mapOf("AA" to "Bob", "BB" to "Alice"),
                                youLabel = "You",
                            ),
                        )
                    }
                }
            }
        }

        onNodeWithText("TEXT_MSG · Alice → Bob", useUnmergedTree = true).assertExists()
        onNodeWithText(stillToRelayTitle, useUnmergedTree = true).assertExists()
        onNodeWithText("33", useUnmergedTree = true).assertExists()
        onNodeWithText("44", useUnmergedTree = true).assertExists()
    }

    @Test
    fun copyMenuAndRawPayloadDisclosureBehaveAsExpected() = runComposeUiTest {
        val clipboard = RecordingClipboard()
        val entry = RxLogEntry(
            id = Uuid.normalized("A0000000-0000-0000-0000-000000000204"),
            radioID = Uuid.normalized("B0000000-0000-0000-0000-000000000203"),
            receivedAtEpochMs = 2_000L,
            snr = null,
            rssi = null,
            routeType = RouteType.FLOOD.raw,
            payloadType = RxLogPayloadType.GROUP_TEXT,
            pathLength = 1,
            pathNodes = byteArrayOf(0x7F),
            packetHash = "FACECAFE",
            packetPayloadSize = 3,
            rawPayload = byteArrayOf(0x01, 0x0A, 0xFF.toByte()),
        )
        var copyMenuDesc = ""
        var copyPathLabel = ""
        var copyHashLabel = ""
        var rawPayloadTitle = ""

        setContent {
            copyMenuDesc = stringResource(R.string.tools_rx_log_copy)
            copyPathLabel = stringResource(R.string.chats_path_copy_button)
            copyHashLabel = stringResource(R.string.tools_rx_log_copy_hash)
            rawPayloadTitle = stringResource(R.string.tools_rx_log_raw_payload)
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                MaterialTheme {
                    TimestampFormatting {
                        Column(Modifier.fillMaxWidth()) {
                            RxLogCopyMenu(entry = entry, framing = RxLogPathFraming.from(entry))
                            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                                RxLogPacketDetail(
                                    entry = entry,
                                    labels = RxLogHopLabels(null, emptyMap(), "You"),
                                )
                            }
                        }
                    }
                }
            }
        }

        onNodeWithText("0000  01 0A FF", useUnmergedTree = true).assertDoesNotExist()
        onNodeWithText(rawPayloadTitle).performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("0000  01 0A FF", useUnmergedTree = true).assertExists()

        onNodeWithContentDescription(copyMenuDesc).performClick()
        onNodeWithText(copyPathLabel).assertExists()
        onNodeWithText(copyHashLabel).performClick()
        waitForIdle()
        assertEquals("FACECAFE", clipboard.copied.single())
    }
}

private class RecordingClipboard : Clipboard {
    val copied = mutableListOf<String>()

    override suspend fun getClipEntry(): ClipEntry? = null

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        val text = clipEntry?.clipData?.getItemAt(0)?.text?.toString()
        if (text != null) copied += text
    }

    override val nativeClipboard: ClipboardManager
        get() = throw UnsupportedOperationException()
}
