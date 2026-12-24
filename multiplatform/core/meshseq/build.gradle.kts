import one.meshcore.buildlogic.RelocatableDirArgProvider
import one.meshcore.buildlogic.configureMc1FfiHostNativeLib

plugins {
    id("mc1.jvm.library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

dependencies {
    api(project(":core:common"))
    api(project(":core:mcoimg"))
    implementation(project(":core:rust-ffi"))
    compileOnly(libs.androidx.compose.runtime.annotation)

    testImplementation(kotlin("test"))
    testImplementation(project(":core:rust-ffi"))
    testImplementation(libs.kotlinx.serialization.json)
}

val rootDir = rootProject.layout.projectDirectory
val servicesFixturesDir = rootProject.layout.projectDirectory.dir("../MC1Services/Tests/MC1ServicesTests/Fixtures")
tasks.withType<Test>().configureEach {
    configureMc1FfiHostNativeLib(rootDir)
    jvmArgumentProviders.add(RelocatableDirArgProvider("mc1.servicesFixturesDir", servicesFixturesDir))
}
