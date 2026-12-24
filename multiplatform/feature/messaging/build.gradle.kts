plugins {
    id("mc1.android.library")
    id("mc1.android.compose")
    id("dev.zacsweers.metro")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "one.meshcore.feature.messaging"
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:mcoimg"))
    implementation(project(":core:meshseq"))
    implementation(project(":core:resources"))
    implementation(project(":core:services"))
    implementation(project(":core:rust-ffi"))
    implementation(project(":core:demo"))
    implementation(project(":core:ui"))
    implementation(project(":feature:node-admin"))
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.coil.compose)
    implementation(libs.coil.gif)
    implementation(libs.androidx.core.ktx)
    implementation(libs.telephoto.zoomable.image.coil3)

    testImplementation(composeBom)
    testImplementation(project(":core:services"))
    testImplementation(project(":core:rust-ffi"))
    testImplementation(project(":core:ui-testing"))
    testImplementation(libs.robolectric)
}
