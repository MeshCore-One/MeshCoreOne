package one.meshcore.tools.livemap

import one.meshcore.map.LatLng
import kotlin.math.max
import kotlin.math.roundToLong

class LiveMapAnimationScheduler {
    data class AnimationKey(val packetHash: String, val route: LiveMapRouteSignature, val replay: Int = 0)

    private data class PacketPass(val packetHash: String, val replay: Int)

    sealed interface CrossingKind {
        data class Hop(val index: Int, val confidence: LiveMapConfidence) : CrossingKind
        data object Arrival : CrossingKind
    }

    data class Crossing(
        val timeMs: Long,
        val coordinate: LatLng,
        val origin: LatLng?,
        val payloadType: Int,
        val kind: CrossingKind,
        val isFirstOfPacket: Boolean,
    )

    data class Animation(
        val route: LiveMapRoute,
        val payloadType: Int,
        val packetHash: String,
        val startMs: Long,
        val travelDurationMs: Long,
        val crossings: List<Crossing>,
    ) {
        val travelEndMs: Long get() = startMs + travelDurationMs

        val endMs: Long
            get() {
                val lastCrossing = crossings.lastOrNull()?.timeMs ?: travelEndMs
                return lastCrossing + PULSE_DURATION_MS
            }
    }

    data class Trail(val route: LiveMapRoute, val packetHash: String, val payloadType: Int, val lastSeenMs: Long) {
        fun opacity(atMs: Long): Double {
            val ageMs = atMs - lastSeenMs
            return max(0.0, 1.0 - ageMs.toDouble() / TRAIL_LIFETIME_MS.toDouble())
        }
    }

    val animations: List<Animation> get() = mutableAnimations
    val hasTrails: Boolean get() = trailsBySignature.isNotEmpty()

    private val mutableAnimations = mutableListOf<Animation>()
    private val animatedAtMs = mutableMapOf<AnimationKey, Long>()
    private val animatedPacketsMs = mutableMapOf<PacketPass, Long>()
    private val trailsBySignature = mutableMapOf<LiveMapRouteSignature, Trail>()

    fun schedule(
        route: LiveMapRoute,
        packetHash: String,
        payloadType: Int,
        atMs: Long,
        speed: Double = 1.0,
        replay: Int = 0,
    ): Boolean {
        prune(atMs)
        val signature = route.signature
        val key = AnimationKey(packetHash = packetHash, route = signature, replay = replay)
        if (animatedAtMs[key] != null) return false
        animatedAtMs[key] = atMs

        val pass = PacketPass(packetHash = packetHash, replay = replay)
        val isFirstOfPacket = animatedPacketsMs[pass] == null
        animatedPacketsMs[pass] = atMs

        if (route.hasDrawableGeometry) {
            trailsBySignature[signature] = Trail(
                route = route,
                packetHash = packetHash,
                payloadType = payloadType,
                lastSeenMs = atMs,
            )
        }

        val travelSeconds = if (route.travelSegments.isEmpty()) {
            0.0
        } else {
            val clamped = (route.travelLengthMeters / GROUND_SPEED_MPS).coerceIn(MIN_TRAVEL_SECONDS, MAX_TRAVEL_SECONDS)
            clamped / speed.coerceAtLeast(MIN_SPEED)
        }
        val travelDurationMs = (travelSeconds * MILLIS_PER_SECOND).roundToLong()

        val crossings = buildCrossings(
            route = route,
            payloadType = payloadType,
            startMs = atMs,
            travelDurationMs = travelDurationMs,
            isFirstOfPacket = isFirstOfPacket,
        )

        mutableAnimations += Animation(
            route = route,
            payloadType = payloadType,
            packetHash = packetHash,
            startMs = atMs,
            travelDurationMs = travelDurationMs,
            crossings = crossings,
        )
        while (mutableAnimations.size > MAX_CONCURRENT_ANIMATIONS) {
            mutableAnimations.removeAt(0)
        }
        return true
    }

    private fun buildCrossings(
        route: LiveMapRoute,
        payloadType: Int,
        startMs: Long,
        travelDurationMs: Long,
        isFirstOfPacket: Boolean,
    ): List<Crossing> {
        val waypoints = route.travelWaypoints
        val totalDistance = route.travelLengthMeters
        val originCoord = route.origin?.coordinate ?: waypoints.firstOrNull()?.coordinate
        val count = waypoints.size

        if (waypoints.isEmpty()) {
            val arrival = route.arrival ?: return emptyList()
            return listOf(
                Crossing(
                    timeMs = startMs,
                    coordinate = arrival,
                    origin = originCoord,
                    payloadType = payloadType,
                    kind = CrossingKind.Arrival,
                    isFirstOfPacket = isFirstOfPacket,
                ),
            )
        }

        val crossings = mutableListOf<Crossing>()
        for ((position, waypoint) in waypoints.withIndex()) {
            val fraction = when {
                totalDistance > 0.0 -> waypoint.distanceMeters / totalDistance
                count > 1 -> position.toDouble() / (count - 1).toDouble()
                else -> 1.0
            }
            val crossingTimeMs = startMs + (travelDurationMs.toDouble() * EASING.timeAtProgress(fraction)).roundToLong()
            val kind = when {
                waypoint.hopIndex != null -> {
                    CrossingKind.Hop(index = waypoint.hopIndex, confidence = route.hops[waypoint.hopIndex].confidence)
                }
                position == count - 1 && route.arrival != null -> CrossingKind.Arrival
                else -> continue
            }
            crossings += Crossing(
                timeMs = crossingTimeMs,
                coordinate = waypoint.coordinate,
                origin = originCoord,
                payloadType = payloadType,
                kind = kind,
                isFirstOfPacket = isFirstOfPacket,
            )
        }
        return crossings
    }

