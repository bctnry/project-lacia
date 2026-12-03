plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "dev.lacia.core.tts"
    compileSdk = 35

    defaultConfig {
        minSdk = 27
    }

    // The observability wrapper logs through android.util.Log; unit tests run on the JVM against
    // the stubbed android.jar unless the calls return defaults. The tests need to run the real
    // speak path end to end.
    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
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
    testImplementation(libs.junit)

    api(project(":core:common"))
    api(libs.kotlinx.coroutines.android)

    // Chinese speech runs through the same sherpa-onnx build the recogniser already carries: the
    // system engine on this phone only has an English voice.
    implementation(project(":vendor:sherpa-onnx"))
}
