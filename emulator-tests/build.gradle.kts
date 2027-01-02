// Helper apps for the emulator end-to-end run (#1012, .github/workflows/emulator-e2e.yml).
// They are separate applications that only the emulator job installs; nothing
// in `:app` depends on them, so they cannot reach a Rouse Context APK.
//
// - writera / writerb: two distinct packages that write records to Health
//   Connect. It de-duplicates per writing package, so one app cannot stand in
//   for two.
// - distributor: a UnifiedPush distributor stand-in. FOSS Rouse registers with
//   the relay only once a distributor reports an endpoint, and opens its tunnel
//   only on a push, so the run needs something that speaks that protocol.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.rousecontext.e2e"
    compileSdk = 36

    defaultConfig {
        // The writers use the platform Health Connect API, which is API 34+.
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    flavorDimensions += "role"
    productFlavors {
        create("writera") { applicationId = "com.rousecontext.e2e.writera" }
        create("writerb") { applicationId = "com.rousecontext.e2e.writerb" }
        create("distributor") { applicationId = "com.rousecontext.e2e.distributor" }
    }

    listOf("writera", "writerb").forEach { writer ->
        sourceSets[writer].kotlin.srcDir("src/writer/kotlin")
        sourceSets[writer].manifest.srcFile("src/writer/AndroidManifest.xml")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}
