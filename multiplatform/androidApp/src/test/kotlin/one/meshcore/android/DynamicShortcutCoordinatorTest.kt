package one.meshcore.android

import android.app.Application
import android.content.pm.ShortcutManager
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import one.meshcore.backup.ChannelDto
import one.meshcore.model.ChannelKind
import one.meshcore.model.Uuid
import one.meshcore.navigation.MessageTargetKind
import one.meshcore.navigation.SEND_ADVERT_SHORTCUT_ID_PREFIX
import one.meshcore.navigation.SEND_MESSAGE_SHORTCUT_ID_PREFIX
import one.meshcore.navigation.SendMessageShortcutSpec
import one.meshcore.notification.ConversationKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DynamicShortcutCoordinatorTest {
    @Test
    fun standardCapLeavesTenMessageAndTwoAdvertShortcutsWithoutOverflow() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val coordinator = DynamicShortcutCoordinator(
            context = app,
            maxPerActivity = { 15 },
            manifestShortcutCount = { 3 },
        )
        val specs = (1..20).map { index ->
            SendMessageShortcutSpec(
                shortcutId = "${SEND_MESSAGE_SHORTCUT_ID_PREFIX}$index",
                displayName = "Contact $index",
                kind = MessageTargetKind.CONTACT,
                rowId = "$index",
                url = "meshcore://send?kind=contact&id=$index",
            )
        }

        coordinator.publishSendAdvert("Zero-hop", "Flood")
        coordinator.publishSendMessage(specs)

        val published = app.getSystemService(ShortcutManager::class.java).dynamicShortcuts
        assertEquals(12, published.size)
        assertEquals(2, published.count { it.id.startsWith(SEND_ADVERT_SHORTCUT_ID_PREFIX) })
        assertEquals(10, published.count { it.id.startsWith(SEND_MESSAGE_SHORTCUT_ID_PREFIX) })
    }

    @Test
    fun restrictiveOemCapAndBlankNamesNeverOverflowOrCrash() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val coordinator = DynamicShortcutCoordinator(
            context = app,
            maxPerActivity = { 5 },
            manifestShortcutCount = { 3 },
        )
        val specs = listOf(
            SendMessageShortcutSpec(
                shortcutId = "${SEND_MESSAGE_SHORTCUT_ID_PREFIX}blank",
                displayName = "   ",
                kind = MessageTargetKind.CHANNEL,
                rowId = "blank",
                url = "meshcore://send?kind=channel&id=blank",
            ),
            SendMessageShortcutSpec(
                shortcutId = "${SEND_MESSAGE_SHORTCUT_ID_PREFIX}valid",
                displayName = "Ops",
                kind = MessageTargetKind.CHANNEL,
                rowId = "valid",
                url = "meshcore://send?kind=channel&id=valid",
            ),
        )

        coordinator.publishSendMessage(specs)
        coordinator.publishSendAdvert("Zero-hop", "Flood")

        val published = app.getSystemService(ShortcutManager::class.java).dynamicShortcuts
        assertEquals(2, published.size)
        assertTrue(published.all { it.id.startsWith(SEND_ADVERT_SHORTCUT_ID_PREFIX) })
    }

    @Test
    fun concurrentPublishesRetainBothFamilies() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val coordinator = DynamicShortcutCoordinator(
            context = app,
            maxPerActivity = { 15 },
            manifestShortcutCount = { 3 },
        )
        val specs = (1..5).map { index ->
            SendMessageShortcutSpec(
                shortcutId = "${SEND_MESSAGE_SHORTCUT_ID_PREFIX}$index",
                displayName = if (index == 1) " " else "Node $index",
                kind = MessageTargetKind.CONTACT,
                rowId = "$index",
                url = "meshcore://send?kind=contact&id=$index",
            )
        }

        awaitAll(
            async { coordinator.publishSendMessage(specs) },
            async { coordinator.publishSendAdvert("Zero-hop", "Flood") },
        )

        val published = app.getSystemService(ShortcutManager::class.java).dynamicShortcuts
        assertEquals(2, published.count { it.id.startsWith(SEND_ADVERT_SHORTCUT_ID_PREFIX) })
        assertEquals(4, published.count { it.id.startsWith(SEND_MESSAGE_SHORTCUT_ID_PREFIX) })
    }

    @Test
    fun pushAndRemoveLongLivedConversationShortcutsRespectRadioPartitionAndCache() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val removed = mutableListOf<List<String>>()
        val coordinator = DynamicShortcutCoordinator(
            context = app,
            removeLongLived = { ids -> removed += ids },
        )
        val radioA = Uuid.normalized("00000000-0000-0000-0000-00000000000A")
        val radioB = Uuid.normalized("00000000-0000-0000-0000-00000000000B")

        coordinator.pushConversationShortcut(
            conversationKey = "dm-a",
            displayName = "Alice",
            isGroup = false,
            radioID = radioA,
        )
        coordinator.pushConversationShortcut(
            conversationKey = "dm-b",
            displayName = "Bob",
            isGroup = false,
            radioID = radioB,
        )
        coordinator.pushConversationShortcut(
            conversationKey = "dm-blank",
            displayName = "   ",
            isGroup = false,
            radioID = radioA,
        )

        val published = ShortcutManagerCompat.getDynamicShortcuts(app)
        assertTrue(
            published.any {
                it.id == "dm-a" &&
                    it.extras?.getString(DynamicShortcutCoordinator.EXTRA_RADIO_ID) == radioA.value
            },
        )
        assertTrue(
            published.any {
                it.id == "dm-b" &&
                    it.extras?.getString(DynamicShortcutCoordinator.EXTRA_RADIO_ID) == radioB.value
            },
        )
        assertTrue(published.none { it.id == "dm-blank" })

        coordinator.removeLongLivedShortcuts(listOf("dm-b", " "))
        assertEquals(listOf(listOf("dm-b")), removed)

        coordinator.removeLongLivedShortcutsForRadio(radioA, fallbackIds = listOf("channel-a-0"))
        assertEquals(setOf("dm-a", "channel-a-0"), removed[1].toSet())
        assertTrue(removed[1].none { it == "dm-b" })
    }

    @Test
    fun publishTargetedUpdatesPreservesExistingConversationShortcutsAndPrunesCache() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val radioA = Uuid.normalized("00000000-0000-0000-0000-00000000000A")
        val coordinator = DynamicShortcutCoordinator(
            context = app,
            maxPerActivity = { 15 },
            manifestShortcutCount = { 3 },
        )

        coordinator.pushConversationShortcut(
            conversationKey = "dm-a",
            displayName = "Alice",
            isGroup = false,
            radioID = radioA,
        )
        coordinator.publishSendAdvert("Zero-hop", "Flood")
        coordinator.publishSendMessage(
            listOf(
                SendMessageShortcutSpec(
                    shortcutId = "${SEND_MESSAGE_SHORTCUT_ID_PREFIX}1",
                    displayName = "Bob",
                    kind = MessageTargetKind.CONTACT,
                    rowId = "1",
                    url = "meshcore://send?kind=contact&id=1",
                ),
            ),
        )

        val dynamicIdsAfterPublish = ShortcutManagerCompat.getDynamicShortcuts(app).map { it.id }.toSet()
        assertTrue("dm-a" in dynamicIdsAfterPublish)
        assertTrue("${SEND_MESSAGE_SHORTCUT_ID_PREFIX}1" in dynamicIdsAfterPublish)

        ShortcutManagerCompat.removeDynamicShortcuts(app, listOf("dm-a"))
        coordinator.publishSendAdvert("Zero-hop", "Flood")
        coordinator.pushConversationShortcut(
            conversationKey = "dm-a",
            displayName = "Alice",
            isGroup = false,
            radioID = radioA,
        )
        assertTrue(ShortcutManagerCompat.getDynamicShortcuts(app).any { it.id == "dm-a" })
    }

    @Test
    fun conversationShortcutsRouteViaNotificationTapTrampolineAndLimitDirectShareToDirectAndChannels() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val radioId = Uuid.normalized("B1000000-0000-0000-0000-000000000001")
        val dmKey = ConversationKey.direct(Uuid.normalized("B1000000-0000-0000-0000-000000000010")).value
        val channelKey = ConversationKey.channel(
            radioId,
            Uuid.normalized("B1000000-0000-0000-0000-000000000015"),
        ).value
        val roomKey = ConversationKey.room(Uuid.normalized("B1000000-0000-0000-0000-000000000020")).value
        val coordinator = DynamicShortcutCoordinator(
            context = app,
            maxPerActivity = { 15 },
            manifestShortcutCount = { 3 },
        )

        coordinator.pushConversationShortcut(dmKey, "Alice", isGroup = false, radioID = radioId)
        coordinator.pushConversationShortcut(channelKey, "#ops", isGroup = true, radioID = radioId)
        coordinator.pushConversationShortcut(roomKey, "Repeater Room", isGroup = true, radioID = radioId)

        val shortcutsById = ShortcutManagerCompat.getDynamicShortcuts(app).associateBy { it.id }
        val dm = shortcutsById.getValue(dmKey)
        val channel = shortcutsById.getValue(channelKey)
        val room = shortcutsById.getValue(roomKey)

        assertEquals(NotificationTapActivity::class.java.name, dm.intent.component?.className)
        assertEquals(dmKey, dm.intent.getStringExtra(NotificationActionReceiver.EXTRA_CONVERSATION_KEY))
        assertTrue(DynamicShortcutCoordinator.TEXT_SHARE_TARGET_CATEGORY in dm.categories.orEmpty())

        assertEquals(NotificationTapActivity::class.java.name, channel.intent.component?.className)
        assertTrue(DynamicShortcutCoordinator.TEXT_SHARE_TARGET_CATEGORY in channel.categories.orEmpty())

        assertEquals(NotificationTapActivity::class.java.name, room.intent.component?.className)
        assertFalse(DynamicShortcutCoordinator.TEXT_SHARE_TARGET_CATEGORY in room.categories.orEmpty())
    }

    @Test
    fun reservesUpToConversationReservationBeforeAllocatingMessageShortcuts() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val radioId = Uuid.normalized("C1000000-0000-0000-0000-000000000001")
        val coordinator = DynamicShortcutCoordinator(
            context = app,
            maxPerActivity = { 15 },
            manifestShortcutCount = { 3 },
        )
        (1..6).forEach { index ->
            coordinator.pushConversationShortcut(
                conversationKey = "conv-$index",
                displayName = "Contact $index",
                isGroup = false,
                radioID = radioId,
            )
        }
        val specs = (1..10).map { index ->
            SendMessageShortcutSpec(
                shortcutId = "${SEND_MESSAGE_SHORTCUT_ID_PREFIX}$index",
                displayName = "Target $index",
                kind = MessageTargetKind.CONTACT,
                rowId = "$index",
                url = "meshcore://send?kind=contact&id=$index",
            )
        }

        coordinator.publishSendAdvert("Zero-hop", "Flood")
        coordinator.publishSendMessage(specs)

        val published = ShortcutManagerCompat.getDynamicShortcuts(app)
        assertEquals(12, published.size)
        assertEquals(2, published.count { it.id.startsWith(SEND_ADVERT_SHORTCUT_ID_PREFIX) })
        assertEquals(6, published.count { it.id.startsWith(SEND_MESSAGE_SHORTCUT_ID_PREFIX) })
        assertEquals(
            DynamicShortcutCoordinator.CONVERSATION_SHORTCUT_RESERVATION,
            published.count { it.id.startsWith("conv-") },
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationAvatarProducesHighContrastBitmapAndHandlesEdgeCaseNames() {
        val radioId = Uuid.normalized("D1000000-0000-0000-0000-000000000001")
        val dmKey = ConversationKey.direct(Uuid.normalized("D1000000-0000-0000-0000-000000000010")).value
        val channelKey = ConversationKey.channel(
            radioId,
            Uuid.normalized("D1000000-0000-0000-0000-000000000015"),
        ).value
        val roomKey = ConversationKey.room(Uuid.normalized("D1000000-0000-0000-0000-000000000020")).value

        assertEquals("M", extractAvatarMonogram("Maya"))
        assertEquals("AS", extractAvatarMonogram("Alice Smith"))
        assertEquals("O", extractAvatarMonogram("#ops"))
        assertEquals("R", extractAvatarMonogram("🚀 Rocket"))
        val expanded = requireNotNull(extractAvatarMonogram("ßeta Test"))
        assertEquals("SS", expanded)
        assertTrue(expanded.codePointCount(0, expanded.length) <= 2)
        assertEquals(null, extractAvatarMonogram("🚀"))
        assertEquals(null, extractAvatarMonogram("   "))

        assertEquals(0xFF336688.toInt(), conversationAvatarBackgroundColor(channelKey))
        assertEquals(0xFFB45309.toInt(), conversationAvatarBackgroundColor(roomKey))
        assertEquals(conversationAvatarBackgroundColor(dmKey), conversationAvatarBackgroundColor(dmKey))

        val icon = createConversationAvatarIcon(displayName = "Maya", colorKey = dmKey)
        assertEquals(IconCompat.TYPE_BITMAP, icon.type)
        val bitmap = createConversationAvatarBitmap(displayName = "Maya", colorKey = dmKey)
        val cachedBitmap = createConversationAvatarBitmap(displayName = "Maya", colorKey = dmKey)
        assertEquals(64, bitmap.width)
        assertEquals(64, bitmap.height)
        assertFalse(bitmap.isMutable)
        assertSame(bitmap, cachedBitmap)
        val centerAlpha = android.graphics.Color.alpha(bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
        val cornerAlpha = android.graphics.Color.alpha(bitmap.getPixel(0, 0))
        assertEquals(255, centerAlpha)
        assertEquals(0, cornerAlpha)
    }

    @Test
    fun publishSendMessageExcludesUnslottedChannelsAndPublishesSlottedChannels() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val radioId = Uuid.normalized("E1000000-0000-0000-0000-000000000001")
        val slottedId = Uuid.normalized("E1000000-0000-0000-0000-000000000010")
        val unslottedId = Uuid.normalized("E1000000-0000-0000-0000-000000000011")
        val coordinator = DynamicShortcutCoordinator(
            context = app,
            maxPerActivity = { 15 },
            manifestShortcutCount = { 3 },
        )
        val slotted = ChannelDto(
            id = slottedId,
            radioID = radioId,
            name = "#mesh",
            secret = ByteArray(16) { 0x11 },
            isEnabled = true,
            unreadCount = 0,
            slotIndex = 1,
            kind = ChannelKind.HASHTAG,
        )
        val unslotted = ChannelDto(
            id = unslottedId,
            radioID = radioId,
            name = "#archived",
            secret = ByteArray(16) { 0x22 },
            isEnabled = true,
            unreadCount = 0,
            slotIndex = null,
            kind = ChannelKind.HASHTAG,
        )

        coordinator.publishSendMessage(contacts = emptyList(), channels = listOf(slotted, unslotted))

        val published = ShortcutManagerCompat.getDynamicShortcuts(app)
        assertEquals(
            listOf(SEND_MESSAGE_SHORTCUT_ID_PREFIX + slottedId.value),
            published.map { it.id },
        )
        assertTrue(published.none { it.id == SEND_MESSAGE_SHORTCUT_ID_PREFIX + unslottedId.value })
    }
}
