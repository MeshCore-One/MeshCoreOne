plugins {
    id("mc1.jvm.library")
    id("dev.zacsweers.metro")
    id("org.jetbrains.kotlin.plugin.serialization")
}

dependencies {
    compileOnly(libs.androidx.compose.runtime.annotation)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.datastore.preferences.core)
    implementation(libs.okhttp)
    implementation(libs.okio)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
}
