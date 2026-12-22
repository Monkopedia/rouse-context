import java.io.File
import java.time.Duration
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.roborazzi)
    alias(libs.plugins.kover)
    alias(libs.plugins.test.retry)
}

// Distribution is selected by a build flag, not a product flavor (issue #467).
// A bare build is the FOSS distribution (no secrets, buildable by anyone /
// F-Droid); `-Pgoogle` opts into the credentialed Firebase build. This encodes
// the real relationship — FOSS is the universal base, Google a credentialed
// superset — instead of the symmetric flavor framing that made the safe build
// non-default and forced task-name sniffing to re-derive "is this credentialed?".
//
// `-Pgoogle` must be an EXPLICIT, REVIEWABLE choice. `project.hasProperty` is
// satisfied by ANY Gradle property source, and two of them are invisible to
// anyone reading the build command or the repo (#548):
//
//   * the `ORG_GRADLE_PROJECT_google` environment variable — a reused or
//     self-hosted runner, or an exported shell var, silently flips the
//     distribution
//   * `<gradle user home>/gradle.properties` — a dev sets `google=true` once for
//     convenience and every later "FOSS" build they sideload is a Firebase build
//
// Both are rejected below. The command line (`-Pgoogle`) and the repo's own
// `gradle.properties` are accepted: both are visible to whoever runs or reviews
// the build. Either way the resolved distribution is logged at configuration
// time, so a build always says out loud which one it thinks it is — and
// `scripts/check-apk-distribution.sh` re-checks the claim against the produced
// APK in CI, because a gate that only inspects its own inputs cannot see a
// mis-staged artifact.
val googleProperty = project.hasProperty("google")
val googleFromEnvironment = System.getenv("ORG_GRADLE_PROJECT_google") != null
val gradleUserHomeProperties = File(gradle.gradleUserHomeDir, "gradle.properties")
val googleFromGradleUserHome = gradleUserHomeProperties.exists() &&
    Properties()
        .apply { gradleUserHomeProperties.inputStream().use { load(it) } }
        .containsKey("google")

if (googleProperty && (googleFromEnvironment || googleFromGradleUserHome)) {
    val source = if (googleFromEnvironment) {
        "the ORG_GRADLE_PROJECT_google environment variable"
    } else {
        "$gradleUserHomeProperties"
    }
    throw GradleException(
        "The `google` build property was set by $source, which selects the " +
            "credentialed Firebase distribution from outside the build command. " +
            "That is how a build published as FOSS ends up containing Firebase " +
            "(issue #548). Clear it and pass `-Pgoogle` on the command line if " +
            "you really want the Google build."
    )
}

val googleBuild = googleProperty
logger.lifecycle(
    if (googleBuild) {
        "Rouse Context distribution: GOOGLE (-Pgoogle — Firebase FCM + Crashlytics)"
    } else {
        "Rouse Context distribution: FOSS (bare build — UnifiedPush + ACRA, no Firebase)"
    }
)

