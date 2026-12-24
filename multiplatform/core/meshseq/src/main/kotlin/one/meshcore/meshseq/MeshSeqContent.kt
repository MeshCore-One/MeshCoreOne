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
) {
    val barCount: Int get() = waveformBars.size

    val formattedDuration: String
        get() {
            val rounded = maxOf(0, durationSeconds.roundToInt())
            val mins = rounded / SECONDS_PER_MINUTE
            val secs = rounded % SECONDS_PER_MINUTE
            return "$mins:${secs.toString().padStart(2, '0')}"
        }
}

@Immutable
sealed interface MeshSeqContent {
    @Immutable
    data class Sequence(val summary: MeshSeqSummary) : MeshSeqContent

    data object Unsupported : MeshSeqContent

    data object Damaged : MeshSeqContent
}

data class MeshSeqTokenMatch(
    val range: IntRange,
    val canonicalText: String,
    val rawPayload: ByteArray,
    val song: MeshSeqSong,
) {
    fun makeSummary(): MeshSeqSummary = MeshSeqV4Decoder.makeSummary(
        song = song,
        payloadByteCount = rawPayload.size,
        canonicalText = canonicalText,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MeshSeqTokenMatch) return false
        return range == other.range &&
            canonicalText == other.canonicalText &&
            rawPayload.contentEquals(other.rawPayload) &&
            song == other.song
    }

    override fun hashCode(): Int {
        var result = range.hashCode()
        result = 31 * result + canonicalText.hashCode()
        result = 31 * result + rawPayload.contentHashCode()
        result = 31 * result + song.hashCode()
        return result
    }
}

data class MeshSeqChatMessageParse(val matches: List<MeshSeqTokenMatch>, val proseText: String) {
    val isPureSequenceMessage: Boolean
        get() = proseText.isEmpty() && matches.isNotEmpty()

    fun makeParsedMessage(): ParsedMeshSeqMessage = ParsedMeshSeqMessage(
        proseText = proseText,
        contents = matches.map { MeshSeqContent.Sequence(it.makeSummary()) },
    )
}

@Immutable
data class ParsedMeshSeqMessage(val proseText: String, val contents: List<MeshSeqContent>) {
    val isPureSequenceMessage: Boolean
        get() = proseText.isEmpty() && contents.isNotEmpty()
}
