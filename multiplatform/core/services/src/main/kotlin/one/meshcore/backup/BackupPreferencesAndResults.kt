package one.meshcore.backup

import one.meshcore.chat.reactions.RecentEmojisStore
import one.meshcore.chat.translation.TranslationTargetPreference
import one.meshcore.contact.NodeSortOrder
import one.meshcore.model.PresetLocation
import one.meshcore.model.PresetLocationSource
import one.meshcore.model.Uuid
import one.meshcore.notification.NotificationPreferenceKeys
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferenceWrite
import one.meshcore.prefs.PreferencesStore
import one.meshcore.prefs.runPreferences
import one.meshcore.quickreplies.QuickRepliesPreferences
import one.meshcore.quickreplies.QuickReplyPathFormat
import one.meshcore.quickreplies.QuickReplyPathSeparator
import one.meshcore.quickreplies.QuickReplySegment
import one.meshcore.quickreplies.QuickReplyTemplate
import one.meshcore.quickreplies.QuickReplyTemplateKind
import one.meshcore.quickreplies.QuickReplyToken
import one.meshcore.quickreplies.QuickReplyZeroHopStyle
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.settings.LinkPreviewScope
import one.meshcore.settings.RegionSelectionStore
import uniffi.mc1_store.BackupUserDefaultsDto
import uniffi.mc1_store.QuickRepliesPreferencesDto
import uniffi.mc1_store.QuickReplyPathFormatDto
import uniffi.mc1_store.QuickReplySegmentDto
import uniffi.mc1_store.QuickReplyTemplateDto
import uniffi.mc1_store.PresetLocation as RustPresetLocation
import uniffi.mc1_store.PresetLocationSource as RustPresetLocationSource
import uniffi.mc1_store.QuickReplyPathSeparator as RustQuickReplyPathSeparator
import uniffi.mc1_store.QuickReplyTemplateKind as RustQuickReplyTemplateKind
import uniffi.mc1_store.QuickReplyToken as RustQuickReplyToken
import uniffi.mc1_store.QuickReplyZeroHopStyle as RustQuickReplyZeroHopStyle
import uniffi.mc1_store.TranslationTargetPreference as RustTranslationTargetPreference

fun formatBackupByteCount(byteCount: Int): String {
    val bytes = byteCount.toLong().coerceAtLeast(0L)
    return when {
        bytes < BYTES_PER_KILOBYTE -> "$bytes B"
        bytes < BYTES_PER_MEGABYTE -> oneDecimal(bytes, BYTES_PER_KILOBYTE) + " KB"
        else -> oneDecimal(bytes, BYTES_PER_MEGABYTE) + " MB"
    }
}

private fun oneDecimal(bytes: Long, unit: Long): String {
    val tenths = (bytes * TENTHS_PER_UNIT) / unit
    return "${tenths / TENTHS_PER_UNIT}.${tenths % TENTHS_PER_UNIT}"
}

const val ENGLISH_BACKUP_FILENAME_TEMPLATE: String = "MC1 Backup %s.mc1backup"

fun suggestedBackupFilename(timestamp: String, template: String = ENGLISH_BACKUP_FILENAME_TEMPLATE): String {
    val withPositional = template.replace("%1\$s", timestamp)
    return withPositional.replace("%s", timestamp)
}

fun backupExportTimestamp(clock: BackupExportClock): String {
    val mm = clock.month.toString().padStart(DATE_FIELD_PAD, '0')
    val dd = clock.dayOfMonth.toString().padStart(DATE_FIELD_PAD, '0')
    val hh = clock.hour.toString().padStart(DATE_FIELD_PAD, '0')
    val min = clock.minute.toString().padStart(DATE_FIELD_PAD, '0')
    val ss = clock.second.toString().padStart(DATE_FIELD_PAD, '0')
    return "${clock.year}-$mm-$dd $hh$min$ss"
}

private const val BYTES_PER_KILOBYTE = 1_024L
private const val BYTES_PER_MEGABYTE = 1_024L * 1_024L
private const val TENTHS_PER_UNIT = 10L
private const val DATE_FIELD_PAD = 2

data class ImportedBackupDevice(val radioId: Uuid, val nodeName: String)

