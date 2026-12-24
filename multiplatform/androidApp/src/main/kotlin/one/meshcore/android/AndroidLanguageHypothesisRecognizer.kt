package one.meshcore.android

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import androidx.annotation.ChecksSdkIntAtLeast
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import one.meshcore.chat.translation.LanguageHypothesisRecognizer
import one.meshcore.di.DefaultDispatcher

@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
class AndroidLanguageHypothesisRecognizer internal constructor(
    private val appContext: Context,
    @param:DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val classifierOverride: (suspend (String) -> Pair<String, Double>?)? = null,
    supportsOverride: Boolean? = null,
) : LanguageHypothesisRecognizer {

    @Inject
    constructor(
        appContext: Context,
        @DefaultDispatcher defaultDispatcher: CoroutineDispatcher,
    ) : this(
        appContext = appContext,
        defaultDispatcher = defaultDispatcher,
        classifierOverride = null,
        supportsOverride = null,
    )

    private val detectionPermits = Semaphore(MAX_CONCURRENT_DETECTIONS)

    private val cachedSupportsSystemTranslation: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        supportsOverride ?: hasProcessTextHandler(appContext)
    }

    override val supportsSystemTranslation: Boolean
        get() = isSupportedSdk() && cachedSupportsSystemTranslation

    override suspend fun detectLanguage(sample: String): Pair<String, Double>? {
        if (!isSupportedSdk() || !cachedSupportsSystemTranslation) return null
        return detectionPermits.withPermit {
            withContext(defaultDispatcher) {
                try {
                    classifierOverride?.invoke(sample) ?: classifyWithPlatform(sample)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    private fun classifyWithPlatform(sample: String): Pair<String, Double>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val manager = appContext.getSystemService(TextClassificationManager::class.java) ?: return null
        val request = TextLanguage.Request.Builder(sample).build()
        val result = manager.textClassifier.detectLanguage(request)
        if (result.localeHypothesisCount <= 0) return null
        val topLocale = result.getLocale(0)
        val topScore = result.getConfidenceScore(topLocale)
        return topLocale.toLanguageTag() to topScore.toDouble()
    }

    companion object {
        private const val MAX_CONCURRENT_DETECTIONS = 2

        @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.Q)
        private fun isSupportedSdk(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        internal fun hasProcessTextHandler(context: Context): Boolean {
            val intent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
                type = "text/plain"
            }
            return try {
                val pm = context.packageManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0)).isNotEmpty()
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(intent, 0).isNotEmpty()
                }
            } catch (_: Exception) {
                false
            }
        }
    }
}
