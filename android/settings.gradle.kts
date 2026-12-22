pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.10.0"
}

rootProject.name = "skein"

// Two modules. Not one, not eight.
include(":shared")
include(":androidApp")

// One extra module, and one generator, so release builds ship a baseline profile.
include(":baselineprofile")

// Macrobenchmark measurement — separate from :baselineprofile, which owns profile generation.
// Both are com.android.test modules targeting :androidApp.
include(":macrobenchmark")