data class BackupImportResult(
    val devicesInserted: Int = 0,
    val devicesMerged: Int = 0,
    val contactsInserted: Int = 0,
    val contactsMerged: Int = 0,
    val contactsSkipped: Int = 0,
    val channelsInserted: Int = 0,
    val channelsMerged: Int = 0,
    val channelsSkipped: Int = 0,
    val channelsDropped: Int = 0,
    val roomMembershipsInserted: Int = 0,
    val roomMembershipsMerged: Int = 0,
    val roomMembershipsSkipped: Int = 0,
    val remoteAdminTargetsInserted: Int = 0,
    val remoteAdminTargetsMerged: Int = 0,
    val remoteAdminTargetsSkipped: Int = 0,
    val messagesInserted: Int = 0,
    val messagesMerged: Int = 0,
    val messagesSkipped: Int = 0,
    val messagesDropped: Int = 0,
    val reactionsInserted: Int = 0,
    val reactionsMerged: Int = 0,
    val reactionsSkipped: Int = 0,
    val reactionsDropped: Int = 0,
    val messageRepeatsInserted: Int = 0,
    val messageRepeatsSkipped: Int = 0,
    val messageRepeatsDropped: Int = 0,
    val roomMessagesInserted: Int = 0,
    val roomMessagesSkipped: Int = 0,
    val savedTracePathsInserted: Int = 0,
    val savedTracePathsSkipped: Int = 0,
    val savedTracePathsMerged: Int = 0,
    val blockedChannelSendersInserted: Int = 0,
    val blockedChannelSendersSkipped: Int = 0,
    val nodeStatusSnapshotsInserted: Int = 0,
    val nodeStatusSnapshotsSkipped: Int = 0,
    val discoveredNodesInserted: Int = 0,
    val discoveredNodesSkipped: Int = 0,
    val devicesSkipped: Int = 0,
    val discoveredNodesDropped: Int = 0,
    val userDefaultsRestored: Boolean = false,
    val restoredDevices: List<ImportedBackupDevice> = emptyList(),
) {
    val totalInserted: Int
        get() = devicesInserted + contactsInserted + channelsInserted +
            roomMembershipsInserted + remoteAdminTargetsInserted +
            messagesInserted + reactionsInserted + messageRepeatsInserted + roomMessagesInserted +
            savedTracePathsInserted + blockedChannelSendersInserted + nodeStatusSnapshotsInserted +
            discoveredNodesInserted

    val totalMerged: Int
        get() = devicesMerged + contactsMerged + channelsMerged +
            roomMembershipsMerged + remoteAdminTargetsMerged + messagesMerged +
            reactionsMerged + savedTracePathsMerged

    val totalSkipped: Int
        get() = messagesSkipped + contactsSkipped + channelsSkipped + devicesSkipped +
            roomMessagesSkipped + reactionsSkipped + messageRepeatsSkipped +
            savedTracePathsSkipped + roomMembershipsSkipped + remoteAdminTargetsSkipped +
            blockedChannelSendersSkipped + nodeStatusSnapshotsSkipped + discoveredNodesSkipped

    val totalDropped: Int
        get() = channelsDropped + messagesDropped + reactionsDropped +
            messageRepeatsDropped + discoveredNodesDropped

    val hasRestoredChanges: Boolean
        get() = totalInserted > 0 || totalMerged > 0 || userDefaultsRestored
}

