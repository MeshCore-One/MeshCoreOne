package one.meshcore.prefs

import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

object PersistenceKeys {
    const val DM_DIRECT_ATTEMPTS = "dmDirectAttempts"
    const val DM_FLOOD_ATTEMPTS = "dmFloodAttempts"

    const val REMOTE_FLOOD_FALLBACK = "remoteFloodFallback"
    const val DEFAULT_REMOTE_FLOOD_FALLBACK = true

    const val LAST_CONNECTED_DEVICE_ID = "one.meshcore.lastConnectedDeviceID"
    const val LAST_CONNECTED_DEVICE_NAME = "one.meshcore.lastConnectedDeviceName"

    const val LAST_CONNECTED_DEVICE_HANDLE = "one.meshcore.lastConnectedDeviceHandle"
    const val LAST_CONNECTED_RADIO_ID = "one.meshcore.lastConnectedRadioID"
    const val LAST_DISCONNECT_DIAGNOSTIC = "one.meshcore.lastDisconnectDiagnostic"

    const val USER_EXPLICITLY_DISCONNECTED = "one.meshcore.userExplicitlyDisconnected"

    const val HAS_COMPLETED_ONBOARDING = "hasCompletedOnboarding"
    const val AUTO_DELETE_STALE_NODES_DAYS = "autoDeleteStaleNodesDays"
    const val LAST_STALE_CLEANUP_DATE = "lastStaleCleanupDate"
    const val IS_DEMO_MODE_UNLOCKED = "isDemoModeUnlocked"
    const val IS_DEMO_MODE_ENABLED = "isDemoModeEnabled"
    const val IS_SCREENSHOT_MODE_ENABLED = "isScreenshotModeEnabled"

    const val SHOW_INCOMING_PATH = "showIncomingPath"
    const val SHOW_INCOMING_HOP_COUNT = "showIncomingHopCount"
    const val SHOW_INCOMING_REGION = "showIncomingRegion"
    const val SHOW_INCOMING_HEARD_COUNT = "showIncomingHeardCount"
    const val SHOW_INCOMING_SEND_TIME = "showIncomingSendTime"
    const val REPLY_WITH_QUOTE = "replyWithQuote"
    const val LINK_PREVIEWS_ENABLED = "linkPreviewsEnabled"
    const val SHOW_INLINE_IMAGES = "showInlineImages"

    const val COLLECT_DEBUG_LOGS = "collectDebugLogs"

    const val AUTO_PLAY_GIFS = "autoPlayGIFs"

    const val RECENT_REACTION_EMOJIS = "recentReactionEmojis"

    const val FREQUENT_EMOJIS = "frequentEmojis"

    const val TRACE_PATH_VIEW_MODE = "tracePathViewMode"
    const val TRACE_PATH_VIEW_MODE_LIST = "list"
    const val TRACE_PATH_VIEW_MODE_MAP = "map"

    const val HAS_SEEN_REPEATER_DRAG_HINT = "hasSeenRepeaterDragHint"

    const val TRANSLATION_TARGET_LANGUAGE = "translationTargetLanguage"
    const val DEFAULT_TRANSLATION_TARGET_LANGUAGE = "app"
    const val TRANSLATION_OFFERS_ENABLED = "translationOffersEnabled"
    const val DEFAULT_TRANSLATION_OFFERS_ENABLED = true

    const val USE_DEFAULT_TRANSLATION_APP = "useDefaultTranslationApp"
    const val DEFAULT_USE_DEFAULT_TRANSLATION_APP = false

    const val SHOW_MAP_PREVIEW_THUMBNAILS = "showMapPreviewThumbnails"

    const val DEFAULT_SHOW_INCOMING_PATH = false
    const val DEFAULT_SHOW_INCOMING_HOP_COUNT = false
    const val DEFAULT_SHOW_INCOMING_REGION = false
    const val DEFAULT_SHOW_INCOMING_HEARD_COUNT = false
    const val DEFAULT_SHOW_INCOMING_SEND_TIME = false
    const val DEFAULT_REPLY_WITH_QUOTE = false
    const val DEFAULT_LINK_PREVIEWS_ENABLED = false

    const val DEFAULT_AUTO_PLAY_GIFS = true
    const val DEFAULT_SHOW_MAP_PREVIEW_THUMBNAILS = true

    const val REGION_SELECTION = "userPrefs.region"

    const val SELECTED_THEME_ID = "selectedThemeID"

    const val APP_COLOR_SCHEME_PREFERENCE = "appColorSchemePreference"

    const val MAP_CAMERA_REGION = "mapCameraRegion"

    const val MAP_STYLE_SELECTION = "mapStyleSelection"

    const val MAP_FILTER_MAIN_MAP = "mapFilterMainMap"

    const val MAP_FILTER_TRACE_PATH = "mapFilterTracePath"

    const val MAP_FILTER_NEIGHBOR_SNR = "mapFilterNeighborSNR"

    const val RX_LOG_FILTER = "rxLogFilter"

    const val SHOW_DISCOVERED_NODES_ON_MAP = "showDiscoveredNodesOnMap"

    const val MAP_SHOW_LABELS = "mapShowLabels"

    const val DEFAULT_MAP_SHOW_LABELS = true

    const val MAP_SHOW_GRID = "mapShowGrid"

    const val DEFAULT_MAP_SHOW_GRID = false

    const val MAP_CLUSTERING_ENABLED = "mapClusteringEnabled"

    const val DEFAULT_MAP_CLUSTERING_ENABLED = true

    const val MAP_NORTH_LOCKED = "mapNorthLocked"

    const val DEFAULT_MAP_NORTH_LOCKED = false

    const val MAP_COLOR_SCHEME_PREFERENCE = "mapColorSchemePreference"

    const val DEFAULT_SHOW_DISCOVERED_NODES_ON_MAP = false

    const val DEFAULT_THEME_ID = "default"
    const val DEFAULT_COLOR_SCHEME_PREFERENCE = "system"

    const val QUICK_REPLY_DRAFTS = "one.meshcore.quickReplyDrafts"
    const val QUICK_REPLIES_PREFERENCES = "quickRepliesPreferences"

    const val PIXEL_PAINT_SHOWS_GRID = "pixelPaintShowsGrid"
    const val DEFAULT_PIXEL_PAINT_SHOWS_GRID = true

    const val HAS_TIPPED = "hasTipped"
    const val DEFAULT_HAS_TIPPED = false

    val STALE_CLEANUP_COOLDOWN: Duration = 3.hours
}
