package one.meshcore.rf

import uniffi.mc1_codecs.RfClearanceStatus
import uniffi.mc1_ffi.rfAnalyzeProfileLe
import uniffi.mc1_ffi.rfBuildProfileSamplesLe
import uniffi.mc1_ffi.rfDiffractionLoss
import uniffi.mc1_ffi.rfDistanceMeters
import uniffi.mc1_ffi.rfEarthBulge
import uniffi.mc1_ffi.rfFresnelRadius
import uniffi.mc1_ffi.rfInterpolateCoordinate
import uniffi.mc1_ffi.rfPathLoss
import uniffi.mc1_ffi.rfWavelength
import java.nio.ByteBuffer
import java.nio.ByteOrder

object RFCalculator {

    const val SPEED_OF_LIGHT: Double = 299_792_458.0

    const val EARTH_RADIUS_KM: Double = 6371.0

    const val CLEAR_CLEARANCE_THRESHOLD: Double = 80.0

    const val MARGINAL_CLEARANCE_THRESHOLD: Double = 60.0

    fun wavelength(frequencyMHz: Double): Double = rfWavelength(frequencyMhz = frequencyMHz)

    fun fresnelRadius(frequencyMHz: Double, distanceToAMeters: Double, distanceToBMeters: Double): Double =
        rfFresnelRadius(
            frequencyMhz = frequencyMHz,
            d1Meters = distanceToAMeters,
            d2Meters = distanceToBMeters,
        )

    fun earthBulge(distanceToAMeters: Double, distanceToBMeters: Double, refractionK: Double): Double = rfEarthBulge(
        d1Meters = distanceToAMeters,
        d2Meters = distanceToBMeters,
        refractionK = refractionK,
    )

    fun pathLoss(distanceMeters: Double, frequencyMHz: Double): Double = rfPathLoss(
        distanceMeters = distanceMeters,
        frequencyMhz = frequencyMHz,
    )

    fun diffractionLoss(
        obstructionHeightMeters: Double,
        distanceToAMeters: Double,
        distanceToBMeters: Double,
        frequencyMHz: Double,
    ): Double = rfDiffractionLoss(
        obstructionHeightMeters = obstructionHeightMeters,
        d1Meters = distanceToAMeters,
        d2Meters = distanceToBMeters,
        frequencyMhz = frequencyMHz,
    )

    fun distance(from: GeoCoordinate, to: GeoCoordinate): Double = rfDistanceMeters(
        lat1 = from.latitude,
        lon1 = from.longitude,
        lat2 = to.latitude,
        lon2 = to.longitude,
    )

    fun interpolateCoordinate(from: GeoCoordinate, to: GeoCoordinate, fraction: Double): GeoCoordinate? {
        val coordinate = rfInterpolateCoordinate(
            lat1 = from.latitude,
            lon1 = from.longitude,
            lat2 = to.latitude,
            lon2 = to.longitude,
            fraction = fraction,
        ) ?: return null
        return GeoCoordinate(latitude = coordinate.latitude, longitude = coordinate.longitude)
    }

    fun analyzePath(
        elevationProfile: List<ElevationSample>,
        pointAHeightMeters: Double,
        pointBHeightMeters: Double,
        frequencyMHz: Double,
        refractionK: Double,
    ): PathAnalysisResult = analyze(
        elevationProfile = elevationProfile,
        startHeightMeters = pointAHeightMeters,
        endHeightMeters = pointBHeightMeters,
        frequencyMHz = frequencyMHz,
        refractionK = refractionK,
        useFirstSampleAsOrigin = false,
    )

    fun analyzePathSegment(
        elevationProfile: List<ElevationSample>,
        startHeightMeters: Double,
        endHeightMeters: Double,
        frequencyMHz: Double,
        refractionK: Double,
    ): PathAnalysisResult = analyze(
        elevationProfile = elevationProfile,
        startHeightMeters = startHeightMeters,
        endHeightMeters = endHeightMeters,
        frequencyMHz = frequencyMHz,
        refractionK = refractionK,
        useFirstSampleAsOrigin = true,
    )

    private fun analyze(
        elevationProfile: List<ElevationSample>,
        startHeightMeters: Double,
        endHeightMeters: Double,
        frequencyMHz: Double,
        refractionK: Double,
        useFirstSampleAsOrigin: Boolean,
    ): PathAnalysisResult {
        val raw = rfAnalyzeProfileLe(
            samplesF64Le = packSamplesLe(elevationProfile),
            startHeightM = startHeightMeters,
            endHeightM = endHeightMeters,
            frequencyMhz = frequencyMHz,
            refractionK = refractionK,
            useFirstSampleAsOrigin = useFirstSampleAsOrigin,
        )
        if (raw == null || raw.obstructionsF64Le.size % OBSTRUCTION_BYTES != 0) {
            return emptyResult(frequencyMHz, refractionK)
        }
        val buffer = ByteBuffer.wrap(raw.obstructionsF64Le).order(ByteOrder.LITTLE_ENDIAN)
        val count = raw.obstructionsF64Le.size / OBSTRUCTION_BYTES
        val obstructionPoints = List(count) {
            ObstructionPoint(
                distanceFromAMeters = buffer.getDouble(),
                obstructionHeightMeters = buffer.getDouble(),
                fresnelClearancePercent = buffer.getDouble(),
            )
        }
        return PathAnalysisResult(
            distanceMeters = raw.distanceMeters,
            freeSpacePathLoss = raw.freeSpacePathLoss,
            peakDiffractionLoss = raw.peakDiffractionLoss,
            totalPathLoss = raw.totalPathLoss,
            clearanceStatus = mapClearanceStatus(raw.clearanceStatus),
            worstClearancePercent = raw.worstClearancePercent,
            obstructionPoints = obstructionPoints,
            frequencyMHz = raw.frequencyMhz,
            refractionK = raw.refractionK,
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

    private fun mapClearanceStatus(status: RfClearanceStatus): ClearanceStatus = when (status) {
        RfClearanceStatus.CLEAR -> ClearanceStatus.Clear
        RfClearanceStatus.MARGINAL -> ClearanceStatus.Marginal
        RfClearanceStatus.PARTIAL_OBSTRUCTION -> ClearanceStatus.PartialObstruction
        RfClearanceStatus.BLOCKED -> ClearanceStatus.Blocked
    }
}

private const val INPUT_SAMPLE_BYTES: Int = 16
private const val OBSTRUCTION_BYTES: Int = 24
private const val PROFILE_SAMPLE_BYTES: Int = 32

private fun packSamplesLe(samples: List<ElevationSample>): ByteArray {
    val buffer = ByteBuffer.allocate(samples.size * INPUT_SAMPLE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    for (sample in samples) {
        buffer.putDouble(sample.distanceFromAMeters)
        buffer.putDouble(sample.elevation)
    }
    return buffer.array()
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
        if (elevationProfile.isEmpty()) return emptyList()
        val raw = rfBuildProfileSamplesLe(
            samplesF64Le = packSamplesLe(elevationProfile),
            startHeightM = pointAHeight,
            endHeightM = pointBHeight,
            frequencyMhz = frequencyMHz,
            refractionK = refractionK,
        ) ?: return emptyList()
        if (raw.size % PROFILE_SAMPLE_BYTES != 0) return emptyList()
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val count = raw.size / PROFILE_SAMPLE_BYTES
        return List(count) {
            ProfileSample(
                x = buffer.getDouble(),
                yTerrain = buffer.getDouble(),
                yLos = buffer.getDouble(),
                fresnelRadius = buffer.getDouble(),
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