// ALL Firebase / Google-services build config — the two Gradle plugins, the
// Crashlytics per-build-type setup, and the Firebase runtime dependencies —
// lives in gradle/google-services.gradle.kts and is applied ONLY for the
// `-Pgoogle` build. The bare FOSS build never applies it, so the FOSS build
// compiles ZERO Firebase/Google-services: no plugins on the classpath, no
// Firebase deps, no Crashlytics config, and `google-services.json` is NOT
// required to assemble it.
//
// The config is extracted into a separate file (rather than guarded inline) so
// that NO Firebase dependency/plugin coordinate appears in any build file that
// survives into the FOSS build. F-Droid's static source scanner therefore sees
// no non-FOSS coordinates; the fdroiddata recipe removes the file in `prebuild:`
// before scanning (safe — the FOSS build never applies it).
//
// The script lives OUTSIDE app/ (in the repo-root gradle/ dir) because Android
// Lint's build-script visitor (lintVitalRelease) crashes when it tries to build
// a FIR light-class for a standalone `apply(from=...)` script inside a module
// that has the Android plugin. Keeping it out of app/'s lint scan tree — the
// root project has no Android lint task — sidesteps that upstream crash while
// still letting the `-Pgoogle` app build apply it.
//
// This comment used to claim that applying the plugins only under `-Pgoogle`
// "preserves the google-services plugin's hard-fail-on-missing-credentials: a
// `-Pgoogle` build with no google-services.json fails loudly rather than
// producing a broken APK", and it was cited as a safety property of the
// FOSS/Google split (#548). Being precise about what is and isn't true here:
//
// The plugin's hard-fail is REAL. Measured: move `app/google-services.json`
// aside and `./gradlew :app:assembleDebug -Pgoogle` fails at
// `:app:processDebugGoogleServices` with "File google-services.json is missing".
//
// It protects NOTHING here, because that file is committed. The credentials are
// always present, so the hard-fail never fires, and the property the comment
// asserted does not exist in this repo. That is exactly why the issue's
// reproduction — flipping the gate from an environment variable — produced a
// working 6.9 MB Firebase APK instead of an error.
//
// What actually guards the FOSS build is `scripts/check-apk-distribution.sh`,
// which greps the built APK and fails if any Google/Firebase marker is present.
// It runs on the FOSS APK in ci.yml and on the staged release asset in
// release.yml. Whether the credentials file is committed is a separate
// (deliberate, owner-owned) decision and is not what makes the split safe.
if (googleBuild) {
    apply(from = "$rootDir/gradle/google-services.gradle.kts")
}

// Loads a value from `.signing/release.properties` if that file exists.
// The file is gitignored; see `.signing/release.properties.example` for format.
val releaseSigningProps: Properties? = run {
    val f = rootProject.file(".signing/release.properties")
    if (f.exists()) {
        Properties().apply { f.inputStream().use { load(it) } }
    } else {
        null
    }
}

fun loadFromSigningProperties(key: String): String? = releaseSigningProps?.getProperty(key)