fun backupUserDefaultsDto(
    hasCompletedOnboarding: Boolean? = null,
    mapStyleSelection: String? = null,
    selectedThemeId: String? = null,
    appColorSchemePreference: String? = null,
    mapShowLabels: Boolean? = null,
    mapShowGrid: Boolean? = null,
    mapClusteringEnabled: Boolean? = null,
    mapNorthLocked: Boolean? = null,
    showDiscoveredNodesOnMap: Boolean? = null,
    mapFilterMainMap: String? = null,
    mapFilterTracePath: String? = null,
    mapFilterNeighborSnr: String? = null,
    rxLogFilter: String? = null,
    mapColorSchemePreference: String? = null,
    replyWithQuote: Boolean? = null,
    showInlineImages: Boolean? = null,
    autoPlayGifs: Boolean? = null,
    showIncomingPath: Boolean? = null,
    showIncomingHopCount: Boolean? = null,
    showIncomingRegion: Boolean? = null,
    showIncomingHeardCount: Boolean? = null,
    showIncomingSendTime: Boolean? = null,
    autoDeleteStaleNodesDays: Long? = null,
    dmDirectAttempts: Long? = null,
    dmFloodAttempts: Long? = null,
    remoteFloodFallback: Boolean? = null,
    discoverySortOrder: String? = null,
    nodesSortOrder: String? = null,
    tracePathViewMode: String? = null,
    linkPreviewsEnabled: Boolean? = null,
    linkPreviewsAutoResolveDm: Boolean? = null,
    linkPreviewsAutoResolveChannels: Boolean? = null,
    showMapPreviewThumbnails: Boolean? = null,
    frequentEmojis: List<String>? = null,
    recentEmojis: List<String>? = null,
    hasSeenRepeaterDragHint: Boolean? = null,
    translationTargetPreference: RustTranslationTargetPreference? = null,
    translationOffersEnabled: Boolean? = null,
    presetLocation: RustPresetLocation? = null,
    quickRepliesPreferences: QuickRepliesPreferencesDto? = null,
    notifyContactMessages: Boolean? = null,
    notifyChannelMessages: Boolean? = null,
    notifyRoomMessages: Boolean? = null,
    notifyNewContacts: Boolean? = null,
    notifyNewContactsContact: Boolean? = null,
    notifyNewContactsRepeater: Boolean? = null,
    notifyNewContactsRoom: Boolean? = null,
    notifyReactions: Boolean? = null,
    notificationSoundEnabled: Boolean? = null,
    notificationBadgeEnabled: Boolean? = null,
    notifyLowBattery: Boolean? = null,
    lowBatteryThreshold: Long? = null,
): BackupUserDefaultsDto = BackupUserDefaultsDto(
    appColorSchemePreference = appColorSchemePreference,
    autoDeleteStaleNodesDays = autoDeleteStaleNodesDays,
    autoPlayGifs = autoPlayGifs,
    discoverySortOrder = discoverySortOrder,
    dmDirectAttempts = dmDirectAttempts,
    dmFloodAttempts = dmFloodAttempts,
    frequentEmojis = frequentEmojis,
    hasCompletedOnboarding = hasCompletedOnboarding,
    hasSeenRepeaterDragHint = hasSeenRepeaterDragHint,
    linkPreviewsAutoResolveChannels = linkPreviewsAutoResolveChannels,
    linkPreviewsAutoResolveDm = linkPreviewsAutoResolveDm,
    linkPreviewsEnabled = linkPreviewsEnabled,
    liveActivityEnabled = null,
    lowBatteryThreshold = lowBatteryThreshold,
    mapClusteringEnabled = mapClusteringEnabled,
    mapColorSchemePreference = mapColorSchemePreference,
    mapFilterMainMap = mapFilterMainMap,
    mapFilterNeighborSnr = mapFilterNeighborSnr,
    mapFilterTracePath = mapFilterTracePath,
    mapNorthLocked = mapNorthLocked,
    mapShowGrid = mapShowGrid,
    mapShowLabels = mapShowLabels,
    mapStyleSelection = mapStyleSelection,
    nodesSortOrder = nodesSortOrder,
    notificationBadgeEnabled = notificationBadgeEnabled,
    notificationSoundEnabled = notificationSoundEnabled,
    notifyChannelMessages = notifyChannelMessages,
    notifyContactMessages = notifyContactMessages,
    notifyLowBattery = notifyLowBattery,
    notifyNewContacts = notifyNewContacts,
    notifyNewContactsContact = notifyNewContactsContact,
    notifyNewContactsRepeater = notifyNewContactsRepeater,
    notifyNewContactsRoom = notifyNewContactsRoom,
    notifyReactions = notifyReactions,
    notifyRoomMessages = notifyRoomMessages,
    presetLocation = presetLocation,
    quickRepliesPreferences = quickRepliesPreferences,
    recentEmojis = recentEmojis,
    remoteFloodFallback = remoteFloodFallback,
    replyWithQuote = replyWithQuote,
    rxLogFilter = rxLogFilter,
    selectedThemeId = selectedThemeId,
    showDiscoveredNodesOnMap = showDiscoveredNodesOnMap,
    showIncomingHeardCount = showIncomingHeardCount,
    showIncomingHopCount = showIncomingHopCount,
    showIncomingPath = showIncomingPath,
    showIncomingRegion = showIncomingRegion,
    showIncomingSendTime = showIncomingSendTime,
    showInlineImages = showInlineImages,
    showMapPreviewThumbnails = showMapPreviewThumbnails,
    tracePathViewMode = tracePathViewMode,
    translationOffersEnabled = translationOffersEnabled,
    translationTargetPreference = translationTargetPreference,
)

suspend fun PreferencesStore.backupUserDefaultsSnapshot(): BackupUserDefaultsDto = snapshot().toBackupUserDefaultsDto()

