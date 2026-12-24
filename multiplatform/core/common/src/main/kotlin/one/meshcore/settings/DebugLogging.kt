package one.meshcore.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import one.meshcore.model.Uuid
import one.meshcore.model.toLowercaseHex
import one.meshcore.remotenode.formatFixed
import one.meshcore.suspendRunCatchingException
import one.meshcore.text.prefixExtendedGraphemes
import one.meshcore.time.formatUtcIso8601Platform
import one.meshcore.time.formatUtcLogTimestampPlatform
import kotlin.concurrent.Volatile
import kotlin.math.round
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
class DebugLogBuffer(
    private val store: DebugLogStore,
    val scope: CoroutineScope,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val newId: () -> Uuid = Uuid::random,
) {
    private val mutex = Mutex()
    private val buffer = mutableListOf<DebugLogEntryDto>()
    private var droppedEntryCount = 0
    private var isPersistingDropSummary = false

    private var lastPrune = now()

    private var flushJob: Job? = null

    private var persistsInFlight = 0
    private val persistIdle = mutableListOf<CompletableDeferred<Unit>>()

    suspend fun append(entry: DebugLogEntryDto) {
        val flushImmediately = mutex.withLock {
            if (!isCollectionEnabled()) return@withLock null
            buffer.add(entry)
            buffer.size >= MAX_BUFFER_SIZE
        } ?: return
        if (flushImmediately) flushNow() else scheduleFlush()
    }

    internal suspend fun relinquishForDisable() = clear()

    suspend fun clear() {
        val pendingFlush = mutex.withLock {
            flushJob?.also { flushJob = null }
        }
        pendingFlush?.cancel()
        val idle = mutex.withLock {
            if (persistsInFlight == 0) null else CompletableDeferred<Unit>().also { persistIdle.add(it) }
        }
        idle?.await()
        mutex.withLock {
            buffer.clear()
            droppedEntryCount = 0
            isPersistingDropSummary = false
        }
        sharedMutex.withLock {
            if (sharedBuffer === this) pending.clear()
        }
    }

    suspend fun flush() {
        val pendingFlush = mutex.withLock {
            flushJob?.also { flushJob = null }
        }
        pendingFlush?.cancel()
        flushBuffer()
        val idle = mutex.withLock {
            if (persistsInFlight == 0) null else CompletableDeferred<Unit>().also { persistIdle.add(it) }
        }
        idle?.await()
    }

    private suspend fun pruneIfDue() {
        val due = mutex.withLock { now() - lastPrune >= DebugLogRetention.PRUNE_INTERVAL_MS }
        if (!due) return
        try {
            store.pruneDebugLogEntries(
                olderThanMillis = now() - DebugLogRetention.WINDOW_MS,
                keepCount = DebugLogRetention.MAX_ENTRIES,
            )
            mutex.withLock { lastPrune = now() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }
    }

    private suspend fun scheduleFlush() {
        mutex.withLock {
            if (flushJob?.isActive == true) return
            flushJob = scope.launch {
                delay(FLUSH_INTERVAL_MS)
                flushBuffer()
            }
        }
    }

    private suspend fun flushNow() {
        val previous = mutex.withLock {
            flushJob?.also { flushJob = null }
        }
        previous?.cancel()
        scope.launch { flushBuffer() }
    }

    private suspend fun flushBuffer() {
        val entries = mutex.withLock {
            if (!isCollectionEnabled()) {
                buffer.clear()
                return@withLock null
            }
            if (buffer.isEmpty()) return@withLock null
            persistsInFlight += 1
            buffer.toList().also { buffer.clear() }
        } ?: return

        try {
            val saved = trySave(entries)
            if (saved && isCollectionEnabled()) {
                persistDropSummaryIfNeeded()
                pruneIfDue()
            } else if (!saved && isCollectionEnabled()) {
                mutex.withLock {
                    val requeue = entries.take(MAX_BUFFER_SIZE)
                    if (buffer.size + requeue.size < MAX_BUFFER_SIZE * 2) {
                        buffer.addAll(0, requeue)
                        droppedEntryCount += entries.size - requeue.size
                    } else {
                        droppedEntryCount += entries.size
                    }
                }
            }
        } finally {
            val idle = mutex.withLock {
                persistsInFlight -= 1
                if (persistsInFlight == 0) persistIdle.toList().also { persistIdle.clear() } else emptyList()
            }
            idle.forEach { it.complete(Unit) }
        }
    }

    private suspend fun persistDropSummaryIfNeeded() {
        val reported = mutex.withLock {
            if (droppedEntryCount <= 0 || isPersistingDropSummary) {
                null
            } else {
                isPersistingDropSummary = true
                droppedEntryCount
            }
        } ?: return

        val message = "Lost $reported log entries due to prior save failures"
        val summary = DebugLogEntryDto.of(
            newId(),
            now(),
            DebugLogLevel.WARNING,
            DebugLogSource(LOG_SUBSYSTEM, LOG_CATEGORY),
            message,
        )
        val saved = trySave(listOf(summary))
        mutex.withLock {
            if (saved) droppedEntryCount -= reported
            isPersistingDropSummary = false
        }
    }

    private suspend fun trySave(entries: List<DebugLogEntryDto>): Boolean = suspendRunCatchingException {
        store.saveDebugLogEntries(entries)
        true
    }.getOrDefault(false)

    companion object {
        const val MAX_BUFFER_SIZE: Int = 50

        const val MAX_PENDING_ENTRIES: Int = 500

        const val FLUSH_INTERVAL_MS: Long = 5000

        private const val LOG_SUBSYSTEM = "com.mc1"
        private const val LOG_CATEGORY = "DebugLogBuffer"

        private val sharedMutex = Mutex()
        private var sharedBuffer: DebugLogBuffer? = null
        private val pending = mutableListOf<DebugLogEntryDto>()

        @Volatile
        private var collectionEnabled: Boolean = false

        private var disableDepth: Int = 0

        fun isCollectionEnabled(): Boolean = collectionEnabled

        suspend fun enableCollection(): Boolean = sharedMutex.withLock {
            if (disableDepth != 0) return@withLock false
            collectionEnabled = true
            true
        }

        suspend fun restoreCollectionEnabled(enabled: Boolean) {
            sharedMutex.withLock {
                if (disableDepth == 0) collectionEnabled = enabled
            }
        }

        fun primeCollectionFromMarker() {
            if (disableDepth == 0) collectionEnabled = true
        }

        suspend fun disableCollection(clearRows: suspend () -> Unit) {
            val buffer = sharedMutex.withLock {
                disableDepth += 1
                collectionEnabled = false
                pending.clear()
                sharedBuffer
            }
            try {
                buffer?.relinquishForDisable()
                clearRows()
            } finally {
                sharedMutex.withLock { disableDepth -= 1 }
            }
        }

        suspend fun resetCollectionForTest() {
            sharedMutex.withLock {
                disableDepth = 0
                collectionEnabled = false
                pending.clear()
            }
        }

        suspend fun getShared(): DebugLogBuffer? = sharedMutex.withLock { sharedBuffer }

        suspend fun setShared(buffer: DebugLogBuffer?) {
            val drained = sharedMutex.withLock {
                sharedBuffer = buffer
                if (buffer == null) emptyList() else pending.toList().also { pending.clear() }
            }
            if (buffer != null && drained.isNotEmpty()) {
                buffer.scope.launch { drained.forEach { buffer.append(it) } }
            }
        }

        suspend fun record(entry: DebugLogEntryDto) {
            val buffer = sharedMutex.withLock {
                if (!collectionEnabled) return@withLock null
                val current = sharedBuffer
                if (current != null) {
                    current
                } else {
                    pending.add(entry)
                    if (pending.size > MAX_PENDING_ENTRIES) {
                        repeat(pending.size - MAX_PENDING_ENTRIES) { pending.removeAt(0) }
                    }
                    null
                }
            }
            buffer?.let { it.scope.launch { it.append(entry) } }
        }
    }
}

object DebugLogExport {
    private const val EXPORT_TITLE = "=== MeshCore One Debug Export ==="
    private const val CONNECTION_HEADER = "=== Connection ==="
    private const val LOGS_HEADER = "=== Logs (Last 7 Days) ==="
    private const val EMPTY_LOGS = "(No logs found)"
    private const val NO_DIAGNOSTIC =
        "Unavailable (no disconnect callback captured; app may have been suspended)"

    private const val DEVICE_ID_PREFIX_LENGTH = 8

    fun format(
        entries: List<DebugLogEntryDto>,
        connection: ConnectionDiagnostics?,
        device: DeviceDiagnostics? = null,
        battery: BatteryDiagnostics? = null,
        platform: PlatformDiagnostics? = null,
    ): String {
        val sections = listOfNotNull(
            headerSection(platform),
            connection?.let(::connectionSection),
            device?.let(::deviceSection),
            battery?.let(::batterySection),
            logsSection(entries),
        )
        return LogRedaction.redactText(sections.joinToString(separator = "\n\n"))
    }

    private fun headerSection(platform: PlatformDiagnostics?): String {
        val lines = mutableListOf(EXPORT_TITLE)
        if (platform != null) {
            lines += "Exported: ${formatUtcIso8601(platform.exportedAtEpochMillis / MILLIS_PER_SECOND)}"
            lines += "App Version: ${platform.appVersion} (${platform.buildNumber})"
            lines += "Device: ${platform.deviceModel}, ${platform.osName} ${platform.osVersion}"
            platform.lastExitReason?.takeIf { it.isNotBlank() }?.let { lines += "Last Process Exit: $it" }
        }
        return lines.joinToString(separator = "\n")
    }

    private fun connectionSection(connection: ConnectionDiagnostics): String {
        val lines = mutableListOf(
            CONNECTION_HEADER,
            "State: ${connection.state}",
            "Intent: ${connection.intent}",
            "Last Disconnect Diagnostic: ${connection.lastDisconnectDiagnostic ?: NO_DIAGNOSTIC}",
        )
        val name = connection.deviceName?.let(LogRedaction::nodeName)
        val id = connection.deviceId
        if (name != null || id != null) {
            val abbreviated = id?.take(DEVICE_ID_PREFIX_LENGTH)?.let { " ($it...)" }.orEmpty()
            lines += "Device: ${name.orEmpty()}$abbreviated"
        }
        connection.lastConnectedEpochSeconds?.let { seconds ->
            lines += "Last Connected: ${formatUtcIso8601(round(seconds).toLong())}"
        }
        connection.bleSummary?.let { lines += it }
        return lines.joinToString(separator = "\n")
    }

    private fun deviceSection(device: DeviceDiagnostics): String {
        val header = if (device.isConnected) "=== Device Info ===" else "=== Device Info (Last Connected) ==="
        val mhz = formatFixed(device.frequencyKHz / KHZ_PER_MHZ, DEVICE_FREQ_FRACTION_DIGITS)
        val bwKHz = RadioOptions.formatBandwidthKHz(device.bandwidthHz / HZ_PER_KHZ)
        return listOf(
            header,
            "Name: ${LogRedaction.nodeName(device.name)}",
            "Firmware: ${device.firmwareVersionString} (v${device.firmwareVersion})",
            "Manufacturer: ${device.manufacturerName}",
            "Build Date: ${device.buildDate}",
            "Radio: $mhz MHz, BW $bwKHz kHz, SF${device.spreadingFactor}, CR${device.codingRate}",
            "TX Power: ${device.txPower} dBm (max ${device.maxTxPower})",
            "Max Nodes: ${device.maxContacts}",
            "Max Channels: ${device.maxChannels}",
            "Manual Add Nodes: ${device.manualAddContacts}",
            "Multi-ACKs: ${device.multiAcks}",
        ).joinToString(separator = "\n")
    }

    private fun batterySection(battery: BatteryDiagnostics): String = listOf(
        "=== Battery ===",
        "Level: ${battery.percentage}%",
        "Voltage: ${formatFixed(battery.voltage, BATTERY_VOLT_FRACTION_DIGITS)} V",
        "Raw: ${battery.millivolts} mV",
    ).joinToString(separator = "\n")

    private fun logsSection(entries: List<DebugLogEntryDto>): String {
        val lines = mutableListOf(LOGS_HEADER)
        if (entries.isEmpty()) {
            lines += EMPTY_LOGS
        } else {
            for (entry in entries) {
                lines +=
                    "${formatUtcLogTimestamp(
                        entry.timestamp,
                    )} [${entry.level.label}] ${entry.category}: ${entry.message}"
            }
            lines += ""
            lines += "Total entries: ${entries.size}"
        }
        return lines.joinToString(separator = "\n")
    }

    private const val KHZ_PER_MHZ = 1000.0
    private const val HZ_PER_KHZ = 1000.0
    private const val DEVICE_FREQ_FRACTION_DIGITS = 3
    private const val BATTERY_VOLT_FRACTION_DIGITS = 2
    private const val MILLIS_PER_SECOND = 1000L
}

