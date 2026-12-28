package one.meshcore.rf

import uniffi.mc1_codecs.RfClearanceStatus
import uniffi.mc1_codecs.RfElevationPoint
import uniffi.mc1_codecs.RfObstructionPoint
import uniffi.mc1_ffi.rfAnalyzeProfile
import uniffi.mc1_ffi.rfBuildProfileSamples
import uniffi.mc1_ffi.rfDistanceMeters
import uniffi.mc1_ffi.rfInterpolateCoordinate
import uniffi.mc1_ffi.rfSampleGreatCircle

object RFCalculator {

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

    fun sampleGreatCircle(from: GeoCoordinate, to: GeoCoordinate, count: Int): List<GreatCircleSample> {
        if (count <= 0) return emptyList()
        return rfSampleGreatCircle(
            lat1 = from.latitude,
            lon1 = from.longitude,
            lat2 = to.latitude,
            lon2 = to.longitude,
            count = count.toUInt(),
        ).map { sample ->
            GreatCircleSample(
                coordinate = GeoCoordinate(latitude = sample.latitude, longitude = sample.longitude),
                distanceMeters = sample.distanceMeters,
            )
        }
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
        val raw = rfAnalyzeProfile(
            samples = elevationProfile.toRfElevationPoints(),
            startHeightM = startHeightMeters,
            endHeightM = endHeightMeters,
            frequencyMhz = frequencyMHz,
            refractionK = refractionK,
            useFirstSampleAsOrigin = useFirstSampleAsOrigin,
        )
        return PathAnalysisResult(
            distanceMeters = raw.distanceMeters,
            freeSpacePathLoss = raw.freeSpacePathLoss,
            peakDiffractionLoss = raw.peakDiffractionLoss,
            totalPathLoss = raw.totalPathLoss,
            clearanceStatus = mapClearanceStatus(raw.clearanceStatus),
            worstClearancePercent = raw.worstClearancePercent,
            obstructionPoints = raw.obstructionPoints.map(::mapObstructionPoint),
            peakObstructionPerRegion = raw.peakObstructionPerRegion.map(::mapObstructionPoint),
            frequencyMHz = raw.frequencyMhz,
            refractionK = raw.refractionK,
        )
    }

    private fun mapObstructionPoint(point: RfObstructionPoint): ObstructionPoint = ObstructionPoint(
        distanceFromAMeters = point.distanceFromAMeters,
        obstructionHeightMeters = point.obstructionHeightMeters,
        fresnelClearancePercent = point.fresnelClearancePercent,
    )

    private fun mapClearanceStatus(status: RfClearanceStatus): ClearanceStatus = when (status) {
        RfClearanceStatus.CLEAR -> ClearanceStatus.Clear
        RfClearanceStatus.MARGINAL -> ClearanceStatus.Marginal
        RfClearanceStatus.PARTIAL_OBSTRUCTION -> ClearanceStatus.PartialObstruction
        RfClearanceStatus.BLOCKED -> ClearanceStatus.Blocked
    }
}

private fun List<ElevationSample>.toRfElevationPoints(): List<RfElevationPoint> = map { sample ->
    RfElevationPoint(
        distanceFromAMeters = sample.distanceFromAMeters,
        elevationMeters = sample.elevation,
    )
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
    fun buildProfileSamples(
        elevationProfile: List<ElevationSample>,
        pointAHeight: Double,
        pointBHeight: Double,
        frequencyMHz: Double,
        refractionK: Double,
    ): List<ProfileSample> {
        if (elevationProfile.isEmpty()) return emptyList()
        return rfBuildProfileSamples(
            samples = elevationProfile.toRfElevationPoints(),
            startHeightM = pointAHeight,
            endHeightM = pointBHeight,
            frequencyMhz = frequencyMHz,
            refractionK = refractionK,
        ).map { sample ->
            ProfileSample(
                x = sample.x,
                yTerrain = sample.yTerrain,
                yLos = sample.yLos,
                fresnelRadius = sample.fresnelRadius,
            )
        }
    }
}

data class GeoCoordinate(val latitude: Double, val longitude: Double)

data class GreatCircleSample(val coordinate: GeoCoordinate, val distanceMeters: Double)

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
    val peakObstructionPerRegion: List<ObstructionPoint> = emptyList(),
    val frequencyMHz: Double,
    val refractionK: Double,
) {
    val distanceKm: Double
        get() = distanceMeters / 1000

    val isValid: Boolean
        get() = distanceMeters > 0.0

    val worstObstructionPoint: ObstructionPoint?
        get() = obstructionPoints.minByOrNull { it.fresnelClearancePercent }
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