android {
    namespace = "com.rousecontext.app"
    compileSdk = 36

    // AGP 8.1+ embeds a "Dependency metadata" block in the APK signing scheme by
    // default. F-Droid's scanner rejects APKs containing it, so drop it from both
    // APK and AAB outputs.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    // Release passwords are resolved lazily so non-release tasks (lint, tests,
    // debug builds) don't require the env vars or .properties file.
    val releaseStorePassword = System.getenv("ROUSE_RELEASE_STORE_PASSWORD")
        ?: loadFromSigningProperties("storePassword")
    val releaseKeyPassword = System.getenv("ROUSE_RELEASE_KEY_PASSWORD")
        ?: loadFromSigningProperties("keyPassword")

    // Resolves to null when the (gitignored) keystore is absent, e.g. a clean
    // F-Droid checkout.
    val releaseKeystore = file("${rootProject.projectDir}/.signing/release.keystore")
        .takeIf { it.exists() }

    // Release signing only happens when the keystore AND both passwords are
    // present (CI, env or .signing/release.properties). When any are missing —
    // a clean F-Droid checkout — the release signingConfig is left off the
    // buildType (below) and AGP builds the release UNSIGNED rather than
    // aborting. F-Droid then verifies the unsigned APK reproduces our published
    // signed asset and ships our signature via the reproducible-builds path
    // (see fdroid/com.rousecontext.yml). Mirrors health-disconnect's proven
    // F-Droid setup; see issue #465.
    val canSignRelease = releaseKeystore != null &&
        releaseStorePassword != null &&
        releaseKeyPassword != null

    signingConfigs {
        create("release") {
            storeFile = releaseKeystore
            storePassword = releaseStorePassword
            keyAlias = "release"
            keyPassword = releaseKeyPassword
        }
        getByName("debug") {
            storeFile = file("${rootProject.projectDir}/.signing/debug.keystore")
            storePassword = "rousecontext"
            keyAlias = "debug"
            keyPassword = "rousecontext"
        }
    }

    // When release signing credentials are absent (env vars and
    // .signing/release.properties both missing), storePassword/keyPassword
    // resolve to null above and AGP builds the release UNSIGNED rather than
    // hard-failing. This mirrors health-disconnect's proven F-Droid setup: a
    // clean F-Droid checkout has neither the (gitignored) keystore nor the
    // passwords, so it builds the unsigned APK, verifies it reproduces our
    // published signed asset, and ships our signature via the reproducible-builds
    // path. A build WITH credentials (CI, env or .signing/release.properties)
    // still produces a SIGNED APK. See issue #465.

    defaultConfig {
        applicationId = "com.rousecontext"
        minSdk = 24
        targetSdk = 36
        versionCode = 18
        versionName = "1.1.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Base domain. Override with `-Pdomain=yourdomain.example` for self-hosting forks.
        // All relay/device/OAuth hostnames derive from this.
        val baseDomain = project.findProperty("domain")?.toString() ?: "rousecontext.com"
        // Relay host defaults to "relay.{baseDomain}" but can be overridden directly.
        val relayHost = project.findProperty("relay.host")?.toString() ?: "relay.$baseDomain"
        val relayPort = project.findProperty("relay.port")?.toString() ?: "443"
        val relayScheme = project.findProperty("relay.scheme")?.toString() ?: "wss"
        buildConfigField("String", "BASE_DOMAIN", "\"$baseDomain\"")
        buildConfigField("String", "RELAY_HOST", "\"$relayHost\"")
        buildConfigField("int", "RELAY_PORT", "$relayPort")
        buildConfigField("String", "RELAY_SCHEME", "\"$relayScheme\"")
    }

    // Distribution code is selected by the `-Pgoogle` flag (issue #467) instead
    // of product-flavor source sets. The FOSS sources are the default; `-Pgoogle`
    // swaps in the Firebase-backed sources. The directories themselves are
    // unchanged from the former `google`/`foss` flavor source sets — they are
    // just no longer registered as flavor source sets. Both distributions ship
    // the same `applicationId` (com.rousecontext); the FOSS build is the same
    // app, Firebase-free, not a separate package.
    //
    // The matching `test{Google,Foss}` source sets carry the distribution's
    // unit tests (Firebase-backed vs ACRA/keypair), selected the same way so the
    // tests only compile/run against the classpath that has their deps.
    sourceSets["main"].java.srcDir(
        if (googleBuild) "src/google/java" else "src/foss/java"
    )
    sourceSets["test"].java.srcDir(
        if (googleBuild) "src/testGoogle/java" else "src/testFoss/java"
    )

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
            applicationIdSuffix = ".debug"
            // Crashlytics per-build-type config (mapping/symbol upload toggles)
            // lives in app/google-services.gradle.kts, applied only under
            // `-Pgoogle`. The FOSS build has no Crashlytics extension to configure.
        }
        release {
            // Only sign when credentials are present; otherwise build unsigned
            // (the F-Droid reproducible-builds path). See canSignRelease above.
            if (canSignRelease) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // AGP embeds VCS/commit info in the release APK by default, which is
            // non-reproducible. Drop it so F-Droid reproducible builds succeed.
            vcsInfo.include = false
            // Crashlytics mapping upload is configured in
            // app/google-services.gradle.kts, applied only under `-Pgoogle`.
        }
    }

    buildFeatures {
        buildConfig = true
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

    packaging {
        resources {
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
        jniLibs {
            // Reproducibility pin for F-Droid (#865). The bundled Conscrypt's
            // .so files ship already stripped, but AGP re-strips native libs
            // with whatever NDK the builder has installed (and skips it when
            // there is none), so CI and F-Droid could package different bytes.
            // Keeping the AAR's bytes as-is makes the APK independent of the NDK.
            keepDebugSymbols += "**/libconscrypt_jni.so"
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.systemProperty("robolectric.graphicsMode", "NATIVE")
            }
        }
    }
}

// Overlay the distribution-specific manifest (FcmReceiver for Google,
// UnifiedPushReceiver for FOSS) by flag, using AGP's Variant Sources API
// (issue #467). `addStaticManifestFile` feeds the overlay into the standard
// manifest merger as a highest-priority source — no module split, no
// duplication of the shared manifest body. Path is relative to the :app dir.
androidComponents {
    onVariants(selector().all()) { variant ->
        variant.sources.manifests.addStaticManifestFile(
            if (googleBuild) "src/google/AndroidManifest.xml" else "src/foss/AndroidManifest.xml"
        )
    }
}

