package one.meshcore.chat.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.chat.reactions.EmojiCatalog
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

@OptIn(ExperimentalCoroutinesApi::class)
class EmojiCatalogRepositoryTest {
    @Test
    fun loadStreamsOnceAndCachesDecodedCatalogAcrossCalls() = runTest {
        val openCount = AtomicInteger(0)
        val payload = """
            {
              "people": [
                {"unicode": "😀", "label": "grinning face", "shortcodes": ["grinning"], "tags": ["smile"]}
              ],
              "flags": [
                {"unicode": "🏁", "label": "chequered flag", "shortcodes": ["checkered_flag"]}
              ]
            }
        """.trimIndent().encodeToByteArray()

        val repository = EmojiCatalogRepository(
            openStream = {
                openCount.incrementAndGet()
                ByteArrayInputStream(payload)
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        val first: EmojiCatalog = repository.load()
        val second: EmojiCatalog = repository.load()

        assertEquals(1, openCount.get())
        assertSame(first, second)
        assertEquals(listOf("😀", "🏁"), first.allUnicodes())
    }
}
