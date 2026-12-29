plugins {
    id("mc1.android.library")
    id("mc1.android.compose")
    id("dev.zacsweers.metro")
}

android {
    namespace = "one.meshcore.feature.nodeadmin"
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:resources"))
    implementation(project(":core:services"))
    implementation(project(":core:rust-ffi"))
    implementation(project(":core:ui"))
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(composeBom)
    testImplementation(project(":core:services"))
    testImplementation(project(":core:rust-ffi"))
    testImplementation(project(":core:demo"))
    testImplementation(project(":core:ui-testing"))
    testImplementation(libs.robolectric)
}
