package one.meshcore.tools.livemap

import one.meshcore.map.LatLng
import one.meshcore.model.toUppercaseHex
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.RxLogPathFraming
import one.meshcore.tools.RxLogPayloadType
import one.meshcore.tools.channelSenderName
import one.meshcore.tools.hopCount
import one.meshcore.tools.matchesHopPrefix
import one.meshcore.tools.pathHopChunks
import one.meshcore.tools.recipientPrefix
import one.meshcore.tools.resolveHashLabel
import one.meshcore.tools.senderPrefix
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sin

data class LiveMapPacket(val packetHash: String, val arrivals: List<RxLogEntry>) {
    val id: String get() = packetHash
    val representative: RxLogEntry get() = arrivals.first()
    val repeatCount: Int get() = arrivals.size

    companion object {
        fun group(newestFirst: List<RxLogEntry>): List<LiveMapPacket> {
            val grouped = linkedMapOf<String, MutableList<RxLogEntry>>()
            for (entry in newestFirst) {
                grouped.getOrPut(entry.packetHash) { mutableListOf() } += entry
            }
            return grouped.entries.map { (hash, items) ->
                LiveMapPacket(packetHash = hash, arrivals = items.asReversed())
            }
        }
    }
}

enum class LiveMapReplaySpeed(val multiplier: Double, val labelValue: Int) {
    NORMAL(multiplier = 1.0, labelValue = 1),
    DOUBLE(multiplier = 2.0, labelValue = 2),
    QUADRUPLE(multiplier = 4.0, labelValue = 4),
    OCTUPLE(multiplier = 8.0, labelValue = 8),
}

sealed interface LiveMapMode {
    data object Live : LiveMapMode
    data object Paused : LiveMapMode
    data class Replay(val clock: ReplayClock) : LiveMapMode

    val replayClock: ReplayClock? get() = (this as? Replay)?.clock
    val isReplay: Boolean get() = this is Replay
}

data class ReplayClock(val anchorDataMs: Long, val anchorWallMs: Long, val rate: Double = 0.0) {
    val isPlaying: Boolean get() = rate > 0.0

    fun timeMs(atWallMs: Long): Long = anchorDataMs + ((atWallMs - anchorWallMs).toDouble() * rate).roundToLong()

    fun wallMs(reachingDataMs: Long): Long? {
        if (rate <= 0.0) return null
        return anchorWallMs + ((reachingDataMs - anchorDataMs).toDouble() / rate).roundToLong()
    }

    fun setRate(newRate: Double, atWallMs: Long): ReplayClock = ReplayClock(
        anchorDataMs = timeMs(atWallMs),
        anchorWallMs = atWallMs,
        rate = newRate,
    )

    fun seek(toDataMs: Long, atWallMs: Long): ReplayClock = ReplayClock(
        anchorDataMs = toDataMs,
        anchorWallMs = atWallMs,
        rate = rate,
    )
}

