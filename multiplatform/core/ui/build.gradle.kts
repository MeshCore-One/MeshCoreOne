plugins {
    id("mc1.android.library")
    id("mc1.android.compose")
    id("dev.zacsweers.metro")
    alias(libs.plugins.roborazzi)
}

android {
    namespace = "one.meshcore.core.ui"
}

roborazzi {
    outputDir.set(file("src/test/screenshots"))
}

dependencies {
    api(project(":core:common"))
    api(project(":core:resources"))
    implementation(project(":core:services"))
    val composeBom = platform(libs.androidx.compose.bom)
    api(composeBom)
    api(libs.androidx.compose.runtime)
    api(libs.androidx.compose.foundation)
    api(libs.androidx.compose.ui)
    api(libs.androidx.compose.material3)
    api(libs.androidx.navigationevent.compose)
    api(libs.androidx.lifecycle.runtime.compose)
    api(libs.androidx.lifecycle.viewmodel.compose)
    api(libs.androidx.lifecycle.viewmodel.savedstate)
    api(libs.metrox.viewmodel.compose) {
        exclude(group = "org.jetbrains.androidx.lifecycle")
    }
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.material.color.utilities)
    implementation(libs.zxing.core)
    implementation(libs.coil.compose)
    implementation(libs.coil.gif)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)

    testImplementation(composeBom)
    testImplementation(project(":core:ui-testing"))
    testImplementation(project(":core:rust-ffi"))
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit.rule)
    testImplementation(libs.kotlinx.serialization.json)
}
