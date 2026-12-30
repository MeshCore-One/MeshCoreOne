package one.meshcore.settings

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import one.meshcore.backup.RegionSelection
import one.meshcore.chat.translation.TranslationTargetPreference
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.prefs.ObservedPref
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferenceWrite
import one.meshcore.prefs.PreferencesStore
import one.meshcore.suspendRunCatching
import one.meshcore.text.prefixExtendedGraphemes
import kotlin.math.abs

data class BatteryDiagnostics(val percentage: Int, val voltage: Double, val millivolts: Int)

data class ChatDisplayPreferences(
    val showIncomingPath: Boolean = PersistenceKeys.DEFAULT_SHOW_INCOMING_PATH,
    val showIncomingHopCount: Boolean = PersistenceKeys.DEFAULT_SHOW_INCOMING_HOP_COUNT,
    val showIncomingRegion: Boolean = PersistenceKeys.DEFAULT_SHOW_INCOMING_REGION,
    val showIncomingHeardCount: Boolean = PersistenceKeys.DEFAULT_SHOW_INCOMING_HEARD_COUNT,
    val showIncomingSendTime: Boolean = PersistenceKeys.DEFAULT_SHOW_INCOMING_SEND_TIME,
    val replyWithQuote: Boolean = PersistenceKeys.DEFAULT_REPLY_WITH_QUOTE,
    val linkPreviewsEnabled: Boolean = PersistenceKeys.DEFAULT_LINK_PREVIEWS_ENABLED,
    val linkPreviewsAutoResolveDM: Boolean = LinkPreviewScope.DEFAULT_AUTO_RESOLVE_DM,
    val linkPreviewsAutoResolveChannels: Boolean = LinkPreviewScope.DEFAULT_AUTO_RESOLVE_CHANNELS,
    val autoPlayGIFs: Boolean = PersistenceKeys.DEFAULT_AUTO_PLAY_GIFS,
    val showMapPreviewThumbnails: Boolean = PersistenceKeys.DEFAULT_SHOW_MAP_PREVIEW_THUMBNAILS,
    val pixelPaintShowsGrid: Boolean = PersistenceKeys.DEFAULT_PIXEL_PAINT_SHOWS_GRID,
)

object LinkPreviewScope {
    const val AUTO_RESOLVE_DM_KEY = "linkPreviewsAutoResolveDM"
    const val AUTO_RESOLVE_CHANNELS_KEY = "linkPreviewsAutoResolveChannels"
    const val DEFAULT_AUTO_RESOLVE_DM = true
    const val DEFAULT_AUTO_RESOLVE_CHANNELS = true
}

suspend fun PreferencesStore.loadChatDisplayPreferences(): ChatDisplayPreferences = ChatDisplayPreferences(
    showIncomingPath = getBoolean(PersistenceKeys.SHOW_INCOMING_PATH)
        ?: PersistenceKeys.DEFAULT_SHOW_INCOMING_PATH,
    showIncomingHopCount = getBoolean(PersistenceKeys.SHOW_INCOMING_HOP_COUNT)
        ?: PersistenceKeys.DEFAULT_SHOW_INCOMING_HOP_COUNT,
    showIncomingRegion = getBoolean(PersistenceKeys.SHOW_INCOMING_REGION)
        ?: PersistenceKeys.DEFAULT_SHOW_INCOMING_REGION,
    showIncomingHeardCount = getBoolean(PersistenceKeys.SHOW_INCOMING_HEARD_COUNT)
        ?: PersistenceKeys.DEFAULT_SHOW_INCOMING_HEARD_COUNT,
    showIncomingSendTime = getBoolean(PersistenceKeys.SHOW_INCOMING_SEND_TIME)
        ?: PersistenceKeys.DEFAULT_SHOW_INCOMING_SEND_TIME,
    replyWithQuote = getBoolean(PersistenceKeys.REPLY_WITH_QUOTE)
        ?: PersistenceKeys.DEFAULT_REPLY_WITH_QUOTE,
    linkPreviewsEnabled = getBoolean(PersistenceKeys.LINK_PREVIEWS_ENABLED)
        ?: PersistenceKeys.DEFAULT_LINK_PREVIEWS_ENABLED,
    linkPreviewsAutoResolveDM = getBoolean(LinkPreviewScope.AUTO_RESOLVE_DM_KEY)
        ?: LinkPreviewScope.DEFAULT_AUTO_RESOLVE_DM,
    linkPreviewsAutoResolveChannels = getBoolean(LinkPreviewScope.AUTO_RESOLVE_CHANNELS_KEY)
        ?: LinkPreviewScope.DEFAULT_AUTO_RESOLVE_CHANNELS,
    autoPlayGIFs = getBoolean(PersistenceKeys.AUTO_PLAY_GIFS)
        ?: PersistenceKeys.DEFAULT_AUTO_PLAY_GIFS,
    showMapPreviewThumbnails = getBoolean(PersistenceKeys.SHOW_MAP_PREVIEW_THUMBNAILS)
        ?: PersistenceKeys.DEFAULT_SHOW_MAP_PREVIEW_THUMBNAILS,
    pixelPaintShowsGrid = getBoolean(PersistenceKeys.PIXEL_PAINT_SHOWS_GRID)
        ?: PersistenceKeys.DEFAULT_PIXEL_PAINT_SHOWS_GRID,
)