class LiveMapTimelineModel private constructor(
    val packets: List<LiveMapPacket>,
    val packetsByTime: List<LiveMapPacket>,
    val packetTimesMs: List<Long>,
    val packetXs: List<Float>,
    val spans: List<Span>,
    val gaps: List<Gap>,
    val buckets: List<Bucket>,
    val maximumCount: Int,
    val newestTimeMs: Long?,
    val oldestTimeMs: Long?,
    val totalWidthDp: Float,
) {
    data class Span(val startMs: Long, val endMs: Long, val drawnStartMs: Long, val x: Float, val width: Float)

    data class Gap(val startMs: Long, val endMs: Long, val x: Float) {
        val durationMs: Long get() = endMs - startMs
    }

    data class Bucket(val x: Float, val width: Float, val count: Int, val earliestMs: Long)

    private val bucketXs: List<Float> = buckets.map { it.x }

    fun xOf(timeMs: Long): Float {
        if (spans.isEmpty()) return 0f
        val spanIdx = upperBound(spans.size) { spans[it].startMs <= timeMs } - 1
        if (spanIdx < 0) return spans.first().x
        val span = spans[spanIdx]
        if (timeMs <= span.endMs) {
            val duration = (span.endMs - span.drawnStartMs).coerceAtLeast(1L).toDouble()
            val fraction = ((timeMs - span.drawnStartMs).toDouble() / duration).coerceIn(0.0, 1.0)
            return span.x + (span.width * fraction.toFloat())
        }
        val nextSpan = spans.getOrNull(spanIdx + 1) ?: return span.x + span.width
        val gapStart = span.x + span.width
        val gapSpan = (nextSpan.startMs - span.endMs).coerceAtLeast(1L).toDouble()
        val fraction = ((timeMs - span.endMs).toDouble() / gapSpan).coerceIn(0.0, 1.0)
        return gapStart + ((nextSpan.x - gapStart) * fraction.toFloat())
    }

    fun timeMsAtX(x: Float): Long? {
        if (spans.isEmpty()) return null
        val spanIdx = upperBound(spans.size) { spans[it].x <= x } - 1
        if (spanIdx < 0) return spans.first().startMs
        val span = spans[spanIdx]
        val spanEnd = span.x + span.width
        if (x <= spanEnd) {
            val fraction = if (span.width > 0f) ((x - span.x) / span.width).coerceIn(0f, 1f) else 1f
            val mapped = span.drawnStartMs +
                ((span.endMs - span.drawnStartMs).toDouble() * fraction.toDouble()).roundToLong()
            return max(span.startMs, mapped)
        }
        val nextSpan = spans.getOrNull(spanIdx + 1) ?: return span.endMs
        val gapWidth = (nextSpan.x - spanEnd).coerceAtLeast(MIN_WIDTH_DP)
        val fraction = ((x - spanEnd) / gapWidth).coerceIn(0f, 1f)
        return span.endMs + ((nextSpan.startMs - span.endMs).toDouble() * fraction.toDouble()).roundToLong()
    }

    fun packetIndexAtOrBefore(timeMs: Long): Int? {
        val idx = upperBound(packetTimesMs.size) { packetTimesMs[it] <= timeMs } - 1
        return idx.takeIf { it >= 0 }
    }

    fun packetAtPlayhead(timeMs: Long): LiveMapPacket? = packetIndexAtOrBefore(timeMs)?.let { packetsByTime[it] }

    fun bucketIndexAtX(x: Float): Int? {
        val idx = upperBound(bucketXs.size) { bucketXs[it] <= x } - 1
        if (idx < 0) return null
        val bucket = buckets[idx]
        return if (x < bucket.x + bucket.width) idx else null
    }

    fun bucketsOverlapping(minX: Float, maxX: Float): List<Bucket> {
        if (buckets.isEmpty()) return emptyList()
        val start = upperBound(buckets.size) { buckets[it].x + buckets[it].width <= minX }
        val end = upperBound(buckets.size) { buckets[it].x < maxX }
        if (start >= end) return emptyList()
        return buckets.subList(start, end)
    }

    fun gapsOverlapping(minX: Float, maxX: Float): List<Gap> {
        if (gaps.isEmpty()) return emptyList()
        val start = upperBound(gaps.size) { gaps[it].x + GAP_WIDTH_DP <= minX }
        val end = upperBound(gaps.size) { gaps[it].x < maxX }
        if (start >= end) return emptyList()
        return gaps.subList(start, end)
    }

    private fun upperBound(size: Int, predicate: (Int) -> Boolean): Int {
        var low = 0
        var high = size
        while (low < high) {
            val mid = low + (high - low) / 2
            if (predicate(mid)) low = mid + 1 else high = mid
        }
        return low
    }

    companion object {
        const val RULER_GAP_COMPRESSION_MS = 300_000L
        const val BUCKET_DURATION_MS = 60_000L
        const val POINTS_PER_MINUTE = 24f
        const val GAP_WIDTH_DP = 32f
        private const val MIN_WIDTH_DP = 0.001f

        fun snapTarget(x: Float, packetXs: List<Float>, nowX: Float?): Float? {
            var low = 0
            var high = packetXs.size
            while (low < high) {
                val mid = low + (high - low) / 2
                if (packetXs[mid] < x) low = mid + 1 else high = mid
            }
            var best: Float? = null
            var bestDistance = Float.MAX_VALUE
            val candidates = listOfNotNull(
                packetXs.getOrNull(low),
                packetXs.getOrNull(low - 1),
                nowX,
            )
            for (candidate in candidates) {
                val distance = abs(candidate - x)
                if (distance < bestDistance) {
                    bestDistance = distance
                    best = candidate
                }
            }
            return best
        }

        fun build(arrivals: List<RxLogEntry>, hiddenPayloadTypes: Set<Int> = emptySet()): LiveMapTimelineModel {
            val shown = arrivals.filter { it.payloadType !in hiddenPayloadTypes }
            val packets = LiveMapPacket.group(shown)
            val packetsByTime = packets.sortedBy { it.representative.receivedAtEpochMs }
            val packetTimesMs = packetsByTime.map { it.representative.receivedAtEpochMs }
            val newestTimeMs = packetsByTime.lastOrNull()?.representative?.receivedAtEpochMs
            val oldestTimeMs = packetsByTime.firstOrNull()?.representative?.receivedAtEpochMs
            val sortedTimes = shown.map { it.receivedAtEpochMs }.sorted()

            if (sortedTimes.isEmpty()) {
                return LiveMapTimelineModel(
                    packets = packets,
                    packetsByTime = packetsByTime,
                    packetTimesMs = packetTimesMs,
                    packetXs = emptyList(),
                    spans = emptyList(),
                    gaps = emptyList(),
                    buckets = emptyList(),
                    maximumCount = 0,
                    newestTimeMs = null,
                    oldestTimeMs = null,
                    totalWidthDp = 0f,
                )
            }

            val spans = mutableListOf<Span>()
            val gaps = mutableListOf<Gap>()
            val spanTimes = mutableListOf<List<Long>>()

            var currentX = 0f
            var spanStart = sortedTimes.first()
            var spanEnd = spanStart
            var currentTimes = mutableListOf<Long>()

            fun closeCurrentSpan() {
                val drawnDurationMs = max(spanEnd - spanStart, BUCKET_DURATION_MS)
                val drawnStart = spanEnd - drawnDurationMs
                val width = (drawnDurationMs.toDouble() / BUCKET_DURATION_MS.toDouble()).toFloat() * POINTS_PER_MINUTE
                spans += Span(
                    startMs = spanStart,
                    endMs = spanEnd,
                    drawnStartMs = drawnStart,
                    x = currentX,
                    width = width,
                )
                spanTimes += currentTimes
                currentX += width
            }

            for (time in sortedTimes) {
                if (time - spanEnd > RULER_GAP_COMPRESSION_MS) {
                    closeCurrentSpan()
                    gaps += Gap(startMs = spanEnd, endMs = time, x = currentX)
                    currentX += GAP_WIDTH_DP
                    spanStart = time
                    spanEnd = time
                    currentTimes = mutableListOf(time)
                } else {
                    spanEnd = time
                    currentTimes += time
                }
            }
            closeCurrentSpan()

            val bucketWidth = POINTS_PER_MINUTE
            val buckets = mutableListOf<Bucket>()
            var maximumCount = 0

            for (spanIndex in spans.indices) {
                val span = spans[spanIndex]
                val timesInSpan = spanTimes[spanIndex]
                val trailing = span.x + span.width
                val lastOffset = max(0, ceil(span.width / bucketWidth).toInt() - 1)
                val counts = mutableMapOf<Int, Int>()
                val earliest = mutableMapOf<Int, Long>()
                val spanDuration = (span.endMs - span.drawnStartMs).coerceAtLeast(1L).toDouble()

                for (time in timesInSpan) {
                    val fraction = ((time - span.drawnStartMs).toDouble() / spanDuration).coerceIn(0.0, 1.0)
                    val x = span.x + (span.width * fraction.toFloat())
                    val offset = min(lastOffset, ((trailing - x) / bucketWidth).toInt().coerceAtLeast(0))
                    counts[offset] = (counts[offset] ?: 0) + 1
                    earliest[offset] = earliest[offset]?.let { min(it, time) } ?: time
                }

                for (offset in lastOffset downTo 0) {
                    val count = counts[offset] ?: continue
                    val left = max(span.x, trailing - (offset + 1) * bucketWidth)
                    val right = trailing - offset * bucketWidth
                    buckets += Bucket(
                        x = left,
                        width = right - left,
                        count = count,
                        earliestMs = earliest[offset] ?: span.startMs,
                    )
                    maximumCount = max(maximumCount, count)
                }
            }

            val preliminary = LiveMapTimelineModel(
                packets = packets,
                packetsByTime = packetsByTime,
                packetTimesMs = packetTimesMs,
                packetXs = emptyList(),
                spans = spans,
                gaps = gaps,
                buckets = buckets,
                maximumCount = maximumCount,
                newestTimeMs = newestTimeMs,
                oldestTimeMs = oldestTimeMs,
                totalWidthDp = currentX,
            )
            val packetXs = packetTimesMs.map { preliminary.xOf(it) }
            return LiveMapTimelineModel(
                packets = packets,
                packetsByTime = packetsByTime,
                packetTimesMs = packetTimesMs,
                packetXs = packetXs,
                spans = spans,
                gaps = gaps,
                buckets = buckets,
                maximumCount = maximumCount,
                newestTimeMs = newestTimeMs,
                oldestTimeMs = oldestTimeMs,
                totalWidthDp = currentX,
            )
        }
    }
}