fun formatUtcLogTimestamp(epochMillis: Long): String = formatUtcLogTimestampPlatform(epochMillis)

fun formatUtcIso8601(epochSeconds: Long): String = formatUtcIso8601Platform(epochSeconds)

fun formatFixed(value: Double, fractionDigits: Int): String = one.meshcore.remotenode.formatFixed(value, fractionDigits)

object LogRedaction {
    const val PASSWORD_PLACEHOLDER: String = "[REDACTED]"

    private const val PUBLIC_KEY_PREFIX_BYTES = 6
    private const val NODE_NAME_VISIBLE_CHARS = 3
    private const val CLI_TRUNCATE_LENGTH = 40
    private val CLI_WHITESPACE_REGEX = Regex("\\s+")
    private val SENSITIVE_CLI_KEYS = setOf(
        "password",
        "pin",
        "wifi.pwd",
        "wifi.password",
        "guest.password",
        "admin.password",
        "prv.key",
        "bridge.secret",
        "ro.password",
    )
    private val BARE_PRIVATE_KEY_HEX_REGEX = Regex("(?i)^(?:>\\s*)?[0-9a-f]{64,}$")
    private val BARE_PRIVATE_KEY_HEX_INLINE_REGEX = Regex("(?i)\\b[0-9a-f]{64,}\\b")
    private val BARE_CHANNEL_SECRET_HEX_INLINE_REGEX = Regex("(?i)(?<![0-9a-f-])[0-9a-f]{32}(?![0-9a-f-])")
    private val MESHCORE_URI_REGEX = Regex("(?i)meshcore://[^\\s\"'<>),;\\]}]+")
    private val MESHCORE_URI_PARAM_SECRET_REGEX =
        Regex("(?i)([?&#](?:secret|key|psk|password)=)[^\\s&#\"'<>),;\\]}]+")
    private val SENSITIVE_KV_REGEX = Regex(
        "(?i)\\b(prv\\.key|wifi\\.(?:pwd|password)|guest\\.password|admin\\.password|" +
            "bridge\\.secret|password|pin|secret)\\b(\\s*[:=]\\s*)" +
            "(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s\"'<>),;\\]}]+)",
    )

