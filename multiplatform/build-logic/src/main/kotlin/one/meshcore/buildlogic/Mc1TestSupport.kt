package one.meshcore.buildlogic

import org.gradle.api.Project
import org.gradle.api.file.Directory
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.Test
import org.gradle.process.CommandLineArgumentProvider
import java.time.Duration

internal const val ROBOLECTRIC_MAX_PARALLEL_USAGES = 2
internal const val ROBOLECTRIC_FORK_EVERY_TESTS = 60L
internal const val MC1_TEST_TIMEOUT_MINUTES = 3L
internal const val MC1_COROUTINE_TEST_DEFAULT_TIMEOUT = "30s"
internal const val MC1_JUNIT_JUPITER_DEFAULT_TIMEOUT = "45s"

fun Project.registerRobolectricTestLimiter(): Provider<RobolectricTestLimiter> =
    gradle.sharedServices.registerIfAbsent(
        "mc1RobolectricTestLimiter",
        RobolectricTestLimiter::class.java,
    ) {
        maxParallelUsages.set(ROBOLECTRIC_MAX_PARALLEL_USAGES)
    }

fun Test.configureMc1FfiHostNativeLib(rootDir: Directory) {
    val hostNativeLibDir = rootDir.dir("../target/release").asFile
    val hostLib = hostNativeLibDir.resolve(System.mapLibraryName("mc1_ffi"))
    inputs.file(hostLib)
        .withPropertyName("mc1FfiHostLib")
        .withPathSensitivity(PathSensitivity.NAME_ONLY)
    systemProperty("jna.library.path", hostNativeLibDir.absolutePath)
}

fun Test.configureMc1TestTimeouts() {
    timeout.set(Duration.ofMinutes(MC1_TEST_TIMEOUT_MINUTES))
    systemProperty("kotlinx.coroutines.test.default_timeout", MC1_COROUTINE_TEST_DEFAULT_TIMEOUT)
    systemProperty("junit.jupiter.execution.timeout.default", MC1_JUNIT_JUPITER_DEFAULT_TIMEOUT)
    systemProperty("junit.jupiter.execution.timeout.lifecycle.method.default", MC1_JUNIT_JUPITER_DEFAULT_TIMEOUT)
}

fun Test.configureMc1RobolectricTest(limiter: Provider<RobolectricTestLimiter>) {
    configureMc1TestTimeouts()
    maxHeapSize = "2g"
    forkEvery = ROBOLECTRIC_FORK_EVERY_TESTS
    jvmArgs("--add-opens=java.base/jdk.internal.access=ALL-UNNAMED")
    // Keep UniFFI handle maps, custom types, and JNA native dispatch in the parent classloader across Robolectric sandboxes.
    systemProperty(
        "org.robolectric.packagesToNotAcquire",
        "uniffi.mc1_ffi,uniffi.mc1_codecs,uniffi.mc1_store,uniffi.mc1_app,uniffi.meshcore,one.meshcore.rustffi,com.sun.jna",
    )
    jvmArgumentProviders.add(
        OptionalSystemPropertyArgProvider(
            propertyName = "robolectric.dependency.repo.url",
            propertyValue = project.providers.gradleProperty("mc1.robolectricRepoUrl"),
        ),
    )
    usesService(limiter)
}

private class OptionalSystemPropertyArgProvider(
    @get:Internal val propertyName: String,
    @get:Internal val propertyValue: Provider<String>,
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> =
        propertyValue.orNull?.takeIf { it.isNotBlank() }?.let { listOf("-D$propertyName=$it") } ?: emptyList()
}
