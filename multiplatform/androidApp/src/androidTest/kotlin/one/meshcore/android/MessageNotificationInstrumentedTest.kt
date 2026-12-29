package one.meshcore.android

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.model.Uuid
import one.meshcore.notification.ChannelMessageNotification
import one.meshcore.notification.ConversationKey
import one.meshcore.notification.DirectMessageNotification
import one.meshcore.notification.NotificationChannelKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessageNotificationInstrumentedTest {
    @get:Rule
    val postNotifications: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)

    @After
    fun tearDown() = manager.cancelAll()

    @Test
    fun channelsAreCreated() {
        MessageNotificationChannels.ensureChannels(context)
        assertTrue(manager.getNotificationChannel(MessageNotificationChannels.MESSAGES_CHANNEL_ID) != null)
        assertTrue(manager.getNotificationChannel(MessageNotificationChannels.MENTIONS_CHANNEL_ID) != null)
    }

    @Test
    fun directMessageNotificationIsPostedAndStacksPerConversation() = runBlocking {
        val poster = AndroidNotificationPoster(context, this)
        val contactID = Uuid.normalized("00000000-0000-0000-0000-0000000000AA")
        val conversationTag = ConversationKey.direct(contactID).value
        val firstMessageID = Uuid.normalized("00000000-0000-0000-0000-000000000001")
        val secondMessageID = Uuid.normalized("00000000-0000-0000-0000-000000000003")
        poster.postDirect(
            DirectMessageNotification(
                contactID = contactID,
                messageID = firstMessageID,
                title = "Alice",
                body = "hello from the mesh",
                playSound = false,
                channelKey = NotificationChannelKey.MESSAGES,
            ),
        )
        assertTrue("direct notification should reach the shade", awaitPosted(conversationTag))

        poster.postDirect(
            DirectMessageNotification(
                contactID = contactID,
                messageID = secondMessageID,
                title = "Alice",
                body = "second line",
                playSound = false,
                channelKey = NotificationChannelKey.MESSAGES,
            ),
        )
        val stacked = awaitNotificationWithMessageCount(conversationTag, expectedCount = 2)
        assertNotNull("stacked MessagingStyle notification should be present", stacked)
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(stacked!!)
        assertEquals(
            listOf("hello from the mesh", "second line"),
            style?.messages?.map { it.text?.toString() },
        )
        assertEquals(conversationTag, stacked.shortcutId)
    }

    @Test
    fun channelMessageNotificationIsPosted() = runBlocking {
        val poster = AndroidNotificationPoster(context, this)
        val radioID = Uuid.normalized("00000000-0000-0000-0000-0000000000BB")
        val channelID = Uuid.normalized("00000000-0000-0000-0000-0000000000CC")
        val conversationTag = ConversationKey.channel(radioID, channelID = channelID).value
        val messageID = Uuid.normalized("00000000-0000-0000-0000-000000000002")
        poster.postChannel(
            ChannelMessageNotification(
                radioID = radioID,
                channelID = channelID,
                messageID = messageID,
                title = "General",
                body = "Bob: hi all",
                senderName = "Bob",
                messageText = "hi all",
                playSound = false,
                channelKey = NotificationChannelKey.MESSAGES,
            ),
        )
        assertTrue("channel notification should reach the shade", awaitPosted(conversationTag))
        poster.removeDeliveredForChannel(radioID, channelID = channelID)
        assertTrue("channel notification should be cleared", awaitPosted(conversationTag, expected = false))
    }

    private suspend fun awaitPosted(tag: String, expected: Boolean = true): Boolean {
        val settled = withTimeoutOrNull(TIMEOUT_MS) {
            while (isPosted(tag) != expected) kotlinx.coroutines.delay(POLL_MS)
            true
        }
        return settled == true
    }

    private suspend fun awaitNotificationWithMessageCount(tag: String, expectedCount: Int) =
        withTimeoutOrNull(TIMEOUT_MS) {
            while (true) {
                val notification = manager.activeNotifications.firstOrNull {
                    it.tag == tag && it.id == NotificationActionReceiver.MESSAGE_NOTIFICATION_ID
                }?.notification
                val count = notification
                    ?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it) }
                    ?.messages
                    ?.size
                if (count == expectedCount) return@withTimeoutOrNull notification
                kotlinx.coroutines.delay(POLL_MS)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }

    private fun isPosted(tag: String): Boolean = manager.activeNotifications.any {
        it.tag == tag && it.id == NotificationActionReceiver.MESSAGE_NOTIFICATION_ID
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val POLL_MS = 50L
    }
}
