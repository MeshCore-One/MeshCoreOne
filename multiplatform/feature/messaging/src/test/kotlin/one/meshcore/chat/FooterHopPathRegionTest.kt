package one.meshcore.chat

import one.meshcore.chat.ui.IncomingFooterSegment
import one.meshcore.chat.ui.incomingFooterSegments
import one.meshcore.model.MessageDirection
import one.meshcore.model.RouteType
import one.meshcore.testing.chat.ChatFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FooterHopPathRegionTest {
    private fun env(showIncomingHopCount: Boolean = false, showIncomingRegion: Boolean = false): EnvInputs = EnvInputs(
        currentUserName = "Me",
        showIncomingSendTime = false,
        showIncomingHopCount = showIncomingHopCount,
        showIncomingRegion = showIncomingRegion,
    )

    private fun floodChannelMessage() = ChatFixtures.message(
        channelID = ChatFixtures.CHANNEL,
        direction = MessageDirection.INCOMING,
    ).copy(
        pathLength = 0x02,
        regionScope = "EU433",
    )

    private fun directMessage() = ChatFixtures.message(channelID = null).copy(
        routeType = RouteType.DIRECT,
        pathLength = 0x02,
        regionScope = "EU433",
    )

    @Test
    fun hopShownForFloodRoutedMessageWhenToggleOn() {
        val item = MessageFragmentBuilder.makeItem(
            floodChannelMessage(),
            buildInputs(ChatFixtures.RADIO),
            env(showIncomingHopCount = true),
        )
        assertTrue(item.footer.showHop)
        assertEquals(2, item.footer.hopCount)
    }

    @Test
    fun hopHiddenForDirectRoutedMessageEvenWhenToggleOn() {
        val item = MessageFragmentBuilder.makeItem(
            directMessage(),
            buildInputs(ChatFixtures.RADIO),
            env(showIncomingHopCount = true),
        )
        assertFalse(item.footer.showHop)
        assertEquals(2, item.footer.hopCount)
    }

    @Test
    fun hopHiddenForOutgoingFloodEvenWhenToggleOn() {
        val item = MessageFragmentBuilder.makeItem(
            ChatFixtures.message(channelID = ChatFixtures.CHANNEL).copy(pathLength = 0x02),
            buildInputs(ChatFixtures.RADIO),
            env(showIncomingHopCount = true),
        )
        assertFalse(item.footer.showHop)
    }

    @Test
    fun hopStaysOffWhenThePathLengthByteDoesNotDecode() {
        val channel = ChatFixtures.message(
            channelID = ChatFixtures.CHANNEL,
            direction = MessageDirection.INCOMING,
        ).copy(
            pathLength = 0xFF,
            routeType = null,
        )
        val channelItem = MessageFragmentBuilder.makeItem(
            channel,
            buildInputs(ChatFixtures.RADIO),
            env(showIncomingHopCount = true),
        )
        assertNull(channel.hopCount)
        assertTrue(channel.isFloodRouted)
        assertFalse(channelItem.footer.showHop)

        val direct = ChatFixtures.message(channelID = null, direction = MessageDirection.INCOMING).copy(
            pathLength = 0xFF,
            routeType = null,
        )
        assertNull(direct.hopCount)
        assertTrue(direct.isDirectRouted)
        val directLine = incomingHopLine(direct)
        assertEquals(true, directLine?.isDirect)
        val flood = channel.copy(routeType = RouteType.FLOOD)
        assertNull(incomingHopLine(flood))
        val directItem = MessageFragmentBuilder.makeItem(
            direct,
            buildInputs(ChatFixtures.RADIO),
            env(showIncomingHopCount = true),
        )
        assertFalse(directItem.footer.showHop)
    }

    @Test
    fun hopHiddenWhenToggleOff() {
        val item = MessageFragmentBuilder.makeItem(
            floodChannelMessage(),
            buildInputs(ChatFixtures.RADIO),
            env(showIncomingHopCount = false),
        )
        assertFalse(item.footer.showHop)
    }

    @Test
    fun regionShownForFloodRoutedMessageWhenToggleOn() {
        val item = MessageFragmentBuilder.makeItem(
            floodChannelMessage(),
            buildInputs(ChatFixtures.RADIO),
            env(showIncomingRegion = true),
        )
        assertEquals("EU433", item.footer.regionToShow)
    }

    @Test
    fun regionHiddenForDirectRoutedMessage() {
        val item = MessageFragmentBuilder.makeItem(
            directMessage(),
            buildInputs(ChatFixtures.RADIO),
            env(showIncomingRegion = true),
        )
        assertNull(item.footer.regionToShow)
    }

    @Test
    fun regionHiddenWhenToggleOff() {
        val item = MessageFragmentBuilder.makeItem(
            floodChannelMessage(),
            buildInputs(ChatFixtures.RADIO),
            env(showIncomingRegion = false),
        )
        assertNull(item.footer.regionToShow)
    }

    @Test
    fun formattedPathPassesThroughFromInputs() {
        val inputs = buildInputs(ChatFixtures.RADIO).copy(formattedPath = "A3 → 7F")
        val item = MessageFragmentBuilder.makeItem(floodChannelMessage(), inputs, env())
        assertEquals("A3 → 7F", item.footer.formattedPath)
    }

    @Test
    fun incomingHeardCountRequiresOptInAndExtraArrival() {
        val message = floodChannelMessage().copy(heardRepeats = 2)
        val inputs = buildInputs(ChatFixtures.RADIO)
        val hidden = MessageFragmentBuilder.makeItem(message, inputs, env()).footer
        val shown = MessageFragmentBuilder.makeItem(message, inputs, env().copy(showIncomingHeardCount = true)).footer
        val firstOnly = MessageFragmentBuilder.makeItem(
            message.copy(heardRepeats = 0),
            inputs,
            env().copy(showIncomingHeardCount = true),
        ).footer
        val outgoing = MessageFragmentBuilder.makeItem(
            message.copy(direction = MessageDirection.OUTGOING),
            inputs,
            env().copy(showIncomingHeardCount = true),
        ).footer

        assertFalse(hidden.showHeardCount)
        assertFalse(IncomingFooterSegment.HEARD in incomingFooterSegments(hidden))
        assertTrue(shown.showHeardCount)
        assertEquals(3, shown.incomingHeardTotal)
        assertTrue(IncomingFooterSegment.HEARD in incomingFooterSegments(shown))
        assertFalse(firstOnly.showHeardCount)
        assertFalse(outgoing.showHeardCount)
    }

    @Test
    fun regionChipJoinsMultiMatchAndIgnoresStickyScope() {
        val item = MessageFragmentBuilder.makeItem(
            floodChannelMessage().copy(
                regionScope = "Germany",
                regionScopeMatches = listOf("de-hh", "de-by"),
            ),
            buildInputs(ChatFixtures.RADIO),
            env(showIncomingRegion = true),
        )
        assertEquals("de-by / de-hh", item.footer.regionToShow)
        assertEquals(listOf("de-by", "de-hh"), item.footer.regionMatchNames)
    }
}
