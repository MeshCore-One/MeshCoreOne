import one.meshcore.buildlogic.configureMc1FfiHostNativeLib

plugins {
    id("mc1.jvm.library")
}

dependencies {
    api(project(":core:common"))
    api(project(":core:mcoimg"))
    implementation(project(":core:rust-ffi"))
    implementation(libs.kotlinx.coroutines.core)
    compileOnly(libs.androidx.compose.runtime.annotation)

    testImplementation(kotlin("test"))
    testImplementation(project(":core:rust-ffi"))
    testImplementation(libs.kotlinx.coroutines.test)
}

val rootDir = rootProject.layout.projectDirectory
tasks.withType<Test>().configureEach {
    configureMc1FfiHostNativeLib(rootDir)
}
