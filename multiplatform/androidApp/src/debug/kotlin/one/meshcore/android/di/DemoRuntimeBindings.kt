package one.meshcore.android.di

import one.meshcore.chat.InlineImageDimensionsStore
import one.meshcore.chat.linkpreview.LinkPreviewCache
import one.meshcore.di.SimulatorSessionSpec
import one.meshcore.model.Uuid
import one.meshcore.simulator.DemoInlineImageSeeder
import one.meshcore.simulator.MockDataProvider
import one.meshcore.simulator.SimulatorMeshLink

internal object DemoRuntimeBindings {
    fun isSimulatorHandle(handle: String): Boolean = handle == MockDataProvider.SIMULATOR_HANDLE

    fun isSimulatorDeviceId(id: Uuid): Boolean = MockDataProvider.isSimulatorDeviceId(id)

    fun createSimulatorSession(nowEpochSeconds: Double): SimulatorSessionSpec? = SimulatorSessionSpec(
        handle = MockDataProvider.SIMULATOR_HANDLE,
        deviceName = MockDataProvider.SIMULATOR_DEVICE_NAME,
        device = MockDataProvider.simulatorDevice(nowEpochSeconds),
        link = SimulatorMeshLink(),
    )

    suspend fun seedDemoInlineImages(
        linkPreviewCache: Lazy<LinkPreviewCache>,
        inlineImageDimensions: InlineImageDimensionsStore,
    ) {
        DemoInlineImageSeeder.seed(linkPreviewCache.value, inlineImageDimensions)
    }
}
