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
    ":vendor:sherpa-onnx",
)