    fun publicKeyHex(key: ByteArray, prefixLength: Int = PUBLIC_KEY_PREFIX_BYTES): String =
        key.take(prefixLength).toByteArray().toLowercaseHex()

    fun nodeName(name: String): String {
        val visible = prefixExtendedGraphemes(name, NODE_NAME_VISIBLE_CHARS)
        return if (visible.length == name.length) "***" else visible + "***"
    }

    fun cliCommand(command: String): String {
        val tokens = command.trim().split(CLI_WHITESPACE_REGEX)
        val first = tokens.firstOrNull()?.lowercase()
        if (first == "password" && tokens.size >= 2) {
            return "${tokens[0]} $PASSWORD_PLACEHOLDER"
        }
        if (first == "set" && tokens.size >= SET_COMMAND_MIN_TOKENS && tokens[1].lowercase() in SENSITIVE_CLI_KEYS) {
            return "${tokens[0]} ${tokens[1]} $PASSWORD_PLACEHOLDER"
        }
        val visible = prefixExtendedGraphemes(command, CLI_TRUNCATE_LENGTH)
        return if (visible.length == command.length) command else visible + "..."
    }

    fun cliResponse(response: String, command: String? = null, maxGraphemes: Int = CLI_TRUNCATE_LENGTH): String {
        val commandTokens = command?.trim()?.split(CLI_WHITESPACE_REGEX)
        if (commandTokens?.firstOrNull()?.lowercase() == "get" &&
            commandTokens.getOrNull(1)?.lowercase() in SENSITIVE_CLI_KEYS
        ) {
            return if (response.trimStart().startsWith(">")) "> $PASSWORD_PLACEHOLDER" else PASSWORD_PLACEHOLDER
        }
        val trimmed = response.trim()
        val sanitized = when {
            BARE_PRIVATE_KEY_HEX_REGEX.matches(trimmed) ->
                if (trimmed.startsWith(">")) "> $PASSWORD_PLACEHOLDER" else PASSWORD_PLACEHOLDER
            else -> SENSITIVE_KV_REGEX.replace(response) { match ->
                "${match.groupValues[1]}${match.groupValues[2]}$PASSWORD_PLACEHOLDER"
            }
        }
        val visible = prefixExtendedGraphemes(sanitized, maxGraphemes)
        return if (visible.length == sanitized.length) sanitized else visible + "..."
    }