dependencies {
    implementation(project(":core:tunnel"))
    implementation(project(":core:mcp"))
    implementation(project(":core:bridge"))
    implementation(project(":api"))
    implementation(project(":integrations"))
    implementation(project(":notifications"))
    implementation(project(":work"))
    implementation(libs.workmanager)

    // OkHttp (mTLS WebSocket client for tunnel — JSSE properly presents client certs)
    implementation(libs.okhttp)
    // Bundled Conscrypt: the TLS stack for every Rouse-owned SSLContext (#865),
    // so both legs negotiate X25519MLKEM768. Scoped provider only -- never
    // installed app-wide (see BundledConscrypt and TlsStack).
    implementation(libs.conscrypt.android)

    implementation(libs.splashscreen)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.material)

    // Koin
    implementation(libs.koin.core)
    implementation(libs.koin.android)
    implementation(libs.koin.compose)

    // DataStore
    implementation(libs.datastore.preferences)

    // Room
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // Distribution-specific dependencies, selected by the `-Pgoogle` flag
    // (issue #467). The Google build links Firebase (FCM wake + Crashlytics) via
    // app/google-services.gradle.kts (applied only under `-Pgoogle`, so no
    // Firebase coordinate appears in any build file that survives into the FOSS
    // build); the FOSS build links UnifiedPush (distributor-based wake) + ACRA
    // (crash reporting via the relay's `POST /crash`) and zero firebase-*
    // artifacts. Both distributions sit behind the same distribution-agnostic
    // Koin seams (BackgroundDelivery, CrashReporter, device-identity providers —
    // see app/src/{google,foss}).
    if (!googleBuild) {
        implementation(libs.unifiedpush.connector)
        implementation(libs.acra.core)
        implementation(libs.acra.http)
    }

    // Health Connect (for HealthConnectIntegration availability check)
    implementation(libs.health.connect)

    // Compose
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.activity.compose)
    implementation(libs.navigation.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    coreLibraryDesugaring(libs.desugar.jdk.libs)

    // Test
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit.rule)
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.mockk)
    testImplementation(libs.okhttp)
    // WorkManager test helpers — `WorkManagerTestInitHelper`, `SynchronousExecutor`,
    // `TestDriver`. Used by the integration-tier scheduling test for
    // [com.rousecontext.work.CertRenewalWorker] (issue #277) to drive periodic
    // / one-time work through to completion without real time passing.
    testImplementation(libs.workmanager.testing)
    // Ktor client used by the integration-test harness to speak to the fixture
    // relay (mirrors the production `createMtlsRelayHttpClient` setup so the
    // real RelayApiClient singleton can run end-to-end against loopback).
    testImplementation(libs.ktor.client.core)
    testImplementation(libs.ktor.client.okhttp)
    testImplementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.ktor.serialization.json)
    testImplementation(libs.kotlinx.serialization.json)

    // On-device tests for third-party providers (#850): run in the debug app's
    // process against the installed `:sample-provider`, and against an
    // in-process provider over a real createSocketPair().
    androidTestImplementation(project(":provider"))
    androidTestImplementation(libs.mcp.sdk.server)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.kotlinx.coroutines.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    // Shared fixture for integration-tier tests that boot the real Rust relay
    // binary. Hosts `TestRelayFixture`, originally from `:core:tunnel:jvmTest`,
    // now extracted so `:app` integration tests (issue #250) can use it without
    // pulling in `:core:tunnel`'s unrelated JUnit5 integration classes.
    testImplementation(project(":core:testfixtures"))
    // The fixture uses `kotlin.test.fail`; surface it here so the integration
    // smoke tests can pattern-match against the same failure messages.
    testImplementation(kotlin("test"))
    // BouncyCastle JSSE — test-scope only. See the comment in
    // `gradle/libs.versions.toml` / issue #262. `AppIntegrationTestHarness`
    // registers the provider at position 1 so synthetic AI-client
    // `SSLSocket`s correctly emit SNI (Conscrypt, Robolectric's default,
    // silently omits it).
    testImplementation(libs.bouncycastle.jsse)
    testImplementation(libs.bouncycastle.prov)
    // The Android AAR's native library cannot load on the host JVM; unit tests
    // run the same org.conscrypt API from the OpenJDK build instead (#865).
    testImplementation(libs.conscrypt.openjdk.uber)
}