val LIVE_MAP_FILTER_ORDER: List<Int> = listOf(
    RxLogPayloadType.ADVERT,
    RxLogPayloadType.GROUP_TEXT,
    RxLogPayloadType.TEXT_MESSAGE,
    RxLogPayloadType.TRACE,
    RxLogPayloadType.ACK,
    RxLogPayloadType.REQUEST,
    RxLogPayloadType.RESPONSE,
    RxLogPayloadType.GROUP_DATA,
    RxLogPayloadType.ANON_REQUEST,
    RxLogPayloadType.PATH,
    RxLogPayloadType.MULTIPART,
    RxLogPayloadType.CONTROL,
    RxLogPayloadType.RAW_CUSTOM,
    RxLogPayloadType.UNKNOWN,
)

data class LiveMapTypeColorHex(val light: String, val dark: String)

private val LIVE_MAP_COLORS: Map<Int, LiveMapTypeColorHex> = mapOf(
    RxLogPayloadType.ADVERT to LiveMapTypeColorHex(light = "#E03672", dark = "#C04170"),
    RxLogPayloadType.GROUP_TEXT to LiveMapTypeColorHex(light = "#41815E", dark = "#86F4BA"),
    RxLogPayloadType.TEXT_MESSAGE to LiveMapTypeColorHex(light = "#8D8C2D", dark = "#FFFC29"),
    RxLogPayloadType.TRACE to LiveMapTypeColorHex(light = "#FD6F7D", dark = "#E51F38"),
    RxLogPayloadType.ACK to LiveMapTypeColorHex(light = "#A47A16", dark = "#F3B91F"),
    RxLogPayloadType.REQUEST to LiveMapTypeColorHex(light = "#3C58FD", dark = "#9089FB"),
    RxLogPayloadType.RESPONSE to LiveMapTypeColorHex(light = "#3784D3", dark = "#3097FF"),
    RxLogPayloadType.GROUP_DATA to LiveMapTypeColorHex(light = "#31B792", dark = "#1AC999"),
    RxLogPayloadType.ANON_REQUEST to LiveMapTypeColorHex(light = "#4D72FF", dark = "#B4BAEE"),
    RxLogPayloadType.PATH to LiveMapTypeColorHex(light = "#B44D32", dark = "#E86A46"),
    RxLogPayloadType.MULTIPART to LiveMapTypeColorHex(light = "#9F95B9", dark = "#8880A0"),
    RxLogPayloadType.CONTROL to LiveMapTypeColorHex(light = "#97ADCF", dark = "#5074B4"),
    RxLogPayloadType.RAW_CUSTOM to LiveMapTypeColorHex(light = "#858F9B", dark = "#7E8891"),
    RxLogPayloadType.UNKNOWN to LiveMapTypeColorHex(light = "#73699B", dark = "#ACA7B8"),
)

