package one.meshcore.chat.ui

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import one.meshcore.avatar.ContactAvatarKey
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.channel.ChannelInfoController
import one.meshcore.chat.ChatErrorMessages
import one.meshcore.chat.ChatScrollRequest
import one.meshcore.chat.ComposerState
import one.meshcore.chat.text.MentionCandidate
import one.meshcore.chat.text.MentionUtilities
import one.meshcore.chat.translation.MessageLanguageCache
import one.meshcore.chat.translation.MessageTranslationPhase
import one.meshcore.contact.displayName
import one.meshcore.contact.ui.ContactAvatar
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.appOutlinedTextFieldColors
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.rememberMeshBridgeErrorText
import one.meshcore.ui.rememberReduceMotion
import one.meshcore.ui.resolveMeshBridgeErrorText
import kotlin.math.PI

@Composable
fun IncomingAvatarGutter(
    showAvatar: Boolean,
    name: String,
    modifier: Modifier = Modifier,
    avatarKey: ContactAvatarKey? = null,
) {
    Box(
        modifier = modifier
            .size(width = INCOMING_AVATAR_COLUMN_WIDTH_DP.dp, height = INCOMING_AVATAR_SIZE_DP.dp)
            .padding(end = INCOMING_AVATAR_GAP_DP.dp),
        contentAlignment = Alignment.BottomStart,
    ) {
        if (showAvatar) {
            Box(Modifier.clearAndSetSemantics { }) {
                ContactAvatar(
                    name = name,
                    size = INCOMING_AVATAR_SIZE_DP.dp,
                    avatarKey = avatarKey,
                )
            }
        }
    }
}

internal const val INCOMING_AVATAR_SIZE_DP = 28

internal const val INCOMING_AVATAR_GAP_DP = 6

internal const val INCOMING_AVATAR_COLUMN_WIDTH_DP = INCOMING_AVATAR_SIZE_DP + INCOMING_AVATAR_GAP_DP

internal data class LiveContactLoad<T>(
    val contact: T?,
    val id: Uuid?,
    val current: () -> T?,
    val load: suspend (Uuid) -> T?,
    val invalidations: Flow<Unit>,
    val assign: (T?) -> Unit,
)

internal suspend fun <T> collectLiveContact(load: LiveContactLoad<T>) {
    val id = load.id ?: return
    suspend fun reload() {
        val refreshed = load.load(id)
        currentCoroutineContext().ensureActive()
        load.assign(refreshed ?: load.current())
    }
    if (load.current() == null) load.assign(load.contact)
    reload()
    load.invalidations.collect { reload() }
}

internal class PathDetailsBringIntoViewSpec(reduceMotion: Boolean) : BringIntoViewSpec {
    @Suppress("OVERRIDE_DEPRECATION")
    override val scrollAnimationSpec: AnimationSpec<Float> = if (reduceMotion) snap() else spring()

    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = offset
}

interface PendingChatScroll {
    val requests: StateFlow<ChatScrollRequest?>
    fun peek(): ChatScrollRequest?
    fun consume(requestID: Uuid): Boolean
}

fun PendingChatScroll.forConversation(conversationID: String): PendingChatScroll = object : PendingChatScroll {
    override val requests: StateFlow<ChatScrollRequest?> = this@forConversation.requests
    override fun peek(): ChatScrollRequest? = this@forConversation.peek()?.takeIf {
        it.conversationID == conversationID
    }
    override fun consume(requestID: Uuid): Boolean =
        peek()?.requestID == requestID && this@forConversation.consume(requestID)
}

val LocalPendingChatScroll: ProvidableCompositionLocal<PendingChatScroll> =
    staticCompositionLocalOf { error("The shell must provide a PendingChatScroll above the chat thread") }

