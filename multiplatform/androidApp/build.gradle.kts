import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.BuiltArtifactsLoader
import one.meshcore.buildlogic.VerifyArchiveSoAlignmentTask
import one.meshcore.buildlogic.VerifyJnaR8RetentionTask
import one.meshcore.buildlogic.VerifySideloadReproducibilityTask
import one.meshcore.buildlogic.configureMc1FfiHostNativeLib
import one.meshcore.buildlogic.configureMc1RobolectricTest
import one.meshcore.buildlogic.registerRobolectricTestLimiter
import org.gradle.api.Action
import org.gradle.api.Task
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.io.File
import java.util.Properties
val shippedAbis = (
    providers.environmentVariable("MESH_CORE_ONE_ABIS").orNull?.takeIf { it.isNotBlank() }
        ?: "arm64-v8a"
    ).split(",").map { it.trim() }.filter { it.isNotEmpty() }

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("dev.zacsweers.metro")
    id("androidx.baselineprofile")
    id("org.jlleitschuh.gradle.ktlint")
    id("dev.detekt")
    id("mc1.android.managed-device")
}

val robolectricLimiter = registerRobolectricTestLimiter()

val keystoreEnvFileText = providers.environmentVariable("ANDROID_KEYSTORE_PROPERTIES_FILE").orNull
    ?.takeIf { it.isNotBlank() }
    ?.let { path -> providers.fileContents(layout.file(providers.provider { File(path) })).asText.orNull }
val keystoreLocalFileText = providers.fileContents(
    rootProject.layout.projectDirectory.file("keystore.properties"),
).asText.orNull
val keystoreUserConfigText = providers.systemProperty("user.home").orNull
    ?.takeIf { it.isNotBlank() }
    ?.let { home ->
        providers.fileContents(
            layout.file(providers.provider { File(home, ".config/meshcore-one/keystore.properties") }),
        ).asText.orNull
    }
val keystoreText = keystoreEnvFileText ?: keystoreLocalFileText ?: keystoreUserConfigText
val keystoreProps = Properties().apply {
    if (!keystoreText.isNullOrEmpty()) {
        load(keystoreText.reader())
    }
}
fun ksProp(name: String): String? = providers.environmentVariable("ANDROID_KEYSTORE_" + name.uppercase()).orNull
    ?: keystoreProps.getProperty(name)

val appVersionName = "1.9.0"
fun resolveVersionCode(versionName: String): Int {
    val override = providers.gradleProperty("versionCode").orNull?.trim()
        ?: providers.environmentVariable("ANDROID_VERSION_CODE").orNull?.trim()
    val resolved = if (!override.isNullOrEmpty()) {
        override.toIntOrNull() ?: error("Invalid versionCode override: '$override'")
    } else {
        val parts = versionName.split(".")
        require(parts.size == 3) { "Expected major.minor.patch versionName, got '$versionName'" }
        val major = parts[0].toInt()
        val minor = parts[1].toInt()
        val patch = parts[2].toInt()
        require(major >= 0 && minor in 0..99 && patch in 0..99) {
            "Cannot derive monotonic versionCode from '$versionName'"
        }
        major * 1_000_000 + minor * 10_000 + patch * 100
    }
    require(resolved > 1) { "Release versionCode must be monotonic (> 1), got $resolved" }
    return resolved
}
val resolvedVersionCode = resolveVersionCode(appVersionName)

