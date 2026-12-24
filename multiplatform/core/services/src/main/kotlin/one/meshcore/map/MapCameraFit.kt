package one.meshcore.map

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

object MapCameraFit {
    sealed interface AnchorMode {
        data object None : AnchorMode

        data class Soft(val coordinate: LatLng, val includeInRegion: Boolean) : AnchorMode

        data class Pinned(val coordinate: LatLng) : AnchorMode
    }

    enum class Scope(val maxRadiusMeters: Double) {
        MESH(MESH_RADIUS_METERS),
        DIRECT_NEIGHBOR(DIRECT_NEIGHBOR_RADIUS_METERS),
    }

    data class Result(
        val region: MapCameraRegion,
        val fullRegion: MapCameraRegion,
        val inlierCoordinates: List<LatLng>,
        val excludedCount: Int,
    ) {
        val hasExcludedOutliers: Boolean get() = excludedCount > 0
    }

    const val MESH_RADIUS_METERS: Double = 2_000_000.0
    const val DIRECT_NEIGHBOR_RADIUS_METERS: Double = 500_000.0

    private const val EARTH_RADIUS_METERS = 6_371_008.8
    private const val EXACT_PAIRWISE_LIMIT = 500
    private const val MINIMUM_CLUSTER_SIZE = 2
    private const val MINIMUM_ANCHORLESS_COUNT_FOR_OUTLIERS = 3
    private const val DEFAULT_PADDING_MULTIPLIER = 1.5
    private const val DEGREES_TO_RADIANS = PI / 180.0
    private const val CHORD_DIAMETER = 2.0

    fun deduplicated(coordinates: List<LatLng>, excluding: LatLng? = null): List<LatLng> {
        val seen = HashSet<CoordinateKey>(coordinates.size + 1)
        if (excluding != null && excluding.isValid) {
            seen += CoordinateKey(excluding)
        }
        val result = ArrayList<LatLng>(coordinates.size)
        for (coordinate in coordinates) {
            if (coordinate.isValid && seen.add(CoordinateKey(coordinate))) {
                result += coordinate
            }
        }
        return result
    }

    fun fit(
        coordinates: List<LatLng>,
        anchor: AnchorMode = AnchorMode.None,
        scope: Scope = Scope.MESH,
        paddingMultiplier: Double = DEFAULT_PADDING_MULTIPLIER,
    ): Result? {
        val valid = coordinates.filter { it.isValid }
        val resolvedAnchor = resolveAnchor(anchor)

        if (valid.isEmpty()) {
            val anchored = resolvedAnchor?.takeIf { it.includeInRegion } ?: return null
            val region = listOf(anchored.coordinate).boundingRegion(paddingMultiplier) ?: return null
            return Result(
                region = region,
                fullRegion = region,
                inlierCoordinates = listOf(anchored.coordinate),
                excludedCount = 0,
            )
        }

        val fullInput = if (resolvedAnchor != null && resolvedAnchor.includeInRegion) {
            valid + resolvedAnchor.coordinate
        } else {
            valid
        }
        val fullRegion = fullInput.boundingRegion(paddingMultiplier) ?: return null
        val vectors = valid.map(::UnitVector)
        val resolution = resolveInliers(
            valid = valid,
            vectors = vectors,
            anchor = resolvedAnchor,
            maxRadiusMeters = scope.maxRadiusMeters,
        )
        val region = resolution.regionCoordinates.boundingRegion(paddingMultiplier) ?: return null
        return Result(
            region = region,
            fullRegion = fullRegion,
            inlierCoordinates = resolution.regionCoordinates,
            excludedCount = resolution.excludedCount,
        )
    }

    private data class ResolvedAnchor(
        val coordinate: LatLng,
        val vector: UnitVector,
        val isPinned: Boolean,
        val includeInRegion: Boolean,
    )

    private data class InlierResolution(val regionCoordinates: List<LatLng>, val excludedCount: Int)

    private fun resolveAnchor(anchor: AnchorMode): ResolvedAnchor? = when (anchor) {
        AnchorMode.None -> null
        is AnchorMode.Soft -> anchor.coordinate.takeIf { it.isValid }?.let {
            ResolvedAnchor(
                coordinate = it,
                vector = UnitVector(it),
                isPinned = false,
                includeInRegion = anchor.includeInRegion,
            )
        }
        is AnchorMode.Pinned -> anchor.coordinate.takeIf { it.isValid }?.let {
            ResolvedAnchor(
                coordinate = it,
                vector = UnitVector(it),
                isPinned = true,
                includeInRegion = true,
            )
        }
    }