suspend fun BackupUserDefaultsDto.restoreInto(store: PreferencesStore, warning: (String) -> Unit): List<String> {
    val entries = LinkedHashMap<String, PreferenceWrite>()
    collectAbsentBooleans(entries)
    collectAbsentStrings(entries)
    val existing = translationTargetPreference?.let {
        runPreferences(warning, PREFERENCES_RESTORE_FAILED, fallback = { null }) {
            store.snapshot()
        } ?: return emptyList()
    }
    translationTargetPreference?.let { pref ->
        // Treat the legacy translation pair as one logical unit so a partial local setting is never overridden.
        val hasLanguage = PersistenceKeys.TRANSLATION_TARGET_LANGUAGE in existing.orEmpty()
        val hasUseDefault = PersistenceKeys.USE_DEFAULT_TRANSLATION_APP in existing.orEmpty()
        if (!hasLanguage && !hasUseDefault) {
            when (pref) {
                RustTranslationTargetPreference.MatchAppLanguage -> {
                    entries.putBool(PersistenceKeys.USE_DEFAULT_TRANSLATION_APP, false)
                    entries.putText(
                        PersistenceKeys.TRANSLATION_TARGET_LANGUAGE,
                        TranslationTargetPreference.MATCH_APP_LANGUAGE,
                    )
                }
                RustTranslationTargetPreference.SystemOverlay -> {
                    entries.putBool(PersistenceKeys.USE_DEFAULT_TRANSLATION_APP, true)
                    entries.putText(
                        PersistenceKeys.TRANSLATION_TARGET_LANGUAGE,
                        TranslationTargetPreference.MATCH_APP_LANGUAGE,
                    )
                }
                is RustTranslationTargetPreference.Language -> {
                    entries.putBool(PersistenceKeys.USE_DEFAULT_TRANSLATION_APP, false)
                    entries.putText(PersistenceKeys.TRANSLATION_TARGET_LANGUAGE, pref.v1)
                }
            }
        }
    }
    presetLocation?.let {
        entries.putText(PersistenceKeys.REGION_SELECTION, RegionSelectionStore.encoded(it.toDomainRegionSelection()))
    }
    quickRepliesPreferences?.let {
        entries.putText(PersistenceKeys.QUICK_REPLIES_PREFERENCES, it.toDomain().encodeJson())
    }
    entries.putCount(PersistenceKeys.AUTO_DELETE_STALE_NODES_DAYS, autoDeleteStaleNodesDays?.toClampedInt())
    entries.putCount(PersistenceKeys.DM_DIRECT_ATTEMPTS, dmDirectAttempts?.toClampedInt())
    entries.putCount(PersistenceKeys.DM_FLOOD_ATTEMPTS, dmFloodAttempts?.toClampedInt())
    entries.putCount(NotificationPreferenceKeys.LOW_BATTERY_THRESHOLD, lowBatteryThreshold?.toClampedInt())
    if (entries.isEmpty()) return emptyList()
    return runPreferences(warning, PREFERENCES_RESTORE_FAILED, fallback = { emptyList() }) {
        store.putAllIfAbsent(entries)
    }
}

private fun BackupUserDefaultsDto.collectAbsentBooleans(target: MutableMap<String, PreferenceWrite>) {
    target.putBool(PersistenceKeys.HAS_COMPLETED_ONBOARDING, hasCompletedOnboarding)
    target.putBool(PersistenceKeys.MAP_SHOW_LABELS, mapShowLabels)
    target.putBool(PersistenceKeys.MAP_SHOW_GRID, mapShowGrid)
    target.putBool(PersistenceKeys.MAP_CLUSTERING_ENABLED, mapClusteringEnabled)
    target.putBool(PersistenceKeys.MAP_NORTH_LOCKED, mapNorthLocked)
    target.putBool(PersistenceKeys.SHOW_DISCOVERED_NODES_ON_MAP, showDiscoveredNodesOnMap)
    target.putBool(PersistenceKeys.REPLY_WITH_QUOTE, replyWithQuote)
    target.putBool(PersistenceKeys.AUTO_PLAY_GIFS, autoPlayGifs)
    target.putBool(PersistenceKeys.SHOW_INCOMING_PATH, showIncomingPath)
    target.putBool(PersistenceKeys.SHOW_INCOMING_HOP_COUNT, showIncomingHopCount)
    target.putBool(PersistenceKeys.SHOW_INCOMING_REGION, showIncomingRegion)
    target.putBool(PersistenceKeys.SHOW_INCOMING_HEARD_COUNT, showIncomingHeardCount)
    target.putBool(PersistenceKeys.SHOW_INCOMING_SEND_TIME, showIncomingSendTime)
    target.putBool(PersistenceKeys.LINK_PREVIEWS_ENABLED, linkPreviewsEnabled)
    target.putBool(PersistenceKeys.SHOW_INLINE_IMAGES, showInlineImages)
    target.putBool(LinkPreviewScope.AUTO_RESOLVE_DM_KEY, linkPreviewsAutoResolveDm)
    target.putBool(LinkPreviewScope.AUTO_RESOLVE_CHANNELS_KEY, linkPreviewsAutoResolveChannels)
    target.putBool(PersistenceKeys.SHOW_MAP_PREVIEW_THUMBNAILS, showMapPreviewThumbnails)
    target.putBool(PersistenceKeys.HAS_SEEN_REPEATER_DRAG_HINT, hasSeenRepeaterDragHint)
    target.putBool(PersistenceKeys.TRANSLATION_OFFERS_ENABLED, translationOffersEnabled)
    target.putBool(PersistenceKeys.REMOTE_FLOOD_FALLBACK, remoteFloodFallback)
    target.putBool(NotificationPreferenceKeys.CONTACT_MESSAGES, notifyContactMessages)
    target.putBool(NotificationPreferenceKeys.CHANNEL_MESSAGES, notifyChannelMessages)
    target.putBool(NotificationPreferenceKeys.ROOM_MESSAGES, notifyRoomMessages)
    target.putBool(NotificationPreferenceKeys.NEW_CONTACT_DISCOVERED, notifyNewContacts)
    target.putBool(NotificationPreferenceKeys.DISCOVERY_CONTACT, notifyNewContactsContact)
    target.putBool(NotificationPreferenceKeys.DISCOVERY_REPEATER, notifyNewContactsRepeater)
    target.putBool(NotificationPreferenceKeys.DISCOVERY_ROOM, notifyNewContactsRoom)
    target.putBool(NotificationPreferenceKeys.REACTIONS, notifyReactions)
    target.putBool(NotificationPreferenceKeys.SOUND, notificationSoundEnabled)
    target.putBool(NotificationPreferenceKeys.BADGE, notificationBadgeEnabled)
    target.putBool(NotificationPreferenceKeys.LOW_BATTERY, notifyLowBattery)
}

