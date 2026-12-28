import one.meshcore.buildlogic.configureMc1FfiHostNativeLib

plugins {
    id("mc1.jvm.library")
}

dependencies {
    api(project(":core:common"))
    implementation(project(":core:rust-ffi"))
    compileOnly(libs.androidx.compose.runtime.annotation)

    testImplementation(kotlin("test"))
    testImplementation(project(":core:rust-ffi"))
}

val rootDir = rootProject.layout.projectDirectory
tasks.withType<Test>().configureEach {
    configureMc1FfiHostNativeLib(rootDir)
}
