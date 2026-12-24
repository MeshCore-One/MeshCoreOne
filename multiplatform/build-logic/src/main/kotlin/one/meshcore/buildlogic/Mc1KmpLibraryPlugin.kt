package one.meshcore.buildlogic

import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import dev.detekt.gradle.Detekt
import dev.detekt.gradle.extensions.DetektExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.plugins.ExtensionAware
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jlleitschuh.gradle.ktlint.tasks.KtLintCheckTask
import org.jlleitschuh.gradle.ktlint.tasks.KtLintFormatTask

class Mc1KmpLibraryPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("org.jetbrains.kotlin.multiplatform")
        pluginManager.apply("com.android.kotlin.multiplatform.library")
        pluginManager.apply("org.jlleitschuh.gradle.ktlint")
        pluginManager.apply("dev.detekt")

        val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")
        val compileSdkVersion = libs.findVersion("compileSdk").get().requiredVersion.toInt()
        val compileSdkMinorVersion = libs.findVersion("compileSdkMinor").get().requiredVersion.toInt()
        val minSdkVersion = libs.findVersion("minSdk").get().requiredVersion.toInt()

        extensions.configure<KotlinMultiplatformExtension> {
            compilerOptions {
                freeCompilerArgs.add("-Xexpect-actual-classes")
            }
            (this as ExtensionAware).extensions.configure<KotlinMultiplatformAndroidLibraryTarget>("android") {
                compileSdk {
                    version = release(compileSdkVersion) {
                        minorApiLevel = compileSdkMinorVersion
                    }
                }
                minSdk = minSdkVersion
                compilerOptions {
                    jvmTarget.set(JvmTarget.JVM_17)
                }
            }

            jvm("desktop") {
                compilerOptions {
                    jvmTarget.set(JvmTarget.JVM_17)
                }
            }
        }

        tasks.withType<KtLintCheckTask>().configureEach {
            exclude { it.file.absolutePath.contains("/build/generated/") }
        }
        tasks.withType<KtLintFormatTask>().configureEach {
            exclude { it.file.absolutePath.contains("/build/generated/") }
        }

        extensions.configure<DetektExtension> {
            buildUponDefaultConfig.set(true)
            config.setFrom(rootProject.file("config/detekt/detekt.yml"))
            parallel.set(true)
            source.setFrom(
                "src/commonMain/kotlin",
                "src/androidMain/kotlin",
                "src/desktopMain/kotlin",
                "src/commonTest/kotlin",
                "src/desktopTest/kotlin",
                "src/androidHostTest/kotlin",
            )
        }
        tasks.withType<Detekt>().configureEach {
            exclude { it.file.absolutePath.contains("/build/generated/") }
        }

        tasks.withType<Test>().configureEach {
            configureMc1TestTimeouts()
            maxHeapSize = "2g"
            forkEvery = 0L
            systemProperty("java.awt.headless", "true")
        }
    }
}
