package one.meshcore.chat.ui

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import one.meshcore.chat.reactions.EmojiCatalog
import one.meshcore.core.resources.R
import one.meshcore.di.IoDispatcher
import java.io.InputStream

@SingleIn(AppScope::class)
class EmojiCatalogRepository internal constructor(
    private val openStream: () -> InputStream,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    @Inject
    constructor(
        appContext: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        openStream = { appContext.resources.openRawResource(R.raw.emojibase) },
        ioDispatcher = ioDispatcher,
    )

    private val loadMutex = Mutex()

    @Volatile
    private var cached: EmojiCatalog? = null

    suspend fun load(): EmojiCatalog {
        cached?.let { return it }
        return loadMutex.withLock {
            cached?.let { return@withLock it }
            withContext(ioDispatcher) {
                openStream().use(EmojiCatalog::parse)
            }.also { cached = it }
        }
    }
}
