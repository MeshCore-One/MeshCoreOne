package one.meshcore.chat.translation

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.isActive
import java.util.Collections
import kotlin.coroutines.coroutineContext

@SingleIn(AppScope::class)
class MessageLanguageCache(
    private val recognizer: LanguageHypothesisRecognizer? = null,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    @Inject
    constructor(recognizer: LanguageHypothesisRecognizer) : this(recognizer, DEFAULT_MAX_ENTRIES)
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private val lock = Any()
    private val entries: MutableMap<String, DetectedLanguage> = Collections.synchronizedMap(
        object : LinkedHashMap<String, DetectedLanguage>(maxEntries + 1, LRU_LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DetectedLanguage>?): Boolean =
                size > maxEntries
        },
    )
    private val inFlight = HashMap<String, CompletableDeferred<DetectedLanguage>>()

    val supportsSystemTranslation: Boolean
        get() = recognizer?.supportsSystemTranslation == true

    fun cached(text: String): DetectedLanguage? {
        if (!supportsSystemTranslation) return DetectedLanguage.Undetermined
        val sample = MessageLanguageDetector.eligibleDetectionSample(text)
            ?: return DetectedLanguage.Undetermined
        return synchronized(lock) { entries[sample] }
    }

    suspend fun detect(text: String): DetectedLanguage {
        if (!supportsSystemTranslation) return DetectedLanguage.Undetermined
        val sample = MessageLanguageDetector.eligibleDetectionSample(text)
            ?: return DetectedLanguage.Undetermined
        while (true) {
            val existingOrCreated = synchronized(lock) {
                entries[sample]?.let { return it }
                val existing = inFlight[sample]
                if (existing != null) {
                    false to existing
                } else {
                    val created = CompletableDeferred<DetectedLanguage>()
                    inFlight[sample] = created
                    true to created
                }
            }
            val isOwner = existingOrCreated.first
            val deferred = existingOrCreated.second
            if (isOwner) {
                try {
                    val detected = try {
                        val hypothesis = recognizer?.detectLanguage(sample)
                        MessageLanguageDetector.dominantLanguage(text, hypothesis)
                    } catch (cancellation: CancellationException) {
                        deferred.cancel(cancellation)
                        throw cancellation
                    }
                    synchronized(lock) {
                        entries[sample] = detected
                    }
                    deferred.complete(detected)
                    return detected
                } finally {
                    synchronized(lock) {
                        if (inFlight[sample] === deferred) {
                            inFlight.remove(sample)
                        }
                    }
                }
            } else {
                try {
                    return deferred.await()
                } catch (cancellation: CancellationException) {
                    if (!coroutineContext.isActive) throw cancellation
                }
            }
        }
    }

    fun resolvedOffer(detected: DetectedLanguage?, preferredLanguageCode: String): MessageTranslationPhase? {
        if (!supportsSystemTranslation) return null
        return MessageTranslationChrome.resolved(
            detected = detected,
            preferredLanguageCode = preferredLanguageCode,
        )?.phase
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 512
        private const val LRU_LOAD_FACTOR = 0.75f
    }
}
