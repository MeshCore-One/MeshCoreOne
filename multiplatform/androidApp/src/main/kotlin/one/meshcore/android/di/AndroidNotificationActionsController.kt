package one.meshcore.android.di

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.android.AndroidNotificationPoster
import one.meshcore.android.DynamicShortcutCoordinator
import one.meshcore.android.notificationQuickReplySent
import one.meshcore.android.quickReplyReadiness
import one.meshcore.app.AppLifecycleController
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.channel.channelDisplayName
import one.meshcore.chat.ChannelMessageEnvelope
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatDraftEditors
import one.meshcore.chat.ChatThreadStore
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.DirectMessageEnvelope
import one.meshcore.chat.MessageServiceException
import one.meshcore.chat.createPendingChannelMessage
import one.meshcore.chat.createPendingMessage
import one.meshcore.chat.enqueueChannel
import one.meshcore.chat.enqueueDM
import one.meshcore.chat.sendChannelMessage
import one.meshcore.chat.sendDirectMessage
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.ConnectionIntentStore
import one.meshcore.connection.lastConnectedDeviceId
import one.meshcore.contact.ContactStore
import one.meshcore.contact.getContactByID
import one.meshcore.di.AppCoroutineScope
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.IoDispatcher
import one.meshcore.di.ListInvalidationBus
import one.meshcore.di.MainDispatcher
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.navigation.DeepLinkRouter
import one.meshcore.navigation.MeshCoreDeepLink
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.NotificationConversationOpen
import one.meshcore.navigation.PendingExternalUrl
import one.meshcore.navigation.SendMessageShortcutOutcome
import one.meshcore.navigation.ShortcutEnqueue
import one.meshcore.navigation.enqueueSendMessageShortcut
import one.meshcore.navigation.isSendMessageRadioReady
import one.meshcore.navigation.navigateToChannel
import one.meshcore.navigation.navigateToChat
import one.meshcore.navigation.navigateToContactDetail
import one.meshcore.navigation.navigateToContacts
import one.meshcore.navigation.navigateToDiscovery
import one.meshcore.navigation.navigateToRoom
import one.meshcore.navigation.openDirectNotification
import one.meshcore.navigation.resolveChannelTarget
import one.meshcore.navigation.resolveContactTarget
import one.meshcore.navigation.sendMessageShortcutSpecs
import one.meshcore.navigation.stageSharedText
import one.meshcore.notification.ConversationKey
import one.meshcore.notification.ConversationTarget
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.channelRowIdForNotification
import one.meshcore.notification.markReadChatConversation
import one.meshcore.notification.postQuickReplyFailed
import one.meshcore.notification.removeDeliveredForChannel
import one.meshcore.notification.saveQuickReplyDraft
import one.meshcore.notification.sendQuickReplyOnRadio
import one.meshcore.prefs.PreferencesStore
import one.meshcore.room.RoomReadStore
import one.meshcore.runLoggedException
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.rustffi.toFfiBytes
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.PersistentLogger
import one.meshcore.suspendRunCatchingException
import one.meshcore.transport.withOptionalWakeLock
import one.meshcore.ui.formatTemplate
import uniffi.mc1_ffi.FfiStoreMutation
import kotlin.time.Duration.Companion.seconds
import one.meshcore.core.resources.R as CoreR
import uniffi.mc1_store.SearchConversationKind as RustSearchConversationKind
private const val NOTIFICATION_READ_PERSIST_FAILED = "Notification read state update failed"
private const val QUICK_REPLY_WAKE_LOCK_TAG = "meshcore:quick-reply"
private val QUICK_REPLY_WAKE_LOCK_TIMEOUT = 30.seconds