suspend fun PreferencesStore.setShowIncomingPath(value: Boolean) = putBoolean(PersistenceKeys.SHOW_INCOMING_PATH, value)

suspend fun PreferencesStore.setShowIncomingHopCount(value: Boolean) =
    putBoolean(PersistenceKeys.SHOW_INCOMING_HOP_COUNT, value)

suspend fun PreferencesStore.setShowIncomingRegion(value: Boolean) =
    putBoolean(PersistenceKeys.SHOW_INCOMING_REGION, value)

suspend fun PreferencesStore.setShowIncomingHeardCount(value: Boolean) =
    putBoolean(PersistenceKeys.SHOW_INCOMING_HEARD_COUNT, value)

suspend fun PreferencesStore.setShowIncomingSendTime(value: Boolean) =
    putBoolean(PersistenceKeys.SHOW_INCOMING_SEND_TIME, value)

suspend fun PreferencesStore.setReplyWithQuote(value: Boolean) = putBoolean(PersistenceKeys.REPLY_WITH_QUOTE, value)

data class ConnectionDiagnostics(
    val state: String,
    val intent: String,
    val lastDisconnectDiagnostic: String?,
    val deviceName: String?,
    val deviceId: String?,
    val lastConnectedEpochSeconds: Double?,
    val bleSummary: String? = null,
)

suspend fun restoreDebugLogCollection(
    preferences: PreferencesStore,
    onCollectionChanged: suspend (Boolean) -> Unit = {},
) {
    val enabled = preferences.getBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS) == true
    DebugLogBuffer.restoreCollectionEnabled(enabled)
    onCollectionChanged(DebugLogBuffer.isCollectionEnabled())
}

suspend fun setDebugLogCollection(
    turnOn: Boolean,
    preferences: PreferencesStore,
    onCollectionChanged: suspend (Boolean) -> Unit = {},
    clearRows: suspend () -> Unit,
): Boolean {
    if (turnOn) {
        val accepted = DebugLogBuffer.enableCollection()
        if (accepted) {
            preferences.putBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS, true)
            onCollectionChanged(true)
        }
        return accepted
    }
    preferences.putBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS, false)
    onCollectionChanged(false)
    return suspendRunCatching {
        DebugLogBuffer.disableCollection(clearRows)
        false
    }.getOrElse { failure ->
        if (failure is Exception && DebugLogBuffer.enableCollection()) {
            preferences.putBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS, true)
            onCollectionChanged(true)
        }
        throw failure
    }
}

private const val MESSAGE_MAX_LENGTH = 4000

data class DebugLogSource(val subsystem: String, val category: String)

data class DebugLogEntryDto(
    val id: Uuid,
    val timestamp: Long,
    val level: DebugLogLevel,
    val subsystem: String,
    val category: String,
    val message: String,
) {
    companion object {
        fun of(
            id: Uuid,
            timestamp: Long,
            level: DebugLogLevel,
            source: DebugLogSource,
            message: String,
        ): DebugLogEntryDto = DebugLogEntryDto(
            id = id,
            timestamp = timestamp,
            level = level,
            subsystem = source.subsystem,
            category = source.category,
            message = prefixExtendedGraphemes(message, MESSAGE_MAX_LENGTH),
        )
    }
}

