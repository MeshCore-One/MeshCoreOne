import one.meshcore.buildlogic.RelocatableDirArgProvider
import one.meshcore.buildlogic.configureMc1FfiHostNativeLib

plugins {
    id("mc1.jvm.library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

dependencies {
    api(project(":core:common"))
    implementation(project(":core:rust-ffi"))
    compileOnly(libs.androidx.compose.runtime.annotation)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(kotlin("test"))
    testImplementation(project(":core:rust-ffi"))
}

val rootDir = rootProject.layout.projectDirectory
val servicesFixturesDir = rootProject.layout.projectDirectory.dir("../MC1Services/Tests/MC1ServicesTests/Fixtures")
val mcoimgFixturesDir = rootProject.layout.projectDirectory.dir("../scripts/mcoimg/fixtures")
tasks.withType<Test>().configureEach {
    configureMc1FfiHostNativeLib(rootDir)
    jvmArgumentProviders.add(RelocatableDirArgProvider("mc1.servicesFixturesDir", servicesFixturesDir))
    jvmArgumentProviders.add(RelocatableDirArgProvider("mc1.mcoimgFixturesDir", mcoimgFixturesDir))
}
