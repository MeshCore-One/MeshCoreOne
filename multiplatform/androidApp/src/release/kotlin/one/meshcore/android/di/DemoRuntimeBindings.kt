package one.meshcore.android.di

import one.meshcore.chat.InlineImageDimensionsStore
import one.meshcore.chat.linkpreview.LinkPreviewCache
import one.meshcore.di.SimulatorSessionSpec
import one.meshcore.model.Uuid

@Suppress("UnusedParameter", "FunctionOnlyReturningConstant")
internal object DemoRuntimeBindings {
    fun isSimulatorHandle(handle: String): Boolean = false

    fun isSimulatorDeviceId(id: Uuid): Boolean = false

    fun createSimulatorSession(nowEpochSeconds: Double): SimulatorSessionSpec? = null

    suspend fun seedDemoInlineImages(
        linkPreviewCache: Lazy<LinkPreviewCache>,
        inlineImageDimensions: InlineImageDimensionsStore,
    ) = Unit
}
