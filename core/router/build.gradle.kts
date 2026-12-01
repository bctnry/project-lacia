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
}