    fun redactText(text: String): String {
        val scrubbed = buildString(text.length) {
            var cursor = 0
            for (uriMatch in MESHCORE_URI_REGEX.findAll(text)) {
                if (uriMatch.range.first > cursor) {
                    append(scrubSensitiveKv(text.substring(cursor, uriMatch.range.first)))
                }
                append(
                    MESHCORE_URI_PARAM_SECRET_REGEX.replace(uriMatch.value) { paramMatch ->
                        "${paramMatch.groupValues[1]}$PASSWORD_PLACEHOLDER"
                    },
                )
                cursor = uriMatch.range.last + 1
            }
            if (cursor < text.length) {
                append(scrubSensitiveKv(text.substring(cursor)))
            }
        }
        val longHexScrubbed = BARE_PRIVATE_KEY_HEX_INLINE_REGEX.replace(scrubbed, PASSWORD_PLACEHOLDER)
        return BARE_CHANNEL_SECRET_HEX_INLINE_REGEX.replace(longHexScrubbed, PASSWORD_PLACEHOLDER)
    }

    private fun scrubSensitiveKv(segment: String): String = SENSITIVE_KV_REGEX.replace(segment) { match ->
        "${match.groupValues[1]}${match.groupValues[2]}$PASSWORD_PLACEHOLDER"
    }