private fun BackupUserDefaultsDto.collectAbsentStrings(target: MutableMap<String, PreferenceWrite>) {
    target.putText(PersistenceKeys.MAP_STYLE_SELECTION, mapStyleSelection)
    target.putText(PersistenceKeys.MAP_FILTER_MAIN_MAP, mapFilterMainMap)
    target.putText(PersistenceKeys.MAP_FILTER_TRACE_PATH, mapFilterTracePath)
    target.putText(PersistenceKeys.MAP_FILTER_NEIGHBOR_SNR, mapFilterNeighborSnr)
    target.putText(PersistenceKeys.RX_LOG_FILTER, rxLogFilter)
    target.putText(PersistenceKeys.MAP_COLOR_SCHEME_PREFERENCE, mapColorSchemePreference)
    target.putText(PersistenceKeys.SELECTED_THEME_ID, selectedThemeId)
    target.putText(PersistenceKeys.APP_COLOR_SCHEME_PREFERENCE, appColorSchemePreference)
    target.putText(NodeSortOrder.SORT_ORDER_PREFERENCE_KEY, nodesSortOrder)
    target.putText(NodeSortOrder.DISCOVERY_SORT_ORDER_PREFERENCE_KEY, discoverySortOrder)
    target.putText(RecentEmojisStore.PREFS_KEY, recentEmojis?.let(RecentEmojisStore::encode))
    target.putText(RecentEmojisStore.FREQUENT_PREFS_KEY, frequentEmojis?.let(RecentEmojisStore::encode))
    target.putText(PersistenceKeys.TRACE_PATH_VIEW_MODE, tracePathViewMode)
}

private fun MutableMap<String, PreferenceWrite>.putBool(key: String, value: Boolean?) {
    if (value != null) put(key, PreferenceWrite.Bool(value))
}

private fun MutableMap<String, PreferenceWrite>.putText(key: String, value: String?) {
    if (value != null) put(key, PreferenceWrite.Text(value))
}

private fun MutableMap<String, PreferenceWrite>.putCount(key: String, value: Int?) {
    if (value != null) put(key, PreferenceWrite.Count(value))
}

