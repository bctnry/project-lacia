plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "dev.lacia.core.router"
    compileSdk = 35

    defaultConfig {
        minSdk = 27
    }

    // The responsiveness suite drives the real loop in a JVM test; android.util.Log is a stub
    // there, so return defaults instead of throwing.
    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    api(project(":core:common"))
    api(project(":skills"))
    api(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.annotation)
    implementation(libs.org.json)

    testImplementation(libs.junit)
    // Real org.json on the test classpath: android.jar only carries a stub that throws.
    testImplementation(libs.org.json)
    // runTest's virtual clock skips the loop's settle delays; the suite measures a simulated
    // wall clock of its own.
    testImplementation(libs.kotlinx.coroutines.test)
    // The production speech chokepoint, so the suite checks the same recording path the app uses.
    testImplementation(project(":core:tts"))
}