    private const val SET_COMMAND_MIN_TOKENS = 3
}

@OptIn(ExperimentalTime::class)
class PersistentLogger(
    private val scope: CoroutineScope,
    private val category: String,
    private val subsystem: String = DEFAULT_SUBSYSTEM,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val newId: () -> Uuid = Uuid::random,
    private val isEnabled: (() -> Boolean)? = null,
    private val record: (suspend (DebugLogEntryDto) -> Unit)? = null,
) {
    @Suppress("UNUSED_PARAMETER")
    fun debug(message: String) {
        // Intentionally empty: debug is not persisted.
    }

    fun info(message: String) = persist(DebugLogLevel.INFO, message)

    fun notice(message: String) = persist(DebugLogLevel.NOTICE, message)

    fun warning(message: String) = persist(DebugLogLevel.WARNING, message)

    fun error(message: String) = persist(DebugLogLevel.ERROR, message)

    fun fault(message: String) = persist(DebugLogLevel.FAULT, message)

    private fun persist(level: DebugLogLevel, message: String) {
        val enabled = isEnabled?.invoke() ?: (record != null || DebugLogBuffer.isCollectionEnabled())
        if (!enabled) return
        val sink = record
        val entry = DebugLogEntryDto.of(
            id = newId(),
            timestamp = now(),
            level = level,
            source = DebugLogSource(subsystem, category),
            message = LogRedaction.redactText(message),
        )
        scope.launch {
            if (sink != null) sink(entry) else DebugLogBuffer.record(entry)
        }
    }

    companion object {
        const val DEFAULT_SUBSYSTEM: String = "com.mc1"
    }
}

data class PlatformDiagnostics(
    val appVersion: String,
    val buildNumber: String,
    val deviceModel: String,
    val osName: String,
    val osVersion: String,
    val exportedAtEpochMillis: Long,
    val lastExitReason: String? = null,
)