enum class DebugLogLevel(val raw: Int) {
    DEBUG(0),
    INFO(1),
    NOTICE(2),
    WARNING(3),
    ERROR(4),
    FAULT(5),
    ;

    val label: String get() = name

    companion object {
        fun fromRaw(raw: Int): DebugLogLevel = entries.firstOrNull { it.raw == raw } ?: INFO
    }
}

interface DebugLogStore {
    suspend fun saveDebugLogEntries(entries: List<DebugLogEntryDto>)

    suspend fun fetchDebugLogEntries(since: Long, limit: Int): List<DebugLogEntryDto>

    suspend fun countDebugLogEntries(): Int

    suspend fun pruneDebugLogEntries(olderThanMillis: Long, keepCount: Int)

    suspend fun clearDebugLogEntries()
}

object DebugLogRetention {
    const val WINDOW_MS: Long = 7L * 24L * 60L * 60L * 1000L

    const val MAX_ENTRIES: Int = 50_000

    const val PRUNE_INTERVAL_MS: Long = 60L * 60L * 1000L
}

data class DeviceDiagnostics(
    val isConnected: Boolean,
    val name: String,
    val firmwareVersionString: String,
    val firmwareVersion: Int,
    val manufacturerName: String,
    val buildDate: String,
    val frequencyKHz: Long,
    val bandwidthHz: Long,
    val spreadingFactor: Int,
    val codingRate: Int,
    val txPower: Int,
    val maxTxPower: Int,
    val maxContacts: Int,
    val maxChannels: Int,
    val manualAddContacts: Boolean,
    val multiAcks: Int,
)

enum class GpsSource(val rawValue: String) {
    PHONE("phone"),
    DEVICE("device"),
    ;

    companion object {
        fun fromRaw(raw: String?): GpsSource? = entries.firstOrNull { it.rawValue == raw }
    }
}

data class DeviceGpsState(val isSupported: Boolean, val isEnabled: Boolean) {
    companion object {
        val unsupported = DeviceGpsState(isSupported = false, isEnabled = false)
    }
}

class DeviceWriteVerificationFailed(val expected: String, val actual: String) :
    Exception("Device write verification failed: expected $expected, got $actual")

class DeviceGpsVerificationFailed(val expectedEnabled: Boolean, val actualEnabled: Boolean) :
    Exception(
        "Device GPS setting was not saved. Expected '${if (expectedEnabled) "On" else "Off"}' " +
            "but device reports '${if (actualEnabled) "On" else "Off"}'.",
    )

object KeyGenerationService {
    const val SEED_SIZE = 32
    const val PUBLIC_KEY_SIZE = 32
    const val EXPANDED_PRIVATE_KEY_SIZE = 64

    private const val BYTE_MASK = 0xFF
    private const val SCALAR_LAST_INDEX = 31
    private const val CLAMP_LOW_MASK = 0x07
    private const val CLAMP_HIGH_CLEAR_MASK = 0x80
    private const val CLAMP_HIGH_SET_MASK = 0x40

    data class GeneratedIdentity(val expandedPrivateKey: ByteArray, val publicKey: ByteArray) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is GeneratedIdentity) return false
            return expandedPrivateKey.contentEquals(other.expandedPrivateKey) &&
                publicKey.contentEquals(other.publicKey)
        }

        override fun hashCode(): Int = 31 * expandedPrivateKey.contentHashCode() + publicKey.contentHashCode()

        override fun toString(): String =
            "GeneratedIdentity(expandedPrivateKey=<redacted>, publicKey=<${publicKey.size}B>)"
    }

    sealed class Error : Exception() {
        data object MaxAttemptsExceeded : Error()
        data object ReservedPrefix : Error()
    }

    fun validateExpandedKey(data: ByteArray): Boolean {
        if (data.size != EXPANDED_PRIVATE_KEY_SIZE) return false
        val scalarFirst = data[0].toInt() and BYTE_MASK
        val scalarLast = data[SCALAR_LAST_INDEX].toInt() and BYTE_MASK
        return scalarFirst and CLAMP_LOW_MASK == 0 &&
            scalarLast and CLAMP_HIGH_CLEAR_MASK == 0 &&
            scalarLast and CLAMP_HIGH_SET_MASK == CLAMP_HIGH_SET_MASK
    }
}

