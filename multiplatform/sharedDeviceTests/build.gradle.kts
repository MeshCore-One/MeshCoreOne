import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.type.ArtifactTypeDefinition
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jlleitschuh.gradle.ktlint")
    id("dev.detekt")
    id("mc1.android.managed-device")
}

android {
    namespace = "one.meshcore.devicetests"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }
    defaultConfig {
        applicationId = "one.meshcore.test"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

private val jvmFriendModulePaths = setOf(
    ":core:common",
    ":core:mcoimg",
    ":core:meshseq",
    ":core:services",
)

private val androidFriendModulePaths = setOf(
    ":core:ui",
    ":feature:node-admin",
    ":feature:messaging",
    ":feature:nodes",
    ":feature:map",
    ":feature:tools",
    ":feature:settings",
    ":app-shell",
)

// Resolve the producers' classes directly into a lazy FileCollection so Configuration Cache
// tracks artifact inputs without calling configurations.getByName inside a Provider.
tasks.withType<KotlinCompile>().matching { it.name == "compileDebugAndroidTestKotlin" }.configureEach {
    val classpath = configurations.getByName("debugAndroidTestCompileClasspath").incoming
    val androidFriends = classpath.artifactView {
        componentFilter { id -> id is ProjectComponentIdentifier && id.projectPath in androidFriendModulePaths }
        attributes.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "android-classes-jar")
    }.files
    val jvmFriends = classpath.artifactView {
        componentFilter { id -> id is ProjectComponentIdentifier && id.projectPath in jvmFriendModulePaths }
        attributes.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE)
    }.files
    friendPaths.from(androidFriends, jvmFriends)
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:mcoimg"))
    implementation(project(":core:meshseq"))
    implementation(project(":core:resources"))
    implementation(project(":core:services"))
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
    androidTestImplementation(composeBom)
    androidTestImplementation(project(":core:testing"))
    androidTestImplementation(project(":core:ui-testing"))
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.activity.compose)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4.accessibility)
    androidTestImplementation(libs.androidx.compose.runtime)
    androidTestImplementation(libs.androidx.compose.foundation)
    androidTestImplementation(libs.androidx.compose.material3)
    androidTestImplementation(libs.androidx.compose.material3.adaptive)
    androidTestImplementation(libs.maplibre.android.sdk)
    androidTestImplementation(libs.kotlinx.coroutines.core)
    androidTestImplementation(libs.kotlinx.serialization.json)
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    parallel = true
    source.setFrom("src/androidTest/kotlin")
}
