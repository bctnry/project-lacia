plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "dev.lacia.core.asr"
    compileSdk = 35

    defaultConfig {
        minSdk = 27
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
    api(libs.kotlinx.coroutines.android)

    // Bilingual zh-en speech recognition. Third-party repackaging of sherpa-onnx; see
    // models/README.md for why it is not the official distribution.
    api(project(":vendor:sherpa-onnx"))

    // Kept as the English-only fallback while the bilingual path is being proven. Deleting this
    // line and VoskTranscriber.kt saves about 20 MB of APK.
    implementation(libs.vosk.android)
}