internal fun Map<String, Any>.toBackupUserDefaultsDto(): BackupUserDefaultsDto = backupUserDefaultsDto(
    hasCompletedOnboarding = bool(PersistenceKeys.HAS_COMPLETED_ONBOARDING),
    mapStyleSelection = text(PersistenceKeys.MAP_STYLE_SELECTION),
    mapFilterMainMap = text(PersistenceKeys.MAP_FILTER_MAIN_MAP),
    mapFilterTracePath = text(PersistenceKeys.MAP_FILTER_TRACE_PATH),
    mapFilterNeighborSnr = text(PersistenceKeys.MAP_FILTER_NEIGHBOR_SNR),
    rxLogFilter = text(PersistenceKeys.RX_LOG_FILTER),
    selectedThemeId = text(PersistenceKeys.SELECTED_THEME_ID),
    appColorSchemePreference = text(PersistenceKeys.APP_COLOR_SCHEME_PREFERENCE),
    mapShowLabels = bool(PersistenceKeys.MAP_SHOW_LABELS),
    mapShowGrid = bool(PersistenceKeys.MAP_SHOW_GRID),
    mapClusteringEnabled = bool(PersistenceKeys.MAP_CLUSTERING_ENABLED),
    mapNorthLocked = bool(PersistenceKeys.MAP_NORTH_LOCKED),
    showDiscoveredNodesOnMap = bool(PersistenceKeys.SHOW_DISCOVERED_NODES_ON_MAP),
    mapColorSchemePreference = text(PersistenceKeys.MAP_COLOR_SCHEME_PREFERENCE),
    replyWithQuote = bool(PersistenceKeys.REPLY_WITH_QUOTE),
    autoPlayGifs = bool(PersistenceKeys.AUTO_PLAY_GIFS),
    showIncomingPath = bool(PersistenceKeys.SHOW_INCOMING_PATH),
    showIncomingHopCount = bool(PersistenceKeys.SHOW_INCOMING_HOP_COUNT),
    showIncomingRegion = bool(PersistenceKeys.SHOW_INCOMING_REGION),
    showIncomingHeardCount = bool(PersistenceKeys.SHOW_INCOMING_HEARD_COUNT),
    showIncomingSendTime = bool(PersistenceKeys.SHOW_INCOMING_SEND_TIME),
    autoDeleteStaleNodesDays = count(PersistenceKeys.AUTO_DELETE_STALE_NODES_DAYS)?.toLong(),
    dmDirectAttempts = count(PersistenceKeys.DM_DIRECT_ATTEMPTS)?.toLong(),
    dmFloodAttempts = count(PersistenceKeys.DM_FLOOD_ATTEMPTS)?.toLong(),
    remoteFloodFallback = bool(PersistenceKeys.REMOTE_FLOOD_FALLBACK),
    discoverySortOrder = text(NodeSortOrder.DISCOVERY_SORT_ORDER_PREFERENCE_KEY),
    nodesSortOrder = text(NodeSortOrder.SORT_ORDER_PREFERENCE_KEY),
    linkPreviewsEnabled = bool(PersistenceKeys.LINK_PREVIEWS_ENABLED),
    linkPreviewsAutoResolveDm = bool(LinkPreviewScope.AUTO_RESOLVE_DM_KEY),
    linkPreviewsAutoResolveChannels = bool(LinkPreviewScope.AUTO_RESOLVE_CHANNELS_KEY),
    showInlineImages = bool(PersistenceKeys.SHOW_INLINE_IMAGES),
    showMapPreviewThumbnails = bool(PersistenceKeys.SHOW_MAP_PREVIEW_THUMBNAILS),
    recentEmojis = text(RecentEmojisStore.PREFS_KEY)?.let(RecentEmojisStore::decode),
    frequentEmojis = text(RecentEmojisStore.FREQUENT_PREFS_KEY)?.let {
        RecentEmojisStore.decode(it, RecentEmojisStore.MAX_FREQUENT)
    },
    hasSeenRepeaterDragHint = bool(PersistenceKeys.HAS_SEEN_REPEATER_DRAG_HINT),
    translationTargetPreference = TranslationTargetPreference.fromLegacy(
        text(PersistenceKeys.TRANSLATION_TARGET_LANGUAGE),
        bool(PersistenceKeys.USE_DEFAULT_TRANSLATION_APP),
    )?.toFfi(),
    translationOffersEnabled = bool(PersistenceKeys.TRANSLATION_OFFERS_ENABLED),
    tracePathViewMode = text(PersistenceKeys.TRACE_PATH_VIEW_MODE),
    presetLocation = text(PersistenceKeys.REGION_SELECTION)?.let(RegionSelectionStore::decodeStored)?.toFfi(),
    quickRepliesPreferences = text(PersistenceKeys.QUICK_REPLIES_PREFERENCES)
        ?.let(QuickRepliesPreferences::decodeJsonOrNull)
        ?.toFfi(),
    notifyContactMessages = bool(NotificationPreferenceKeys.CONTACT_MESSAGES),
    notifyChannelMessages = bool(NotificationPreferenceKeys.CHANNEL_MESSAGES),
    notifyRoomMessages = bool(NotificationPreferenceKeys.ROOM_MESSAGES),
    notifyNewContacts = bool(NotificationPreferenceKeys.NEW_CONTACT_DISCOVERED),
    notifyNewContactsContact = bool(NotificationPreferenceKeys.DISCOVERY_CONTACT),
    notifyNewContactsRepeater = bool(NotificationPreferenceKeys.DISCOVERY_REPEATER),
    notifyNewContactsRoom = bool(NotificationPreferenceKeys.DISCOVERY_ROOM),
    notifyReactions = bool(NotificationPreferenceKeys.REACTIONS),
    notificationSoundEnabled = bool(NotificationPreferenceKeys.SOUND),
    notificationBadgeEnabled = bool(NotificationPreferenceKeys.BADGE),
    notifyLowBattery = bool(NotificationPreferenceKeys.LOW_BATTERY),
    lowBatteryThreshold = count(NotificationPreferenceKeys.LOW_BATTERY_THRESHOLD)?.toLong(),
)

private fun Map<String, Any>.bool(key: String): Boolean? = this[key] as? Boolean

private fun Map<String, Any>.text(key: String): String? = this[key] as? String

private fun Map<String, Any>.count(key: String): Int? = this[key] as? Int

private fun Long.toClampedInt(): Int = coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

