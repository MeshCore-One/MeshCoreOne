package one.meshcore.rf

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// Operation order and Double precision are frozen for exact floating-point characterization.
object RFCalculator {

    const val SPEED_OF_LIGHT: Double = 299_792_458.0

    const val EARTH_RADIUS_KM: Double = 6371.0

    const val CLEAR_CLEARANCE_THRESHOLD: Double = 80.0

    const val MARGINAL_CLEARANCE_THRESHOLD: Double = 60.0

    private const val DIFFRACTION_CLEAR_THRESHOLD_V: Double = -0.78

    private const val MINIMUM_PROFILE_SAMPLE_COUNT: Int = 3

    private const val LATITUDE_LIMIT: Double = 90.0
    private const val LONGITUDE_LIMIT: Double = 180.0

    private const val HZ_PER_MHZ: Double = 1_000_000.0
    private const val METERS_PER_KM: Double = 1000.0
    private const val DEGREES_PER_HALF_CIRCLE: Double = 180.0

    private const val DECIBEL_FACTOR: Double = 20.0

    private const val FSPL_DISTANCE_FREQUENCY_CONSTANT: Double = -27.55

    private const val PERCENT_SCALE: Double = 100.0

    private const val KNIFE_EDGE_LOSS_OFFSET: Double = 6.9
    private const val KNIFE_EDGE_V_SHIFT: Double = 0.1

    fun wavelength(frequencyMHz: Double): Double {
        if (!frequencyMHz.isFinite() || frequencyMHz <= 0.0) return 0.0
        val frequencyHz = frequencyMHz * HZ_PER_MHZ
        if (!frequencyHz.isFinite() || frequencyHz <= 0.0) return 0.0
        val result = SPEED_OF_LIGHT / frequencyHz
        return if (result.isFinite() && result > 0.0) result else 0.0
    }

    fun fresnelRadius(frequencyMHz: Double, distanceToAMeters: Double, distanceToBMeters: Double): Double {
        val lambda = wavelength(frequencyMHz)
        if (lambda <= 0.0 || distanceToAMeters <= 0.0 || distanceToBMeters <= 0.0) return 0.0

        val totalDistance = distanceToAMeters + distanceToBMeters

        return sqrt((lambda * distanceToAMeters * distanceToBMeters) / totalDistance)
    }

    fun earthBulge(distanceToAMeters: Double, distanceToBMeters: Double, refractionK: Double): Double {
        if (distanceToAMeters <= 0 || distanceToBMeters <= 0 || refractionK <= 0) return 0.0

        val earthRadiusMeters = EARTH_RADIUS_KM * METERS_PER_KM
        val effectiveEarthRadius = refractionK * earthRadiusMeters

        return (distanceToAMeters * distanceToBMeters) / (2 * effectiveEarthRadius)
    }

    fun pathLoss(distanceMeters: Double, frequencyMHz: Double): Double {
        if (distanceMeters <= 0.0 || wavelength(frequencyMHz) <= 0.0) return 0.0

        val distanceComponent = DECIBEL_FACTOR * log10(distanceMeters)
        val frequencyComponent = DECIBEL_FACTOR * log10(frequencyMHz)

        return distanceComponent + frequencyComponent + FSPL_DISTANCE_FREQUENCY_CONSTANT
    }

    fun diffractionLoss(
        obstructionHeightMeters: Double,
        distanceToAMeters: Double,
        distanceToBMeters: Double,
        frequencyMHz: Double,
    ): Double {
        val lambda = wavelength(frequencyMHz)
        if (lambda <= 0.0 || distanceToAMeters <= 0.0 || distanceToBMeters <= 0.0) return 0.0

        val totalDistance = distanceToAMeters + distanceToBMeters

        val vParam = obstructionHeightMeters * sqrt(
            2 * totalDistance / (lambda * distanceToAMeters * distanceToBMeters),
        )

        return Analysis.diffractionLossFromV(vParam)
    }

