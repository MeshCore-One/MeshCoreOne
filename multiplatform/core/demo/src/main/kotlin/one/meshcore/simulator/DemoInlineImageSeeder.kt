package one.meshcore.simulator

import one.meshcore.chat.CachedDecodedImage
import one.meshcore.chat.ImageDimensionReader
import one.meshcore.chat.ImageURLClassifier
import one.meshcore.chat.InlineImageDimensionsStore
import one.meshcore.chat.linkpreview.LinkPreviewCache
import one.meshcore.transport.MeshLink
import one.meshcore.transport.MeshLinkListener

object DemoInlineImageSeeder {
    suspend fun seed(cache: LinkPreviewCache, dimensions: InlineImageDimensionsStore? = null) {
        val url = ImageURLClassifier.directImageURL(MockDataProvider.INLINE_IMAGE_URL)
        val bytes = MockDataProvider.demoImageData
        cache.inlineMedia.storeDecodedInline(CachedDecodedImage(bytes = bytes, isGIF = false), url)
        val size = ImageDimensionReader.read(bytes) ?: return
        dimensions?.save(url, size.width, size.height)
    }
}

class SimulatorMeshLink : MeshLink {
    private var connected = false

    override val isConnected: Boolean
        get() = connected

    override fun setListener(listener: MeshLinkListener?) = Unit

    override suspend fun connect() {
        connected = true
    }

    override suspend fun writeFrame(bytes: ByteArray): Boolean = true

    override suspend fun disconnect() {
        connected = false
    }
}
