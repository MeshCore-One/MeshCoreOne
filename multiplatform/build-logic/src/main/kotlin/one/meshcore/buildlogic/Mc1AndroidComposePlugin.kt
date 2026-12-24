package one.meshcore.buildlogic

import com.android.build.api.dsl.LibraryExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.compose.compiler.gradle.ComposeCompilerGradlePluginExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

class Mc1AndroidComposePlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("org.jetbrains.kotlin.plugin.compose")

        extensions.configure<LibraryExtension> {
            buildFeatures {
                compose = true
            }
        }

        val enableComposeReports = providers.gradleProperty("mc1.composeReports").orNull == "true"
        val composeReportsDir = layout.buildDirectory.dir("compose_compiler")
        extensions.configure<ComposeCompilerGradlePluginExtension> {
            stabilityConfigurationFiles.add(
                rootProject.layout.projectDirectory.file("config/compose/stability.conf"),
            )
        }
        tasks.withType<KotlinCompile>().configureEach {
            inputs.property("mc1ComposeReports", enableComposeReports)
            if (enableComposeReports && name == "compileDebugKotlin") {
                incremental = false
                outputs.dir(composeReportsDir)
                outputs.doNotCacheIf("Compose stability reports require non-cached full compilation") { true }
                val reportArgs = composeReportsDir.map { dir ->
                    val path = dir.asFile.absolutePath
                    listOf(
                        "-P",
                        "plugin:androidx.compose.compiler.plugins.kotlin:reportsDestination=$path",
                        "-P",
                        "plugin:androidx.compose.compiler.plugins.kotlin:metricsDestination=$path",
                    )
                }
                compilerOptions.freeCompilerArgs.addAll(reportArgs)
            }
        }
        if (enableComposeReports) {
            afterEvaluate {
                tasks.named("compileDebugKotlin", KotlinCompile::class.java) {
                    incremental = false
                    doFirst {
                        check(!incremental) { "Compose report task $path requires incremental = false" }
                    }
                }
            }
        }
    }
}
