plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "dev.lacia.core.voice"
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

    // The speaker embedding model runs through the same sherpa-onnx native library as the
    // recogniser, so no second copy of ONNX Runtime is packaged.
    api(project(":vendor:sherpa-onnx"))

    testImplementation(libs.junit)
}
