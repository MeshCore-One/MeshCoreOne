package one.meshcore.rust

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import one.meshcore.backup.BackupImportPreview
import one.meshcore.backup.BackupImportResult
import one.meshcore.backup.toDomain
import one.meshcore.model.PresetLocationSource
import one.meshcore.testing.backup.backupJson
import one.meshcore.testing.backup.backupJsonObject
import uniffi.mc1_store.BackupUserDefaultsDto
import uniffi.mc1_store.TranslationTargetPreference as RustTranslationTargetPreference

data class RustBackupCommitOutput(val result: BackupImportResult, val restoredUserDefaults: BackupUserDefaultsDto?)

private fun uniffi.mc1_store.PresetLocation.toFixtureJsonObject(): JsonObject {
    val domain = toDomain()
    return backupJsonObject(
        "countryCode" to domain.countryCode,
        "administrativeAreaCode" to domain.administrativeAreaCode,
        "countyKey" to domain.countyKey,
        "source" to when (domain.source) {
            PresetLocationSource.LOCATION -> "location"
            PresetLocationSource.MANUAL -> "manual"
        },
    )
}

private fun RustTranslationTargetPreference.toFixtureJsonObject(): JsonObject = buildJsonObject {
    when (this@toFixtureJsonObject) {
        RustTranslationTargetPreference.MatchAppLanguage -> put("kind", "matchAppLanguage")
        RustTranslationTargetPreference.SystemOverlay -> put("kind", "systemOverlay")
        is RustTranslationTargetPreference.Language -> {
            put("kind", "language")
            put("languageCode", v1)
        }
    }
}

fun BackupUserDefaultsDto.toFixtureJsonObject(): JsonObject = backupJsonObject(
    "hasCompletedOnboarding" to hasCompletedOnboarding, "liveActivityEnabled" to liveActivityEnabled,
    "mapStyleSelection" to mapStyleSelection, "selectedThemeID" to selectedThemeId,
    "appColorSchemePreference" to appColorSchemePreference, "mapShowLabels" to mapShowLabels,
    "mapShowGrid" to mapShowGrid, "mapClusteringEnabled" to mapClusteringEnabled,
    "mapNorthLocked" to mapNorthLocked, "showDiscoveredNodesOnMap" to showDiscoveredNodesOnMap,
    "mapFilterMainMap" to mapFilterMainMap, "mapFilterTracePath" to mapFilterTracePath,
    "mapFilterNeighborSNR" to mapFilterNeighborSnr, "rxLogFilter" to rxLogFilter,
    "mapColorSchemePreference" to mapColorSchemePreference, "replyWithQuote" to replyWithQuote,
    "showInlineImages" to showInlineImages, "autoPlayGIFs" to autoPlayGifs,
    "showIncomingPath" to showIncomingPath, "showIncomingHopCount" to showIncomingHopCount,
    "showIncomingRegion" to showIncomingRegion, "showIncomingHeardCount" to showIncomingHeardCount,
    "showIncomingSendTime" to showIncomingSendTime, "autoDeleteStaleNodesDays" to autoDeleteStaleNodesDays,
    "dmDirectAttempts" to dmDirectAttempts, "dmFloodAttempts" to dmFloodAttempts,
    "remoteFloodFallback" to remoteFloodFallback, "discoverySortOrder" to discoverySortOrder,
    "nodesSortOrder" to nodesSortOrder, "tracePathViewMode" to tracePathViewMode,
    "linkPreviewsEnabled" to linkPreviewsEnabled, "linkPreviewsAutoResolveDM" to linkPreviewsAutoResolveDm,
    "linkPreviewsAutoResolveChannels" to linkPreviewsAutoResolveChannels,
    "showMapPreviewThumbnails" to showMapPreviewThumbnails, "frequentEmojis" to frequentEmojis,
    "recentEmojis" to recentEmojis, "hasSeenRepeaterDragHint" to hasSeenRepeaterDragHint,
    "translationTargetPreference" to translationTargetPreference?.toFixtureJsonObject(),
    "translationOffersEnabled" to translationOffersEnabled,
    "presetLocation" to presetLocation?.toFixtureJsonObject(),
    "quickRepliesPreferences" to quickRepliesPreferences?.let {
        backupJson.parseToJsonElement(it.toDomain().encodeJson())
    },
    "notifyContactMessages" to notifyContactMessages, "notifyChannelMessages" to notifyChannelMessages,
    "notifyRoomMessages" to notifyRoomMessages, "notifyNewContacts" to notifyNewContacts,
    "notifyNewContactsContact" to notifyNewContactsContact,
    "notifyNewContactsRepeater" to notifyNewContactsRepeater,
    "notifyNewContactsRoom" to notifyNewContactsRoom, "notifyReactions" to notifyReactions,
    "notificationSoundEnabled" to notificationSoundEnabled,
    "notificationBadgeEnabled" to notificationBadgeEnabled, "notifyLowBattery" to notifyLowBattery,
    "lowBatteryThreshold" to lowBatteryThreshold,
)

fun previewBackupJsonViaRust(json: String): BackupImportPreview = runBlocking {
    TestRustRuntime("mc1-backup-preview-").use { it.previewBackupJson(json) }
}

fun stageAndCommitBackupJsonViaRust(
    json: String,
    localUserDefaults: BackupUserDefaultsDto? = null,
): RustBackupCommitOutput = runBlocking {
    TestRustRuntime("mc1-backup-commit-").use { it.stageAndCommitBackupJson(json, localUserDefaults) }
}

fun roundTripBackupJsonViaRust(
    json: String,
    exportDateEpochSeconds: Double = 1_700_000_000.0,
    appVersion: String = "1.0.0",
    appBuild: String = "1",
    localUserDefaults: BackupUserDefaultsDto? = null,
): String = runBlocking {
    TestRustRuntime("mc1-backup-roundtrip-").use { rt ->
        val committed = rt.stageAndCommitBackupJson(json, localUserDefaults)
        rt.exportBackupJson(exportDateEpochSeconds, appVersion, appBuild, committed.restoredUserDefaults)
    }
}

fun roundTripBackupJsonObjectViaRust(
    json: String,
    exportDateEpochSeconds: Double = 1_700_000_000.0,
    appVersion: String = "1.0.0",
    appBuild: String = "1",
    localUserDefaults: BackupUserDefaultsDto? = null,
): JsonObject = runBlocking {
    TestRustRuntime("mc1-backup-roundtrip-obj-").use { rt ->
        val committed = rt.stageAndCommitBackupJson(json, localUserDefaults)
        rt.exportBackupJsonObject(exportDateEpochSeconds, appVersion, appBuild, committed.restoredUserDefaults)
    }
}