@Composable
fun rememberChatErrorMessages(): ChatErrorMessages {
    val bridgeErrorText = rememberMeshBridgeErrorText()
    return ChatErrorMessages(
        notConnected = stringResource(R.string.localizable_error_message_service_not_connected),
        sendFailed = stringResource(R.string.localizable_error_message_service_send_failed),
        invalidRecipient = stringResource(R.string.localizable_error_message_service_invalid_recipient),
        messageTooLong = stringResource(R.string.localizable_error_message_service_message_too_long),
        loadConversationsFailed = stringResource(R.string.chats_error_load_conversations_failed),
        pinSaveFailed = stringResource(R.string.chats_error_pin_save_failed),
        readStateSaveFailed = stringResource(R.string.chats_error_read_state_save_failed),
        loadOlderMessagesFailed = stringResource(R.string.chats_error_load_older_messages_failed),
        notConnectedToDelete = stringResource(R.string.chats_error_not_connected_to_delete),
        servicesUnavailable = stringResource(R.string.chats_error_services_unavailable),
        sendQueuePersistFailed = stringResource(R.string.chats_error_send_queue_persist_failed),
        unableToSend = stringResource(R.string.chats_alert_unable_to_send_message),
        loadMessagesFailed = stringResource(R.string.android_chats_error_load_messages_failed),
        deleteConversationFailed = stringResource(R.string.android_chats_error_delete_conversation_failed),
        deleteMessageFailed = stringResource(R.string.android_chats_error_delete_message_failed),
        deleteTimedOut = stringResource(R.string.android_chats_error_delete_timed_out),
        sessionError = bridgeErrorText,
        channelDataUnsupported = stringResource(R.string.localizable_error_message_service_channel_data_unsupported),
        channelNotSlotted = stringResource(R.string.android_localizable_error_channel_not_slotted),
    )
}

fun resolveChatErrorMessages(context: Context): ChatErrorMessages = ChatErrorMessages(
    notConnected = context.getString(R.string.localizable_error_message_service_not_connected),
    sendFailed = context.getString(R.string.localizable_error_message_service_send_failed),
    invalidRecipient = context.getString(R.string.localizable_error_message_service_invalid_recipient),
    messageTooLong = context.getString(R.string.localizable_error_message_service_message_too_long),
    loadConversationsFailed = context.getString(R.string.chats_error_load_conversations_failed),
    pinSaveFailed = context.getString(R.string.chats_error_pin_save_failed),
    readStateSaveFailed = context.getString(R.string.chats_error_read_state_save_failed),
    loadOlderMessagesFailed = context.getString(R.string.chats_error_load_older_messages_failed),
    notConnectedToDelete = context.getString(R.string.chats_error_not_connected_to_delete),
    servicesUnavailable = context.getString(R.string.chats_error_services_unavailable),
    sendQueuePersistFailed = context.getString(R.string.chats_error_send_queue_persist_failed),
    unableToSend = context.getString(R.string.chats_alert_unable_to_send_message),
    loadMessagesFailed = context.getString(R.string.android_chats_error_load_messages_failed),
    deleteConversationFailed = context.getString(R.string.android_chats_error_delete_conversation_failed),
    deleteMessageFailed = context.getString(R.string.android_chats_error_delete_message_failed),
    deleteTimedOut = context.getString(R.string.android_chats_error_delete_timed_out),
    sessionError = { error -> resolveMeshBridgeErrorText(context, error) },
    channelDataUnsupported = context.getString(R.string.localizable_error_message_service_channel_data_unsupported),
    channelNotSlotted = context.getString(R.string.android_localizable_error_channel_not_slotted),
)

@Composable
internal fun ThreadInfoAction(
    channel: ChannelDto?,
    contact: ContactDto?,
    channelInfoDeps: ChannelInfoController.Dependencies?,
    onShowChannelInfo: () -> Unit,
    onOpenContactInfo: (String) -> Unit,
) {
    when {
        channel != null && channelInfoDeps != null -> {
            AppIconButton(
                icon = AppIcons.Info,
                contentDescription = stringResource(R.string.android_chats_channel_info_title),
                onClick = onShowChannelInfo,
            )
        }
        contact != null -> {
            AppIconButton(
                icon = AppIcons.Info,
                contentDescription = stringResource(R.string.chats_common_info),
                onClick = { onOpenContactInfo(contact.id.value) },
            )
        }
    }
}

