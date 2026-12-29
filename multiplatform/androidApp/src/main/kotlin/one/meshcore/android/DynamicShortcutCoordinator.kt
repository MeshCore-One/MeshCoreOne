package one.meshcore.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.PersistableBundle
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.net.toUri
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.di.IoDispatcher
import one.meshcore.model.Uuid
import one.meshcore.navigation.SEND_ADVERT_SHORTCUT_ID_PREFIX
import one.meshcore.navigation.SEND_MESSAGE_SHORTCUT_ID_PREFIX
import one.meshcore.navigation.SendMessageShortcutSpec
import one.meshcore.navigation.sendAdvertShortcutSpecs
import one.meshcore.navigation.sendMessageShortcutSpecs
import one.meshcore.notification.ConversationKey
import one.meshcore.notification.ConversationTarget
import java.util.Locale

private data class ConversationShortcutCacheKey(
    val displayName: String,
    val isGroup: Boolean,
    val radioId: String?,
    val avatarHash: Int = 0,
)

@SingleIn(AppScope::class)
@Suppress("LongParameterList")
class DynamicShortcutCoordinator(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxPerActivity: () -> Int = { ShortcutManagerCompat.getMaxShortcutCountPerActivity(context) },
    private val manifestShortcutCount: () -> Int = {
        maxOf(
            ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_MANIFEST).size,
            STATIC_SHORTCUT_COUNT,
        )
    },
    private val removeLongLived: (List<String>) -> Unit = { ids ->
        ShortcutManagerCompat.removeLongLivedShortcuts(context, ids)
    },
    private val onError: (String) -> Unit = {},
) {
    @Inject
    constructor(context: Context, @IoDispatcher ioDispatcher: CoroutineDispatcher) : this(
        context = context,
        ioDispatcher = ioDispatcher,
        onError = {},
    )
    private val mutex = Mutex()
    private val conversationCache = mutableMapOf<String, ConversationShortcutCacheKey>()
    private var latestMessageSpecs: List<SendMessageShortcutSpec> = emptyList()
    private var latestAdvertLabels: Pair<String, String>? = null

    suspend fun publishSendMessage(specs: List<SendMessageShortcutSpec>) = withContext(ioDispatcher) {
        mutex.withLock {
            latestMessageSpecs = specs
            publishLocked()
        }
    }

    suspend fun publishSendMessage(contacts: List<ContactDto>, channels: List<ChannelDto>) =
        publishSendMessage(sendMessageShortcutSpecs(contacts, channels))

    suspend fun publishSendAdvert(zeroHopLabel: String, floodLabel: String) = withContext(ioDispatcher) {
        mutex.withLock {
            latestAdvertLabels = zeroHopLabel to floodLabel
            publishLocked()
        }
    }

    suspend fun reportSendMessageUsed(targetId: String) {
        reportUsed(SEND_MESSAGE_SHORTCUT_ID_PREFIX + targetId)
    }

    suspend fun reportSendAdvertUsed(flood: Boolean) {
        val shortcutId = sendAdvertShortcutSpecs().first { it.flood == flood }.shortcutId
        reportUsed(shortcutId)
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun reportUsed(shortcutId: String) = withContext(ioDispatcher) {
        mutex.withLock {
            try {
                val shortcut = ShortcutManagerCompat.getDynamicShortcuts(context)
                    .firstOrNull { it.id == shortcutId } ?: return@withLock
                ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
            } catch (error: RuntimeException) {
                onError("Failed to report shortcut used: ${error.message ?: error::class.simpleName}")
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun pushConversationShortcut(
        conversationKey: String,
        displayName: String,
        isGroup: Boolean,
        radioID: Uuid? = null,
        avatarHash: Int = 0,
    ) = withContext(ioDispatcher) {
        if (displayName.isBlank()) return@withContext
        mutex.withLock {
            val cacheKey = ConversationShortcutCacheKey(
                displayName = displayName,
                isGroup = isGroup,
                radioId = radioID?.value,
                avatarHash = avatarHash,
            )
            if (conversationCache[conversationKey] == cacheKey) return@withLock
            val avatarIcon = createConversationAvatarIcon(
                displayName = displayName,
                colorKey = conversationKey,
            )
            val person = Person.Builder()
                .setKey(conversationKey)
                .setName(displayName)
                .setIcon(avatarIcon)
                .build()
            val extras = PersistableBundle().apply {
                radioID?.let { putString(EXTRA_RADIO_ID, it.value) }
            }
            val tapIntent = Intent(Intent.ACTION_VIEW, null, context, NotificationTapActivity::class.java).apply {
                putExtra(NotificationActionReceiver.EXTRA_CONVERSATION_KEY, conversationKey)
            }
            val supportsDirectShare = ConversationKey(conversationKey).target().let {
                it is ConversationTarget.Direct || it is ConversationTarget.Channel
            }
            val builder = ShortcutInfoCompat.Builder(context, conversationKey)
                .setShortLabel(displayName)
                .setLongLabel(displayName)
                .setLongLived(true)
                .setPerson(person)
                .setIcon(avatarIcon)
                .setIntent(tapIntent)
                .setExtras(extras)
            if (supportsDirectShare) {
                builder.setCategories(setOf(TEXT_SHARE_TARGET_CATEGORY))
            }
            val shortcut = builder.build()
            try {
                ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
                conversationCache[conversationKey] = cacheKey
            } catch (error: RuntimeException) {
                onError("Failed to push conversation shortcut: ${error.message ?: error::class.simpleName}")
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun removeLongLivedShortcuts(ids: List<String>) = withContext(ioDispatcher) {
        val uniqueIds = ids.filter { it.isNotBlank() }.distinct()
        if (uniqueIds.isEmpty()) return@withContext
        mutex.withLock {
            uniqueIds.forEach { conversationCache.remove(it) }
            try {
                removeLongLived(uniqueIds)
            } catch (error: RuntimeException) {
                onError("Failed to remove long-lived shortcuts: ${error.message ?: error::class.simpleName}")
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun removeLongLivedShortcutsForRadio(radioId: Uuid, fallbackIds: List<String> = emptyList()) =
        withContext(ioDispatcher) {
            mutex.withLock {
                val matching = buildSet {
                    conversationCache.entries
                        .filter { it.value.radioId == radioId.value }
                        .forEach { add(it.key) }
                    try {
                        (
                            ShortcutManagerCompat.getDynamicShortcuts(context) +
                                ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_CACHED)
                            ).filter { it.extras?.getString(EXTRA_RADIO_ID) == radioId.value }
                            .forEach { add(it.id) }
                    } catch (error: RuntimeException) {
                        onError("Failed to query cached shortcuts: ${error.message ?: error::class.simpleName}")
                    }
                    fallbackIds.filter { it.isNotBlank() }.forEach { add(it) }
                }.toList()
                if (matching.isEmpty()) return@withLock
                matching.forEach { conversationCache.remove(it) }
                try {
                    removeLongLived(matching)
                } catch (error: RuntimeException) {
                    onError("Failed to remove radio shortcuts: ${error.message ?: error::class.simpleName}")
                }
            }
        }

    @Suppress("TooGenericExceptionCaught")
    private fun publishLocked() {
        val maxTotal = maxPerActivity().coerceAtLeast(0)
        val staticCount = manifestShortcutCount().coerceAtLeast(STATIC_SHORTCUT_COUNT)
        val dynamicBudget = (maxTotal - staticCount).coerceAtLeast(0)
        val advertShortcuts = buildAdvertShortcuts().take(dynamicBudget)
        try {
            val existingDynamic = ShortcutManagerCompat.getDynamicShortcuts(context)
            val cachedIds = ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_CACHED)
                .map { it.id }
            val liveConversationIds = (existingDynamic.map { it.id } + cachedIds).toSet()
            conversationCache.keys.retainAll(liveConversationIds)

            val (existingManaged, existingConversations) = existingDynamic.partition(::isManagedShortcut)
            val conversationReservationCap =
                ((dynamicBudget * CONVERSATION_SHORTCUT_RESERVATION) / STANDARD_DYNAMIC_BUDGET)
                    .coerceIn(0, CONVERSATION_SHORTCUT_RESERVATION)
            val reservedForConversations = existingConversations.size
                .coerceAtMost(conversationReservationCap)
                .coerceAtMost((dynamicBudget - advertShortcuts.size).coerceAtLeast(0))
            val messageBudget = (dynamicBudget - advertShortcuts.size - reservedForConversations).coerceAtLeast(0)
            val messageShortcuts = buildMessageShortcuts().take(messageBudget)
            val combined = advertShortcuts + messageShortcuts
            val combinedIds = combined.map { it.id }.toSet()
            val staleManagedIds = existingManaged.map { it.id }.filterNot { it in combinedIds }
            val availableForConversations = (dynamicBudget - combined.size).coerceAtLeast(0)
            val evictedConversationIds = existingConversations
                .sortedBy { it.rank }
                .drop(availableForConversations)
                .map { it.id }
            val idsToRemove = (staleManagedIds + evictedConversationIds).distinct()
            if (idsToRemove.isNotEmpty()) {
                ShortcutManagerCompat.removeDynamicShortcuts(context, idsToRemove)
                evictedConversationIds.forEach { conversationCache.remove(it) }
            }

            val existingManagedIds = existingManaged.map { it.id }.toSet()
            val (toUpdate, toAdd) = combined.partition { it.id in existingManagedIds }
            if (toUpdate.isNotEmpty()) {
                ShortcutManagerCompat.updateShortcuts(context, toUpdate)
            }
            if (toAdd.isNotEmpty()) {
                ShortcutManagerCompat.addDynamicShortcuts(context, toAdd)
            }
        } catch (error: RuntimeException) {
            onError("Failed to publish dynamic shortcuts: ${error.message ?: error::class.simpleName}")
        }
    }

    private fun isManagedShortcut(shortcut: ShortcutInfoCompat): Boolean =
        shortcut.id.startsWith(SEND_ADVERT_SHORTCUT_ID_PREFIX) ||
            shortcut.id.startsWith(SEND_MESSAGE_SHORTCUT_ID_PREFIX)

    private fun buildMessageShortcuts(): List<ShortcutInfoCompat> = latestMessageSpecs
        .filter { it.displayName.isNotBlank() }
        .map { spec ->
            ShortcutInfoCompat.Builder(context, spec.shortcutId)
                .setShortLabel(spec.displayName)
                .setLongLabel(spec.displayName)
                .setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_chats))
                .setIntent(
                    Intent(Intent.ACTION_VIEW, spec.url.toUri()).setClassName(
                        context.packageName,
                        MAIN_ACTIVITY,
                    ),
                )
                .addCapabilityBinding(
                    SEND_MESSAGE_CAPABILITY,
                    RECIPIENT_NAME_PARAMETER,
                    listOf(spec.displayName),
                )
                .setExcludedFromSurfaces(ShortcutInfoCompat.SURFACE_LAUNCHER)
                .build()
        }

    private fun buildAdvertShortcuts(): List<ShortcutInfoCompat> {
        val (zeroHopLabel, floodLabel) = latestAdvertLabels ?: return emptyList()
        return sendAdvertShortcutSpecs().mapNotNull { spec ->
            val label = if (spec.flood) floodLabel else zeroHopLabel
            if (label.isBlank()) return@mapNotNull null
            ShortcutInfoCompat.Builder(context, spec.shortcutId)
                .setShortLabel(label)
                .setLongLabel(label)
                .setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_map))
                .setIntent(
                    Intent(Intent.ACTION_VIEW, spec.url.toUri()).setClassName(
                        context.packageName,
                        MAIN_ACTIVITY,
                    ),
                )
                .addCapabilityBinding(
                    SEND_ADVERT_CAPABILITY,
                    REACH_PARAMETER,
                    listOf(label),
                )
                .setExcludedFromSurfaces(ShortcutInfoCompat.SURFACE_LAUNCHER)
                .build()
        }
    }

    companion object {
        const val STATIC_SHORTCUT_COUNT = 3
        const val CONVERSATION_SHORTCUT_RESERVATION = 4
        const val EXTRA_RADIO_ID = "one.meshcore.android.extra.RADIO_ID"
        const val TEXT_SHARE_TARGET_CATEGORY = "one.meshcore.android.category.TEXT_SHARE_TARGET"
        const val SEND_ADVERT_CAPABILITY = "custom.actions.intent.SEND_ADVERT"
        const val REACH_PARAMETER = "reach"
        const val SEND_MESSAGE_CAPABILITY = "actions.intent.SEND_MESSAGE"
        const val RECIPIENT_NAME_PARAMETER = "message.recipient.name"
        private const val STANDARD_DYNAMIC_BUDGET = 12
        private const val MAIN_ACTIVITY = "one.meshcore.android.MainActivity"
    }
}

fun mergeSendMessageText(dataString: String?, extraText: String?): String? {
    if (dataString == null) return null
    if (!dataString.startsWith("meshcore://send")) return dataString
    if (dataString.contains("?text=") || dataString.contains("&text=")) return dataString
    if (extraText.isNullOrEmpty()) return dataString
    val separator = if ('?' in dataString) '&' else '?'
    return buildString {
        append(dataString)
        append(separator)
        append("text=")
        append(encodeQueryValue(extraText))
    }
}

private fun encodeQueryValue(value: String): String = buildString {
    for (byte in value.encodeToByteArray()) {
        val unsigned = byte.toInt() and QUERY_BYTE_MASK
        val ascii = unsigned.toChar()
        when {
            ascii.isLetterOrDigit() || ascii == '-' || ascii == '_' || ascii == '.' || ascii == '~' -> append(ascii)
            unsigned == QUERY_SPACE_BYTE -> append("%20")
            else -> append('%').append(unsigned.toString(QUERY_HEX_RADIX).padStart(QUERY_HEX_PAD, '0').uppercase())
        }
    }
}

private const val QUERY_BYTE_MASK = 0xFF
private const val QUERY_SPACE_BYTE = 0x20
private const val QUERY_HEX_RADIX = 16
private const val QUERY_HEX_PAD = 2

internal const val NOTIFICATION_ACCENT_COLOR = 0xFF2463EB.toInt()
private const val CHANNEL_AVATAR_COLOR = 0xFF336688.toInt()
private const val ROOM_AVATAR_COLOR = 0xFFB45309.toInt()
private const val AVATAR_ICON_SIZE_PX = 64
private const val AVATAR_CACHE_MAX_ENTRIES = 64
private const val AVATAR_CACHE_LOAD_FACTOR = 0.75f
private const val MAX_MONOGRAM_CODE_POINTS = 2
private const val AVATAR_SINGLE_CHAR_TEXT_RATIO = 0.46f
private const val AVATAR_MULTI_CHAR_TEXT_RATIO = 0.38f
private const val AVATAR_GLYPH_LEFT_RATIO = 0.27f
private const val AVATAR_GLYPH_TOP_RATIO = 0.30f
private const val AVATAR_GLYPH_RIGHT_RATIO = 0.73f
private const val AVATAR_GLYPH_BOTTOM_RATIO = 0.62f
private const val AVATAR_GLYPH_CORNER_RATIO = 0.08f
private const val AVATAR_TAIL_LEFT_RATIO = 0.36f
private const val AVATAR_TAIL_RIGHT_RATIO = 0.48f
private const val AVATAR_TAIL_BOTTOM_RATIO = 0.73f
private const val AVATAR_TAIL_OVERLAP_RATIO = 0.02f
private const val FNV_OFFSET_BASIS = 0x811C9DC5u
private const val FNV_PRIME = 0x01000193u
private const val BYTE_MASK_INT = 0xFF

private val NOTIFICATION_AVATAR_PALETTE = intArrayOf(
    NOTIFICATION_ACCENT_COLOR,
    CHANNEL_AVATAR_COLOR,
    0xFF1B7A43.toInt(),
    0xFF6D28D9.toInt(),
    0xFF0E7490.toInt(),
    ROOM_AVATAR_COLOR,
    0xFFBE123C.toInt(),
)

internal fun createConversationAvatarIcon(displayName: String, colorKey: String): IconCompat =
    IconCompat.createWithBitmap(
        createConversationAvatarBitmap(displayName = displayName, colorKey = colorKey),
    )

private data class AvatarBitmapCacheKey(val monogram: String?, val backgroundColor: Int, val sizePx: Int)

private val avatarBitmapCache = object : LinkedHashMap<AvatarBitmapCacheKey, Bitmap>(
    AVATAR_CACHE_MAX_ENTRIES,
    AVATAR_CACHE_LOAD_FACTOR,
    true,
) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<AvatarBitmapCacheKey, Bitmap>?): Boolean =
        size > AVATAR_CACHE_MAX_ENTRIES
}

internal fun createConversationAvatarBitmap(
    displayName: String,
    colorKey: String,
    sizePx: Int = AVATAR_ICON_SIZE_PX,
): Bitmap {
    val monogram = extractAvatarMonogram(displayName)
    val backgroundColor = conversationAvatarBackgroundColor(colorKey)
    val cacheKey = AvatarBitmapCacheKey(
        monogram = monogram,
        backgroundColor = backgroundColor,
        sizePx = sizePx,
    )
    synchronized(avatarBitmapCache) {
        avatarBitmapCache[cacheKey]?.let { return it }
    }
    val immutable = renderConversationAvatarBitmap(
        monogram = monogram,
        backgroundColor = backgroundColor,
        sizePx = sizePx,
    )
    return synchronized(avatarBitmapCache) {
        val existing = avatarBitmapCache[cacheKey]
        if (existing != null) {
            if (existing !== immutable) {
                immutable.recycle()
            }
            existing
        } else {
            avatarBitmapCache[cacheKey] = immutable
            immutable
        }
    }
}

private fun renderConversationAvatarBitmap(monogram: String?, backgroundColor: Int, sizePx: Int): Bitmap {
    val rendered = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(rendered)
    val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = backgroundColor
        style = Paint.Style.FILL
    }
    val center = sizePx / 2f
    canvas.drawCircle(center, center, center, backgroundPaint)

    val foregroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    if (monogram != null) {
        foregroundPaint.textSize = sizePx * if (monogram.codePointCount(0, monogram.length) == 1) {
            AVATAR_SINGLE_CHAR_TEXT_RATIO
        } else {
            AVATAR_MULTI_CHAR_TEXT_RATIO
        }
        foregroundPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        foregroundPaint.textAlign = Paint.Align.CENTER
        val baseline = center - (foregroundPaint.descent() + foregroundPaint.ascent()) / 2f
        canvas.drawText(monogram, center, baseline, foregroundPaint)
    } else {
        drawChatBubbleGlyph(canvas, sizePx, foregroundPaint)
    }
    val immutable = rendered.copy(Bitmap.Config.ARGB_8888, false)
    return if (immutable != null) {
        if (immutable !== rendered) {
            rendered.recycle()
        }
        immutable
    } else {
        rendered
    }
}

internal fun conversationAvatarBackgroundColor(colorKey: String): Int = when (ConversationKey(colorKey).target()) {
    is ConversationTarget.Channel -> CHANNEL_AVATAR_COLOR
    is ConversationTarget.Room -> ROOM_AVATAR_COLOR
    else -> {
        var hash = FNV_OFFSET_BASIS
        for (byte in colorKey.encodeToByteArray()) {
            hash = hash xor (byte.toInt() and BYTE_MASK_INT).toUInt()
            hash *= FNV_PRIME
        }
        NOTIFICATION_AVATAR_PALETTE[(hash % NOTIFICATION_AVATAR_PALETTE.size.toUInt()).toInt()]
    }
}

internal fun extractAvatarMonogram(name: String): String? {
    val words = name.trim()
        .split(WHITESPACE_REGEX)
        .mapNotNull(::firstLetterOrDigit)
    val raw = when {
        words.isEmpty() -> return null
        words.size == 1 -> words[0]
        else -> words[0] + words[1]
    }
    return takeCodePoints(raw, MAX_MONOGRAM_CODE_POINTS)
}

private fun takeCodePoints(value: String, maxCodePoints: Int): String {
    if (value.codePointCount(0, value.length) <= maxCodePoints) return value
    return value.substring(0, value.offsetByCodePoints(0, maxCodePoints))
}

private fun firstLetterOrDigit(word: String): String? {
    var index = 0
    while (index < word.length) {
        val codePoint = word.codePointAt(index)
        if (Character.isLetterOrDigit(codePoint)) {
            return String(Character.toChars(codePoint)).uppercase(Locale.ROOT)
        }
        index += Character.charCount(codePoint)
    }
    return null
}

private fun drawChatBubbleGlyph(canvas: Canvas, sizePx: Int, paint: Paint) {
    val size = sizePx.toFloat()
    val corner = size * AVATAR_GLYPH_CORNER_RATIO
    val body = RectF(
        size * AVATAR_GLYPH_LEFT_RATIO,
        size * AVATAR_GLYPH_TOP_RATIO,
        size * AVATAR_GLYPH_RIGHT_RATIO,
        size * AVATAR_GLYPH_BOTTOM_RATIO,
    )
    canvas.drawRoundRect(body, corner, corner, paint)
    val tail = Path().apply {
        moveTo(size * AVATAR_TAIL_LEFT_RATIO, body.bottom - size * AVATAR_TAIL_OVERLAP_RATIO)
        lineTo(size * AVATAR_TAIL_LEFT_RATIO, size * AVATAR_TAIL_BOTTOM_RATIO)
        lineTo(size * AVATAR_TAIL_RIGHT_RATIO, body.bottom - size * AVATAR_TAIL_OVERLAP_RATIO)
        close()
    }
    canvas.drawPath(tail, paint)
}

private val WHITESPACE_REGEX = Regex("\\s+")
