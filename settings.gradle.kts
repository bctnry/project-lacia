pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    // Toolchain auto-provisioning for the pure-Kotlin JVM modules (currently :server).
    // The daemon's JBR is JDK 25, whose version string Kotlin 2.0.21's jrt reader
    // chokes on (IllegalArgumentException: 25.0.4), so :server compiles on a 21.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "project-lacia"

include(
    ":app",
    ":core:common",
    ":core:audio",
    ":core:wake",
    ":core:voice",
    ":core:asr",
    ":core:tts",
    ":core:router",
    ":skills",
    ":server",
    ":vendor:sherpa-onnx",
)
