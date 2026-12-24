@file:Suppress("UnstableApiUsage")

rootProject.name = "MeshCoreOne"

pluginManagement {
    includeBuild("build-logic")
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
    }
}

include(":core:common")
include(":core:mcoimg")
include(":core:meshseq")
include(":core:resources")
include(":core:services")
include(":core:demo")
include(":core:rust-ffi")
include(":core:ui")
include(":core:testing")
include(":core:ui-testing")
include(":feature:node-admin")
include(":feature:messaging")
include(":feature:nodes")
include(":feature:map")
include(":feature:tools")
include(":feature:settings")
include(":app-shell")
include(":sharedDeviceTests")
include(":baselineProfile")
include(":androidApp")
