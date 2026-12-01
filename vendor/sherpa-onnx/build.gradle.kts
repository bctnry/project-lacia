plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.k2fsa.sherpa.onnx"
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

// The Kotlin API sources and the native libraries are both taken from sherpa-onnx v2.0.1, so the
// Java layer and the JNI layer are guaranteed to match. Mixing them from different builds is what
// produced the crash this module exists to fix.