android {
    namespace = "one.meshcore.android"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }

    signingConfigs {
        val storeFile = ksProp("storeFile")
        if (!storeFile.isNullOrBlank()) {
            val storePasswordValue = requireNotNull(ksProp("storePassword")?.takeIf { it.isNotBlank() }) {
                "ANDROID_KEYSTORE_STOREPASSWORD / storePassword is required when storeFile is set"
            }
            val keyAliasValue = requireNotNull(ksProp("keyAlias")?.takeIf { it.isNotBlank() }) {
                "ANDROID_KEYSTORE_KEYALIAS / keyAlias is required when storeFile is set"
            }
            val keyPasswordValue = requireNotNull(ksProp("keyPassword")?.takeIf { it.isNotBlank() }) {
                "ANDROID_KEYSTORE_KEYPASSWORD / keyPassword is required when storeFile is set"
            }
            create("release") {
                val rawFile = File(storeFile)
                this.storeFile = if (rawFile.isAbsolute) {
                    rawFile
                } else {
                    val candidate = rootProject.layout.projectDirectory.file(storeFile)
                    val existsAtRoot = providers.of(FileExistsValueSource::class.java) {
                        parameters.targetFile.set(candidate)
                    }.get()
                    if (existsAtRoot) candidate.asFile else project.file(storeFile)
                }
                storePassword = storePasswordValue
                keyAlias = keyAliasValue
                keyPassword = keyPasswordValue
            }
        }
    }

    defaultConfig {
        applicationId = "one.meshcore.app"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = resolvedVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("sideload") {
            dimension = "distribution"
            ndk { abiFilters += shippedAbis }
        }
        create("play") {
            dimension = "distribution"
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
    }

    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".debug"
        }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            ndk {
                debugSymbolLevel = "FULL"
            }
            vcsInfo {
                include = false
            }
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = true
    }

    bundle {
        language {
            // Preserve all 12 app locales in AAB installs for AppCompatDelegate per-app language switching.
            enableSplit = false
        }
    }

    packaging {
        resources {
            excludes += listOf(
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/DEPENDENCIES",
                "META-INF/INDEX.LIST",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        getByName("main") {
            jniLibs.directories.add(
                rootProject.layout.projectDirectory.dir("../target/android/jniLibs").asFile.absolutePath,
            )
        }
    }

    buildFeatures {
        compose = true
    }

    lint {
        lintConfig = rootProject.file("config/lint/lint.xml")
        // API 37 is the preview compile surface required by Compose 1.13; API 36 is the current Play target.
        disable += "OldTargetApi"
        disable += "ChromeOsAbiSupport"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        val rootDir = rootProject.layout.projectDirectory
        unitTests.all {
            it.configureMc1RobolectricTest(robolectricLimiter)
            it.configureMc1FfiHostNativeLib(rootDir)
        }
    }
}

abstract class FileExistsValueSource : ValueSource<Boolean, FileExistsValueSource.Parameters> {
    interface Parameters : ValueSourceParameters {
        val targetFile: RegularFileProperty
    }

    override fun obtain(): Boolean = parameters.targetFile.get().asFile.exists()
}

abstract class ExportSideloadApk : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apkDirectory: DirectoryProperty

    @get:OutputFile
    abstract val outputApk: RegularFileProperty

    @get:Internal
    abstract val builtArtifactsLoader: Property<BuiltArtifactsLoader>

    @TaskAction
    fun export() {
        val artifacts = checkNotNull(builtArtifactsLoader.get().load(apkDirectory.get())) {
            "Cannot load release APK metadata"
        }
        check(artifacts.elements.size == 1) { "Expected a single release APK" }
        val destination = outputApk.get().asFile
        destination.parentFile.mkdirs()
        File(artifacts.elements.single().outputFile).copyTo(destination, overwrite = true)
    }
}

abstract class GenerateShortcutsXml : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val templateFile: RegularFileProperty

    @get:Input
    abstract val applicationId: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val target = File(outputDir.get().asFile, "xml/shortcuts.xml")
        target.parentFile.mkdirs()
        val rendered = templateFile.get().asFile.readText(Charsets.UTF_8)
            .replace("@APPLICATION_ID@", applicationId.get())
        target.writeText(rendered, Charsets.UTF_8)
    }
}

private val pinnedNdkVersion = libs.versions.ndk.get()