fun RegionSelection.toPresetLocation(): PresetLocation = PresetLocation(
    countryCode = countryCode,
    administrativeAreaCode = administrativeAreaCode,
    countyKey = countyKey,
    source = when (source) {
        RegionSource.LOCATION -> PresetLocationSource.LOCATION
        RegionSource.MANUAL -> PresetLocationSource.MANUAL
    },
)

fun PresetLocation.toRegionSelection(): RegionSelection = RegionSelection(
    countryCode = countryCode,
    administrativeAreaCode = administrativeAreaCode,
    countyKey = countyKey,
    source = when (source) {
        PresetLocationSource.LOCATION -> RegionSource.LOCATION
        PresetLocationSource.MANUAL -> RegionSource.MANUAL
    },
)

fun PresetLocation.toFfi(): RustPresetLocation = RustPresetLocation(
    administrativeAreaCode = administrativeAreaCode,
    countryCode = countryCode,
    countyKey = countyKey,
    source = when (source) {
        PresetLocationSource.LOCATION -> RustPresetLocationSource.LOCATION
        PresetLocationSource.MANUAL -> RustPresetLocationSource.MANUAL
    },
)

fun RustPresetLocation.toDomain(): PresetLocation = PresetLocation(
    countryCode = countryCode,
    administrativeAreaCode = administrativeAreaCode,
    countyKey = countyKey,
    source = when (source) {
        RustPresetLocationSource.LOCATION -> PresetLocationSource.LOCATION
        RustPresetLocationSource.MANUAL -> PresetLocationSource.MANUAL
    },
)

fun RegionSelection.toFfi(): RustPresetLocation = toPresetLocation().toFfi()

fun RustPresetLocation.toDomainRegionSelection(): RegionSelection = toDomain().toRegionSelection()

fun TranslationTargetPreference.toFfi(): RustTranslationTargetPreference = when (this) {
    TranslationTargetPreference.MatchAppLanguage -> RustTranslationTargetPreference.MatchAppLanguage
    TranslationTargetPreference.SystemOverlay -> RustTranslationTargetPreference.SystemOverlay
    is TranslationTargetPreference.Language -> RustTranslationTargetPreference.Language(languageCode)
}

fun RustTranslationTargetPreference.toDomain(): TranslationTargetPreference = when (this) {
    RustTranslationTargetPreference.MatchAppLanguage -> TranslationTargetPreference.MatchAppLanguage
    RustTranslationTargetPreference.SystemOverlay -> TranslationTargetPreference.SystemOverlay
    is RustTranslationTargetPreference.Language -> TranslationTargetPreference.Language(v1)
}

fun QuickRepliesPreferences.toFfi(): QuickRepliesPreferencesDto = QuickRepliesPreferencesDto(
    pathFormat = QuickReplyPathFormatDto(
        separator = when (pathFormat.separator) {
            QuickReplyPathSeparator.COMMA -> RustQuickReplyPathSeparator.Comma
            QuickReplyPathSeparator.ARROW -> RustQuickReplyPathSeparator.Arrow
            QuickReplyPathSeparator.SPACE -> RustQuickReplyPathSeparator.Space
        },
        uppercaseHex = pathFormat.uppercaseHex,
        zeroHopStyle = when (pathFormat.zeroHopStyle) {
            QuickReplyZeroHopStyle.DIRECT -> RustQuickReplyZeroHopStyle.Direct
            QuickReplyZeroHopStyle.ZERO_HOP -> RustQuickReplyZeroHopStyle.ZeroHop
        },
    ),
    templates = templates.map { template ->
        QuickReplyTemplateDto(
            id = template.id.toFfiBytes(),
            kind = when (template.kind) {
                QuickReplyTemplateKind.MESSAGE_REPLY -> RustQuickReplyTemplateKind.MESSAGE_REPLY
                QuickReplyTemplateKind.QUICK_MESSAGE -> RustQuickReplyTemplateKind.QUICK_MESSAGE
            },
            segments = template.segments.map { segment ->
                when (segment) {
                    is QuickReplySegment.Text -> QuickReplySegmentDto.Text(segment.value)
                    is QuickReplySegment.Token -> QuickReplySegmentDto.Token(segment.value.toFfi())
                }
            },
        )
    },
)