    fun activeAnimations(atMs: Long): List<Animation> = mutableAnimations.filter { atMs in it.startMs until it.endMs }

    fun crossings(afterMs: Long, throughMs: Long): List<Crossing> {
        if (afterMs >= throughMs) return emptyList()
        return mutableAnimations
            .flatMap { it.crossings }
            .filter { it.timeMs > afterMs && it.timeMs <= throughMs }
            .sortedBy { it.timeMs }
    }

    fun trails(atMs: Long): List<Trail> = trailsBySignature.values
        .filter { it.lastSeenMs <= atMs && it.opacity(atMs) > 0.0 }
        .sortedByDescending { it.lastSeenMs }
        .take(MAX_DRAWN_TRAILS)

    fun needsPrune(atMs: Long): Boolean {
        val cutoff = atMs - TRAIL_LIFETIME_MS
        return mutableAnimations.any { it.endMs <= atMs } ||
            trailsBySignature.values.any { it.opacity(atMs) <= 0.0 } ||
            animatedAtMs.values.any { it <= cutoff } ||
            animatedPacketsMs.values.any { it <= cutoff }
    }

    fun prune(atMs: Long) {
        val cutoff = atMs - TRAIL_LIFETIME_MS
        mutableAnimations.removeAll { it.endMs <= atMs }
        trailsBySignature.entries.removeAll { it.value.opacity(atMs) <= 0.0 }
        animatedAtMs.entries.removeAll { it.value <= cutoff }
        animatedPacketsMs.entries.removeAll { it.value <= cutoff }
    }

    fun clear() {
        mutableAnimations.clear()
        animatedAtMs.clear()
        animatedPacketsMs.clear()
        trailsBySignature.clear()
    }

    companion object {
        val EASING: LiveMapEasing = LiveMapEasing.STREAK
        const val GROUND_SPEED_MPS = 15_000.0
        const val MIN_TRAVEL_SECONDS = 1.2
        const val MAX_TRAVEL_SECONDS = 4.0
        const val PULSE_DURATION_SECONDS = 1.4
        const val PULSE_DURATION_MS = 1_400L
        const val MAX_CONCURRENT_ANIMATIONS = 12
        const val TRAIL_LIFETIME_SECONDS = 60.0
        const val TRAIL_LIFETIME_MS = 60_000L
        const val MAX_DRAWN_TRAILS = 40
        private const val MILLIS_PER_SECOND = 1_000.0
        private const val MIN_SPEED = 1e-6
    }
}

class LiveMapEasing(private val x1: Double, private val y1: Double, private val x2: Double, private val y2: Double) {
    fun progressAtTime(t: Double): Double {
        val clamped = t.coerceIn(0.0, 1.0)
        val u = solve(target = clamped) { uVal -> bezier(uVal, x1, x2) }
        return bezier(u, y1, y2)
    }

    fun timeAtProgress(progress: Double): Double {
        val clamped = progress.coerceIn(0.0, 1.0)
        val u = solve(target = clamped) { uVal -> bezier(uVal, y1, y2) }
        return bezier(u, x1, x2)
    }

    private fun solve(target: Double, evaluate: (Double) -> Double): Double {
        var low = 0.0
        var high = 1.0
        for (ignored in 0 until SOLVER_ITERATIONS) {
            val mid = (low + high) / 2.0
            if (evaluate(mid) < target) {
                low = mid
            } else {
                high = mid
            }
        }
        return (low + high) / 2.0
    }

    private fun bezier(u: Double, c1: Double, c2: Double): Double {
        val inv = 1.0 - u
        return CUBIC_TERM * inv * inv * u * c1 + CUBIC_TERM * inv * u * u * c2 + u * u * u
    }

    companion object {
        private const val SOLVER_ITERATIONS = 40
        private const val CUBIC_TERM = 3.0
        private const val STREAK_X1 = 0.45
        private const val STREAK_Y1 = 0.0
        private const val STREAK_X2 = 0.25
        private const val STREAK_Y2 = 1.0

        val STREAK = LiveMapEasing(x1 = STREAK_X1, y1 = STREAK_Y1, x2 = STREAK_X2, y2 = STREAK_Y2)
    }
}
