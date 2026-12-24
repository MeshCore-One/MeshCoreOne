package one.meshcore.buildlogic

import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.ManagedDevices
import com.android.build.api.dsl.ManagedVirtualDevice
import com.android.build.api.dsl.TestExtension
import org.gradle.api.Plugin
import org.gradle.api.Project

class Mc1ManagedDevicePlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        pluginManager.withPlugin("com.android.application") {
            extensions.configure(ApplicationExtension::class.java) {
                testOptions.managedDevices.configurePixel6Api35()
            }
        }
        pluginManager.withPlugin("com.android.test") {
            extensions.configure(TestExtension::class.java) {
                testOptions.managedDevices.configurePixel6Api35()
            }
        }
    }

    private fun ManagedDevices.configurePixel6Api35() {
        allDevices.maybeCreate("pixel6Api35", ManagedVirtualDevice::class.java).apply {
            device = "Pixel 6"
            apiLevel = PIXEL_6_API_LEVEL
            systemImageSource = "aosp-atd"
        }
    }

    private companion object {
        const val PIXEL_6_API_LEVEL = 35
    }
}
