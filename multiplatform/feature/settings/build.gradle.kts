plugins {
    id("mc1.android.library")
    id("mc1.android.compose")
    id("dev.zacsweers.metro")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "one.meshcore.feature.settings"
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:resources"))
    implementation(project(":core:services"))
    implementation(project(":core:ui"))
    implementation(project(":feature:node-admin"))
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(composeBom)
    testImplementation(project(":core:ui-testing"))
    testImplementation(libs.robolectric)
}