// Integration-tier tests that boot the real relay binary and exercise the
// full Koin graph (umbrella issue #247, scaffold issue #250). These tests
// live in the standard Android unit-test source set under the
// `com.rousecontext.app.integration` package but take tens of seconds to run
// and depend on `relay/target/debug/rouse-relay` being built with
// `--features test-mode`.
//
// They are excluded from the default `testDebugUnitTest` run (CI's "unit
// tests" step stays fast) and fronted by a dedicated `:app:integrationTest`
// task so CI can gate them separately. Both tasks are Android `Test` tasks
// on the debug variant, so Kover's auto-discovery picks them up for the
// aggregated coverage report (issue #248). With the distribution flag (issue
// #467) `integrationTest` covers whichever distribution is selected — CI runs
// it once bare (FOSS, incl. the keypair round-trip from src/testFoss) and once
// with `-Pgoogle` (Firebase-backed), so both are exercised end-to-end.
// conscrypt-android's classes need its native library, which only exists for
// Android ABIs. Unit tests (Robolectric and plain JVM) get the identical
// org.conscrypt API from conscrypt-openjdk-uber instead (testImplementation
// above), so drop the AAR from the host-side test classpaths: two copies of
// org.conscrypt.* on one classpath would make the winner order-dependent (#865).
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    exclude(group = "org.conscrypt", module = "conscrypt-android")
}

private val integrationPackage = "com.rousecontext.app.integration"

// Per-distribution test output directories (issue #640).
//
// Distribution is a build FLAG, not a flavor (#467), so `:app:testDebugUnitTest`
// and `:app:integrationTest` keep the same task names across both passes and,
// by default, the same output paths. CI runs each task twice -- bare (FOSS)
// then `-Pgoogle` -- so Gradle cleared the shared results directory at the start
// of the second pass and the FOSS results were gone before either upload step
// ran. Measured on green run 33228348111: the `test-results-xml` artifact held
// 73 `:app` XML files / 614 tests (the `-Pgoogle` pass) where a bare local run
// produces 76 / 623, and the seven FOSS-only classes -- `AcraCrashReporterTest`,
// `FossFgsTypeSelectorTest`, the `UnifiedPush*` suites -- appeared nowhere.
// They ran, they passed, and no record survived.
//
// On a FAILING run the data was preserved by accident (the workflow's `run: |`
// block is `bash -e`, so a red FOSS pass means the `-Pgoogle` line never
// executes). What was lost is the GREEN-run audit trail, which is the whole
// reason #637 uploads the XML unconditionally.
//
// Fixed at the source rather than by copying directories aside in the workflow:
// one declaration covers every consumer (both workflows, Kover, a developer
// reading `app/build/`), and it keeps each pass's outputs as real, separately
// tracked Gradle outputs instead of a shell `cp` that only one of the two
// workflows would remember to make.
//
// The workflows' `**/build/test-results/**/*.xml` and `**/build/reports/tests/`
// globs are unchanged -- both still match one level deeper.
private val distributionSlug = if (googleBuild) "google" else "foss"

// Registered from `afterEvaluate`, and that is load-bearing rather than
// cargo-culted. AGP creates its unit-test tasks in its own `afterEvaluate` and
// sets `reports.junitXml.outputLocation` / `reports.html.outputLocation` from a
// `TaskProvider.configure {}` registered there, so a plain top-level
// `tasks.withType<Test>().configureEach {}` in this script is registered
// EARLIER and is silently overwritten at realization time. Measured: with the
// same three `set(...)` calls in the top-level block, `binaryResultsDirectory`
// moved (nothing else sets it) while both report locations resolved back to
// AGP's defaults --
//
//   DBG testDebugUnitTest junitXml=.../app/build/test-results/testDebugUnitTest
//   DBG testDebugUnitTest html=.../app/build/reports/tests/testDebugUnitTest
//   DBG testDebugUnitTest binary=.../app/build/test-results/testDebugUnitTest/foss/binary
//
// -- i.e. a change that looks applied, builds green, and does nothing: the
// failure mode all four of the issues in this PR are about. This block runs
// after AGP's, so its `set(...)` is the last one to win. It also still reaches
// the hand-registered `integrationTest`, which AGP never touches.
afterEvaluate {
    tasks.withType<Test>().configureEach {
        // See the note above (#640): each distribution gets its own results and
        // reports tree, so the bare (FOSS) pass survives the `-Pgoogle` pass
        // that follows it instead of being cleared by it.
        reports.junitXml.outputLocation.set(
            layout.buildDirectory.dir("test-results/$name/$distributionSlug")
        )
        reports.html.outputLocation.set(
            layout.buildDirectory.dir("reports/tests/$name/$distributionSlug")
        )
        binaryResultsDirectory.set(
            layout.buildDirectory.dir("test-results/$name/$distributionSlug/binary")
        )
    }
}

