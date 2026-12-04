plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kover)
}

android {
    namespace = "com.rousecontext.integrations"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
            isIncludeAndroidResources = true
        }
    }
}

// Room schema exports land under integrations/schemas/<db-class-fqn>/<version>.json,
// so each migration of NotificationDatabase has a committed record of the
// schema it starts from (#830). Same layout as notifications/ (#344).
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    implementation(project(":core:mcp"))
    implementation(project(":api"))
    implementation(project(":notifications"))
    // Third-party provider host side (#850): the provider contract (AIDL,
    // constants) and the stdio-framed socket transport.
    implementation(project(":provider"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.health.connect)
    implementation(libs.koin.android)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // Compose — runtime on implementation classpath for the compose plugin.
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.material3)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk)
    testImplementation(libs.robolectric)
    // Third-party provider host tests (#850): drive real provider sessions and
    // the real MCP HTTP routing.
    testImplementation(libs.mcp.sdk.server)
    testImplementation(libs.ktor.server.test.host)
    // The real relay blocklist (#854), to test enable/bind refusal end to end.
    testImplementation(project(":core:tunnel"))
    testImplementation(libs.room.testing)
    testImplementation("androidx.test:core:1.6.1")
}