@Inject
@SingleIn(AppScope::class)
class AndroidNotificationActionsController(
    private val appContext: Context,
    @param:AppCoroutineScope private val appScope: CoroutineScope,
    private val rustHostProvider: RustRuntimeHostProvider,
    private val channels: AppRuntimeChannels,
    private val activePartition: ActivePartitionTracker,
    private val deviceStore: RustDeviceStore,
    private val preferences: PreferencesStore,
    private val contactStore: ContactStore,
    private val conversationListStore: ConversationListStore,
    private val roomReadStore: RoomReadStore,
    private val radioTransport: AndroidRadioTransport,
    private val connectionIntentStore: ConnectionIntentStore,
    private val notificationCoordinator: NotificationCoordinator,
    val notificationPoster: AndroidNotificationPoster,
    private val pendingExternalUrl: PendingExternalUrl,
    private val deepLinkRouter: DeepLinkRouter,
    private val navigationCoordinator: NavigationCoordinator,
    private val listInvalidationBus: ListInvalidationBus,
    // Keep Lazy: AppLifecycleController -> AppLifecycleHooks (AndroidRuntimeHooks) -> this controller.
    private val appLifecycleController: Lazy<AppLifecycleController>,
    private val appSessionCoordinator: Lazy<AppSessionCoordinator>,
    val shortcutCoordinator: DynamicShortcutCoordinator,
    private val chatDraftEditors: ChatDraftEditors,
    private val transportPorts: Lazy<HostTransportCapabilities>,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    @param:MainDispatcher private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    private val logger = PersistentLogger(appScope, category = "Notifications")

    fun submitDeepLink(url: String) = pendingExternalUrl.submit(url)

    fun submitConversationOpen(conversationKey: String, messageId: String? = null) =
        channels.pendingConversationOpen.submit(NotificationConversationOpen(conversationKey, messageId))

    fun submitContactOpen(contactId: String) = channels.pendingContactOpen.submit(contactId)

    fun routeExternal(url: String) {
        appScope.launch { deepLinkRouter.routeExternalOpen(url) }
    }

    fun openConversationFromNotification(open: NotificationConversationOpen) {
        appScope.launch(ioDispatcher) {
            appSessionCoordinator.value.awaitInitialOfflineData()
            val target = ConversationKey(open.conversationKey).target() ?: return@launch
            when (target) {
                is ConversationTarget.Direct -> {
                    notificationCoordinator.removeDeliveredForContact(target.contactID)
                    withContext(mainDispatcher) {
                        navigationCoordinator.openDirectNotification(open)
                    }
                }
                is ConversationTarget.Channel -> {
                    notificationCoordinator.removeDeliveredForChannel(target.radioID, target.channelIndex)
                    val channels = conversationListStore.fetchChannels(target.radioID)
                    val channelId = channelRowIdForNotification(channels, target.channelIndex)?.value
                    if (channelId != null) {
                        withContext(mainDispatcher) {
                            navigationCoordinator.navigateToChannel(
                                channelId = channelId,
                                scrollToMessageId = open.messageId,
                            )
                        }
                    }
                }
                is ConversationTarget.Room -> {
                    notificationPoster.removeDeliveredForRoom(target.sessionID)
                    val session = roomReadStore.fetchSessionById(target.sessionID)
                    withContext(mainDispatcher) {
                        navigationCoordinator.navigateToRoom(
                            sessionId = target.sessionID.value,
                            isConnected = session?.isConnected ?: false,
                        )
                    }
                }
            }
            notificationCoordinator.updateBadge()
        }
    }

    fun openContactFromNotification(contactIdString: String) {
        appScope.launch(ioDispatcher) {
            appSessionCoordinator.value.awaitInitialOfflineData()
            val contactId = try {
                Uuid.normalized(contactIdString)
            } catch (_: IllegalArgumentException) {
                null
            }
            val exists = contactId != null && contactStore.fetchContact(contactId) != null
            if (exists) {
                withContext(mainDispatcher) {
                    navigationCoordinator.navigateToContactDetail(contactId.value)
                }
                return@launch
            }
            val device = radioTransport.radioId?.let { deviceStore.fetchDeviceByRadioId(it) }
                ?: preferences.lastConnectedDeviceId()?.let { deviceStore.fetchDeviceById(it) }
            if (device?.manualAddContacts == true) {
                withContext(mainDispatcher) {
                    navigationCoordinator.navigateToDiscovery()
                }
                return@launch
            }
            if (contactId == null) return@launch
            withContext(mainDispatcher) {
                navigationCoordinator.navigateToContacts()
            }
        }
    }

    fun submitDirectShare(shortcutId: String, sharedText: String) {
        if (sharedText.isBlank()) return
        appScope.launch(ioDispatcher) {
            handleDirectShare(shortcutId, sharedText)
        }
    }

    internal suspend fun handleDirectShare(shortcutId: String, sharedText: String) {
        appSessionCoordinator.value.awaitInitialOfflineData()
        val transport = radioTransport
        val activeRadioId = transport.radioId ?: activePartition.currentRadioId()
        if (activeRadioId == null) {
            withContext(mainDispatcher) { navigationCoordinator.stageSharedText(sharedText) }
            return
        }
        when (val target = ConversationKey(shortcutId).target()) {
            is ConversationTarget.Direct -> {
                val contact = contactStore.fetchContact(target.contactID)
                    ?.takeIf { it.radioID == activeRadioId && it.typeRawValue == ContactType.CHAT.raw }
                if (contact == null) {
                    withContext(mainDispatcher) { navigationCoordinator.stageSharedText(sharedText) }
                    return
                }
                val chatId = ChatConversationID.dm(activeRadioId, contact.id)
                stageOrPreserveDraft(chatId, sharedText) {
                    navigationCoordinator.navigateToChat(contactId = contact.id.value)
                }
            }
            is ConversationTarget.Channel -> {
                if (target.radioID != activeRadioId) {
                    withContext(mainDispatcher) { navigationCoordinator.stageSharedText(sharedText) }
                    return
                }
                val channelsList = conversationListStore.fetchChannels(activeRadioId)
                val channel = channelsList.firstOrNull { it.index == target.channelIndex && it.isEnabled }
                if (channel == null) {
                    withContext(mainDispatcher) { navigationCoordinator.stageSharedText(sharedText) }
                    return
                }
                val chatId = ChatConversationID.channel(activeRadioId, channel.index)
                stageOrPreserveDraft(chatId, sharedText) {
                    navigationCoordinator.navigateToChannel(channelId = channel.id.value)
                }
            }
            is ConversationTarget.Room, null -> {
                withContext(mainDispatcher) { navigationCoordinator.stageSharedText(sharedText) }
            }
        }
    }

    private suspend fun stageOrPreserveDraft(chatId: ChatConversationID, sharedText: String, openTarget: () -> Unit) {
        val editor = withContext(mainDispatcher) { chatDraftEditors.editor(chatId) }
        editor.awaitInitialized()
        val applied = withContext(mainDispatcher) {
            if (editor.text.value.isNotBlank()) {
                navigationCoordinator.stageSharedText(sharedText)
                false
            } else {
                editor.setText(sharedText)
                openTarget()
                true
            }
        }
        if (applied) {
            editor.flush()
        }
    }

    fun handleNotificationQuickReply(key: ConversationKey, text: String, messageID: Uuid? = null): Job =
        appScope.launch(ioDispatcher) {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) {
                withContext(NonCancellable) {
                    notificationPoster.clearReplySpinner(key)
                }
                return@launch
            }
            if (shouldShortCircuitDisconnectedQuickReply()) {
                try {
                    appSessionCoordinator.value.awaitInitialOfflineData()
                    val conversation = quickReplyConversationInfo(key) ?: return@launch
                    notificationCoordinator.saveQuickReplyDraft(key, trimmed, conversation.radioID)
                    notificationCoordinator.postQuickReplyFailed(key, conversation.name)
                } finally {
                    withContext(NonCancellable) {
                        notificationPoster.clearReplySpinner(key)
                    }
                }
                return@launch
            }
            transportPorts.value.wakeLockGuard.withOptionalWakeLock(
                QUICK_REPLY_WAKE_LOCK_TAG,
                QUICK_REPLY_WAKE_LOCK_TIMEOUT,
            ) {
                var spinnerHandled = false
                try {
                    if (!appLifecycleController.value.hasCompletedActivation) {
                        val activation = withContext(mainDispatcher) {
                            appLifecycleController.value.activateHeadless()
                        }
                        activation.await()
                    }
                    appSessionCoordinator.value.awaitInitialOfflineData()
                    val conversation = quickReplyConversationInfo(key) ?: return@withOptionalWakeLock
                    val sent = notificationQuickReplySent { trySendQuickReply(key, trimmed) }
                    if (sent) {
                        clearUnreadAfterQuickReply(key, messageID)
                        notificationPoster.appendOutgoingReply(key, trimmed)
                        spinnerHandled = true
                    } else {
                        notificationCoordinator.saveQuickReplyDraft(key, trimmed, conversation.radioID)
                        notificationCoordinator.postQuickReplyFailed(key, conversation.name)
                    }
                } finally {
                    if (!spinnerHandled) {
                        withContext(NonCancellable) {
                            notificationPoster.clearReplySpinner(key)
                        }
                    }
                }
            }
        }

    fun handleNotificationMarkAsRead(key: ConversationKey, messageID: Uuid? = null): Job =
        appScope.launch(ioDispatcher) {
            appSessionCoordinator.value.awaitInitialOfflineData()
            when (val target = key.target()) {
                is ConversationTarget.Direct -> {
                    val contactRadioID = contactStore.fetchContact(target.contactID)?.radioID ?: return@launch
                    if (markReadChatConversation(target, contactRadioID) == null) return@launch
                    markDirectNotificationRead(target.contactID, messageID)
                }
                is ConversationTarget.Channel -> {
                    if (markReadChatConversation(target, contactRadioId = null) == null) return@launch
                    markChannelNotificationRead(target.radioID, target.channelIndex, messageID)
                }
                is ConversationTarget.Room -> {
                    roomReadStore.fetchSessionById(target.sessionID) ?: return@launch
                    runLoggedException(logger::warning, NOTIFICATION_READ_PERSIST_FAILED, fallback = {}) {
                        roomReadStore.resetRoomUnreadCount(target.sessionID)
                    }
                }
                null -> return@launch
            }
            notificationCoordinator.updateBadge()
            listInvalidationBus.notifyChanged()
        }

    suspend fun enqueueSendMessage(request: MeshCoreDeepLink.SendMessage): SendMessageShortcutOutcome {
        appSessionCoordinator.value.awaitInitialOfflineData()
        val transport = radioTransport
        val services = transport.services
        val radioID = transport.radioId ?: activePartition.currentRadioId()
        val contacts = radioID?.let { contactStore.fetchContacts(it) }.orEmpty()
        val channelsList = radioID?.let { conversationListStore.fetchChannels(it) }.orEmpty()
        val resolvedId = when (request.kind) {
            MeshCoreDeepLink.SendMessage.Kind.CONTACT -> resolveContactTarget(request.targetId, contacts)?.id?.value
            MeshCoreDeepLink.SendMessage.Kind.CHANNEL -> resolveChannelTarget(request.targetId, channelsList)?.id?.value
        }
        val outcome = when {
            resolvedId == null -> SendMessageShortcutOutcome.InvalidRecipient
            services == null -> SendMessageShortcutOutcome.MustForeground
            else -> enqueueLiveShortcut(request, resolvedId, services, contacts, channelsList)
        }
        if (outcome == SendMessageShortcutOutcome.Queued) {
            listInvalidationBus.notifyChanged()
            notificationCoordinator.updateBadge()
        }
        return outcome
    }

    fun refreshSendMessageShortcuts() {
        appScope.launch(ioDispatcher) {
            appSessionCoordinator.value.awaitInitialOfflineData()
            val radio = activePartition.currentRadioId()
            if (radio == null) {
                shortcutCoordinator.publishSendMessage(emptyList())
                return@launch
            }
            val contacts = contactStore.fetchContacts(radio)
            val channelsList = conversationListStore.fetchChannels(radio)
            shortcutCoordinator.publishSendMessage(sendMessageShortcutSpecs(contacts, channelsList))
        }
    }

    fun refreshSendAdvertShortcuts() {
        appScope.launch(ioDispatcher) {
            shortcutCoordinator.publishSendAdvert(
                zeroHopLabel = appContext.getString(CoreR.string.tools_intent_advert_reach_zero_hop),
                floodLabel = appContext.getString(CoreR.string.tools_intent_advert_reach_flood),
            )
        }
    }

    private data class QuickReplyConversationInfo(val radioID: Uuid, val name: String)

    private suspend fun shouldShortCircuitDisconnectedQuickReply(): Boolean {
        val transport = radioTransport
        if (transport.services != null && transport.state.value.isReady) return false
        if (appLifecycleController.value.hasCompletedActivation) return true
        return connectionIntentStore.restore().isUserDisconnected || preferences.lastConnectedDeviceId() == null
    }

    private suspend fun quickReplyConversationInfo(key: ConversationKey): QuickReplyConversationInfo? =
        when (val t = key.target()) {
            is ConversationTarget.Direct -> contactStore.fetchContact(t.contactID)?.let { contact ->
                val name = contact.nickname?.takeIf { it.isNotBlank() } ?: contact.name
                QuickReplyConversationInfo(radioID = contact.radioID, name = name)
            }
            is ConversationTarget.Channel -> {
                val stored = conversationListStore.fetchChannels(t.radioID)
                    .firstOrNull { it.index == t.channelIndex }
                val unnamedTemplate = appContext.getString(CoreR.string.chats_channel_default_name)
                val name = channelDisplayName(stored?.name.orEmpty(), t.channelIndex) { index ->
                    formatTemplate(unnamedTemplate, listOf(index))
                }
                QuickReplyConversationInfo(radioID = t.radioID, name = name)
            }
            is ConversationTarget.Room, null -> null
        }

    private suspend fun clearUnreadAfterQuickReply(key: ConversationKey, messageID: Uuid? = null) {
        when (val target = key.target()) {
            is ConversationTarget.Direct -> {
                val contactRadioID = contactStore.fetchContact(target.contactID)?.radioID ?: return
                if (markReadChatConversation(target, contactRadioID) == null) return
                markDirectNotificationRead(target.contactID, messageID)
            }
            is ConversationTarget.Channel -> {
                if (markReadChatConversation(target, contactRadioId = null) == null) return
                markChannelNotificationRead(target.radioID, target.channelIndex, messageID)
            }
            is ConversationTarget.Room, null -> return
        }
        notificationCoordinator.updateBadge()
        listInvalidationBus.notifyChanged()
    }

    private suspend fun markDirectNotificationRead(contactID: Uuid, messageID: Uuid?) {
        if (messageID != null) {
            runLoggedException(logger::warning, NOTIFICATION_READ_PERSIST_FAILED, fallback = {}) {
                rustHostProvider.awaitHost()
                    .applyMutation(FfiStoreMutation.MarkMessageAsRead(messageID.toFfiBytes()))
            }
        }
        val owner = currentCoroutineContext().job
        runLoggedException(logger::warning, NOTIFICATION_READ_PERSIST_FAILED, fallback = {}) {
            if (owner.isActive) {
                contactStore.clearUnreadCount(contactID)
            }
        }
    }

    private suspend fun markChannelNotificationRead(radioID: Uuid, channelIndex: Int, messageID: Uuid?) {
        if (messageID != null) {
            runLoggedException(logger::warning, NOTIFICATION_READ_PERSIST_FAILED, fallback = {}) {
                rustHostProvider.awaitHost()
                    .applyMutation(FfiStoreMutation.MarkMessageAsRead(messageID.toFfiBytes()))
            }
        }
        runLoggedException(logger::warning, NOTIFICATION_READ_PERSIST_FAILED, fallback = {}) {
            val channelID = conversationListStore.fetchChannels(radioID)
                .firstOrNull { it.index == channelIndex }
                ?.id
            if (channelID != null) {
                rustHostProvider.awaitHost().applyMutation(
                    FfiStoreMutation.ClearConversationUnread(
                        RustSearchConversationKind.CHANNEL,
                        channelID.toFfiBytes(),
                    ),
                )
            }
        }
    }

    private suspend fun trySendQuickReply(key: ConversationKey, text: String): Boolean {
        val transport = radioTransport
        val services = transport.services ?: return false
        val target = key.target() ?: return false
        val messageService = services.messageService
        return sendQuickReplyOnRadio(
            target = target,
            fetchContact = { id -> services.contactService.getContactByID(id) },
            isConnectionReady = quickReplyReadiness(
                owner = services,
                currentOwner = { transport.services },
                state = { transport.state.value },
                radioId = { transport.radioId },
            ),
            sendDirect = { contact -> messageService.sendDirectMessage(text, contact) },
            sendChannel = { index, radio -> messageService.sendChannelMessage(text, index, radio) },
        )
    }

    private suspend fun enqueueLiveShortcut(
        request: MeshCoreDeepLink.SendMessage,
        resolvedId: String,
        services: RustHostServices,
        contacts: List<ContactDto>,
        channelsList: List<ChannelDto>,
    ): SendMessageShortcutOutcome {
        val transport = radioTransport
        val radioID = transport.radioId ?: activePartition.currentRadioId()
        val ready = isSendMessageRadioReady(transport.state.value, hasServices = true)
        return try {
            enqueueSendMessageShortcut(
                ShortcutEnqueue(
                    request = request.copy(targetId = resolvedId),
                    radioReady = ready,
                    currentRadioId = radioID,
                    fetchContact = { id ->
                        contacts.firstOrNull { it.id == id } ?: services.contactService.getContactByID(id)
                    },
                    fetchChannel = { id -> channelsList.firstOrNull { it.id == id } },
                    enqueueDm = { contact ->
                        val message = services.messageService.createPendingMessage(request.text, contact)
                        acceptShortcutSend(message.id, services.chatStore) {
                            services.messageService.enqueueDM(
                                DirectMessageEnvelope(
                                    messageID = message.id,
                                    contactID = contact.id,
                                    messageText = message.text,
                                    textType = message.textType,
                                    replyToID = message.replyToID,
                                ),
                            )
                        }
                    },
                    enqueueChannel = { channel ->
                        val pending = services.messageService.createPendingChannelMessage(
                            request.text,
                            channel.index,
                            channel.radioID,
                        )
                        val message = pending.message
                        acceptShortcutSend(message.id, services.chatStore) {
                            services.messageService.enqueueChannel(
                                ChannelMessageEnvelope(
                                    messageID = message.id,
                                    channelIndex = channel.index,
                                    messageText = message.text,
                                    messageTimestamp = message.timestamp,
                                    localNodeName = channels.localNodeName.value,
                                    textType = message.textType,
                                    forceGroupText = pending.forceGroupText,
                                ),
                            )
                        }
                    },
                    localNodeName = channels.localNodeName.value,
                ),
            )
        } catch (_: MessageServiceException.MessageTooLong) {
            SendMessageShortcutOutcome.MessageTooLong
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun acceptShortcutSend(messageId: Uuid, store: ChatThreadStore, enqueue: suspend () -> Unit) {
        try {
            enqueue()
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                if (!store.hasPendingSend(messageId)) {
                    suspendRunCatchingException { store.markMessageFailedUnlessDelivered(messageId) }
                }
            }
            throw cancelled
        } catch (error: Exception) {
            withContext(NonCancellable) {
                suspendRunCatchingException { store.markMessageFailedUnlessDelivered(messageId) }
            }
            throw error
        }
    }
}