    fun distance(from: GeoCoordinate, to: GeoCoordinate): Double {
        if (!Geometry.isUsable(from) || !Geometry.isUsable(to)) return Double.NaN
        val earthRadiusMeters = EARTH_RADIUS_KM * METERS_PER_KM

        val lat1 = from.latitude * PI / DEGREES_PER_HALF_CIRCLE
        val lat2 = to.latitude * PI / DEGREES_PER_HALF_CIRCLE
        val deltaLat = (to.latitude - from.latitude) * PI / DEGREES_PER_HALF_CIRCLE
        val deltaLon = (to.longitude - from.longitude) * PI / DEGREES_PER_HALF_CIRCLE

        val haversineA = sin(deltaLat / 2) * sin(deltaLat / 2) +
            cos(lat1) * cos(lat2) * sin(deltaLon / 2) * sin(deltaLon / 2)
        val boundedHaversine = min(1.0, max(0.0, haversineA))
        val angularDistance = 2 * atan2(sqrt(boundedHaversine), sqrt(1.0 - boundedHaversine))

        return earthRadiusMeters * angularDistance
    }

    fun interpolateCoordinate(from: GeoCoordinate, to: GeoCoordinate, fraction: Double): GeoCoordinate? {
        if (!Geometry.isUsable(from) || !Geometry.isUsable(to)) return null
        if (!fraction.isFinite() || fraction !in 0.0..1.0) return null
        val start = Geometry.unitVector(from)
        val end = Geometry.unitVector(to)
        val dot = min(1.0, max(-1.0, start.x * end.x + start.y * end.y + start.z * end.z))
        val crossX = start.y * end.z - start.z * end.y
        val crossY = start.z * end.x - start.x * end.z
        val crossZ = start.x * end.y - start.y * end.x
        val crossLength = hypot(hypot(crossX, crossY), crossZ)
        val degenerate = crossLength <= Geometry.ANGULAR_DEGENERACY_TOLERANCE
        return when {
            degenerate && dot < 0.0 -> null
            fraction == 0.0 -> from
            fraction == 1.0 -> to
            degenerate -> from
            else -> {
                val angle = atan2(crossLength, dot)
                val startWeight = sin((1.0 - fraction) * angle) / crossLength
                val endWeight = sin(fraction * angle) / crossLength
                val x = startWeight * start.x + endWeight * end.x
                val y = startWeight * start.y + endWeight * end.y
                val z = startWeight * start.z + endWeight * end.z
                GeoCoordinate(
                    latitude = atan2(z, hypot(x, y)) * DEGREES_PER_HALF_CIRCLE / PI,
                    longitude = atan2(y, x) * DEGREES_PER_HALF_CIRCLE / PI,
                )
            }
        }
    }

    private object Geometry {
        const val ANGULAR_DEGENERACY_TOLERANCE: Double = 64.0 * 2.220446049250313E-16

        fun isUsable(coordinate: GeoCoordinate): Boolean = coordinate.latitude.isFinite() &&
            coordinate.longitude.isFinite() &&
            coordinate.latitude in -LATITUDE_LIMIT..LATITUDE_LIMIT &&
            coordinate.longitude in -LONGITUDE_LIMIT..LONGITUDE_LIMIT

        fun unitVector(coordinate: GeoCoordinate): UnitVector {
            val latitudeRadians = coordinate.latitude * PI / DEGREES_PER_HALF_CIRCLE
            val longitudeRadians = coordinate.longitude * PI / DEGREES_PER_HALF_CIRCLE
            return UnitVector(
                x = cos(latitudeRadians) * cos(longitudeRadians),
                y = cos(latitudeRadians) * sin(longitudeRadians),
                z = sin(latitudeRadians),
            )
        }
    }

    private data class UnitVector(val x: Double, val y: Double, val z: Double)

    fun analyzePath(
        elevationProfile: List<ElevationSample>,
        pointAHeightMeters: Double,
        pointBHeightMeters: Double,
        frequencyMHz: Double,
        refractionK: Double,
    ): PathAnalysisResult = Analysis.analyze(
        PathAnalysisRequest(
            elevationProfile = elevationProfile,
            startHeightMeters = pointAHeightMeters,
            endHeightMeters = pointBHeightMeters,
            frequencyMHz = frequencyMHz,
            refractionK = refractionK,
            distanceOriginMeters = 0.0,
        ),
    )

