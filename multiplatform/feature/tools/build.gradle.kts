plugins {
    id("mc1.android.library")
    id("mc1.android.compose")
    id("dev.zacsweers.metro")
}

android {
    namespace = "one.meshcore.feature.tools"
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

    testImplementation(composeBom)
    testImplementation(project(":core:ui-testing"))
    testImplementation(libs.robolectric)
}