@Composable
fun ChatInputBar(
    state: ComposerState,
    isReady: Boolean,
    isEncrypted: Boolean,
    placeholder: String,
    onTextChange: (String) -> Unit,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
    onFocus: () -> Unit = {},
    leading: (@Composable () -> Unit)? = null,
    header: (@Composable () -> Unit)? = null,
) {
    val canSend = state.canSend(isReady)
    val composerFocus = remember { FocusRequester() }
    var composerWasFocused by remember { mutableStateOf(false) }
    LaunchedEffect(state.focusRequest) {
        if (state.focusRequest > 0) composerFocus.requestFocus()
    }
    val haptics = rememberAppHaptics()
    val sendIfAllowed: () -> Unit = {
        if (canSend) {
            haptics.start()
            onSend()
        }
    }
    Surface(modifier = modifier, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().chatImePadding()) {
            if (header != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        .padding(
                            start = COMPOSER_BAR_HORIZONTAL_PADDING_DP.dp,
                            end = COMPOSER_BAR_HORIZONTAL_PADDING_DP.dp,
                            top = 8.dp,
                        ),
                ) {
                    header()
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .padding(horizontal = COMPOSER_BAR_HORIZONTAL_PADDING_DP.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(COMPOSER_CONTROL_GAP_DP.dp),
            ) {
                leading?.invoke()
                val composerLabel = composerAccessibilityLabel(
                    fieldLabel = stringResource(R.string.chats_input_accessibility_label),
                    encryptionStatus = if (isEncrypted) {
                        stringResource(R.string.chats_input_encrypted)
                    } else {
                        stringResource(R.string.chats_input_not_encrypted)
                    },
                )
                val composerHint = stringResource(R.string.chats_input_accessibility_hint)
                AppOutlinedTextField(
                    value = state.text,
                    onValueChange = onTextChange,
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(composerFocus)
                        .onFocusChanged { focus ->
                            if (focus.isFocused && !composerWasFocused) onFocus()
                            composerWasFocused = focus.isFocused
                        }
                        .semantics {
                            if (state.text.isEmpty()) {
                                contentDescription = composerLabel
                                stateDescription = composerHint
                            }
                        }
                        .onPreviewKeyEvent { event ->
                            val isEnterKey = event.key == Key.Enter || event.key == Key.NumPadEnter
                            val shouldSend =
                                event.type == KeyEventType.KeyDown && isEnterKey && !event.isShiftPressed
                            if (shouldSend) {
                                sendIfAllowed()
                                true
                            } else {
                                false
                            }
                        },
                    placeholder = { Text(placeholder) },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Send,
                    ),
                    keyboardActions = KeyboardActions(onSend = { sendIfAllowed() }),
                    maxLines = COMPOSER_MAX_LINES,
                    shape = MaterialTheme.shapes.extraLarge,
                    textStyle = MaterialTheme.typography.bodyLarge,
                    colors = appOutlinedTextFieldColors(
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        errorContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ),
                    trailingIcon = { EncryptionGlyph(isEncrypted = isEncrypted) },
                )
                SendColumn(
                    state = state,
                    isReady = isReady,
                    canSend = canSend,
                    onSend = sendIfAllowed,
                )
            }
        }
    }
}

@Composable
private fun SendColumn(
    state: ComposerState,
    isReady: Boolean,
    canSend: Boolean,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(COMPOSER_SEND_COLUMN_GAP_DP.dp),
    ) {
        val label = if (state.isOverLimit) {
            stringResource(R.string.chats_input_too_long)
        } else {
            stringResource(R.string.chats_input_send_message)
        }
        val hint = sendHint(state = state, isReady = isReady, canSend = canSend)
        FilledIconButton(
            onClick = onSend,
            enabled = canSend,
            modifier = Modifier.semantics {
                contentDescription = label
                stateDescription = hint
            },
        ) {
            Icon(
                painter = painterResource(AppIcons.Send),
                contentDescription = null,
            )
        }
        if (state.shouldShowCharacterCount) {
            CharacterCount(byteCount = state.byteCount, maxBytes = state.maxBytes, isOverLimit = state.isOverLimit)
        }
    }
}

@Composable
private fun sendHint(state: ComposerState, isReady: Boolean, canSend: Boolean): String = when {
    state.isOverLimit ->
        stringResource(R.string.chats_input_remove_characters, state.byteCount - state.maxBytes)
    !isReady -> stringResource(R.string.chats_input_requires_connection)
    canSend -> stringResource(R.string.chats_input_tap_to_send)
    else -> stringResource(R.string.chats_input_type_first)
}

@Composable
private fun CharacterCount(byteCount: Int, maxBytes: Int, isOverLimit: Boolean) {
    val spoken = stringResource(R.string.chats_input_character_count, byteCount, maxBytes)
    Text(
        text = "$byteCount/$maxBytes",
        style = MaterialTheme.typography.labelSmall,
        color = if (isOverLimit) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.semantics { contentDescription = spoken },
    )
}

@Composable
private fun EncryptionGlyph(isEncrypted: Boolean) {
    Icon(
        painter = painterResource(if (isEncrypted) AppIcons.Lock else AppIcons.LockOpen),
        contentDescription = null,
        tint = if (isEncrypted) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.tertiary
        },
        modifier = Modifier.size(COMPOSER_LOCK_ICON_DP.dp),
    )
}

internal fun composerAccessibilityLabel(fieldLabel: String, encryptionStatus: String): String =
    "$fieldLabel, $encryptionStatus"