    fun analyzePathSegment(
        elevationProfile: List<ElevationSample>,
        startHeightMeters: Double,
        endHeightMeters: Double,
        frequencyMHz: Double,
        refractionK: Double,
    ): PathAnalysisResult = Analysis.analyze(
        PathAnalysisRequest(
            elevationProfile = elevationProfile,
            startHeightMeters = startHeightMeters,
            endHeightMeters = endHeightMeters,
            frequencyMHz = frequencyMHz,
            refractionK = refractionK,
            distanceOriginMeters = elevationProfile.firstOrNull()?.distanceFromAMeters ?: 0.0,
        ),
    )

    private data class PathAnalysisRequest(
        val elevationProfile: List<ElevationSample>,
        val startHeightMeters: Double,
        val endHeightMeters: Double,
        val frequencyMHz: Double,
        val refractionK: Double,
        val distanceOriginMeters: Double,
    )

    private data class ProfileSweep(
        val worstClearancePercent: Double,
        val peakDiffractionLoss: Double,
        val obstructionPoints: List<ObstructionPoint>,
    )

    private data class SampleReading(
        val clearancePercent: Double,
        val diffractionLoss: Double,
        val obstructionHeight: Double,
    )

    private object Analysis {
        fun diffractionLossFromV(vParam: Double): Double {
            if (vParam <= RFCalculator.DIFFRACTION_CLEAR_THRESHOLD_V) return 0.0
            val shifted = vParam - RFCalculator.KNIFE_EDGE_V_SHIFT
            return RFCalculator.KNIFE_EDGE_LOSS_OFFSET +
                RFCalculator.DECIBEL_FACTOR * log10(sqrt(shifted * shifted + 1) + shifted)
        }

        fun analyze(request: PathAnalysisRequest): PathAnalysisResult {
            if (
                request.elevationProfile.size < RFCalculator.MINIMUM_PROFILE_SAMPLE_COUNT ||
                RFCalculator.wavelength(request.frequencyMHz) <= 0.0
            ) {
                return emptyResult(request.frequencyMHz, request.refractionK)
            }
            val elevationProfile = request.elevationProfile
            val firstSample = elevationProfile.first()
            val lastSample = elevationProfile.last()
            val lengthMeters = lastSample.distanceFromAMeters - request.distanceOriginMeters
            val antennaStartHeight = firstSample.elevation + request.startHeightMeters
            val antennaEndHeight = lastSample.elevation + request.endHeightMeters
            val fspl = RFCalculator.pathLoss(lengthMeters, request.frequencyMHz)
            val sweep = if (lengthMeters > 0.0) {
                sweepProfile(request, lengthMeters, antennaStartHeight, antennaEndHeight)
            } else {
                null
            }
            if (sweep == null || !sweep.worstClearancePercent.isFinite()) {
                return emptyResult(request.frequencyMHz, request.refractionK)
            }
            val worstClearancePercent = sweep.worstClearancePercent
            return PathAnalysisResult(
                distanceMeters = lengthMeters,
                freeSpacePathLoss = fspl,
                peakDiffractionLoss = sweep.peakDiffractionLoss,
                totalPathLoss = fspl + sweep.peakDiffractionLoss,
                clearanceStatus = clearanceStatus(worstClearancePercent),
                worstClearancePercent = worstClearancePercent,
                obstructionPoints = sweep.obstructionPoints,
                frequencyMHz = request.frequencyMHz,
                refractionK = request.refractionK,
            )
        }

