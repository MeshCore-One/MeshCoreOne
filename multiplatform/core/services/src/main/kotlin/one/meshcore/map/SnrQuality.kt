package one.meshcore.map

interface SnrBadgeFormatter {
    fun formatDistance(meters: Double): String

    fun formatSnr(snr: Double): String

    val snrUnit: String
}

enum class SnrQuality {
    EXCELLENT,
    GOOD,
    FAIR,
    POOR,
    UNKNOWN,
}

fun snrQuality(snr: Double?): SnrQuality {
    if (snr == null) return SnrQuality.UNKNOWN
    return when {
        snr > SNR_EXCELLENT_THRESHOLD -> SnrQuality.EXCELLENT
        snr > SNR_GOOD_THRESHOLD -> SnrQuality.GOOD
        snr > SNR_FAIR_THRESHOLD -> SnrQuality.FAIR
        else -> SnrQuality.POOR
    }
}

private const val SNR_EXCELLENT_THRESHOLD = 6.0
private const val SNR_GOOD_THRESHOLD = 0.0
private const val SNR_FAIR_THRESHOLD = -6.0
