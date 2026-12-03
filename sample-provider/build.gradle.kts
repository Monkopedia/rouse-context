import java.time.Duration

// `:sample-provider` — a sideloadable third-party MCP provider app that
// exercises every edge of the provider contract (issue #849). It is a separate
// application (its own applicationId and signing), never a dependency of
// `:app`, so it cannot reach the Rouse Context APK — FOSS or Google.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.rousecontext.sampleprovider"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.rousecontext.sampleprovider"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Debug builds sign with the standard Android debug key (NOT the Rouse
    // keystores under .signing/), so the APK is sideloadable on any device.

    // The bind permission the provider service requires. Release and debug
    // Rouse are signed with different keys, so they cannot both define one
    // permission name; each defines `${applicationId}.permission.BIND_MCP_PROVIDER`
    // (#850). A debug build of this app talks to debug Rouse
    // (com.rousecontext.debug), a release build to release Rouse. See
    // docs/design/third-party-providers.md, "Debug builds".
    buildTypes {
        debug {
            manifestPlaceholders["rouseBindPermission"] =
                "com.rousecontext.debug.permission.BIND_MCP_PROVIDER"
        }
        release {
            manifestPlaceholders["rouseBindPermission"] =
                "com.rousecontext.permission.BIND_MCP_PROVIDER"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

tasks.withType<Test>().configureEach {
    // Backstop behind the per-test JUnit Timeout rules: a hung socket test must
    // fail the build, not stall CI.
    timeout.set(Duration.ofMinutes(10))
}

dependencies {
    implementation(project(":provider"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.mcp.sdk.client)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)

    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.mcp.sdk.client)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