        private fun sweepProfile(
            request: PathAnalysisRequest,
            lengthMeters: Double,
            antennaStartHeight: Double,
            antennaEndHeight: Double,
        ): ProfileSweep? {
            var worstClearancePercent = Double.POSITIVE_INFINITY
            var peakDiffractionLoss = 0.0
            val obstructionPoints = mutableListOf<ObstructionPoint>()
            for (sample in request.elevationProfile.drop(1).dropLast(1)) {
                val reading = sampleReading(
                    sample,
                    request,
                    lengthMeters,
                    antennaStartHeight,
                    antennaEndHeight,
                ) ?: return null
                if (reading.clearancePercent < worstClearancePercent) {
                    worstClearancePercent = reading.clearancePercent
                }
                if (reading.diffractionLoss > peakDiffractionLoss) {
                    peakDiffractionLoss = reading.diffractionLoss
                }
                if (reading.clearancePercent < RFCalculator.MARGINAL_CLEARANCE_THRESHOLD) {
                    obstructionPoints.add(
                        ObstructionPoint(
                            distanceFromAMeters = sample.distanceFromAMeters,
                            obstructionHeightMeters = reading.obstructionHeight,
                            fresnelClearancePercent = reading.clearancePercent,
                        ),
                    )
                }
            }
            return ProfileSweep(
                worstClearancePercent = worstClearancePercent,
                peakDiffractionLoss = peakDiffractionLoss,
                obstructionPoints = obstructionPoints,
            )
        }

        private fun sampleReading(
            sample: ElevationSample,
            request: PathAnalysisRequest,
            lengthMeters: Double,
            antennaStartHeight: Double,
            antennaEndHeight: Double,
        ): SampleReading? {
            val distanceFromStart = sample.distanceFromAMeters - request.distanceOriginMeters
            val distanceToEnd = lengthMeters - distanceFromStart
            val fraction = distanceFromStart / lengthMeters
            val losHeight = antennaStartHeight + fraction * (antennaEndHeight - antennaStartHeight)
            val bulge = RFCalculator.earthBulge(distanceFromStart, distanceToEnd, request.refractionK)
            val effectiveTerrainHeight = sample.elevation + bulge
            val fresnelZoneRadius = RFCalculator.fresnelRadius(request.frequencyMHz, distanceFromStart, distanceToEnd)
            val fresnelUsable = fresnelZoneRadius.isFinite() && fresnelZoneRadius > 0.0
            val clearance = losHeight - effectiveTerrainHeight
            val clearancePercent = if (fresnelUsable) {
                (clearance / fresnelZoneRadius) * RFCalculator.PERCENT_SCALE
            } else {
                Double.NaN
            }
            if (!fresnelUsable || !clearancePercent.isFinite()) return null
            val obstructionHeight = effectiveTerrainHeight - losHeight
            val diffractionLoss = if (obstructionHeight > -fresnelZoneRadius) {
                RFCalculator.diffractionLoss(obstructionHeight, distanceFromStart, distanceToEnd, request.frequencyMHz)
            } else {
                0.0
            }
            return SampleReading(
                clearancePercent = clearancePercent,
                diffractionLoss = diffractionLoss,
                obstructionHeight = obstructionHeight,
            )
        }

        private fun emptyResult(frequencyMHz: Double, refractionK: Double): PathAnalysisResult = PathAnalysisResult(
            distanceMeters = 0.0,
            freeSpacePathLoss = 0.0,
            peakDiffractionLoss = 0.0,
            totalPathLoss = 0.0,
            clearanceStatus = ClearanceStatus.Blocked,
            worstClearancePercent = 0.0,
            obstructionPoints = emptyList(),
            frequencyMHz = frequencyMHz,
            refractionK = refractionK,
        )

        private fun clearanceStatus(percent: Double): ClearanceStatus = when {
            percent >= RFCalculator.CLEAR_CLEARANCE_THRESHOLD -> ClearanceStatus.Clear
            percent >= RFCalculator.MARGINAL_CLEARANCE_THRESHOLD -> ClearanceStatus.Marginal
            percent >= 0 -> ClearanceStatus.PartialObstruction
            else -> ClearanceStatus.Blocked
        }
    }
}

// rawValue is persisted; declaration order (clear < marginal < partialObstruction < blocked)
// is relied on by RelayPathAnalysisResult.overallStatus.
enum class ClearanceStatus(val rawValue: String) {
    Clear("Clear"),
    Marginal("Marginal"),
    PartialObstruction("Partial obstruction"),
    Blocked("Blocked"),
}

data class ElevationSample(val coordinate: GeoCoordinate, val elevation: Double, val distanceFromAMeters: Double)