fun QuickRepliesPreferencesDto.toDomain(): QuickRepliesPreferences = QuickRepliesPreferences(
    templates = templates.map { template ->
        QuickReplyTemplate(
            id = template.id.toMc1Uuid(),
            kind = when (template.kind) {
                RustQuickReplyTemplateKind.MESSAGE_REPLY -> QuickReplyTemplateKind.MESSAGE_REPLY
                RustQuickReplyTemplateKind.QUICK_MESSAGE -> QuickReplyTemplateKind.QUICK_MESSAGE
            },
            segments = template.segments.mapNotNull { segment ->
                when (segment) {
                    is QuickReplySegmentDto.Text -> QuickReplySegment.Text(segment.v1)
                    is QuickReplySegmentDto.Token -> segment.v1.toDomain()?.let(QuickReplySegment::Token)
                }
            },
        )
    },
    pathFormat = QuickReplyPathFormat(
        separator = when (pathFormat.separator) {
            RustQuickReplyPathSeparator.Comma -> QuickReplyPathSeparator.COMMA
            RustQuickReplyPathSeparator.Arrow -> QuickReplyPathSeparator.ARROW
            RustQuickReplyPathSeparator.Space -> QuickReplyPathSeparator.SPACE
            is RustQuickReplyPathSeparator.Unknown -> QuickReplyPathSeparator.COMMA
        },
        uppercaseHex = pathFormat.uppercaseHex,
        zeroHopStyle = when (pathFormat.zeroHopStyle) {
            RustQuickReplyZeroHopStyle.Direct -> QuickReplyZeroHopStyle.DIRECT
            RustQuickReplyZeroHopStyle.ZeroHop -> QuickReplyZeroHopStyle.ZERO_HOP
            is RustQuickReplyZeroHopStyle.Unknown -> QuickReplyZeroHopStyle.DIRECT
        },
    ),
)

@Suppress("CyclomaticComplexMethod")
private fun QuickReplyToken.toFfi(): RustQuickReplyToken = when (this) {
    QuickReplyToken.PATH -> RustQuickReplyToken.Path
    QuickReplyToken.SENDER -> RustQuickReplyToken.Sender
    QuickReplyToken.HOPS -> RustQuickReplyToken.Hops
    QuickReplyToken.SNR -> RustQuickReplyToken.Snr
    QuickReplyToken.RSSI -> RustQuickReplyToken.Rssi
    QuickReplyToken.LAST_HOP -> RustQuickReplyToken.LastHop
    QuickReplyToken.LAST_HOP_NAME -> RustQuickReplyToken.LastHopName
    QuickReplyToken.FIRST_HOP -> RustQuickReplyToken.FirstHop
    QuickReplyToken.FIRST_HOP_NAME -> RustQuickReplyToken.FirstHopName
    QuickReplyToken.MSG_TIME -> RustQuickReplyToken.MsgTime
    QuickReplyToken.ARRIVALS -> RustQuickReplyToken.Arrivals
    QuickReplyToken.TIME -> RustQuickReplyToken.Time
    QuickReplyToken.UTC -> RustQuickReplyToken.Utc
    QuickReplyToken.DATE -> RustQuickReplyToken.Date
    QuickReplyToken.BATTERY -> RustQuickReplyToken.Battery
    QuickReplyToken.VOLTAGE -> RustQuickReplyToken.Voltage
    QuickReplyToken.REGION -> RustQuickReplyToken.Region
    QuickReplyToken.GRID -> RustQuickReplyToken.Grid
    QuickReplyToken.COORDS -> RustQuickReplyToken.Coords
    QuickReplyToken.ALTITUDE -> RustQuickReplyToken.Altitude
}

@Suppress("CyclomaticComplexMethod")
private fun RustQuickReplyToken.toDomain(): QuickReplyToken? = when (this) {
    RustQuickReplyToken.Path -> QuickReplyToken.PATH
    RustQuickReplyToken.Sender -> QuickReplyToken.SENDER
    RustQuickReplyToken.Hops -> QuickReplyToken.HOPS
    RustQuickReplyToken.Snr -> QuickReplyToken.SNR
    RustQuickReplyToken.Rssi -> QuickReplyToken.RSSI
    RustQuickReplyToken.LastHop -> QuickReplyToken.LAST_HOP
    RustQuickReplyToken.LastHopName -> QuickReplyToken.LAST_HOP_NAME
    RustQuickReplyToken.FirstHop -> QuickReplyToken.FIRST_HOP
    RustQuickReplyToken.FirstHopName -> QuickReplyToken.FIRST_HOP_NAME
    RustQuickReplyToken.MsgTime -> QuickReplyToken.MSG_TIME
    RustQuickReplyToken.Arrivals -> QuickReplyToken.ARRIVALS
    RustQuickReplyToken.Time -> QuickReplyToken.TIME
    RustQuickReplyToken.Utc -> QuickReplyToken.UTC
    RustQuickReplyToken.Date -> QuickReplyToken.DATE
    RustQuickReplyToken.Battery -> QuickReplyToken.BATTERY
    RustQuickReplyToken.Voltage -> QuickReplyToken.VOLTAGE
    RustQuickReplyToken.Region -> QuickReplyToken.REGION
    RustQuickReplyToken.Grid -> QuickReplyToken.GRID
    RustQuickReplyToken.Coords -> QuickReplyToken.COORDS
    RustQuickReplyToken.Altitude -> QuickReplyToken.ALTITUDE
    is RustQuickReplyToken.Unknown -> null
}

private const val PREFERENCES_RESTORE_FAILED = "Preferences restore failed"