object RegionSelectionStore {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun load(prefs: PreferencesStore): RegionSelection? =
        prefs.getString(PersistenceKeys.REGION_SELECTION)?.let(::decodeStored)

    fun decodeStored(raw: String): RegionSelection? =
        runCatching { json.decodeFromString(RegionSelection.serializer(), raw) }.getOrNull()

    suspend fun save(prefs: PreferencesStore, selection: RegionSelection) {
        prefs.putString(PersistenceKeys.REGION_SELECTION, encoded(selection))
    }

    suspend fun saveIfAbsent(prefs: PreferencesStore, selection: RegionSelection): Boolean =
        prefs.putIfAbsent(PersistenceKeys.REGION_SELECTION, PreferenceWrite.Text(encoded(selection)))

    suspend fun clear(prefs: PreferencesStore) {
        prefs.remove(PersistenceKeys.REGION_SELECTION)
    }

    fun encoded(selection: RegionSelection): String = json.encodeToString(RegionSelection.serializer(), selection)
}

object VanityPrefix {
    const val MIN_LENGTH = 1
    const val MAX_LENGTH = 4

    sealed class Validation {
        data object Ok : Validation()
        data object InvalidLength : Validation()
        data object Reserved : Validation()
        data object InvalidHex : Validation()
    }

    fun sanitize(raw: String): String = raw.filter { it in HEX_DIGITS }.uppercase().take(MAX_LENGTH)

    fun validate(raw: String): Validation {
        val cleaned = raw.trim()
        val upper = cleaned.uppercase()
        return when {
            cleaned.length !in MIN_LENGTH..MAX_LENGTH -> Validation.InvalidLength
            cleaned.any { it !in HEX_DIGITS } -> Validation.InvalidHex
            upper.length >= 2 && (upper.startsWith("00") || upper.startsWith("FF")) -> Validation.Reserved
            else -> Validation.Ok
        }
    }

    fun matchesPrefix(publicKeyHex: String, prefix: String): Boolean {
        val cleaned = prefix.trim()
        if (cleaned.isEmpty()) return true
        return publicKeyHex.startsWith(cleaned, ignoreCase = true)
    }

    private const val HEX_DIGITS = "0123456789abcdefABCDEF"
}

fun adoptRadioGpsAsSource(deviceGpsEnabled: Boolean, hasSetGpsSource: Boolean): Boolean =
    deviceGpsEnabled && !hasSetGpsSource

enum class AdvertLocationPolicy(val rawValue: Int) {
    NONE(0),
    SHARE(1),
    PREFS(2),
    ;

    val isEnabled: Boolean
        get() = this != NONE

    companion object {
        fun fromRaw(raw: Int): AdvertLocationPolicy? = entries.firstOrNull { it.rawValue == raw }

        fun fromSharePublicly(enabled: Boolean): AdvertLocationPolicy = if (enabled) PREFS else NONE

        fun forSharePublicly(
            share: Boolean,
            autoUpdateLocation: Boolean,
            deviceHasGps: Boolean,
            gpsSource: GpsSource,
        ): AdvertLocationPolicy {
            if (!share) return NONE
            if (autoUpdateLocation && deviceHasGps && gpsSource == GpsSource.DEVICE) return SHARE
            return PREFS
        }
    }
}

suspend fun runDangerZoneFactoryReset(
    servicesAvailable: Boolean,
    sendReset: suspend () -> Unit,
    afterExpectedReboot: suspend () -> Unit,
): Boolean {
    if (!servicesAvailable) return false
    try {
        sendReset()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
    }
    afterExpectedReboot()
    return true
}

suspend fun runFactoryResetWhileFetchSuspended(
    suspendFetching: suspend () -> Unit,
    resumeFetching: suspend () -> Unit,
    sendReset: suspend () -> Unit,
    afterExpectedReboot: suspend () -> Unit,
): Boolean {
    suspendFetching()
    var tearingDown = false
    return try {
        runDangerZoneFactoryReset(
            servicesAvailable = true,
            sendReset = sendReset,
            afterExpectedReboot = {
                tearingDown = true
                afterExpectedReboot()
            },
        )
    } catch (cancelled: CancellationException) {
        if (!tearingDown) resumeFetching()
        throw cancelled
    }
}

