import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// LLM settings come from local.properties so that no key ever lands in git.
//   lacia.llm.baseUrl=https://api.openai.com/v1
//   lacia.llm.model=gpt-4o-mini
//   lacia.llm.apiKey=sk-...
// Leave apiKey empty to run without the LLM; the grammar fast path still works.
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun localOr(name: String, fallback: String): String =
    localProperties.getProperty(name)?.takeIf { it.isNotBlank() } ?: fallback

fun buildConfigString(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "dev.lacia.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.lacia.app"
        // API 31 because that is where the assistant role, foreground-service microphone type
        // and the current session APIs settle together.
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.2.0"

        buildConfigField(
            "String",
            "LLM_PROVIDER",
            buildConfigString(localOr("lacia.llm.provider", "ollama-local")),
        )
        buildConfigField(
            "String",
            "LLM_BASE_URL",
            // Empty means "use the provider's preset address".
            buildConfigString(localOr("lacia.llm.baseUrl", "")),
        )
        buildConfigField(
            "String",
            "LLM_MODEL",
            buildConfigString(localOr("lacia.llm.model", "")),
        )
        buildConfigField(
            "String",
            "LLM_API_KEY",
            buildConfigString(localOr("lacia.llm.apiKey", "")),
        )

        // The hosted-loop gateway (HOSTED_LOOP_PLAN.md §4): when set, the phone agent's
        // model calls cross to the served gateway (its keys, its metering, its logs)
        // instead of calling the provider from the phone. Empty = direct, as always.
        buildConfigField(
            "String",
            "AGENT_GATEWAY_URL",
            buildConfigString(localOr("lacia.agent.gateway", "")),
        )
        buildConfigField(
            "String",
            "AGENT_GATEWAY_TOKEN",
            buildConfigString(localOr("lacia.agent.gatewayToken", "")),
        )

        // Language used for replies before any transcript exists (mic failures, silence), and
        // the fallback when the utterance has no letters at all. "zh" or "en".
        buildConfigField(
            "String",
            "ASSISTANT_LANG",
            buildConfigString(localOr("lacia.lang", "zh")),
        )

        // Vosk ships native libs for four ABIs. Two is enough: phones are arm64 and emulators
        // are x86_64. Each one costs about 9 MB of APK.
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        // Keep the model out of the compressed asset table: sherpa mmaps it through
        // AssetManager, and a compressed 180 MB entry is both slow to read and slow to start.
        noCompress += listOf("onnx", "fst")
    }

    packaging {
        jniLibs {
            // Vosk reaches its native library through JNA, which is most reliable with the
            // libraries extracted to disk. If you confirm loading works without this, removing
            // it shrinks the install size.
            useLegacyPackaging = true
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
    implementation(project(":core:common"))
    implementation(project(":core:audio"))
    implementation(project(":core:wake"))
    implementation(project(":core:voice"))
    implementation(project(":core:asr"))
    implementation(project(":core:tts"))
    implementation(project(":core:router"))
    implementation(project(":skills"))
    // Speech enhancement (denoising) reuses the recogniser's native build.
    implementation(project(":vendor:sherpa-onnx"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
