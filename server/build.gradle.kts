plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

dependencies {
    implementation(libs.org.json)
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    // JDK 21, not the daemon's 25: Kotlin 2.0.21's jrt-file-system reader throws
    // IllegalArgumentException on a "25.0.4" version string (see settings.gradle.kts).
    // The Android modules are unaffected: AGP compiles them against android.jar.
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

application {
    mainClass.set("dev.lacia.server.MainKt")
}
