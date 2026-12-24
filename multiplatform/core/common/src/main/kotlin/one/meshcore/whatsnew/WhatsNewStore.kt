package one.meshcore.whatsnew

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore

// Frozen preference key; renaming it re-shows the What's New sheet.
const val LAST_SHOWN_WHATS_NEW_VERSION = "lastShownWhatsNewVersion"

fun shouldPresentWhatsNew(pending: WhatsNewRelease?, connectionAlertPresent: Boolean): Boolean =
    pending != null && !connectionAlertPresent

class WhatsNewStore(private val preferences: PreferencesStore, private val scope: CoroutineScope) {
    private val _pendingRelease = MutableStateFlow<WhatsNewRelease?>(null)
    val pendingRelease: StateFlow<WhatsNewRelease?> = _pendingRelease.asStateFlow()

    fun evaluate(isOnboarded: Boolean, isScreenshotMode: Boolean = false) {
        if (isScreenshotMode) return
        scope.launch { evaluateStoredVersion(isOnboarded) }
    }

    fun evaluateStoredInstallState() {
        scope.launch {
            if (preferences.getBoolean(PersistenceKeys.IS_SCREENSHOT_MODE_ENABLED) == true) return@launch
            val isOnboarded = preferences.getBoolean(PersistenceKeys.HAS_COMPLETED_ONBOARDING) ?: false
            evaluateStoredVersion(isOnboarded)
        }
    }

    fun load() = evaluate(isOnboarded = true)

    fun markShown() {
        val pending = _pendingRelease.value ?: return
        _pendingRelease.value = null
        scope.launch {
            preferences.putString(LAST_SHOWN_WHATS_NEW_VERSION, pending.version.encode())
        }
    }

    private suspend fun evaluateStoredVersion(isOnboarded: Boolean) {
        val last = preferences.getString(LAST_SHOWN_WHATS_NEW_VERSION)
        val pending = WhatsNewCatalog.resolve(
            current = WhatsNewCatalog.currentVersion,
            baselineString = last,
            isOnboarded = isOnboarded,
        )
        if (pending != null) {
            _pendingRelease.value = pending
        } else {
            preferences.putString(LAST_SHOWN_WHATS_NEW_VERSION, WhatsNewCatalog.currentVersion.encode())
        }
    }
}

data class WhatsNewVersion(val major: Int, val minor: Int) : Comparable<WhatsNewVersion> {
    fun encode(): String = "$major.$minor"

    override fun compareTo(other: WhatsNewVersion): Int = compareValuesBy(this, other, { it.major }, { it.minor })

    companion object {
        fun decode(raw: String): WhatsNewVersion? {
            val parts = raw.trim().split('.')
            val maj = parts.getOrNull(0)?.toIntOrNull() ?: return null
            val min = parts.getOrNull(1)?.toIntOrNull() ?: 0
            return WhatsNewVersion(maj, min)
        }
    }
}

object WhatsNewSymbols {
    const val TRANSLATE = "translate"
    const val PERSON = "person.crop.circle"
    const val REFRESH = "arrow.clockwise"
    const val ROUTE = "point.topleft.down.to.point.bottomright.curvepath"
    const val REACTIONS = "face.smiling"
    const val PIN = "pin"
    const val ENVELOPE = "envelope.badge"
    const val SLIDERS = "slider.horizontal.3"
    const val SWAP = "arrow.left.arrow.right"
    const val LIST = "list.bullet"
    const val FILTER = "line.3.horizontal.decrease"
    const val PAPERPLANE = "paperplane"
    const val GAUGE = "gauge.with.dots.needle.67percent"
    const val WATCHLIST = "server.rack"
    const val LIVE_MAP = "map"
    const val PIXEL_PAINT = "paintpalette"
    const val RX_LOG = "waveform.badge.magnifyingglass"
    const val SEARCH = "magnifyingglass"
    const val TEXT_BUBBLE = "text.bubble"
    const val GRID = "square.grid.3x3"
    const val HAND_TAP = "hand.tap"
    const val PAINTBRUSH = "paintbrush"
    const val SPARKLES = "sparkles"
}