fun shouldPollDeviceGps(
    autoUpdateLocation: Boolean,
    gpsSource: GpsSource,
    deviceGpsEnabled: Boolean,
    hasRefresh: Boolean,
): Boolean = autoUpdateLocation &&
    gpsSource == GpsSource.DEVICE &&
    deviceGpsEnabled &&
    hasRefresh

@Immutable
data class DeviceOtherParamsSnapshot(
    val telemetryModeBase: Int,
    val telemetryModeLocation: Int,
    val telemetryModeEnvironment: Int,
    // Wire value is 0 or 1; the picker displays this plus one.
    val multiAcks: Int,
    val pathHashMode: Int,
    val firmwareVersion: Int,
) {
    val telemetryModes: TelemetryModes
        get() = TelemetryModes.masked(telemetryModeBase, telemetryModeLocation, telemetryModeEnvironment)

    val supportsPathHashMode: Boolean
        get() = firmwareVersion >= PATH_HASH_MODE_MIN_FIRMWARE_VERSION

    companion object {
        private const val PATH_HASH_MODE_MIN_FIRMWARE_VERSION = 10

        const val TELEMETRY_MODE_OFF = 0
        const val TELEMETRY_MODE_TRUSTED_ONLY = 1
        const val TELEMETRY_MODE_EVERYONE = 2
    }
}

object FirmwareVersion {
    const val REGION_DEFAULT_SCOPE_MIN_MAJOR: Int = 1
    const val REGION_DEFAULT_SCOPE_MIN_MINOR: Int = 15

    fun isAtLeast(versionString: String, major: Int, minor: Int): Boolean {
        val parsed = parse(versionString) ?: return false
        return when {
            parsed.first > major -> true
            parsed.first < major -> false
            else -> parsed.second >= minor
        }
    }

    fun supportsRegionDefaultScope(versionString: String?): Boolean = isAtLeast(
        versionString.orEmpty(),
        REGION_DEFAULT_SCOPE_MIN_MAJOR,
        REGION_DEFAULT_SCOPE_MIN_MINOR,
    )

    private fun parse(raw: String): Pair<Int, Int>? {
        for (token in versionTokens(raw)) {
            val parts = token.split('.')
            if (parts.size >= 2) {
                val maj = parts[0].toIntOrNull()
                val min = parts[1].toIntOrNull()
                if (maj != null && min != null) return maj to min
            }
        }
        return null
    }

    private fun versionTokens(raw: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        for (ch in raw) {
            if (ch.isDigit() || ch == '.') {
                current.append(ch)
            } else if (current.isNotEmpty()) {
                tokens.add(current.toString())
                current.clear()
            }
        }
        if (current.isNotEmpty()) tokens.add(current.toString())
        return tokens
    }
}

fun sanitizePrivateKeyHexInput(raw: String): String = raw.filter { it in HEX_DIGITS }.uppercase()

fun isPrivateKeyHexLength(raw: String): Boolean {
    val cleaned = raw.trim().removePrefix("0x").removePrefix("0X").filterNot { it.isWhitespace() }
    return cleaned.length == PRIVATE_KEY_HEX_LENGTH && cleaned.all { it in HEX_DIGITS }
}

fun parsePrivateKeyHex(raw: String): ByteArray? {
    val cleaned = raw.trim().removePrefix("0x").removePrefix("0X").filterNot { it.isWhitespace() }
    if (cleaned.length != PRIVATE_KEY_HEX_LENGTH || !cleaned.all { it in HEX_DIGITS }) return null
    return decodeHex(cleaned)?.takeIf { KeyGenerationService.validateExpandedKey(it) }
}

private const val PRIVATE_KEY_BYTE_LENGTH = KeyGenerationService.EXPANDED_PRIVATE_KEY_SIZE
private const val PRIVATE_KEY_HEX_LENGTH = PRIVATE_KEY_BYTE_LENGTH * 2
private const val HEX_DIGITS = "0123456789abcdefABCDEF"

data class LocationSettingsSnapshot(val latitude: Double, val longitude: Double, val advertLocationPolicyRaw: Int) {
    val hasLocation: Boolean
        get() = latitude != 0.0 || longitude != 0.0