val abiReleaseTag = shippedAbis.joinToString("-")
androidComponents {
    onVariants { variant ->
        val isSideload = variant.flavorName?.contains("sideload") == true
        variant.packaging.dex.useLegacyPackaging.set(isSideload)
        val capName = variant.name.replaceFirstChar { it.uppercase() }
        val genShortcuts = tasks.register<GenerateShortcutsXml>("generate${capName}ShortcutsXml") {
            templateFile.set(layout.projectDirectory.file("src/main/shortcuts/shortcuts.xml"))
            applicationId.set(variant.applicationId)
        }
        variant.sources.res?.addGeneratedSourceDirectory(genShortcuts, GenerateShortcutsXml::outputDir)
    }
    onVariants(selector().withBuildType("release").withFlavor("distribution" to "sideload")) { variant ->
        val exportTask = tasks.register<ExportSideloadApk>("exportReleaseApk") {
            outputApk.set(
                layout.buildDirectory.file("outputs/sideload/androidApp-${variant.name}-$abiReleaseTag.apk"),
            )
            builtArtifactsLoader.set(variant.artifacts.getBuiltArtifactsLoader())
        }
        variant.artifacts.use(exportTask).wiredWith(ExportSideloadApk::apkDirectory).toListenTo(SingleArtifact.APK)
        tasks.register<VerifySideloadReproducibilityTask>("verifySideloadReleasePackaging") {
            group = "verification"
            description =
                "Verifies sideload release APK omits dependenciesInfo, vcsInfo, and GMS/Play/Firebase DEX classes."
            apkDirectory.set(variant.artifacts.get(SingleArtifact.APK))
            builtArtifactsLoader.set(variant.artifacts.getBuiltArtifactsLoader())
        }
    }
    onVariants(selector().withBuildType("release")) { variant ->
        val capName = variant.name.replaceFirstChar { it.uppercase() }
        val resolvedNdkVersion = pinnedNdkVersion
        val expectedAbis = if (variant.flavorName?.contains("play") == true) {
            setOf("arm64-v8a", "x86_64")
        } else {
            shippedAbis.toSet()
        }
        val sdkDirectoryProvider = androidComponents.sdkComponents.sdkDirectory
        val ndkHomeProvider = providers.environmentVariable("ANDROID_NDK_HOME").orElse("")
        tasks.register<VerifyArchiveSoAlignmentTask>("verify${capName}ApkAlignment") {
            group = "verification"
            description = "Checks 16 KB ELF + ZIP alignment and ABI allowlist across all .so files in ${variant.name}."
            apkDirectory.set(variant.artifacts.get(SingleArtifact.APK))
            soPrefix.set("lib/")
            allowedAbis.set(expectedAbis)
            requireStored.set(true)
            sdkDirectory.set(sdkDirectoryProvider)
            ndkHome.set(ndkHomeProvider)
            ndkVersion.set(resolvedNdkVersion)
            builtArtifactsLoader.set(variant.artifacts.getBuiltArtifactsLoader())
        }
        tasks.register<VerifyJnaR8RetentionTask>("verify${capName}JnaR8Retention") {
            group = "verification"
            description =
                "Verifies R8 preserved @Structure.FieldOrder, fields, constructors, and Callback methods in ${variant.name}."
            apkDirectory.set(variant.artifacts.get(SingleArtifact.APK))
            builtArtifactsLoader.set(variant.artifacts.getBuiltArtifactsLoader())
        }
        if (variant.flavorName?.contains("play") == true) {
            tasks.register<VerifyArchiveSoAlignmentTask>("verify${capName}BundleAlignment") {
                group = "verification"
                description =
                    "Checks 16 KB ELF alignment and ABI allowlist across all .so files in ${variant.name} AAB."
                bundleFile.set(variant.artifacts.get(SingleArtifact.BUNDLE))
                soPrefix.set("base/lib/")
                allowedAbis.set(expectedAbis)
                requireStored.set(false)
                sdkDirectory.set(sdkDirectoryProvider)
                ndkHome.set(ndkHomeProvider)
                ndkVersion.set(resolvedNdkVersion)
                builtArtifactsLoader.set(variant.artifacts.getBuiltArtifactsLoader())
            }
        }
    }
}

private class ReleaseSigningGuardAction(
    private val hasReleaseSigningConfig: Boolean,
    private val allowUnsignedReleaseBuild: Boolean,
) : Action<Task> {
    override fun execute(task: Task) {
        check(hasReleaseSigningConfig || allowUnsignedReleaseBuild) {
            "Release signing config missing; configure keystore.properties / ANDROID_KEYSTORE_* or pass " +
                "-Pmc1.allowUnsignedRelease=true for verification builds."
        }
    }
}

tasks.configureEach {
    if (
        (name.startsWith("package") || name.startsWith("sign") || name.startsWith("bundle")) &&
        name.contains("Release") &&
        !name.endsWith("UnitTest") &&
        !name.endsWith("AndroidTest")
    ) {
        val hasSigning = android.signingConfigs.findByName("release") != null
        val allowUnsigned = providers.gradleProperty("mc1.allowUnsignedRelease").orNull == "true"
        doFirst(ReleaseSigningGuardAction(hasSigning, allowUnsigned))
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

val enableComposeReports = providers.gradleProperty("mc1.composeReports").orNull == "true"
val androidAppComposeReportsDir = layout.buildDirectory.dir("compose_compiler")

composeCompiler {
    stabilityConfigurationFiles.add(
        rootProject.layout.projectDirectory.file("config/compose/stability.conf"),
    )
}

tasks.withType<KotlinCompile>().configureEach {
    inputs.property("mc1ComposeReports", enableComposeReports)
    if (enableComposeReports && name == "compileSideloadDebugKotlin") {
        incremental = false
        outputs.dir(androidAppComposeReportsDir)
        outputs.doNotCacheIf("Compose stability reports require non-cached full compilation") { true }
        val reportArgs = androidAppComposeReportsDir.map { dir ->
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
        tasks.named("compileSideloadDebugKotlin", KotlinCompile::class.java) {
            incremental = false
            doFirst {
                check(!incremental) { "Compose report task $path requires incremental = false" }
            }
        }
    }
}

baselineProfile {
    saveInSrc = true
    mergeIntoMain = false
    automaticGenerationDuringBuild = false
    dexLayoutOptimization = true
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:mcoimg"))
    implementation(project(":core:meshseq"))
    implementation(project(":core:resources"))
    implementation(project(":core:services"))
    debugImplementation(project(":core:demo"))
    implementation(project(":core:rust-ffi"))
    implementation(project(":core:ui"))
    implementation(project(":feature:node-admin"))
    implementation(project(":feature:messaging"))
    implementation(project(":feature:nodes"))
    implementation(project(":feature:map"))
    implementation(project(":feature:tools"))
    implementation(project(":feature:settings"))
    implementation(project(":app-shell"))
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.work.runtime.ktx)
    baselineProfile(project(":baselineProfile"))
    implementation(libs.coil.compose)
    implementation(libs.coil.gif)
    implementation(libs.kotlinx.coroutines.core)
    "playImplementation"(libs.billing.client)
    testImplementation(composeBom)
    testImplementation(testFixtures(project(":core:services")))
    testImplementation(project(":core:ui-testing"))
    testImplementation(libs.junit)
    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    // The shortcut-send host test shadows MapLibre.getInstance. The SDK is an implementation
    // dependency of :feature:map, so this module cannot see the class without a test compile dep.
    testImplementation(libs.maplibre.android.sdk)
    // Android JNA ships phone .so libraries in an AAR; Robolectric unit tests load the JVM JNA jar.
    testImplementation(libs.jna.jvm)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.compose)
    implementation(libs.zxing.core)
    androidTestImplementation(project(":core:testing"))
    androidTestImplementation(testFixtures(project(":core:services")))
    androidTestImplementation(composeBom)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.uiautomator)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4.accessibility)
    androidTestImplementation(libs.junit)
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    parallel = true
    source.setFrom(
        "src/main/kotlin",
        "src/debug/kotlin",
        "src/release/kotlin",
        "src/play/kotlin",
        "src/sideload/kotlin",
        "src/test/kotlin",
        "src/testPlay/kotlin",
    )
}