    private fun resolveInliers(
        valid: List<LatLng>,
        vectors: List<UnitVector>,
        anchor: ResolvedAnchor?,
        maxRadiusMeters: Double,
    ): InlierResolution {
        val thresholdSq = UnitVector.chordSquaredThreshold(maxRadiusMeters)
        if (anchor != null) {
            return resolveAnchoredInliers(valid, vectors, anchor, thresholdSq)
        }
        if (valid.size < MINIMUM_ANCHORLESS_COUNT_FOR_OUTLIERS) {
            return InlierResolution(regionCoordinates = valid, excludedCount = 0)
        }
        val clusterCenter = dominantClusterCenter(vectors, thresholdSq)
            ?: return InlierResolution(regionCoordinates = valid, excludedCount = 0)
        val inliers = filterWithinThreshold(valid, vectors, clusterCenter, thresholdSq)
        return InlierResolution(regionCoordinates = inliers, excludedCount = valid.size - inliers.size)
    }

    private fun resolveAnchoredInliers(
        valid: List<LatLng>,
        vectors: List<UnitVector>,
        anchor: ResolvedAnchor,
        thresholdSq: Double,
    ): InlierResolution {
        val inliers = filterWithinThreshold(valid, vectors, anchor.vector, thresholdSq)
        if (anchor.isPinned) {
            return InlierResolution(
                regionCoordinates = inliers + anchor.coordinate,
                excludedCount = valid.size - inliers.size,
            )
        }
        if (inliers.isNotEmpty()) {
            val regionCoords = if (anchor.includeInRegion) inliers + anchor.coordinate else inliers
            return InlierResolution(regionCoordinates = regionCoords, excludedCount = valid.size - inliers.size)
        }
        val remoteCluster = dominantClusterCenter(vectors, thresholdSq)
        if (remoteCluster != null) {
            val clusterInliers = filterWithinThreshold(valid, vectors, remoteCluster, thresholdSq)
            return InlierResolution(
                regionCoordinates = clusterInliers,
                excludedCount = valid.size - clusterInliers.size,
            )
        }
        return if (anchor.includeInRegion) {
            InlierResolution(regionCoordinates = listOf(anchor.coordinate), excludedCount = valid.size)
        } else {
            InlierResolution(regionCoordinates = valid, excludedCount = 0)
        }
    }

    private fun dominantClusterCenter(vectors: List<UnitVector>, thresholdSq: Double): UnitVector? {
        if (vectors.size < MINIMUM_CLUSTER_SIZE) return null
        val candidateIndices = if (vectors.size <= EXACT_PAIRWISE_LIMIT) {
            vectors.indices.toList()
        } else {
            val step = vectors.size.toDouble() / EXACT_PAIRWISE_LIMIT.toDouble()
            (0 until EXACT_PAIRWISE_LIMIT).map { idx ->
                minOf(vectors.size - 1, (idx * step).toInt())
            }
        }

        var bestIndex = -1
        var bestCount = 0
        var bestSumSq = Double.POSITIVE_INFINITY
        for (candidateIndex in candidateIndices) {
            val center = vectors[candidateIndex]
            var count = 0
            var sumSq = 0.0
            for (other in vectors) {
                val chordSq = center.chordSquared(other)
                if (chordSq <= thresholdSq) {
                    count++
                    sumSq += chordSq
                }
            }
            if (count > bestCount || (count == bestCount && sumSq < bestSumSq)) {
                bestCount = count
                bestSumSq = sumSq
                bestIndex = candidateIndex
            }
        }
        return if (bestCount >= MINIMUM_CLUSTER_SIZE && bestIndex >= 0) vectors[bestIndex] else null
    }

    private fun filterWithinThreshold(
        valid: List<LatLng>,
        vectors: List<UnitVector>,
        center: UnitVector,
        thresholdSq: Double,
    ): List<LatLng> {
        val inliers = ArrayList<LatLng>(valid.size)
        for (index in valid.indices) {
            if (center.chordSquared(vectors[index]) <= thresholdSq) {
                inliers += valid[index]
            }
        }
        return inliers
    }

    private data class CoordinateKey(val latBits: Long, val lonBits: Long) {
        constructor(coordinate: LatLng) : this(
            latBits = (if (coordinate.latitude == 0.0) 0.0 else coordinate.latitude).toRawBits(),
            lonBits = (if (coordinate.longitude == 0.0) 0.0 else coordinate.longitude).toRawBits(),
        )
    }

    private class UnitVector(coordinate: LatLng) {
        private val x: Double
        private val y: Double
        private val z: Double

        init {
            val latRad = coordinate.latitude * DEGREES_TO_RADIANS
            val lonRad = coordinate.longitude * DEGREES_TO_RADIANS
            val cosLat = cos(latRad)
            x = cosLat * cos(lonRad)
            y = cosLat * sin(lonRad)
            z = sin(latRad)
        }

        fun chordSquared(other: UnitVector): Double {
            val dx = x - other.x
            val dy = y - other.y
            val dz = z - other.z
            return dx * dx + dy * dy + dz * dz
        }

        companion object {
            fun chordSquaredThreshold(meters: Double): Double {
                val halfAngle = (meters / EARTH_RADIUS_METERS).coerceIn(0.0, PI) / 2.0
                val chord = CHORD_DIAMETER * sin(halfAngle)
                return chord * chord
            }
        }
    }
}
