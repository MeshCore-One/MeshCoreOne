plugins {
    id("mc1.android.library")
    id("mc1.android.compose")
    id("dev.zacsweers.metro")
}

android {
    namespace = "one.meshcore.core.uitesting"
}

dependencies {
    api(project(":core:testing"))
    api(testFixtures(project(":core:services")))
    api(project(":core:resources"))
    api(project(":core:ui"))
    val composeBom = platform(libs.androidx.compose.bom)
    api(composeBom)
    api(libs.androidx.compose.runtime)
    api(libs.androidx.compose.foundation)
    api(libs.androidx.compose.ui)
    api(libs.androidx.compose.material3)
    api(libs.androidx.compose.material3.adaptive.navigation.suite)
    api(libs.androidx.compose.material3.adaptive)
    api(libs.androidx.compose.material3.adaptive.layout)
    api(libs.androidx.compose.material3.adaptive.navigation)
    api(libs.androidx.compose.material3.adaptive.navigation3)
    api(libs.androidx.navigationevent.compose)
    api(libs.androidx.navigation3.ui)
    api(libs.androidx.lifecycle.runtime.compose)
    api(libs.androidx.lifecycle.viewmodel.compose)
    api(libs.androidx.lifecycle.viewmodel.savedstate)
    api(libs.androidx.lifecycle.viewmodel.navigation3)
    api(libs.metrox.viewmodel.compose) {
        exclude(group = "org.jetbrains.androidx.lifecycle")
    }
    api(libs.androidx.compose.ui.test)
    api(libs.androidx.compose.ui.test.junit4)
    api(libs.androidx.compose.ui.test.junit4.accessibility)
    api(kotlin("test-junit"))
    api(libs.junit)
    api(libs.androidx.test.core)

    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(composeBom)
    testImplementation(libs.robolectric)
}
