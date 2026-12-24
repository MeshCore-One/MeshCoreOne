plugins {
    kotlin("jvm") version "2.1.20"
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("net.java.dev.jna:jna:5.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.10.2")
    testImplementation(kotlin("test-junit5"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(21)
}

sourceSets {
    main {
        kotlin.srcDir(file("../../../../target/host-kotlin"))
    }
}

tasks.test {
    useJUnitPlatform()
    val libDir = file("../../../../target/release")
    inputs.file(libDir.resolve(System.mapLibraryName("mc1_ffi")))
        .withPropertyName("mc1FfiHostLib")
        .withPathSensitivity(PathSensitivity.NAME_ONLY)
    systemProperty("jna.library.path", libDir.absolutePath)
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
    }
}