fun liveMapTypeColorHex(payloadType: Int): LiveMapTypeColorHex =
    LIVE_MAP_COLORS[payloadType] ?: LIVE_MAP_COLORS.getValue(RxLogPayloadType.UNKNOWN)

object LiveMapPacketText {
    private const val SEPARATOR = " · "
    private const val DIRECT_ARROW = " → "

    fun subtitle(
        entry: RxLogEntry,
        route: LiveMapRoute,
        uniqueNodeNames: Map<String, String>,
        localPublicKey: ByteArray?,
        youLabel: String,
    ): String? = when (entry.payloadType) {
        RxLogPayloadType.GROUP_TEXT, RxLogPayloadType.GROUP_DATA -> {
            listOfNotNull(entry.channelName, entry.channelSenderName)
                .joinToString(SEPARATOR)
                .takeIf { it.isNotEmpty() }
        }
        RxLogPayloadType.ADVERT -> route.origin?.name
        RxLogPayloadType.TEXT_MESSAGE -> {
            val sender = entry.senderPrefix ?: return null
            val recipient = entry.recipientPrefix ?: return null
            val from = route.origin?.name
                ?: resolveHashLabel(sender, localPublicKey, uniqueNodeNames, youLabel)
            val to = resolveHashLabel(recipient, localPublicKey, uniqueNodeNames, youLabel)
            "$from$DIRECT_ARROW$to"
        }
        else -> null
    }

