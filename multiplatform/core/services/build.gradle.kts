import one.meshcore.buildlogic.configureMc1FfiHostNativeLib

plugins {
    id("mc1.jvm.library")
    id("dev.zacsweers.metro")
    id("org.jetbrains.kotlin.plugin.serialization")
    `java-test-fixtures`
}

dependencies {
    api(project(":core:common"))
    implementation(project(":core:mcoimg"))
    implementation(project(":core:meshseq"))
    api(project(":core:rust-ffi"))
    compileOnly(libs.androidx.compose.runtime.annotation)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.jsoup)

    testFixturesApi(project(":core:testing"))
    testFixturesImplementation(project(":core:rust-ffi"))
    testFixturesImplementation(libs.kotlinx.coroutines.core)
    testFixturesImplementation(libs.kotlinx.coroutines.test)
    testFixturesImplementation(libs.kotlinx.serialization.json)

    testImplementation(project(":core:testing"))
    testImplementation(libs.androidx.datastore.preferences.core)
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
}

val rootDir = rootProject.layout.projectDirectory
tasks.withType<Test>().configureEach {
    configureMc1FfiHostNativeLib(rootDir)
}
