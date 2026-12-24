plugins {
    id("mc1.android.library")
    id("mc1.android.compose")
    id("dev.zacsweers.metro")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "one.meshcore.appshell"
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:mcoimg"))
    implementation(project(":core:meshseq"))
    implementation(project(":core:resources"))
    implementation(project(":core:services"))
    implementation(project(":core:demo"))
    implementation(project(":core:ui"))
    implementation(project(":feature:node-admin"))
    implementation(project(":feature:messaging"))
    implementation(project(":feature:nodes"))
    implementation(project(":feature:map"))
    implementation(project(":feature:tools"))
    implementation(project(":feature:settings"))
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.androidx.compose.material3.adaptive)
    implementation(libs.androidx.compose.material3.adaptive.layout)
    implementation(libs.androidx.compose.material3.adaptive.navigation)
    implementation(libs.androidx.compose.material3.adaptive.navigation3)
    implementation(libs.androidx.compose.material3.adaptive.navigation.suite)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.nordic.ble.client.android)

    testImplementation(composeBom)
    testImplementation(project(":core:ui-testing"))
    testImplementation(libs.robolectric)
    testImplementation(libs.nordic.ble.client.android.mock)
}
