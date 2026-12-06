plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

dependencies {
    implementation(libs.org.json)
    implementation(libs.sqlite.jdbc)
    implementation(libs.postgresql)
    implementation(libs.hikaricp)
    implementation(libs.bouncycastle)
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}

tasks.test {
    // The Postgres smoke test points at a real server when one is provided, either as an
    // environment variable or as -Dlacia.test.postgres.url on the invoking Gradle.
    // Set only when the env exists: null passed to systemProperty would become the string
    // "null", and Hikari would then reject it instead of the Assume guard skipping the test.
    System.getenv("LACIA_TEST_POSTGRES_URL")?.let { systemProperty("lacia.test.postgres.url", it) }
    systemProperty("lacia.test.postgres.user", System.getenv("LACIA_TEST_POSTGRES_USER") ?: "postgres")
    systemProperty("lacia.test.postgres.password", System.getenv("LACIA_TEST_POSTGRES_PASSWORD") ?: System.getProperty("lacia.test.postgres.password") ?: "testpw")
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
