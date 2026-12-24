plugins {
    `kotlin-dsl`
}

dependencies {
    implementation(libs.gradle.android)
    implementation(libs.gradle.kotlin)
    implementation(libs.gradle.compose.compiler)
    implementation(libs.gradle.ktlint)
    implementation(libs.gradle.detekt)
    testImplementation(libs.junit)
}

gradlePlugin {
    plugins {
        register("mc1JvmLibrary") {
            id = "mc1.jvm.library"
            implementationClass = "one.meshcore.buildlogic.Mc1JvmLibraryPlugin"
        }
        register("mc1KmpLibrary") {
            id = "mc1.kmp.library"
            implementationClass = "one.meshcore.buildlogic.Mc1KmpLibraryPlugin"
        }
        register("mc1AndroidLibrary") {
            id = "mc1.android.library"
            implementationClass = "one.meshcore.buildlogic.Mc1AndroidLibraryPlugin"
        }
        register("mc1AndroidCompose") {
            id = "mc1.android.compose"
            implementationClass = "one.meshcore.buildlogic.Mc1AndroidComposePlugin"
        }
        register("mc1AndroidManagedDevice") {
            id = "mc1.android.managed-device"
            implementationClass = "one.meshcore.buildlogic.Mc1ManagedDevicePlugin"
        }
    }
}
