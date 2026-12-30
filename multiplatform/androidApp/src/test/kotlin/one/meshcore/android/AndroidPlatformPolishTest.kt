package one.meshcore.android

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.companion.DevicePresenceEvent
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import androidx.core.app.NotificationCompat
import dev.zacsweers.metro.createGraphFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import one.meshcore.android.di.AndroidAppGraph
import one.meshcore.connection.CompanionAssociateResult
import one.meshcore.model.Uuid
import one.meshcore.notification.ConversationKey
import one.meshcore.notification.QuickReplyFailedNotification
import one.meshcore.notification.ReactionNotification
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.stores.RustRoomMembershipStore
import one.meshcore.testing.backup.writeCompressedBackupFixture
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testMessageDto
import one.meshcore.testing.testRoomMembershipDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AssociationInfoBuilder
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AndroidPlatformPolishTest {
    @Test
    @Config(sdk = [31])
    fun appLocaleHelperRoutesPre33ToInAppPickerAndAppliesAppCompatLocales() {
        assertFalse(shouldUseSystemAppLocaleSettings(32))
        assertTrue(shouldUseSystemAppLocaleSettings(33))
        assertTrue(SUPPORTED_APP_LANGUAGE_TAGS.containsAll(listOf("en", "de", "fr", "zh-CN", "uk")))

        applyAppLanguageTag("fr")
        assertEquals("fr", currentAppLanguageTag())

        applyAppLanguageTag(null)
        assertNull(currentAppLanguageTag())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun notificationClearReplySpinnerRePostsWithOnlyAlertOnce() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val poster = AndroidNotificationPoster(
            context = app,
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        val contactId = Uuid.random()
        val messageId = Uuid.random()
        poster.postDirect(
            one.meshcore.notification.DirectMessageNotification(
                contactID = contactId,
                messageID = messageId,
                title = "Alice",
                body = "Hello mesh",
                playSound = false,
                channelKey = one.meshcore.notification.NotificationChannelKey.MESSAGES,
            ),
        )
        advanceUntilIdle()
        poster.clearReplySpinner(one.meshcore.notification.ConversationKey.direct(contactId))
        advanceUntilIdle()
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val posted = shadowOf(manager).allNotifications.firstOrNull {
            it.extras.getString(Notification.EXTRA_TITLE) == "Alice"
        }
        assertNotNull(posted)
        assertTrue((posted!!.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0)
    }

    @Test
    fun companionCancellationInvokesLauncherWithoutCallingDeprecatedActivityStartIntentSender() {
        val app = RuntimeEnvironment.getApplication()
        val registry = AndroidCompanionDeviceRegistry(context = app)

        registry.launchCancellationIntentSender = {}
        val attempt = registry.attemptGate.begin()
        registry.chooserAttempt = attempt
        registry.cancelAssociate()
        assertNull(registry.chooserAttempt)
        assertEquals(0, registry.associations().size)
    }

    @Test
    @Config(sdk = [36])
    fun api36DevicePresenceTypesAndRequestBuilderOperateCleanly() {
        val request = ObservingDevicePresenceRequest.Builder()
            .setAssociationId(7)
            .build()
        assertEquals(7, request.associationId)

        val event = DevicePresenceEvent(7, DevicePresenceEvent.EVENT_BLE_APPEARED, null)
        assertEquals(7, event.associationId)
        assertEquals(DevicePresenceEvent.EVENT_BLE_APPEARED, event.event)
    }

    @Test
    fun postReactionSetsPrivateVisibilityMessageCategoryAndPublicVersionIncludingSummary() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val host = AndroidNotificationHost(context = app, scope = scope)
            val posts = AndroidNotificationPosts(host)
            val contactId = Uuid("00000000-0000-0000-0000-000000000001")
            val messageId = Uuid("00000000-0000-0000-0000-000000000002")
            val radioId = Uuid("00000000-0000-0000-0000-000000000003")

            posts.postReaction(
                ReactionNotification(
                    reactorName = "Alice",
                    emoji = "👍",
                    messagePreview = "Secret mesh payload",
                    messageID = messageId,
                    contactID = contactId,
                    channelID = null,
                    radioID = radioId,
                    playSound = true,
                ),
            )

            val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val posted = shadowOf(manager).allNotifications.filter {
                it.channelId == MessageNotificationChannels.REACTIONS_CHANNEL_ID
            }
            assertEquals(2, posted.size)
            val conversationKey = one.meshcore.notification.ConversationKey.direct(contactId)
            val expectedGroup = reactionGroupKey(conversationKey)
            for (notification in posted) {
                assertEquals(Notification.CATEGORY_MESSAGE, notification.category)
                assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
                assertEquals(expectedGroup, notification.group)
                assertNotNull(notification.publicVersion)
            }

            host.clearConversation(conversationKey)
            val remainingReactions = shadowOf(manager).allNotifications.filter {
                it.channelId == MessageNotificationChannels.REACTIONS_CHANNEL_ID
            }
            assertEquals(0, remainingReactions.size)
        } finally {
            scope.cancel()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun appendOutgoingReplyUpdatesActiveNotificationWithoutCancellingIt() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val poster = AndroidNotificationPoster(
            context = app,
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        val contactId = Uuid.random()
        val key = one.meshcore.notification.ConversationKey.direct(contactId)
        poster.postDirect(
            one.meshcore.notification.DirectMessageNotification(
                contactID = contactId,
                messageID = Uuid.random(),
                title = "Bob",
                body = "Incoming",
                playSound = false,
                channelKey = one.meshcore.notification.NotificationChannelKey.MESSAGES,
            ),
        )
        advanceUntilIdle()

        poster.appendOutgoingReply(key, "Roger")
        advanceUntilIdle()

        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val active = manager.activeNotifications.firstOrNull { it.tag == key.value }
        assertNotNull(active)
        val style = androidx.core.app.NotificationCompat.MessagingStyle
            .extractMessagingStyleFromNotification(active!!.notification)
        assertNotNull(style)
        assertTrue(style!!.messages.any { it.text.toString() == "Roger" })
        assertEquals(NOTIFICATION_ACCENT_COLOR, active.notification.color)
        val incomingIcon = style.messages.first().person?.icon
        assertNotNull(incomingIcon)
        assertEquals(androidx.core.graphics.drawable.IconCompat.TYPE_BITMAP, incomingIcon!!.type)
    }

    @Test
    fun tapAndActionPendingIntentsSeparateReactionsAndReuseConversationSlotAcrossMessages() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val host = AndroidNotificationHost(context = app, scope = scope)
            val key = one.meshcore.notification.ConversationKey.direct(Uuid.random())
            val firstMsg = Uuid.random()
            val secondMsg = Uuid.random()

            val messageTap = host.tapIntent(key)
            val firstReactionTap = host.tapIntent(key, scrollToMessageID = firstMsg)
            val secondReactionTap = host.tapIntent(key, scrollToMessageID = secondMsg)
            assertFalse(messageTap == firstReactionTap)
            assertFalse(firstReactionTap == secondReactionTap)
            assertEquals(
                firstMsg.value,
                shadowOf(firstReactionTap).savedIntent.getStringExtra(NotificationActionReceiver.EXTRA_MESSAGE_ID),
            )
            assertEquals(
                secondMsg.value,
                shadowOf(secondReactionTap).savedIntent.getStringExtra(NotificationActionReceiver.EXTRA_MESSAGE_ID),
            )

            val firstMarkRead = host.markReadAction(key, firstMsg).actionIntent
            val secondMarkRead = host.markReadAction(key, secondMsg).actionIntent
            assertEquals(firstMarkRead, secondMarkRead)

            val radioId = Uuid.random()
            val channelA = ConversationKey.channel(radioId, Uuid.random())
            val channelB = ConversationKey.channel(radioId, Uuid.random())
            val tapA1 = host.tapIntent(channelA)
            val tapA2 = host.tapIntent(channelA)
            val tapB = host.tapIntent(channelB)
            assertEquals(tapA1, tapA2)
            assertFalse(tapA1 == tapB)
            assertEquals(
                channelA.value,
                shadowOf(tapA1).savedIntent.getStringExtra(NotificationActionReceiver.EXTRA_CONVERSATION_KEY),
            )
            assertEquals(
                channelB.value,
                shadowOf(tapB).savedIntent.getStringExtra(NotificationActionReceiver.EXTRA_CONVERSATION_KEY),
            )
            assertFalse(
                host.replyAction(channelA).actionIntent == host.replyAction(channelB).actionIntent,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    @Config(sdk = [28])
    fun deterministicRequestCodesAndApi28IntentIdentitySurviveRestartWithoutCollision() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val firstScope = CoroutineScope(SupervisorJob())
        val secondScope = CoroutineScope(SupervisorJob())
        try {
            val hostA = AndroidNotificationHost(context = app, scope = firstScope)
            val hostB = AndroidNotificationHost(context = app, scope = secondScope)
            val radioId = Uuid.random()
            val convoA = ConversationKey.channel(radioId, Uuid.random())
            val convoB = ConversationKey.channel(radioId, Uuid.random())

            val keyA = NotificationRequestKey.Tap(convoA)
            val keyB = NotificationRequestKey.Tap(convoB)
            assertEquals(hostA.requestCodeFor(keyA), hostB.requestCodeFor(keyA))
            assertFalse(hostA.requestCodeFor(keyA) == hostB.requestCodeFor(keyB))
            assertFalse(
                hostA.requestCodeFor(NotificationRequestKey.Reply(convoA, isRetry = false)) ==
                    hostB.requestCodeFor(NotificationRequestKey.Reply(convoA, isRetry = true)),
            )

            val tapA = hostA.tapIntent(convoA)
            val tapB = hostB.tapIntent(convoB)
            assertFalse(tapA == tapB)
            assertFalse(shadowOf(tapA).savedIntent.filterEquals(shadowOf(tapB).savedIntent))
            assertEquals(
                convoA.value,
                shadowOf(tapA).savedIntent.getStringExtra(NotificationActionReceiver.EXTRA_CONVERSATION_KEY),
            )
            assertEquals(
                convoB.value,
                shadowOf(tapB).savedIntent.getStringExtra(NotificationActionReceiver.EXTRA_CONVERSATION_KEY),
            )

            val replyA = hostA.replyAction(convoA).actionIntent
            val replyB = hostB.replyAction(convoB).actionIntent
            val markReadA = hostA.markReadAction(convoA).actionIntent
            val markReadB = hostB.markReadAction(convoB).actionIntent
            assertFalse(replyA == replyB)
            assertFalse(markReadA == markReadB)
            assertFalse(shadowOf(replyA).savedIntent.filterEquals(shadowOf(replyB).savedIntent))
            assertFalse(shadowOf(markReadA).savedIntent.filterEquals(shadowOf(markReadB).savedIntent))
        } finally {
            firstScope.cancel()
            secondScope.cancel()
        }
    }

    @Test
    fun postQuickReplyFailedNotificationAttachesActionsForDirectAndChannelOnly() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val host = AndroidNotificationHost(context = app, scope = scope)
            val posts = AndroidNotificationPosts(host)
            val radioId = Uuid.random()
            val directKey = ConversationKey.direct(Uuid.random())
            val channelKey = ConversationKey.channel(radioId, channelID = Uuid.random())
            val roomKey = ConversationKey.room(Uuid.random())

            posts.postQuickReplyFailed(QuickReplyFailedNotification(directKey, "Alice"))
            posts.postQuickReplyFailed(QuickReplyFailedNotification(channelKey, "#mesh"))
            posts.postQuickReplyFailed(QuickReplyFailedNotification(roomKey, "Relay Room"))

            val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val byTag = manager.activeNotifications.associateBy { it.tag }

            val directNotification = checkNotNull(byTag[NotificationActionReceiver.quickReplyFailedTag(directKey)])
                .notification
            assertEquals(2, directNotification.actions?.size ?: 0)
            assertEquals(
                listOf(
                    NotificationCompat.Action.SEMANTIC_ACTION_REPLY,
                    NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ,
                ),
                (0 until 2).map { NotificationCompat.getAction(directNotification, it)!!.semanticAction },
            )

            val channelNotification = checkNotNull(byTag[NotificationActionReceiver.quickReplyFailedTag(channelKey)])
                .notification
            assertEquals(2, channelNotification.actions?.size ?: 0)
            assertEquals(
                listOf(
                    NotificationCompat.Action.SEMANTIC_ACTION_REPLY,
                    NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ,
                ),
                (0 until 2).map { NotificationCompat.getAction(channelNotification, it)!!.semanticAction },
            )

            val roomNotification = checkNotNull(byTag[NotificationActionReceiver.quickReplyFailedTag(roomKey)])
                .notification
            assertTrue(roomNotification.actions == null || roomNotification.actions.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    @Config(
        sdk = [35],
        application = Application::class,
        instrumentedPackages = ["org.maplibre.android"],
        shadows = [ShadowMapLibre::class],
    )
    fun roomMarkAsReadNotificationResetsRoomUnreadWithoutMarkingMessagesTable() {
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        try {
            runTest(mainDispatcher) {
                val graph = createGraphFactory<AndroidAppGraph.Factory>().create(RuntimeEnvironment.getApplication())
                try {
                    graph.appSessionCoordinator.awaitInitialOfflineData()
                    val radioId = Uuid.normalized("C1000000-0000-0000-0000-000000000001")
                    val deviceId = Uuid.normalized("C1000000-0000-0000-0000-000000000002")
                    val sessionId = Uuid.normalized("C1000000-0000-0000-0000-000000000003")
                    val messageId = Uuid.normalized("C1000000-0000-0000-0000-000000000004")

                    graph.rustRuntimeController.stagingDir.mkdirs()
                    val archive = File.createTempFile(
                        "room-mark-read-",
                        ".mc1backup",
                        graph.rustRuntimeController.stagingDir,
                    )
                    try {
                        archive.writeCompressedBackupFixture(
                            devices = listOf(testDeviceDto(radioID = radioId, nodeName = "Radio")),
                            messages = listOf(testMessageDto(id = messageId, radioID = radioId)),
                            roomMemberships = listOf(
                                testRoomMembershipDto(id = sessionId, radioID = radioId, unreadCount = 3),
                            ),
                        )
                        val coordinator = graph.rustRuntimeController.awaitBackupCoordinator()
                        val staged = coordinator.stageHandleFromPath(archive.absolutePath)
                        coordinator.commitHandle(staged, localUserDefaults = null)
                    } finally {
                        archive.delete()
                    }

                    val hostProvider = RustRuntimeHostProvider { graph.rustRuntimeController.awaitHost() }
                    val roomStore = RustRoomMembershipStore(hostProvider)
                    assertEquals(3, roomStore.fetchMembershipById(sessionId)?.unreadCount)

                    graph.notificationActionsController
                        .handleNotificationMarkAsRead(ConversationKey.room(sessionId), messageID = messageId)
                        .join()

                    val updatedSession = roomStore.fetchMembershipById(sessionId)
                    assertEquals(0, updatedSession?.unreadCount)
                    assertEquals(false, updatedSession?.hasUnreadReminder)
                } finally {
                    withContext(NonCancellable) {
                        graph.appScope.coroutineContext.job.cancelAndJoin()
                        graph.rustRuntimeController.close()
                    }
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun statusNotificationsSetExplicitIconsCategoryAndDisableChannelBadges() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val scope = CoroutineScope(SupervisorJob())
        try {
            MessageNotificationChannels.ensureChannels(app)
            val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val lowBatteryChannel = manager.getNotificationChannel(
                MessageNotificationChannels.LOW_BATTERY_CHANNEL_ID,
            )
            assertFalse(lowBatteryChannel.canShowBadge())
            val discoveryChannel = manager.getNotificationChannel(
                MessageNotificationChannels.DISCOVERY_CHANNEL_ID,
            )
            assertFalse(discoveryChannel.canShowBadge())

            val host = AndroidNotificationHost(context = app, scope = scope)
            val posts = AndroidNotificationPosts(host)
            posts.postLowBattery(
                one.meshcore.notification.LowBatteryNotification(
                    deviceName = "Relay-1",
                    batteryPercentage = 12,
                    playSound = false,
                ),
            )
            posts.postNewContact(
                one.meshcore.notification.NewContactNotification(
                    contactID = Uuid.random(),
                    contactName = "Scout",
                    contactType = one.meshcore.model.ContactType.CHAT,
                    playSound = false,
                ),
            )
            val notifications = shadowOf(manager).allNotifications
            val lowBattery = notifications.first {
                it.channelId == MessageNotificationChannels.LOW_BATTERY_CHANNEL_ID
            }
            assertEquals(Notification.CATEGORY_STATUS, lowBattery.category)
            assertEquals(R.drawable.ic_stat_error, lowBattery.smallIcon.resId)
            assertEquals(NOTIFICATION_ACCENT_COLOR, lowBattery.color)
            assertEquals(NOTIFICATION_ACCENT_COLOR, lowBattery.publicVersion.color)
            assertNotNull(lowBattery.publicVersion)

            val discovery = notifications.first {
                it.channelId == MessageNotificationChannels.DISCOVERY_CHANNEL_ID
            }
            assertEquals(Notification.CATEGORY_STATUS, discovery.category)
            assertEquals(R.drawable.ic_stat_meshcore, discovery.smallIcon.resId)
            assertEquals(NOTIFICATION_ACCENT_COLOR, discovery.color)
            assertEquals(NOTIFICATION_ACCENT_COLOR, discovery.publicVersion.color)
            assertNotNull(discovery.publicVersion)
        } finally {
            scope.cancel()
        }
    }

    @Test
    @Config(sdk = [33])
    fun companionAssociationCatalogNormalizesLowercaseMacForBluetoothAdapter() {
        val context: Context = RuntimeEnvironment.getApplication()
        val registry = AndroidCompanionDeviceRegistry { null }
        val info = AssociationInfoBuilder.newBuilder()
            .setId(1)
            .setPackageName(context.packageName)
            .setDeviceMacAddress("aa:bb:cc:dd:ee:ff")
            .setDisplayName("Ada")
            .build()

        val handle = registry.associationHandle(info)
        assertEquals("AA:BB:CC:DD:EE:FF", handle)
        val result = registry.fromInfo(info)
        assertEquals(
            CompanionAssociateResult.Associated(
                one.meshcore.connection.CompanionAssociation("AA:BB:CC:DD:EE:FF", "Ada"),
            ),
            result,
        )
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        if (adapter != null) {
            assertEquals("AA:BB:CC:DD:EE:FF", adapter.getRemoteDevice(handle).address)
        }
    }

    @Test
    fun classifyCompanionCallbackFailureMapsCancellationAndOtherErrors() {
        assertEquals(CompanionAssociateResult.Cancelled, classifyCompanionCallbackFailure("user_rejected"))
        assertEquals(CompanionAssociateResult.Cancelled, classifyCompanionCallbackFailure("canceled"))
        assertEquals(CompanionAssociateResult.Cancelled, classifyCompanionCallbackFailure("  CANCELLED "))
        assertEquals(
            CompanionAssociateResult.Failed("discovery_timeout"),
            classifyCompanionCallbackFailure("discovery_timeout"),
        )
    }

    @Test
    @Config(sdk = [36])
    fun radioPresenceServiceSkipsDeprecatedOnDeviceAppearedOnApi36() {
        val service = RadioPresenceService()
        @Suppress("DEPRECATION")
        service.onDeviceAppeared("AA:BB:CC:DD:EE:FF")
    }
}