    val shareLocationPublicly: Boolean
        get() = advertLocationPolicyRaw > AdvertLocationPolicy.NONE.rawValue
}

data class TranslationTargetPreferences(
    val languageRawValue: String = PersistenceKeys.DEFAULT_TRANSLATION_TARGET_LANGUAGE,
    val useDefaultTranslationApp: Boolean = PersistenceKeys.DEFAULT_USE_DEFAULT_TRANSLATION_APP,
    val translationOffersEnabled: Boolean = PersistenceKeys.DEFAULT_TRANSLATION_OFFERS_ENABLED,
) {
    val usesSystemOverlay: Boolean
        get() = TranslationTargetPreference.usesSystemOverlay(languageRawValue, useDefaultTranslationApp)

    val targetPreference: TranslationTargetPreference
        get() = if (usesSystemOverlay) {
            TranslationTargetPreference.SystemOverlay
        } else {
            TranslationTargetPreference.fromRawValue(languageRawValue)
        }

    fun resolvedLanguageCode(appLocaleIdentifier: String): String =
        targetPreference.resolvedLanguageCode(appLocaleIdentifier)
}

class TranslationTargetPreferencesStore(private val preferences: PreferencesStore, scope: CoroutineScope) {
    private val _state = MutableStateFlow(TranslationTargetPreferences())
    val state: StateFlow<TranslationTargetPreferences> = _state.asStateFlow()

    private val languagePref = ObservedPref(
        initial = PersistenceKeys.DEFAULT_TRANSLATION_TARGET_LANGUAGE,
        scope = scope,
        flow = preferences.observeString(PersistenceKeys.TRANSLATION_TARGET_LANGUAGE)
            .map { it ?: PersistenceKeys.DEFAULT_TRANSLATION_TARGET_LANGUAGE },
        write = { preferences.putString(PersistenceKeys.TRANSLATION_TARGET_LANGUAGE, it) },
    )
    private val defaultAppPref = ObservedPref(
        initial = PersistenceKeys.DEFAULT_USE_DEFAULT_TRANSLATION_APP,
        scope = scope,
        flow = preferences.observeBoolean(PersistenceKeys.USE_DEFAULT_TRANSLATION_APP)
            .map { it ?: PersistenceKeys.DEFAULT_USE_DEFAULT_TRANSLATION_APP },
        write = { preferences.putBoolean(PersistenceKeys.USE_DEFAULT_TRANSLATION_APP, it) },
    )
    private val offersPref = ObservedPref(
        initial = PersistenceKeys.DEFAULT_TRANSLATION_OFFERS_ENABLED,
        scope = scope,
        flow = preferences.observeBoolean(PersistenceKeys.TRANSLATION_OFFERS_ENABLED)
            .map { it ?: PersistenceKeys.DEFAULT_TRANSLATION_OFFERS_ENABLED },
        write = { preferences.putBoolean(PersistenceKeys.TRANSLATION_OFFERS_ENABLED, it) },
    )

    init {
        scope.launch { languagePref.state.collect { v -> _state.update { it.copy(languageRawValue = v) } } }
        scope.launch { defaultAppPref.state.collect { v -> _state.update { it.copy(useDefaultTranslationApp = v) } } }
        scope.launch { offersPref.state.collect { v -> _state.update { it.copy(translationOffersEnabled = v) } } }
    }

    fun setLanguageRawValue(value: String) {
        languagePref.set(value)
        defaultAppPref.set(false)
        _state.update { it.copy(languageRawValue = value, useDefaultTranslationApp = false) }
    }

    fun setUseDefaultTranslationApp(value: Boolean) {
        val current = _state.value
        val nextLanguage = if (!value &&
            TranslationTargetPreference(current.languageRawValue).isSystemOverlay
        ) {
            TranslationTargetPreference.MATCH_APP_LANGUAGE
        } else {
            current.languageRawValue
        }
        defaultAppPref.set(value)
        if (nextLanguage != current.languageRawValue) languagePref.set(nextLanguage)
        _state.value = current.copy(useDefaultTranslationApp = value, languageRawValue = nextLanguage)
    }

    fun setTranslationOffersEnabled(value: Boolean) {
        offersPref.set(value)
        _state.update { it.copy(translationOffersEnabled = value) }
    }

