plugins {
    id("mc1.jvm.library") apply false
    id("mc1.kmp.library") apply false
    id("mc1.android.library") apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinSerialization) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidLibrary) apply false
    alias(libs.plugins.androidTest) apply false
    alias(libs.plugins.androidKmpLibrary) apply false
    alias(libs.plugins.androidxBaselineprofile) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.metro) apply false
    alias(libs.plugins.roborazzi) apply false
}

private val extraLintModules = listOf(
    ":androidApp",
    ":baselineProfile",
    ":sharedDeviceTests",
)

val testAllAndroidHost = tasks.register("testAllAndroidHost") {
    group = "verification"
    description = "Runs Android host unit tests across all library modules that declare them."
}

val verifyLint = tasks.register("verifyLint") {
    group = "verification"
    description = "Runs Android resource lint, baselineProfile/androidTest compiles, ktlint, and detekt."
    dependsOn(
        ":baselineProfile:compilePlayNonMinifiedReleaseKotlin",
        ":baselineProfile:compileSideloadNonMinifiedReleaseKotlin",
        ":sharedDeviceTests:compileDebugAndroidTestKotlin",
        ":androidApp:compileSideloadDebugAndroidTestKotlin",
        ":androidApp:lintSideloadDebug",
        ":androidApp:lintPlayDebug",
        ":androidApp:compileSideloadDebugKotlin",
    )
    dependsOn(extraLintModules.map { "$it:ktlintCheck" })
    dependsOn(extraLintModules.map { "$it:detekt" })
}

val verifyHostTests = tasks.register("verifyHostTests") {
    group = "verification"
    description = "Runs all host unit tests, KMP desktop tests, Android library tests, and sideload app tests."
    dependsOn(testAllAndroidHost)
    dependsOn(":core:ui:verifyRoborazziDebug")
    dependsOn(":androidApp:testSideloadDebugUnitTest")
}

subprojects {
    pluginManager.withPlugin("mc1.jvm.library") {
        verifyLint.configure { dependsOn(tasks.named("ktlintCheck"), tasks.named("detekt")) }
        verifyHostTests.configure { dependsOn(tasks.named("test")) }
    }
    pluginManager.withPlugin("mc1.kmp.library") {
        verifyLint.configure { dependsOn(tasks.named("ktlintCheck"), tasks.named("detekt")) }
        verifyHostTests.configure { dependsOn(tasks.named("desktopTest")) }
    }
    pluginManager.withPlugin("mc1.android.library") {
        verifyLint.configure {
            dependsOn(tasks.named("lintDebug"), tasks.named("ktlintCheck"), tasks.named("detekt"))
        }
        if (layout.projectDirectory.dir("src/test").asFile.isDirectory) {
            testAllAndroidHost.configure { dependsOn(tasks.named("testDebugUnitTest")) }
        }
    }
    pluginManager.withPlugin("mc1.android.compose") {
        verifyLint.configure { dependsOn(tasks.named("compileDebugKotlin")) }
    }
}

tasks.register("verifyPlayDelta") {
    group = "verification"
    description = "Runs Play-flavor delta unit tests without duplicating shared sideload Robolectric suites."
    dependsOn(":androidApp:verifyPlayDelta")
}

tasks.register("verifyHost") {
    group = "verification"
    description = "Runs host tests, Compose stability, and lint/compile verification without duplicating full Play Robolectric runs."
    dependsOn("verifyLint", "verifyHostTests", "verifyComposeStability")
}

tasks.register<Exec>("verifyComposeStability") {
    group = "verification"
    description = "Checks generated Compose compiler stability reports against required-stable and unstable threshold."
    dependsOn(
        ":core:ui:compileDebugKotlin",
        ":feature:node-admin:compileDebugKotlin",
        ":feature:settings:compileDebugKotlin",
        ":feature:tools:compileDebugKotlin",
        ":feature:nodes:compileDebugKotlin",
        ":feature:map:compileDebugKotlin",
        ":feature:messaging:compileDebugKotlin",
        ":app-shell:compileDebugKotlin",
        ":androidApp:compileSideloadDebugKotlin",
    )
    workingDir = projectDir
    commandLine(
        "python3",
        "multiplatform-scripts/check-compose-reports.py",
        "--require-modules",
        "core/ui",
        "feature/node-admin",
        "feature/settings",
        "feature/tools",
        "feature/nodes",
        "feature/map",
        "feature/messaging",
        "app-shell",
        "androidApp",
        "--require-stable-file",
        "config/compose/required-stable.txt",
        "--max-unstable",
        "330",
    )
}

tasks.register("verifyRelease") {
    group = "verification"
    description = "Runs release lint, Play/sideload packaging, JNA R8 retention, and 16 KB ELF + ZIP alignment verification."
    dependsOn(
        ":androidApp:lintPlayRelease",
        ":androidApp:lintSideloadRelease",
        ":androidApp:bundlePlayRelease",
        ":androidApp:assemblePlayRelease",
        ":androidApp:verifyPlayReleaseApkAlignment",
        ":androidApp:verifyPlayReleaseBundleAlignment",
        ":androidApp:verifyPlayReleaseJnaR8Retention",
        ":androidApp:assembleSideloadRelease",
        ":androidApp:verifySideloadReleaseApkAlignment",
        ":androidApp:verifySideloadReleasePackaging",
        ":androidApp:verifySideloadReleaseJnaR8Retention",
    )
}
