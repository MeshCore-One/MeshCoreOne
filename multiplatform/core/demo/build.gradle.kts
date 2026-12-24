plugins {
    id("mc1.jvm.library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

dependencies {
    api(project(":core:common"))
    implementation(project(":core:services"))
    implementation(libs.kotlinx.serialization.json)

    testImplementation(kotlin("test"))
}
