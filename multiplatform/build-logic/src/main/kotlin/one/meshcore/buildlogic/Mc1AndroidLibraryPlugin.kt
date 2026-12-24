package one.meshcore.buildlogic

import com.android.build.api.dsl.LibraryExtension
import dev.detekt.gradle.Detekt
import dev.detekt.gradle.extensions.DetektExtension
import org.gradle.api.JavaVersion
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile
import org.jlleitschuh.gradle.ktlint.tasks.KtLintCheckTask
import org.jlleitschuh.gradle.ktlint.tasks.KtLintFormatTask

class Mc1AndroidLibraryPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("com.android.library")
        pluginManager.apply("org.jlleitschuh.gradle.ktlint")
        pluginManager.apply("dev.detekt")

        val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")
        val compileSdkVersion = libs.findVersion("compileSdk").get().requiredVersion.toInt()
        val compileSdkMinorVersion = libs.findVersion("compileSdkMinor").get().requiredVersion.toInt()
        val minSdkVersion = libs.findVersion("minSdk").get().requiredVersion.toInt()
        dependencies.add("testImplementation", libs.findLibrary("jna-jvm").get())

        extensions.configure<LibraryExtension> {
            compileSdk {
                version = release(compileSdkVersion) {
                    minorApiLevel = compileSdkMinorVersion
                }
            }
            defaultConfig {
                minSdk = minSdkVersion
            }
            compileOptions {
                sourceCompatibility = JavaVersion.VERSION_17
                targetCompatibility = JavaVersion.VERSION_17
            }
            testOptions {
                unitTests {
                    isIncludeAndroidResources = true
                    isReturnDefaultValues = true
                }
            }
            lint {
                lintConfig = rootProject.file("config/lint/lint.xml")
            }
        }

        tasks.withType<KotlinJvmCompile>().configureEach {
            compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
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
            source.setFrom("src/main/kotlin", "src/test/kotlin")
        }
        tasks.withType<Detekt>().configureEach {
            exclude { it.file.absolutePath.contains("/build/generated/") }
        }

        val robolectricLimiter = registerRobolectricTestLimiter()

        val rootDir = rootProject.layout.projectDirectory
        val fixturesDir = rootDir.dir("../fixtures/backup")
        val repoFixturesDir = rootDir.dir("../fixtures")
        val mecpSuiteDir = rootDir.dir("../MC1Services/Tests/MC1ServicesTests/MECP")
        val androidResDir = rootDir.dir("core/resources/src/main/res")

        tasks.withType<Test>().configureEach {
            val usesRobolectric = configurations.findByName("testImplementation")
                ?.dependencies
                ?.any { it.group == "org.robolectric" } == true
            if (usesRobolectric) {
                configureMc1RobolectricTest(robolectricLimiter)
            } else {
                configureMc1TestTimeouts()
                maxHeapSize = "2g"
            }
            configureMc1FfiHostNativeLib(rootDir)
            jvmArgumentProviders.add(RelocatableDirArgProvider("mc1.fixturesDir", fixturesDir))
            jvmArgumentProviders.add(RelocatableDirArgProvider("mc1.repoFixturesDir", repoFixturesDir))
            jvmArgumentProviders.add(RelocatableDirArgProvider("mc1.mecpSuiteDir", mecpSuiteDir))
            jvmArgumentProviders.add(RelocatableDirArgProvider("mc1.androidResDir", androidResDir))
        }
    }
}
