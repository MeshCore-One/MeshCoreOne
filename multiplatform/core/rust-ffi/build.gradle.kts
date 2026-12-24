import one.meshcore.buildlogic.configureMc1FfiHostNativeLib

plugins {
    id("mc1.kmp.library")
}

val syncUniffiKotlinBindings = tasks.register<Sync>("syncUniffiKotlinBindings") {
    from(rootProject.layout.projectDirectory.dir("../target/android/kotlin"))
    into(layout.buildDirectory.dir("generated/uniffi/kotlin"))
}

kotlin {
    android {
        namespace = "one.meshcore.core.rustffi"
        optimization {
            consumerKeepRules.publish = true
            consumerKeepRules.file("consumer-rules.pro")
        }
    }

    sourceSets {
        commonMain {
            kotlin.srcDir(syncUniffiKotlinBindings)
            dependencies {
                api(project(":core:common"))
                implementation(libs.kotlinx.coroutines.core)
                compileOnly(libs.jna.jvm)
            }
        }
        androidMain.dependencies {
            api("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")
        }
        val desktopMain by getting {
            dependencies {
                api(libs.jna.jvm)
            }
        }
        val desktopTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}

val rootDir = rootProject.layout.projectDirectory
tasks.withType<Test>().configureEach {
    configureMc1FfiHostNativeLib(rootDir)
}