tasks.withType<Test>().configureEach {
    // Cheap backstop for the stubborn single-JVM `TestMainDispatcher` leak flake
    // (#376): retry only the FAILED tests in a fresh JVM, so an intermittent
    // leak-induced failure passes on the isolated retry while a real
    // deterministic failure still fails every attempt (no masking). Only kicks
    // in on failure, so the green path is unaffected — far cheaper than the ~7x
    // `forkEvery = 1` isolation tax.
    retry {
        maxRetries.set(2)
        failOnPassedAfterRetry.set(false)
    }
    // Pin JCA's XDH services to SunEC in test JVMs (#971). Robolectric installs
    // the test classpath's Conscrypt (2.10.0, forced up from Robolectric's own
    // 2.5.2 by #865) at JCA priority 1 and never removes it. Conscrypt 2.10's
    // XDH KeyPairGenerator rejects NamedParameterSpec, which is exactly what the
    // JDK's SunJSSE passes for an X25519 key share -- so once any Robolectric
    // test has run, Robolectric's own HTTPS fetch of an uncached
    // android-all-instrumented jar dies with "Could not generate XDH keypair".
    // Conscrypt's TLS uses BoringSSL directly and never looks these up.
    // TestJvmXdhProviderTest guards this.
    jvmArgumentProviders.add(
        JavaSecurityPropertiesArg(layout.projectDirectory.file("test-jvm.security").asFile)
    )
    // Roborazzi goldens are an INPUT of the suite that compares them (#636).
    //
    // Without this, `verifyRoborazziDebug` has a false-green mode that is worse
    // than no gate: corrupt a committed PNG, run the verify task WITHOUT
    // clearing `build/`, and it exits 0. `:app:testDebugUnitTest` was
    // `UP-TO-DATE` and never ran -- a changed file under `app/screenshots/` was
    // not a declared input, so Gradle correctly concluded nothing had changed
    // -- and the verify then had no fresh results to compare. The task the gate
    // depends on skipped, and the skip reported success. CI is unaffected (it
    // checks out fresh); every LOCAL verification is exposed, which is exactly
    // the evidence agents and reviewers run before pushing.
    //
    // Both golden trees `:app` renders into are declared, because
    // `:app:verifyRoborazziDebug` compares both:
    //   * `app/screenshots/`  -- the browsable gallery (ScreenScreenshotTest,
    //     SwitchRowScreenshotTest, BackgroundDeliveryScreenshotTest)
    //   * `fastlane/.../phoneScreenshots/` -- the F-Droid store listing
    //     (ListingScreenshotTest, which captures via a `../fastlane/...` path)
    // Declaring only the first would leave the listing goldens with the same
    // hole this closes.
    //
    // `PathSensitivity.RELATIVE` so the declaration hashes CONTENT under a
    // relative path, not absolute paths: ordinary runs that touch no golden
    // still report UP-TO-DATE, and the entries stay portable across checkout
    // locations and cacheable.
    if (name == "testDebugUnitTest") {
        inputs.dir(layout.projectDirectory.dir("screenshots"))
            .withPropertyName("roborazziGalleryGoldens")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.dir(
            rootProject.layout.projectDirectory.dir(
                "fastlane/metadata/android/en-US/images/phoneScreenshots"
            )
        )
            .withPropertyName("roborazziListingGoldens")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }

    // The fast `testDebugUnitTest` run stays lean by excluding the slow
    // relay-backed integration scenarios, which run via `integrationTest`.
    if (name == "testDebugUnitTest") {
        filter {
            excludeTestsMatching("$integrationPackage.*")
            // Gradle's default, restated so it cannot drift back (issue #632).
            //
            // WHY IT WAS `false`, since flipping a value someone set deserves an
            // answer: it arrived with `integrationTest` in #258/#250, on BOTH
            // filters, in the same hunk, with no comment and no mention in the
            // commit message -- and nothing in the repo has ever depended on it.
            //   * The patterns here are static package globs that always match:
            //     this exclude, and `integrationTest`'s include below.
            //   * No workflow step passes `--tests` at all. The only `--tests`
            //     strings under `.github/` are prose inside comments.
            //   * `:core:tunnel`'s own `integrationTest` never set it, so it has
            //     had Gradle's strict default all along -- and the documented
            //     recipe in `docs/agent-quickstart.md`
            //     (`:core:tunnel:integrationTest --tests '*OAuthEndToEndTest*'`)
            //     works fine against it. `:app` was the only outlier.
            // It reads as a defensive default copied in with a new task, not a
            // requirement.
            //
            // What it cost: `--tests` with a pattern matching nothing printed
            // BUILD SUCCESSFUL and exited 0 having run ZERO tests, which is
            // indistinguishable from a full green suite -- the near-miss on
            // #626, where the author ran a filter that matched nothing and
            // caught it only by checking the count by hand. A misspelled TASK
            // name hard-errors; a misspelled TEST name did not.
            //
            // If some future caller genuinely needs a filter that may match
            // nothing, the opt-out belongs on that caller -- its own `Test`
            // task, or this line re-set to `false` with the reason written down
            // -- rather than on the shared default for everyone.
            isFailOnNoMatchingTests = true
        }
    }
}

