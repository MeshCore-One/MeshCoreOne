package one.meshcore.chat

import android.graphics.Bitmap
import android.graphics.Color
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.asImage
import coil3.decode.DataSource
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.fetch.SourceFetchResult
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import kotlinx.coroutines.test.runTest
import one.meshcore.chat.ui.previewImageMemoryCacheKey
import one.meshcore.contact.ui.avatarMemoryCacheKey
import one.meshcore.model.Uuid
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertIs

@OptIn(ExperimentalCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CoilMemoryCacheKeyAndroidHostTest {
    @Test
    fun distinctByteArraysWithSameMemoryCacheKeyHitMemoryCacheWithoutRedecoding() = runTest {
        val context = RuntimeEnvironment.getApplication()
        var decodeCount = 0
        val loader = ImageLoader.Builder(context)
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(4L * 1024L * 1024L)
                    .build()
            }
            .components {
                add(
                    Decoder.Factory { _: SourceFetchResult, _, _ ->
                        Decoder {
                            decodeCount += 1
                            DecodeResult(
                                image = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).asImage(),
                                isSampled = false,
                            )
                        }
                    },
                )
            }
            .build()

        val firstBytes = solidPngBytes()
        val secondBytes = firstBytes.copyOf()
        val ref = ImageReference(
            cacheKey = Uuid.normalized("00000000-0000-0000-0000-000000000042"),
            role = ImageReference.Role.INLINE,
        )
        val cacheKey = previewImageMemoryCacheKey(ref)
        assertEquals(avatarMemoryCacheKey(firstBytes), avatarMemoryCacheKey(secondBytes))

        val first = loader.execute(
            ImageRequest.Builder(context)
                .data(firstBytes)
                .memoryCacheKey(cacheKey)
                .build(),
        )
        assertIs<SuccessResult>(first)

        val second = loader.execute(
            ImageRequest.Builder(context)
                .data(secondBytes)
                .memoryCacheKey(cacheKey)
                .build(),
        )
        val success = assertIs<SuccessResult>(second)
        assertEquals(DataSource.MEMORY_CACHE, success.dataSource)
        assertEquals(1, decodeCount)
    }

    private fun solidPngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(Color.BLUE)
            ByteArrayOutputStream().use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
                stream.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}
