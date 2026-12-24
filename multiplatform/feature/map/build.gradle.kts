plugins {
    id("mc1.android.library")
    id("mc1.android.compose")
    id("dev.zacsweers.metro")
}

android {
    namespace = "one.meshcore.feature.map"
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:resources"))
    implementation(project(":core:services"))
    implementation(project(":core:ui"))
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.maplibre.android.sdk)
    implementation(libs.okhttp)
    implementation(libs.androidx.core.ktx)

    testImplementation(composeBom)
    testImplementation(project(":feature:node-admin"))
    testImplementation(project(":core:ui-testing"))
    testImplementation(libs.robolectric)
}