abstract class PlayDeltaOnlyValueSource : ValueSource<Boolean, PlayDeltaOnlyValueSource.Parameters> {
    interface Parameters : ValueSourceParameters {
        val taskNames: org.gradle.api.provider.ListProperty<String>
    }

    override fun obtain(): Boolean {
        val names = parameters.taskNames.get()
        val wantsDelta = names.any { it == "verifyPlayDelta" || it.endsWith(":verifyPlayDelta") }
        val wantsFullPlay = names.any { it == "testPlayDebugUnitTest" || it.endsWith(":testPlayDebugUnitTest") }
        return wantsDelta && !wantsFullPlay
    }
}

val playDeltaOnly = providers.of(PlayDeltaOnlyValueSource::class.java) {
    parameters.taskNames.set(gradle.startParameter.taskNames)
}

tasks.withType<Test>().matching { it.name == "testPlayDebugUnitTest" }.configureEach {
    if (playDeltaOnly.get()) {
        val playSourceRoot = layout.projectDirectory.dir("src/testPlay/kotlin").asFile
        val discoveredPlayTests = fileTree(playSourceRoot).matching {
            include("**/*Test.kt")
        }.files.mapNotNull { file ->
            val rel = file.relativeTo(playSourceRoot).invariantSeparatorsPath
            rel.removeSuffix(".kt").replace('/', '.').takeIf { it.isNotBlank() }
        }
        val patterns = (
            discoveredPlayTests + listOf(
                "one.meshcore.android.AndroidSystemBridgesAndScannerTest",
                "one.meshcore.android.AndroidAppGraphTest",
            )
            ).distinct().sorted()
        filter {
            patterns.forEach { includeTestsMatching(it) }
        }
    }
}

tasks.register("verifyPlayDelta") {
    group = "verification"
    description = "Runs Play-flavor delta unit tests without duplicating shared sideload Robolectric suites."
    dependsOn("testPlayDebugUnitTest")
}

tasks.register<Exec>("syncLocalesConfig") {
    group = "localization"
    description = "Regenerates androidApp xml/locales_config.xml from the configured locale list."
    val script = layout.projectDirectory.file("../multiplatform-scripts/strings-to-compose.py")
    val localesConfig = layout.projectDirectory.file("../config/locales.json")
    val appRes = layout.projectDirectory.dir("src/main/res")
    inputs.file(script)
    inputs.file(localesConfig)
    outputs.file(appRes.file("xml/locales_config.xml"))
    commandLine(
        "python3",
        script.asFile.absolutePath,
        "--locales-config-only",
        "--android-app-res",
        appRes.asFile.absolutePath,
    )
}

tasks.withType<org.jlleitschuh.gradle.ktlint.tasks.KtLintCheckTask>().configureEach {
    exclude { it.file.absolutePath.contains("/build/generated/") }
}
tasks.withType<org.jlleitschuh.gradle.ktlint.tasks.KtLintFormatTask>().configureEach {
    exclude { it.file.absolutePath.contains("/build/generated/") }
}
tasks.withType<dev.detekt.gradle.Detekt>().configureEach {
    exclude { it.file.absolutePath.contains("/build/generated/") }
}