enum class FresnelBand(val fraction: Double) {
    OUTER(1.0),

    INNER(FRESNEL_INNER_FRACTION),
}

data class ProfileVertex(val x: Double, val elevation: Double)

fun fresnelBandOutlines(samples: List<ProfileSample>): List<FresnelBandOutline> {
    if (samples.size < MIN_FILL_SAMPLES) return emptyList()
    return FresnelBand.entries.map { band ->
        FresnelBandOutline(
            band = band,
            vertices = samples.map { ProfileVertex(it.x, it.yTop(band)) } +
                samples.asReversed().map { ProfileVertex(it.x, it.yVisibleBottom(band)) },
        )
    }
}

data class FresnelBandOutline(val band: FresnelBand, val vertices: List<ProfileVertex>)

fun ProfileSample.yTop(band: FresnelBand): Double = yLos + fresnelRadius * band.fraction

fun ProfileSample.yVisibleBottom(band: FresnelBand): Double {
    val bottom = yLos - fresnelRadius * band.fraction
    return minOf(maxOf(yTerrain, bottom), yTop(band))
}

private const val MIN_FILL_SAMPLES = 2

object FresnelZoneRenderer {
    fun losHeight(atDistance: Double, totalDistance: Double, heightA: Double, heightB: Double): Double {
        if (totalDistance <= 0) return heightA
        val fraction = atDistance / totalDistance
        return heightA + fraction * (heightB - heightA)
    }

    fun buildProfileSamples(
        elevationProfile: List<ElevationSample>,
        pointAHeight: Double,
        pointBHeight: Double,
        frequencyMHz: Double,
        refractionK: Double,
    ): List<ProfileSample> {
        val first = elevationProfile.firstOrNull() ?: return emptyList()
        val last = elevationProfile.lastOrNull() ?: return emptyList()

        val segmentOffset = first.distanceFromAMeters
        val segmentLength = last.distanceFromAMeters - segmentOffset

        val heightA = first.elevation + pointAHeight
        val heightB = last.elevation + pointBHeight

        return elevationProfile.map { sample ->
            val distanceFromSegmentStart = sample.distanceFromAMeters - segmentOffset
            val distanceToSegmentEnd = segmentLength - distanceFromSegmentStart

            val yLos = losHeight(
                atDistance = distanceFromSegmentStart,
                totalDistance = segmentLength,
                heightA = heightA,
                heightB = heightB,
            )
            val radius = RFCalculator.fresnelRadius(
                frequencyMHz = frequencyMHz,
                distanceToAMeters = distanceFromSegmentStart,
                distanceToBMeters = distanceToSegmentEnd,
            )
            val earthBulge = RFCalculator.earthBulge(
                distanceToAMeters = distanceFromSegmentStart,
                distanceToBMeters = distanceToSegmentEnd,
                refractionK = refractionK,
            )
            ProfileSample(
                x = sample.distanceFromAMeters,
                yTerrain = sample.elevation + earthBulge,
                yLos = yLos,
                fresnelRadius = radius,
            )
        }
    }
}

data class GeoCoordinate(val latitude: Double, val longitude: Double)

data class LineOfSightShareLabels(
    val title: String,
    val distance: String,
    val clearance: String,
    val freeSpaceLoss: String,
    val diffractionLoss: String,
    val totalLoss: String,
    val frequency: String,
    val refraction: String,
)

fun formatLineOfSightShareText(
    analysis: PathAnalysisResult,
    clearanceLabel: String,
    elevationNote: String,
    labels: LineOfSightShareLabels,
): String = buildString {
    appendLine(labels.title)
    appendLine(elevationNote)
    appendLine("${labels.distance}: ${analysis.distanceMeters}")
    appendLine("${labels.clearance}: $clearanceLabel")
    appendLine("${labels.freeSpaceLoss}: ${analysis.freeSpacePathLoss} dB")
    appendLine("${labels.diffractionLoss}: ${analysis.peakDiffractionLoss} dB")
    appendLine("${labels.totalLoss}: ${analysis.totalPathLoss} dB")
    appendLine("${labels.frequency}: ${analysis.frequencyMHz} MHz")
    appendLine("${labels.refraction}: ${analysis.refractionK}")
}.trimEnd()

