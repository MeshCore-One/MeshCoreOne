package one.meshcore.chat.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.v2.runComposeUiTest
import one.meshcore.core.resources.R
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.RouteType
import one.meshcore.remotenode.testUuid
import one.meshcore.room.roomMessage
import one.meshcore.room.ui.RoomMessageDetailsSection
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.uitesting.chat.ui.JvmTimestampFormatter
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class MessageDetailsSectionRenderTest {
    private val formatter = JvmTimestampFormatter(Locale.US, ZoneId.of("UTC"), "Unavailable")

    @Test
    fun incomingChatDetailsRenderUnscopedFloodRssiHopsAndSnr() = runComposeUiTest {
        val message = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            routeType = RouteType.FLOOD,
            regionScope = "Cascade",
            pathLength = 2,
            snr = 6.5,
            rssi = -78,
        )
        lateinit var expectedRegion: String
        lateinit var expectedHops: String
        lateinit var expectedRssi: String
        lateinit var expectedSnrPrefix: String
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalTimestampFormatter provides formatter) {
                    expectedRegion = "${stringResource(R.string.chats_channel_info_region)}: " +
                        stringResource(R.string.chats_channel_info_region_all_regions)
                    expectedHops = "${stringResource(R.string.chats_message_detail_label_hops)}: " +
                        stringResource(R.string.chats_message_detail_summary_hop_plural, 2)
                    expectedRssi = "${stringResource(R.string.tools_live_map_detail_rssi)}: " +
                        stringResource(R.string.tools_live_map_detail_rssi_value, -78)
                    expectedSnrPrefix = "${stringResource(R.string.chats_message_detail_label_snr)}:"
                    ChatMessageDetailsSection(message = message)
                }
            }
        }
        waitForIdle()
        val descriptions = detailDescriptions()
        assertTrue(expectedRegion in descriptions, "Expected $expectedRegion in $descriptions")
        assertFalse(descriptions.any { it.contains("Cascade") })
        assertTrue(expectedHops in descriptions, "Expected $expectedHops in $descriptions")
        assertTrue(expectedRssi in descriptions, "Expected $expectedRssi in $descriptions")
        assertTrue(descriptions.any { it.startsWith(expectedSnrPrefix) })
    }

    @Test
    fun incomingChatDetailsRenderTcFloodSingleHopAndDirectOmission() = runComposeUiTest {
        val tcFlood = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            routeType = RouteType.TC_FLOOD,
            pathLength = 1,
            regionScope = null,
        )
        lateinit var expectedUnknownRegion: String
        lateinit var expectedSingleHop: String
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalTimestampFormatter provides formatter) {
                    expectedUnknownRegion = "${stringResource(R.string.chats_channel_info_region)}: " +
                        stringResource(R.string.chats_message_detail_value_region_unknown)
                    expectedSingleHop = "${stringResource(R.string.chats_message_detail_label_hops)}: " +
                        stringResource(R.string.chats_message_detail_summary_hop_singular)
                    ChatMessageDetailsSection(message = tcFlood)
                }
            }
        }
        waitForIdle()
        val tcDescriptions = detailDescriptions()
        assertTrue(expectedUnknownRegion in tcDescriptions)
        assertTrue(expectedSingleHop in tcDescriptions)
        assertFalse(tcDescriptions.any { it.contains("Unscoped") })
        assertFalse(tcDescriptions.any { it.startsWith("RSSI:") })
    }

    @Test
    fun incomingDirectChatDetailsOmitRegionAndShowDirectHops() = runComposeUiTest {
        val direct = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            routeType = RouteType.DIRECT,
            regionScope = "Cascade",
        )
        lateinit var expectedDirectHops: String
        lateinit var regionPrefix: String
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalTimestampFormatter provides formatter) {
                    expectedDirectHops = "${stringResource(R.string.chats_message_detail_label_hops)}: " +
                        stringResource(R.string.chats_message_hops_direct)
                    regionPrefix = "${stringResource(R.string.chats_channel_info_region)}:"
                    ChatMessageDetailsSection(message = direct)
                }
            }
        }
        waitForIdle()
        val descriptions = detailDescriptions()
        assertTrue(expectedDirectHops in descriptions)
        assertFalse(descriptions.any { it.startsWith(regionPrefix) })
        assertFalse(descriptions.any { it.contains("Cascade") })
        assertFalse(descriptions.any { it.contains("Unscoped") })
    }

    @Test
    fun outgoingChatDetailsRenderHeardRepeatsSingularAndPlural() = runComposeUiTest {
        val single = ChatFixtures.message(direction = MessageDirection.OUTGOING).copy(heardRepeats = 1)
        val plural = ChatFixtures.message(direction = MessageDirection.OUTGOING).copy(heardRepeats = 3)
        lateinit var expectedSingle: String
        lateinit var expectedPlural: String
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalTimestampFormatter provides formatter) {
                    expectedSingle = "${stringResource(R.string.chats_message_detail_label_heard_repeats)}: " +
                        stringResource(R.string.chats_message_detail_summary_heard_repeats_singular)
                    expectedPlural = "${stringResource(R.string.chats_message_detail_label_heard_repeats)}: " +
                        stringResource(R.string.chats_message_detail_summary_heard_repeats_plural, 3)
                    androidx.compose.foundation.layout.Column {
                        ChatMessageDetailsSection(message = single)
                        ChatMessageDetailsSection(message = plural)
                    }
                }
            }
        }
        waitForIdle()
        val descriptions = detailDescriptions()
        assertTrue(expectedSingle in descriptions)
        assertTrue(expectedPlural in descriptions)
    }

    @Test
    fun roomMessageDetailsRenderStatusLabelRoundTripAndMecp() = runComposeUiTest {
        val mecpWire = "MECP/1/R03 15"
        val message = roomMessage(
            id = testUuid(9),
            text = mecpWire,
            isFromSelf = true,
            statusRawValue = MessageStatus.DELIVERED.raw,
        ).copy(roundTripTime = 240L)
        lateinit var expectedStatus: String
        lateinit var expectedRtt: String
        lateinit var expectedMecp: String
        lateinit var sentPrefix: String
        lateinit var receivedPrefix: String
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalTimestampFormatter provides formatter) {
                    expectedStatus = "${stringResource(R.string.chats_message_detail_label_status)}: " +
                        stringResource(R.string.chats_message_status_delivered)
                    expectedRtt = "${stringResource(R.string.chats_message_detail_label_round_trip)}: " +
                        stringResource(R.string.chats_message_detail_value_round_trip_ms, 240)
                    expectedMecp = "${stringResource(R.string.chats_message_detail_label_mecp)}: $mecpWire"
                    sentPrefix = "${stringResource(R.string.chats_message_detail_label_sent)}:"
                    receivedPrefix = "${stringResource(R.string.chats_message_detail_label_received)}:"
                    RoomMessageDetailsSection(message = message)
                }
            }
        }
        waitForIdle()
        val descriptions = detailDescriptions()
        assertTrue(expectedStatus in descriptions)
        assertTrue(expectedRtt in descriptions)
        assertTrue(expectedMecp in descriptions)
        assertTrue(descriptions.any { it.startsWith(sentPrefix) })
        assertFalse(descriptions.any { it.startsWith(receivedPrefix) })
    }

    @Test
    fun incomingRoomMessageDetailsShowStatusAndReceivedWithoutRoundTrip() = runComposeUiTest {
        val message = roomMessage(
            id = testUuid(10),
            text = "Plain incoming",
            isFromSelf = false,
            statusRawValue = MessageStatus.SENT.raw,
        )
        lateinit var expectedStatus: String
        lateinit var receivedPrefix: String
        lateinit var rttPrefix: String
        lateinit var mecpPrefix: String
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalTimestampFormatter provides formatter) {
                    expectedStatus = "${stringResource(R.string.chats_message_detail_label_status)}: " +
                        stringResource(R.string.chats_message_status_sent)
                    receivedPrefix = "${stringResource(R.string.chats_message_detail_label_received)}:"
                    rttPrefix = "${stringResource(R.string.chats_message_detail_label_round_trip)}:"
                    mecpPrefix = "${stringResource(R.string.chats_message_detail_label_mecp)}:"
                    RoomMessageDetailsSection(message = message)
                }
            }
        }
        waitForIdle()
        val descriptions = detailDescriptions()
        assertTrue(expectedStatus in descriptions)
        assertTrue(descriptions.any { it.startsWith(receivedPrefix) })
        assertFalse(descriptions.any { it.startsWith(rttPrefix) })
        assertFalse(descriptions.any { it.startsWith(mecpPrefix) })
    }

    private fun ComposeUiTest.detailDescriptions(): List<String> =
        onAllNodes(HAS_CONTENT_DESCRIPTION, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .map { node -> node.config[SemanticsProperties.ContentDescription].joinToString() }

    private companion object {
        val HAS_CONTENT_DESCRIPTION = SemanticsMatcher("has content description") { node ->
            node.config.contains(SemanticsProperties.ContentDescription)
        }
    }
}
