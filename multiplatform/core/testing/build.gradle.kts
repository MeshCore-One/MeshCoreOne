plugins {
    id("mc1.jvm.library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

dependencies {
    api(project(":core:common"))
    api(kotlin("test"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.coroutines.test)
    api(libs.kotlinx.serialization.json)
    api(libs.okhttp)
    api(libs.okio)
}

tasks.withType<dev.detekt.gradle.Detekt>().configureEach {
    enabled = false
}
