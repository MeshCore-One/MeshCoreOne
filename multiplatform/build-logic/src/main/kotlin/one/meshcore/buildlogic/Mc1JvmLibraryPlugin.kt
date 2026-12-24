package one.meshcore.buildlogic

import dev.detekt.gradle.Detekt
import dev.detekt.gradle.extensions.DetektExtension
import org.gradle.api.JavaVersion
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jlleitschuh.gradle.ktlint.tasks.KtLintCheckTask
import org.jlleitschuh.gradle.ktlint.tasks.KtLintFormatTask

class Mc1JvmLibraryPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("org.jetbrains.kotlin.jvm")
        pluginManager.apply("org.jlleitschuh.gradle.ktlint")
        pluginManager.apply("dev.detekt")

        extensions.configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }

        extensions.configure<KotlinJvmProjectExtension> {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_17)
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
            source.setFrom("src/main/kotlin", "src/test/kotlin")
        }
        tasks.withType<Detekt>().configureEach {
            exclude { it.file.absolutePath.contains("/build/generated/") }
        }

        val rootDir = rootProject.layout.projectDirectory
        val fixturesDir = rootDir.dir("../fixtures/backup")
        val repoFixturesDir = rootDir.dir("../fixtures")
        val mecpSuiteDir = rootDir.dir("../MC1Services/Tests/MC1ServicesTests/MECP")

        tasks.withType<Test>().configureEach {
            configureMc1TestTimeouts()
            maxHeapSize = "2g"
            forkEvery = 0L
            systemProperty("java.awt.headless", "true")
            jvmArgumentProviders.add(RelocatableDirArgProvider("mc1.fixturesDir", fixturesDir))
            jvmArgumentProviders.add(RelocatableDirArgProvider("mc1.repoFixturesDir", repoFixturesDir))
            jvmArgumentProviders.add(RelocatableDirArgProvider("mc1.mecpSuiteDir", mecpSuiteDir))
        }
    }
}