    sealed interface HopPhrase {
        data class Via(val hopName: String) : HopPhrase
        data class Next(val hopName: String) : HopPhrase
    }

    fun hopPhrase(
        entry: RxLogEntry,
        route: LiveMapRoute,
        uniqueNodeNames: Map<String, String>,
        localPublicKey: ByteArray?,
        youLabel: String,
    ): HopPhrase? = when (RxLogPathFraming.from(entry)) {
        RxLogPathFraming.TRAVERSED -> route.hops.lastOrNull()?.let { hop ->
            HopPhrase.Via(hopName(hop, localPublicKey, youLabel))
        }
        RxLogPathFraming.REMAINING -> entry.pathHopChunks().firstOrNull()?.let { next ->
            HopPhrase.Next(resolveHashLabel(next, localPublicKey, uniqueNodeNames, youLabel))
        }
        RxLogPathFraming.TRACE -> route.hops.lastOrNull { !it.isAhead }?.let { hop ->
            HopPhrase.Via(hopName(hop, localPublicKey, youLabel))
        }
    }

    fun hopName(hop: LiveMapRoute.Hop, localPublicKey: ByteArray?, youLabel: String): String {
        if (localPublicKey != null && localPublicKey.matchesHopPrefix(hop.hash)) {
            return youLabel
        }
        return hop.name ?: hop.hash.toUppercaseHex()
    }

    fun hopCount(entry: RxLogEntry): Int = entry.hopCount
}

enum class LiveMapSound {
    HOP,
    HOP_UNCERTAIN,
    ARRIVAL_ADVERT,
    ARRIVAL_GROUP_TEXT,
    ARRIVAL_DIRECT_MESSAGE,
    ARRIVAL_TRACE,
    ARRIVAL_ACK,
    ARRIVAL_REQUEST,
    ARRIVAL_RESPONSE,
    ARRIVAL_GROUP_DATA,
    ARRIVAL_ANON_REQUEST,
    ARRIVAL_PATH,
    ARRIVAL_MULTIPART,
    ARRIVAL_CONTROL,
    ARRIVAL_RAW_CUSTOM,
    ARRIVAL_UNKNOWN,
    ;

