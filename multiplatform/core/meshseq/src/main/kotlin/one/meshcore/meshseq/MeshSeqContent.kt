package one.meshcore.meshseq

import androidx.compose.runtime.Immutable
import kotlin.math.roundToInt

private const val SECONDS_PER_MINUTE = 60

@Immutable
data class MeshSeqSummary(
    val canonicalText: String,
    val payloadByteCount: Int,
    val durationSeconds: Double,
    val isPlayable: Boolean,
    val bpm: Int,
    val meterLabel: String,
    val voiceCount: Int,
    val hasDrums: Boolean,
    val loopByDefault: Boolean,
    val message: String?,
    val waveformBars: List<Float>,
    val rawPayload: ByteArray? = null,
) {
    val barCount: Int get() = waveformBars.size

    fun playbackPayloadBytes(): ByteArray? = rawPayload?.copyOf()

    val formattedDuration: String
        get() {
            val rounded = maxOf(0, durationSeconds.roundToInt())
            val mins = rounded / SECONDS_PER_MINUTE
            val secs = rounded % SECONDS_PER_MINUTE
            return "$mins:${secs.toString().padStart(2, '0')}"
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MeshSeqSummary) return false
        return canonicalText == other.canonicalText &&
            payloadByteCount == other.payloadByteCount &&
            durationSeconds == other.durationSeconds &&
            isPlayable == other.isPlayable &&
            bpm == other.bpm &&
            meterLabel == other.meterLabel &&
            voiceCount == other.voiceCount &&
            hasDrums == other.hasDrums &&
            loopByDefault == other.loopByDefault &&
            message == other.message &&
            waveformBars == other.waveformBars &&
            rawPayload.contentEquals(other.rawPayload)
    }

    override fun hashCode(): Int {
        var r = canonicalText.hashCode()
        r = 31 * r + payloadByteCount
        r = 31 * r + durationSeconds.hashCode()
        r = 31 * r + isPlayable.hashCode()
        r = 31 * r + bpm
        r = 31 * r + meterLabel.hashCode()
        r = 31 * r + voiceCount
        r = 31 * r + hasDrums.hashCode()
        r = 31 * r + loopByDefault.hashCode()
        r = 31 * r + (message?.hashCode() ?: 0)
        r = 31 * r + waveformBars.hashCode()
        return 31 * r + rawPayload.contentHashCode()
    }

    companion object {
        const val WAVEFORM_BAR_COUNT: Int = 48
    }
}

@Immutable
sealed interface MeshSeqContent {
    @Immutable
    data class Sequence(val summary: MeshSeqSummary) : MeshSeqContent
}

data class MeshSeqTokenMatch(
    val range: IntRange,
    val canonicalText: String,
    val rawPayload: ByteArray,
    val summary: MeshSeqSummary,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MeshSeqTokenMatch) return false
        return range == other.range &&
            canonicalText == other.canonicalText &&
            rawPayload.contentEquals(other.rawPayload) &&
            summary == other.summary
    }

    override fun hashCode(): Int {
        var result = range.hashCode()
        result = 31 * result + canonicalText.hashCode()
        result = 31 * result + rawPayload.contentHashCode()
        result = 31 * result + summary.hashCode()
        return result
    }
}

data class MeshSeqChatMessageParse(val matches: List<MeshSeqTokenMatch>, val proseText: String) {
    val isPureSequenceMessage: Boolean
        get() = proseText.isEmpty() && matches.isNotEmpty()

    fun makeParsedMessage(): ParsedMeshSeqMessage = ParsedMeshSeqMessage(
        proseText = proseText,
        contents = matches.map { MeshSeqContent.Sequence(it.summary) },
    )
}

@Immutable
data class ParsedMeshSeqMessage(val proseText: String, val contents: List<MeshSeqContent>) {
    val isPureSequenceMessage: Boolean
        get() = proseText.isEmpty() && contents.isNotEmpty()
}