    fun adoptOverlaySentinel() {
        val current = _state.value
        if (!TranslationTargetPreference(current.languageRawValue).isSystemOverlay) return
        defaultAppPref.set(true)
        languagePref.set(TranslationTargetPreference.MATCH_APP_LANGUAGE)
        _state.value = current.copy(
            useDefaultTranslationApp = true,
            languageRawValue = TranslationTargetPreference.MATCH_APP_LANGUAGE,
        )
    }
}

suspend fun PreferencesStore.loadTranslationTargetPreferences(): TranslationTargetPreferences =
    TranslationTargetPreferences(
        languageRawValue = getString(PersistenceKeys.TRANSLATION_TARGET_LANGUAGE)
            ?: PersistenceKeys.DEFAULT_TRANSLATION_TARGET_LANGUAGE,
        useDefaultTranslationApp = getBoolean(PersistenceKeys.USE_DEFAULT_TRANSLATION_APP)
            ?: PersistenceKeys.DEFAULT_USE_DEFAULT_TRANSLATION_APP,
        translationOffersEnabled = getBoolean(PersistenceKeys.TRANSLATION_OFFERS_ENABLED)
            ?: PersistenceKeys.DEFAULT_TRANSLATION_OFFERS_ENABLED,
    )

object RadioCliKey {
    const val WIFI_ENABLED = "wifi.enabled"
    const val WIFI_SSID = "wifi.ssid"
    const val WIFI_STATUS = "wifi.status"
    const val WIFI_IP = "wifi.ip"
    const val WIFI_PASSWORD = "wifi.pwd"
    const val WIFI_CLEAR = "wifi.clear"
    const val TIMEZONE_OFFSET = "tz.offset"
}

sealed interface RadioCliReply {
    data object UnknownCommand : RadioCliReply
    data class Error(val text: String) : RadioCliReply
    data class Value(val text: String) : RadioCliReply
    data class Ok(val text: String) : RadioCliReply
    data class Other(val text: String) : RadioCliReply

    companion object {
        const val NOT_SET = "(not set)"
        const val NOT_CONNECTED = "(not connected)"
        private const val VALUE_PREFIX = "> "
        const val UNKNOWN_COMMAND_TEXT = "Unknown command"
        private const val OK_PREFIX = "OK"
        private val ERROR_PREFIXES = listOf("Error", "ERROR", "ERR")

        fun parse(reply: String): RadioCliReply {
            val text = reply.trimEnd('\r', '\n')
            return when {
                text == UNKNOWN_COMMAND_TEXT -> UnknownCommand
                ERROR_PREFIXES.any(text::startsWith) -> Error(text)
                text.startsWith(VALUE_PREFIX) -> Value(text.drop(VALUE_PREFIX.length))
                text.startsWith(OK_PREFIX) -> Ok(text)
                else -> Other(text)
            }
        }
    }
}

object RadioOptions {
    val bandwidthsHz: List<Long> = listOf(
        7_800L,
        10_400L,
        15_600L,
        20_800L,
        31_250L,
        41_700L,
        62_500L,
        125_000L,
        250_000L,
        500_000L,
    )

    val bandwidthsKHz: List<Double> = bandwidthsHz.map { it / HZ_PER_KHZ }

    val spreadingFactors: IntRange = 5..12

    val codingRates: IntRange = 5..8

    fun formatBandwidthKHz(kHz: Double): String = if (kHz % 1.0 == 0.0) kHz.toLong().toString() else kHz.toString()

    fun nearestBandwidthHz(hz: Long): Long =
        bandwidthsHz.minByOrNull { abs(it - hz) }?.takeIf { abs(it - hz) <= SNAP_TOLERANCE_HZ } ?: hz

    fun nearestBandwidthKHz(kHz: Double): Double =
        bandwidthsKHz.minByOrNull { abs(it - kHz) }?.takeIf { abs(it - kHz) <= SNAP_TOLERANCE_KHZ } ?: kHz

    fun isStandardBandwidthKHz(kHz: Double): Boolean = bandwidthsKHz.any { abs(it - kHz) < TOLERANCE_KHZ }

    private const val HZ_PER_KHZ = 1000.0
    private const val TOLERANCE_KHZ = 0.001
    private const val SNAP_TOLERANCE_HZ = 50L
    private const val SNAP_TOLERANCE_KHZ = 0.05
}