enum class WhatsNewCopy {
    BLOCKS_AND_FILTERS,
    DIRECT_MESSAGES,
    NODE_TELEMETRY,
    PINNED_CHATS,
    READ_AND_UNREAD,
    ADVANCED_MAP_FILTERS,
    BLUETOOTH_AND_WIFI,
    MORE_CHANGES,
    PATH_DETAILS,
    WHO_REACTED,
    MESSAGE_TRANSLATION,
    SENDER_AVATARS,
    FAILED_SENDS,
    WATCHLIST,
    LIVE_MAP,
    PIXEL_PAINT,
    RX_LOG,
    MESSAGE_SEARCH,
    QUICK_REPLIES,
    MAIDENHEAD_GRID,
    MESSAGE_ACTIONS,
    SPRUCE,
}

data class WhatsNewItem(val id: String, val symbol: String, val copy: WhatsNewCopy)

data class WhatsNewRelease(val version: WhatsNewVersion, val items: List<WhatsNewItem>, val releaseNotesUrl: String)

object WhatsNewCatalog {
    val currentVersion: WhatsNewVersion = WhatsNewVersion(major = 1, minor = 9)

    val releases: List<WhatsNewRelease> = listOf(
        WhatsNewRelease(
            version = WhatsNewVersion(1, 9),
            items = listOf(
                WhatsNewItem(
                    id = "message-search",
                    symbol = WhatsNewSymbols.SEARCH,
                    copy = WhatsNewCopy.MESSAGE_SEARCH,
                ),
                WhatsNewItem(
                    id = "quick-replies",
                    symbol = WhatsNewSymbols.TEXT_BUBBLE,
                    copy = WhatsNewCopy.QUICK_REPLIES,
                ),
                WhatsNewItem(
                    id = "maidenhead-grid",
                    symbol = WhatsNewSymbols.GRID,
                    copy = WhatsNewCopy.MAIDENHEAD_GRID,
                ),
                WhatsNewItem(
                    id = "message-actions",
                    symbol = WhatsNewSymbols.HAND_TAP,
                    copy = WhatsNewCopy.MESSAGE_ACTIONS,
                ),
                WhatsNewItem(
                    id = "spruce",
                    symbol = WhatsNewSymbols.PAINTBRUSH,
                    copy = WhatsNewCopy.SPRUCE,
                ),
                WhatsNewItem(
                    id = "more-changes",
                    symbol = WhatsNewSymbols.SPARKLES,
                    copy = WhatsNewCopy.MORE_CHANGES,
                ),
            ),
            releaseNotesUrl = "https://github.com/MeshCore-One/MeshCoreOne/releases/tag/v1.9.0",
        ),
        WhatsNewRelease(
            version = WhatsNewVersion(1, 8),
            items = listOf(
                WhatsNewItem(
                    id = "watchlist",
                    symbol = WhatsNewSymbols.WATCHLIST,
                    copy = WhatsNewCopy.WATCHLIST,
                ),
                WhatsNewItem(
                    id = "live-map",
                    symbol = WhatsNewSymbols.LIVE_MAP,
                    copy = WhatsNewCopy.LIVE_MAP,
                ),
                WhatsNewItem(
                    id = "pixel-paint",
                    symbol = WhatsNewSymbols.PIXEL_PAINT,
                    copy = WhatsNewCopy.PIXEL_PAINT,
                ),
                WhatsNewItem(
                    id = "rx-log",
                    symbol = WhatsNewSymbols.RX_LOG,
                    copy = WhatsNewCopy.RX_LOG,
                ),
            ),
            releaseNotesUrl = "https://github.com/Avi0n/MeshCoreOne/releases/tag/v1.8.0",
        ),
        WhatsNewRelease(
            version = WhatsNewVersion(1, 7),
            items = listOf(
                WhatsNewItem(
                    id = "blocks-and-filters",
                    symbol = WhatsNewSymbols.FILTER,
                    copy = WhatsNewCopy.BLOCKS_AND_FILTERS,
                ),
                WhatsNewItem(
                    id = "direct-messages",
                    symbol = WhatsNewSymbols.PAPERPLANE,
                    copy = WhatsNewCopy.DIRECT_MESSAGES,
                ),
                WhatsNewItem(
                    id = "node-telemetry",
                    symbol = WhatsNewSymbols.GAUGE,
                    copy = WhatsNewCopy.NODE_TELEMETRY,
                ),
            ),
            releaseNotesUrl = "https://github.com/Avi0n/MeshCoreOne/releases/tag/v1.7.0",
        ),
        WhatsNewRelease(
            version = WhatsNewVersion(1, 6),
            items = listOf(
                WhatsNewItem(
                    id = "pinned-chats",
                    symbol = WhatsNewSymbols.PIN,
                    copy = WhatsNewCopy.PINNED_CHATS,
                ),
                WhatsNewItem(
                    id = "read-and-unread",
                    symbol = WhatsNewSymbols.ENVELOPE,
                    copy = WhatsNewCopy.READ_AND_UNREAD,
                ),
                WhatsNewItem(
                    id = "advanced-map-filters",
                    symbol = WhatsNewSymbols.SLIDERS,
                    copy = WhatsNewCopy.ADVANCED_MAP_FILTERS,
                ),
                WhatsNewItem(
                    id = "bluetooth-and-wifi",
                    symbol = WhatsNewSymbols.SWAP,
                    copy = WhatsNewCopy.BLUETOOTH_AND_WIFI,
                ),
                WhatsNewItem(
                    id = "more-changes",
                    symbol = WhatsNewSymbols.LIST,
                    copy = WhatsNewCopy.MORE_CHANGES,
                ),
            ),
            releaseNotesUrl = "https://github.com/Avi0n/MeshCoreOne/releases/tag/v1.6.0",
        ),
        WhatsNewRelease(
            version = WhatsNewVersion(1, 5),
            items = listOf(
                WhatsNewItem(
                    id = "path-details",
                    symbol = WhatsNewSymbols.ROUTE,
                    copy = WhatsNewCopy.PATH_DETAILS,
                ),
                WhatsNewItem(
                    id = "who-reacted",
                    symbol = WhatsNewSymbols.REACTIONS,
                    copy = WhatsNewCopy.WHO_REACTED,
                ),
            ),
            releaseNotesUrl = "https://github.com/Avi0n/MeshCoreOne/releases/tag/v1.5.0",
        ),
        WhatsNewRelease(
            version = WhatsNewVersion(1, 4),
            items = listOf(
                WhatsNewItem(
                    id = "message-translation",
                    symbol = WhatsNewSymbols.TRANSLATE,
                    copy = WhatsNewCopy.MESSAGE_TRANSLATION,
                ),
                WhatsNewItem(
                    id = "sender-avatars",
                    symbol = WhatsNewSymbols.PERSON,
                    copy = WhatsNewCopy.SENDER_AVATARS,
                ),
                WhatsNewItem(
                    id = "failed-sends",
                    symbol = WhatsNewSymbols.REFRESH,
                    copy = WhatsNewCopy.FAILED_SENDS,
                ),
            ),
            releaseNotesUrl = "https://github.com/Avi0n/MeshCoreOne/releases/tag/v1.4.0",
        ),
    )

    fun resolve(
        current: WhatsNewVersion,
        baselineString: String?,
        isOnboarded: Boolean,
        catalog: List<WhatsNewRelease> = releases,
    ): WhatsNewRelease? {
        val release = catalog.firstOrNull { it.version == current } ?: return null
        if (release.items.isEmpty()) return null
        if (baselineString == null) return if (isOnboarded) release else null
        val baseline = WhatsNewVersion.decode(baselineString) ?: return null
        return if (current > baseline) release else null
    }
}