private const val COMPOSER_MAX_LINES = 6

internal const val COMPOSER_BAR_HORIZONTAL_PADDING_DP = 16

internal const val COMPOSER_CONTROL_GAP_DP = 8

internal const val COMPOSER_SEND_COLUMN_GAP_DP = 4

internal const val COMPOSER_LOCK_ICON_DP = 20

internal const val MENTION_SUGGESTION_LIMIT = 20

internal const val MENTION_SUGGESTION_MAX_HEIGHT_DP = 200

internal const val MENTION_SUGGESTION_AVATAR_DP = 32

internal const val MENTION_SUGGESTION_ROW_SPACING_DP = 12

internal const val MENTION_SUGGESTION_ROW_HEIGHT_DP = 48

internal const val MENTION_SUGGESTION_CORNER_DP = 12

internal const val MENTION_SUGGESTION_HORIZONTAL_PADDING_DP = 16

internal const val MENTION_SUGGESTION_TONAL_ELEVATION_DP = 3

internal const val MENTION_OVERLAY_INSERT_SCALE = 0.95f

private const val MENTION_OVERLAY_INSERT_SPRING_RESPONSE_S = 0.3

internal const val MENTION_OVERLAY_INSERT_SPRING_DAMPING = 0.8f

private const val MENTION_OVERLAY_HEIGHT_SPRING_RESPONSE_S = 0.25

internal const val MENTION_OVERLAY_HEIGHT_SPRING_DAMPING = 0.9f

internal val MENTION_OVERLAY_INSERT_SPRING_STIFFNESS =
    (2.0 * PI / MENTION_OVERLAY_INSERT_SPRING_RESPONSE_S).let { it * it }.toFloat()

internal val MENTION_OVERLAY_HEIGHT_SPRING_STIFFNESS =
    (2.0 * PI / MENTION_OVERLAY_HEIGHT_SPRING_RESPONSE_S).let { it * it }.toFloat()

private val mentionOverlayBottomOrigin = TransformOrigin(pivotFractionX = 0.5f, pivotFractionY = 1f)

internal fun mentionSuggestionContentHeightDp(count: Int): Int {
    val capped = count.coerceIn(0, MENTION_SUGGESTION_LIMIT)
    if (capped == 0) return 0
    return minOf(capped * MENTION_SUGGESTION_ROW_HEIGHT_DP, MENTION_SUGGESTION_MAX_HEIGHT_DP)
}

internal fun nextFrozenMentionOrder(
    queryActive: Boolean,
    frozen: Map<String, UInt>?,
    live: Map<String, UInt>,
): Map<String, UInt>? = when {
    !queryActive -> null
    frozen != null -> frozen
    else -> live
}

@Composable
internal fun rememberMentionSuggestions(
    text: String,
    candidates: List<MentionCandidate>,
    liveSenderOrder: Map<String, UInt>,
): List<MentionCandidate> {
    val mentionQuery = remember(text) { MentionUtilities.detectActiveMention(text) }
    var frozenSenderOrder by remember { mutableStateOf<Map<String, UInt>?>(null) }
    val queryActive = mentionQuery != null
    val nextFrozen = nextFrozenMentionOrder(queryActive, frozenSenderOrder, liveSenderOrder)
    SideEffect { frozenSenderOrder = nextFrozen }
    val orderForSuggestions = nextFrozen ?: liveSenderOrder
    return remember(mentionQuery, candidates, orderForSuggestions) {
        if (mentionQuery == null) {
            emptyList()
        } else {
            MentionUtilities
                .filterCandidates(candidates, mentionQuery, orderForSuggestions.takeIf { it.isNotEmpty() })
                .take(MENTION_SUGGESTION_LIMIT)
        }
    }
}