    companion object {
        fun forCrossing(crossing: LiveMapAnimationScheduler.Crossing): LiveMapSound = when (val kind = crossing.kind) {
            is LiveMapAnimationScheduler.CrossingKind.Hop -> {
                if (kind.confidence.isUncertain) HOP_UNCERTAIN else HOP
            }
            LiveMapAnimationScheduler.CrossingKind.Arrival -> arrivalForPayloadType(crossing.payloadType)
        }

        fun arrivalForPayloadType(payloadType: Int): LiveMapSound = when (payloadType) {
            RxLogPayloadType.ADVERT -> ARRIVAL_ADVERT
            RxLogPayloadType.GROUP_TEXT -> ARRIVAL_GROUP_TEXT
            RxLogPayloadType.TEXT_MESSAGE -> ARRIVAL_DIRECT_MESSAGE
            RxLogPayloadType.TRACE -> ARRIVAL_TRACE
            RxLogPayloadType.ACK -> ARRIVAL_ACK
            RxLogPayloadType.REQUEST -> ARRIVAL_REQUEST
            RxLogPayloadType.RESPONSE -> ARRIVAL_RESPONSE
            RxLogPayloadType.GROUP_DATA -> ARRIVAL_GROUP_DATA
            RxLogPayloadType.ANON_REQUEST -> ARRIVAL_ANON_REQUEST
            RxLogPayloadType.PATH -> ARRIVAL_PATH
            RxLogPayloadType.MULTIPART -> ARRIVAL_MULTIPART
            RxLogPayloadType.CONTROL -> ARRIVAL_CONTROL
            RxLogPayloadType.RAW_CUSTOM -> ARRIVAL_RAW_CUSTOM
            else -> ARRIVAL_UNKNOWN
        }
    }
}

class LiveMapSoundPolicy {
    private val playedAtMs = mutableListOf<Long>()

    fun select(
        crossings: List<LiveMapAnimationScheduler.Crossing>,
        packetsInFlight: Int,
        atMs: Long,
    ): List<LiveMapAnimationScheduler.Crossing> {
        playedAtMs.removeAll { atMs - it >= RATE_WINDOW_MS }
        val arrivals = crossings.filter {
            it.kind == LiveMapAnimationScheduler.CrossingKind.Arrival && it.isFirstOfPacket
        }
        val hops = if (packetsInFlight > MAX_SOUNDING_PACKETS) {
            emptyList()
        } else {
            crossings.filter { it.kind != LiveMapAnimationScheduler.CrossingKind.Arrival }
        }
        val chosen = mutableListOf<LiveMapAnimationScheduler.Crossing>()
        for (crossing in arrivals + hops) {
            if (playedAtMs.size >= MAX_SOUNDS_PER_SECOND) break
            playedAtMs += atMs
            chosen += crossing
        }
        return chosen
    }

    fun reset() {
        playedAtMs.clear()
    }

    companion object {
        const val MAX_SOUNDING_PACKETS = 4
        const val MAX_SOUNDS_PER_SECOND = 8
        const val RATE_WINDOW_MS = 1_000L
    }
}

object LiveMapSpatialAudio {
    const val PAN_WIDTH = 0.8f
    private const val DEGREES_TO_RADIANS = PI / 180.0

    fun pan(target: LatLng, origin: LatLng?, mapHeadingDegrees: Double): Float {
        if (origin == null) return 0f
        val lat1 = origin.latitude * DEGREES_TO_RADIANS
        val lon1 = origin.longitude * DEGREES_TO_RADIANS
        val lat2 = target.latitude * DEGREES_TO_RADIANS
        val lon2 = target.longitude * DEGREES_TO_RADIANS
        val dLon = lon2 - lon1
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        if (x == 0.0 && y == 0.0) return 0f
        val bearing = atan2(y, x) - mapHeadingDegrees * DEGREES_TO_RADIANS
        return sin(bearing).toFloat() * PAN_WIDTH
    }
}