tasks.register<Test>("integrationTest") {
    group = "verification"
    description =
        "Runs `$integrationPackage.*` tests against the real relay binary. " +
        "Requires `cd relay && cargo build --features test-mode` first."

    // Reuse everything about `testDebugUnitTest` (Robolectric runtime, compiled
    // test classes, android resources, JVM args) — we just want a different
    // filter applied to the same test task classpath. The selected distribution
    // (issue #467) determines which `DistributionModule` and distribution test
    // source set are live: bare = FOSS (keypair device identity, zero Firebase,
    // incl. the keypair round-trip from src/testFoss); `-Pgoogle` = Firebase.
    val source = tasks.named<Test>("testDebugUnitTest").get()
    testClassesDirs = source.testClassesDirs
    classpath = source.classpath
    systemProperty("repo.root", rootProject.projectDir.absolutePath)
    // Mirror Robolectric graphics config from `testOptions.unitTests.all`.
    systemProperty("robolectric.graphicsMode", "NATIVE")

    filter {
        includeTestsMatching("$integrationPackage.*")
        // See the note on `testDebugUnitTest` above (issue #632). Same
        // unexplained default, same silent-zero-tests hazard -- and worse here,
        // because this task exists to run the relay-backed scenarios and a
        // filter that selected none of them would report a green integration
        // tier that ran nothing.
        isFailOnNoMatchingTests = true
    }

    useJUnit()

    // Integration tests are I/O-heavy (relay subprocess + real TLS + cert
    // generation) so fail if something hangs instead of wedging CI.
    timeout.set(Duration.ofMinutes(10L))
}

// Disable baseline profile ArtProfile tasks. Compose pulls in profileinstaller
// transitively, which adds non-deterministic baseline.prof generation that
// breaks F-Droid reproducible builds.
tasks.matching { it.name.contains("ArtProfile") }.configureEach {
    enabled = false
}

/**
 * Passes `-Djava.security.properties=<file>` to a test JVM, declaring the file
 * as a content-hashed input (not an absolute-path string) so the test task
 * stays up-to-date-correct and relocatable.
 */
class JavaSecurityPropertiesArg(
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    val file: File
) : CommandLineArgumentProvider {
    override fun asArguments(): List<String> =
        listOf("-Djava.security.properties=${file.absolutePath}")
}