@Composable
fun MentionSuggestionOverlay(
    suggestions: List<MentionCandidate>,
    onSelect: (MentionCandidate) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = rememberReduceMotion()
    val enterFloat = spring<Float>(
        dampingRatio = MENTION_OVERLAY_INSERT_SPRING_DAMPING,
        stiffness = MENTION_OVERLAY_INSERT_SPRING_STIFFNESS,
    )
    val enterOffset = spring<IntOffset>(
        dampingRatio = MENTION_OVERLAY_INSERT_SPRING_DAMPING,
        stiffness = MENTION_OVERLAY_INSERT_SPRING_STIFFNESS,
    )
    val enter = if (reduceMotion) {
        fadeIn(animationSpec = snap())
    } else {
        fadeIn(animationSpec = enterFloat) +
            slideInVertically(animationSpec = enterOffset) { it } +
            scaleIn(
                animationSpec = enterFloat,
                initialScale = MENTION_OVERLAY_INSERT_SCALE,
                transformOrigin = mentionOverlayBottomOrigin,
            )
    }
    val exit = if (reduceMotion) {
        fadeOut(animationSpec = snap())
    } else {
        fadeOut(animationSpec = enterFloat) +
            slideOutVertically(animationSpec = enterOffset) { it }
    }
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(
            visible = suggestions.isNotEmpty(),
            enter = enter,
            exit = exit,
        ) {
            MentionSuggestionCard(
                candidates = suggestions,
                onSelect = onSelect,
                reduceMotion = reduceMotion,
                modifier = Modifier.padding(horizontal = MENTION_SUGGESTION_HORIZONTAL_PADDING_DP.dp),
            )
        }
    }
}

@Composable
private fun MentionSuggestionCard(
    candidates: List<MentionCandidate>,
    onSelect: (MentionCandidate) -> Unit,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier,
) {
    val suggestionsLabel = stringResource(R.string.chats_suggestions_accessibility_label)
    val targetHeight = mentionSuggestionContentHeightDp(candidates.size).dp
    val animatedHeight by animateDpAsState(
        targetValue = targetHeight,
        animationSpec = if (reduceMotion) {
            snap()
        } else {
            spring(
                dampingRatio = MENTION_OVERLAY_HEIGHT_SPRING_DAMPING,
                stiffness = MENTION_OVERLAY_HEIGHT_SPRING_STIFFNESS,
            )
        },
        label = "mentionSuggestionHeight",
    )
    val cardShape = RoundedCornerShape(MENTION_SUGGESTION_CORNER_DP.dp)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .height(animatedHeight)
            .semantics { contentDescription = suggestionsLabel },
        shape = cardShape,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = MENTION_SUGGESTION_TONAL_ELEVATION_DP.dp,
    ) {
        LazyColumn(modifier = Modifier.fillMaxWidth()) {
            items(
                items = candidates,
                key = { candidate -> candidate.id },
                contentType = { "mention-suggestion" },
            ) { candidate ->
                MentionSuggestionRow(candidate = candidate, onSelect = { onSelect(candidate) })
            }
        }
    }
}

@Composable
private fun MentionSuggestionRow(candidate: MentionCandidate, onSelect: () -> Unit) {
    val label = stringResource(R.string.chats_mention_accessibility_label, candidate.displayName)
    val hint = when (candidate) {
        is MentionCandidate.ChannelSender -> stringResource(R.string.chats_mention_accessibility_hint_channel)
        is MentionCandidate.SavedContact -> stringResource(R.string.chats_mention_accessibility_hint_contact)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(MENTION_SUGGESTION_ROW_HEIGHT_DP.dp)
            .clickable(onClick = onSelect)
            .padding(horizontal = MENTION_SUGGESTION_ROW_SPACING_DP.dp)
            .semantics {
                contentDescription = label
                stateDescription = hint
            },
        horizontalArrangement = Arrangement.spacedBy(MENTION_SUGGESTION_ROW_SPACING_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (candidate) {
            is MentionCandidate.SavedContact ->
                ContactAvatar(contact = candidate.contact, size = MENTION_SUGGESTION_AVATAR_DP.dp)
            is MentionCandidate.ChannelSender ->
                ContactAvatar(name = candidate.displayName, size = MENTION_SUGGESTION_AVATAR_DP.dp)
        }
        Text(
            text = candidate.displayName,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Immutable
data class TranslationOfferConfig(
    val enabled: Boolean = false,
    val preferredLanguageCode: String = "",
    val languageCache: MessageLanguageCache? = null,
)

@Composable
internal fun rememberResolvedTranslationPhase(
    text: String,
    canOffer: Boolean,
    explicitPhase: MessageTranslationPhase?,
    offer: TranslationOfferConfig,
): MessageTranslationPhase? {
    val languageCache = offer.languageCache
    val detectEnabled = canOffer && offer.enabled && languageCache != null
    val detectedLanguage by produceState(
        initialValue = if (detectEnabled) languageCache.cached(text) else null,
        key1 = text,
        key2 = detectEnabled,
        key3 = languageCache,
    ) {
        if (detectEnabled && value == null) {
            value = languageCache.detect(text)
        }
    }
    if (explicitPhase != null) return explicitPhase
    return if (detectEnabled) {
        languageCache.resolvedOffer(detectedLanguage, offer.preferredLanguageCode)
    } else {
        null
    }
}