data class ObstructionPoint(
    val distanceFromAMeters: Double,
    val obstructionHeightMeters: Double,
    val fresnelClearancePercent: Double,
)

data class PathAnalysisResult(
    val distanceMeters: Double,
    val freeSpacePathLoss: Double,
    val peakDiffractionLoss: Double,
    val totalPathLoss: Double,
    val clearanceStatus: ClearanceStatus,
    val worstClearancePercent: Double,
    val obstructionPoints: List<ObstructionPoint>,
    val frequencyMHz: Double,
    val refractionK: Double,
) {
    val distanceKm: Double
        get() = distanceMeters / 1000

    val isValid: Boolean
        get() = distanceMeters > 0.0

    val worstObstructionPoint: ObstructionPoint?
        get() = obstructionPoints.minByOrNull { it.fresnelClearancePercent }

    private companion object {
        const val REGION_GAP_MULTIPLIER = 2.5
    }

    val peakObstructionPerRegion: List<ObstructionPoint>
        get() {
            if (obstructionPoints.size < 2) return obstructionPoints

            var minGap = Double.POSITIVE_INFINITY
            for (i in 1 until obstructionPoints.size) {
                val gap = obstructionPoints[i].distanceFromAMeters - obstructionPoints[i - 1].distanceFromAMeters
                if (gap > 0 && gap < minGap) minGap = gap
            }
            if (!minGap.isFinite()) return listOf(obstructionPoints[0])

            val gapThreshold = minGap * REGION_GAP_MULTIPLIER

            val regions = mutableListOf<ObstructionPoint>()
            var regionWorst = obstructionPoints[0]

            for (i in 1 until obstructionPoints.size) {
                val point = obstructionPoints[i]
                val gap = point.distanceFromAMeters - obstructionPoints[i - 1].distanceFromAMeters

                if (gap > gapThreshold) {
                    regions.add(regionWorst)
                    regionWorst = point
                } else if (point.fresnelClearancePercent < regionWorst.fresnelClearancePercent) {
                    regionWorst = point
                }
            }
            regions.add(regionWorst)

            return regions
        }
}

data class ProfileSample(val x: Double, val yTerrain: Double, val yLos: Double, val fresnelRadius: Double) {
    val yTop: Double get() = yTop(FresnelBand.OUTER)
    val yBottom: Double get() = yLos - fresnelRadius

    val yTop60: Double get() = yTop(FresnelBand.INNER)
    val yBottom60: Double get() = yLos - fresnelRadius * FRESNEL_INNER_FRACTION

    val yVisibleBottom60: Double get() = yVisibleBottom(FresnelBand.INNER)

    val isObstructed: Boolean get() = yTerrain > yBottom60

    val yVisibleBottom: Double get() = yVisibleBottom(FresnelBand.OUTER)
}

internal const val FRESNEL_INNER_FRACTION = 0.6

data class RelayPathAnalysisResult(val segmentAR: SegmentAnalysisResult, val segmentRB: SegmentAnalysisResult) {
    val totalDistanceMeters: Double
        get() = segmentAR.distanceMeters + segmentRB.distanceMeters

    val totalDistanceKm: Double
        get() = totalDistanceMeters / 1000

    val overallStatus: ClearanceStatus
        get() {
            val statusOrder = listOf(
                ClearanceStatus.Clear,
                ClearanceStatus.Marginal,
                ClearanceStatus.PartialObstruction,
                ClearanceStatus.Blocked,
            )
            val arIndex = statusOrder.indexOf(segmentAR.clearanceStatus).coerceAtLeast(0)
            val rbIndex = statusOrder.indexOf(segmentRB.clearanceStatus).coerceAtLeast(0)
            return statusOrder[maxOf(arIndex, rbIndex)]
        }
}

data class SegmentAnalysisResult(
    val startLabel: String,
    val endLabel: String,
    val clearanceStatus: ClearanceStatus,
    val distanceMeters: Double,
    val worstClearancePercent: Double,
) {
    val distanceKm: Double
        get() = distanceMeters / 1000
}
