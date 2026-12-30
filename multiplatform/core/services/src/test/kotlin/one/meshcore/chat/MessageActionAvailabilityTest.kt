package one.meshcore.chat

import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.RouteType
import one.meshcore.testing.chat.ChatFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MessageActionAvailabilityTest {
    @Test
    fun fetchedMessageWithHopsUnlocksPathActionsOverAStaleBakedItem() {
        val baked = MessageActionAvailability.of(
            ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
                pathNodes = null,
                routeType = RouteType.FLOOD,
            ),
        )
        val fetched = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            pathNodes = byteArrayOf(0xA3.toByte(), 0x7F),
            routeType = RouteType.FLOOD,
        )
        assertFalse(baked.canViewPath)
        assertTrue(messageActionsAvailability(baked, fetched).canViewPath)
        assertFalse(messageActionsAvailability(baked, fetched = null).canViewPath)
    }

    @Test
    fun hopLessFetchDoesNotHidePathActionsTheBakedItemAlreadyHas() {
        val baked = MessageActionAvailability.of(
            ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
                pathNodes = byteArrayOf(0xA3.toByte(), 0x7F),
                routeType = RouteType.FLOOD,
            ),
        )
        val fetched = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            pathNodes = null,
            routeType = RouteType.FLOOD,
        )
        assertTrue(baked.canViewPath)
        assertTrue(messageActionsAvailability(baked, fetched).canViewPath)
    }

    @Test
    fun floodRoutedWithNonEmptyPathNodesCanViewPath() {
        val message = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            pathNodes = byteArrayOf(0xA3.toByte(), 0x7F),
            routeType = RouteType.FLOOD,
        )
        assertTrue(MessageActionAvailability.of(message).canViewPath)
    }

    @Test
    fun floodRoutedWithEmptyPathNodesCannotViewPath() {
        val message = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            pathNodes = byteArrayOf(),
            routeType = RouteType.FLOOD,
        )
        assertFalse(MessageActionAvailability.of(message).canViewPath)
    }

    @Test
    fun floodRoutedWithNullPathNodesCannotViewPath() {
        val message = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            pathNodes = null,
            routeType = RouteType.FLOOD,
        )
        assertFalse(MessageActionAvailability.of(message).canViewPath)
    }

    @Test
    fun incomingExtraPathsStayAvailableWhenCanonicalPathIsUnknown() {
        val message = ChatFixtures.message(
            direction = MessageDirection.INCOMING,
            channelID = ChatFixtures.CHANNEL,
        ).copy(
            pathNodes = null,
            heardRepeats = 2,
        )

        val availability = MessageActionAvailability.of(message)

        assertFalse(availability.canViewPath)
        assertTrue(availability.canShowIncomingPaths)
    }

    @Test
    fun directRoutedCannotViewPath() {
        val message = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            pathNodes = byteArrayOf(0xA3.toByte(), 0x7F),
            routeType = RouteType.DIRECT,
        )
        assertFalse(MessageActionAvailability.of(message).canViewPath)
    }

    @Test
    fun outgoingMessageCannotViewPath() {
        val message = ChatFixtures.message(direction = MessageDirection.OUTGOING).copy(
            pathNodes = byteArrayOf(0xA3.toByte(), 0x7F),
            routeType = RouteType.FLOOD,
        )
        assertFalse(MessageActionAvailability.of(message).canViewPath)
    }

    @Test
    fun channelMessageWithDirectRouteTypeIsStillFloodAndCanViewPath() {
        val message = ChatFixtures.message(
            direction = MessageDirection.INCOMING,
            channelID = ChatFixtures.CHANNEL,
        ).copy(
            pathNodes = byteArrayOf(0xA3.toByte(), 0x7F),
            routeType = RouteType.DIRECT,
        )
        assertTrue(MessageActionAvailability.of(message).canViewPath)
    }

    @Test
    fun channelIncomingWithSenderNameCanSendDmAndBlock() {
        val message = ChatFixtures.message(
            direction = MessageDirection.INCOMING,
            channelID = ChatFixtures.CHANNEL,
            senderNodeName = "RemoteNode",
        )
        val availability = MessageActionAvailability.of(message)
        assertTrue(availability.canSendDM)
        assertTrue(availability.canBlockSender)
        assertTrue(availability.canReply)
        assertFalse(availability.canSendAgain)
    }

    @Test
    fun channelOutgoingCannotSendDm() {
        val message = ChatFixtures.message(
            direction = MessageDirection.OUTGOING,
            channelID = ChatFixtures.CHANNEL,
            senderNodeName = "Me",
        )
        val availability = MessageActionAvailability.of(message)
        assertFalse(availability.canSendDM)
        assertFalse(availability.canBlockSender)
        assertTrue(availability.canSendAgain)
        assertFalse(availability.canReply)
    }

    @Test
    fun dmIncomingCannotSendDm() {
        val message = ChatFixtures.message(direction = MessageDirection.INCOMING, channelID = null)
        assertFalse(MessageActionAvailability.of(message).canSendDM)
    }

    @Test
    fun channelIncomingPrefixOnlyCannotSendDmOrBlock() {
        val message = ChatFixtures.message(
            direction = MessageDirection.INCOMING,
            channelID = ChatFixtures.CHANNEL,
            senderNodeName = null,
        ).copy(senderKeyPrefix = byteArrayOf(0xAA.toByte()))
        val availability = MessageActionAvailability.of(message)
        assertFalse(availability.canSendDM)
        assertFalse(availability.canBlockSender)
    }

    @Test
    fun fetchedMessageDoesNotHideBakedRepeatDetails() {
        val baked = MessageActionAvailability.of(
            ChatFixtures.message(direction = MessageDirection.OUTGOING).copy(heardRepeats = 2),
        )
        val fetched = ChatFixtures.message(direction = MessageDirection.OUTGOING).copy(heardRepeats = 0)
        assertTrue(baked.showsPathArrivals)
        assertTrue(messageActionsAvailability(baked, fetched).canShowRepeatDetails)
        assertFalse(messageActionsAvailability(baked, fetched).canViewPath)
    }

    @Test
    fun outgoingWithHeardRepeatsCanShowRepeatDetails() {
        val message = ChatFixtures.message(direction = MessageDirection.OUTGOING).copy(heardRepeats = 2)
        assertTrue(MessageActionAvailability.of(message).canShowRepeatDetails)
    }

    @Test
    fun incomingCannotShowRepeatDetails() {
        val message = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(heardRepeats = 2)
        assertFalse(MessageActionAvailability.of(message).canShowRepeatDetails)
    }

    @Test
    fun dmIncomingSheetUsesPrimaryThenDestructiveOrder() {
        val availability = MessageActionAvailability.of(
            ChatFixtures.message(direction = MessageDirection.INCOMING, channelID = null),
        )
        assertEquals(
            listOf(MessageAction.REPLY, MessageAction.COPY, MessageAction.TRANSLATE),
            availability.primaryActions,
        )
        assertEquals(listOf(MessageAction.DELETE), availability.destructiveActions)
    }

    @Test
    fun channelIncomingNamedSenderSheetUsesButtonOrder() {
        val availability = MessageActionAvailability.of(
            ChatFixtures.message(
                direction = MessageDirection.INCOMING,
                channelID = ChatFixtures.CHANNEL,
                senderNodeName = "RemoteNode",
            ),
        )
        assertEquals(
            listOf(
                MessageAction.REPLY,
                MessageAction.SEND_DM,
                MessageAction.COPY,
                MessageAction.TRANSLATE,
            ),
            availability.primaryActions,
        )
        assertEquals(
            listOf(MessageAction.BLOCK_SENDER, MessageAction.DELETE),
            availability.destructiveActions,
        )
    }

    @Test
    fun failedOutgoingStillOffersSendAgainOnTheSheet() {
        val availability = MessageActionAvailability.of(
            ChatFixtures.message(direction = MessageDirection.OUTGOING, status = MessageStatus.DM_FAILED),
        )
        assertTrue(availability.canSendAgain)
        assertEquals(
            listOf(MessageAction.COPY, MessageAction.TRANSLATE, MessageAction.SEND_AGAIN),
            availability.primaryActions,
        )
        assertEquals(listOf(MessageAction.DELETE), availability.destructiveActions)
    }

    @Test
    fun canReactRequiresReactionTargetForIncomingChannelMessages() {
        val namelessChannel = ChatFixtures.message(
            direction = MessageDirection.INCOMING,
            channelID = ChatFixtures.CHANNEL,
            senderNodeName = null,
            text = "hello",
        )
        assertFalse(MessageActionAvailability.of(namelessChannel).canReact)

        val namedChannel = ChatFixtures.message(
            direction = MessageDirection.INCOMING,
            channelID = ChatFixtures.CHANNEL,
            senderNodeName = "Alice",
            text = "im4:bad",
        )
        assertTrue(MessageActionAvailability.of(namedChannel).canReact)
    }
}
