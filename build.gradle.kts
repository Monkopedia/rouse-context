import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.detekt)
    alias(libs.plugins.roborazzi) apply false
    alias(libs.plugins.google.services) apply false
    alias(libs.plugins.firebase.crashlytics) apply false
    alias(libs.plugins.kover)
    alias(libs.plugins.vanniktech.publish) apply false
    alias(libs.plugins.animalsniffer) apply false
}

// The JVM-only KMP modules that ship inside the APK (minSdk 24). Android lint
// cannot cover them (#866): its NewApi detector returns no handler for a
// project that is not an Android project, and with partial analysis that is
// the KMP module itself, so `:app`'s `checkDependencies` sees nothing. (Measured
// on AGP 8.13.2: `com.android.lint` applied to `:core:tunnel`, an unguarded API
// 29 call added, `:app:lintDebug` with `checkDependencies = true` reported "No
// issues found".) `:core:testfixtures` is test-only and does not ship.
val apkJvmModules = setOf(":core:tunnel", ":core:mcp", ":core:bridge")

subprojects {
    apply(plugin = "org.jlleitschuh.gradle.ktlint")

    configure<org.jlleitschuh.gradle.ktlint.KtlintExtension> {
        android.set(true)
        outputColorName.set("RED")
    }

    // CI's NewApi gate (#959): `./gradlew lintDebug -PlintNewApiOnly` narrows
    // Android lint to NewApi in every Android module. minSdk is 24, and an
    // unguarded API 29 call (AppOpsManager.unsafeCheckOpNoThrow) crashed API
    // 24-28 phones because nothing in CI ran Android lint. Full lint is not
    // gated (it has unrelated pre-existing errors, #717); without the
    // property, local lint behaves as before.
    val newApiOnly = providers.gradleProperty("lintNewApiOnly").isPresent
    val configureLint: com.android.build.api.dsl.Lint.() -> Unit = {
        if (newApiOnly) checkOnly += "NewApi"
    }
    pluginManager.withPlugin("com.android.application") {
        extensions.configure<com.android.build.api.dsl.ApplicationExtension> { lint(configureLint) }
    }
    pluginManager.withPlugin("com.android.library") {
        extensions.configure<com.android.build.api.dsl.LibraryExtension> { lint(configureLint) }
    }

    if (path in apkJvmModules) {
        pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") { configureAndroidApiCheck() }
    }
}

/**
 * `checkAndroidApi` (#866): checks this module's compiled main classes against
 * the Android API 24 signature with Animal Sniffer, the bytecode counterpart of
 * lint's NewApi for modules lint cannot see. CI runs it in the "Android lint
 * (NewApi)" job.
 *
 * The APK is dexed by D8 with core library desugaring, so the raw signature
 * over-reports. Three layers of exemptions:
 * - The signature is API 24 plus the `java.time` classes of the app's
 *   desugar_jdk_libs (#965). Below API 26 the library's desugar.json rewrites
 *   every `java.time` type to the library's own copy (`j$.time`), so exactly
 *   the members that copy has are safe. A later JDK addition it lacks
 *   (`Duration.isPositive()`, `DateTimeFormatter.localizedBy`, `InstantSource`)
 *   fails the check.
 * The other two were checked against D8's output (`d8 --min-api 24
 * --desugared-lib` + dexdump, see #866):
 * - `ignore`: `java.util.Base64`, which desugar_jdk_libs supplies whole.
 * - `config/animalsniffer/android-api-24-allowlist.txt`: single references D8
 *   rewrites, or that are safe where they sit. Anything else fails the build.
 *
 * A call guarded by an SDK check is invisible to a bytecode checker: mark the
 * guarded function `@IgnoreJRERequirement` (see `ServerAlpn.setViaSslParameters`).
 */
fun Project.configureAndroidApiCheck() {
    apply(plugin = "ru.vyarus.animalsniffer")
    configure<ru.vyarus.gradle.plugin.animalsniffer.AnimalSnifferExtension> {
        // The violations are judged against the allowlist below, not here.
        isIgnoreFailures = true
        ignore("java.util.Base64*")
    }
    val androidSignature = configurations.create("androidApiSignature") {
        isCanBeConsumed = false
        isTransitive = false
    }
    val desugarLibrary = configurations.create("desugarJdkLibs") {
        isCanBeConsumed = false
        isTransitive = false
    }
    dependencies {
        androidSignature.name(rootProject.libs.android.signature.api24) {
            artifact { type = "signature" }
        }
        // The same artifact `:app` passes to coreLibraryDesugaring.
        desugarLibrary.name(rootProject.libs.desugar.jdk.libs)
    }
    val desugaredTime = tasks.register<Sync>("extractDesugaredJavaTime") {
        from(zipTree(desugarLibrary.elements.map { it.single().asFile })) {
            include("java/time/**")
        }
        into(layout.buildDirectory.dir("animalsniffer/desugared-java-time"))
    }
    val signature = tasks.register<ru.vyarus.gradle.plugin.animalsniffer.signature.BuildSignatureTask>(
        "androidApiDesugaredSignature"
    ) {
        signatures(androidSignature)
        files(desugaredTime)
        outputName = "android-api-24-desugared"
    }
    val allowlist = rootProject.layout.projectDirectory.file(
        "config/animalsniffer/android-api-24-allowlist.txt"
    )
    // The positive control (#969): the plugin's worker catches every exception,
    // logs "Failed to check signatures" and returns, so a broken check reports
    // nothing and passes. The canary always has a violation, so a report
    // without it means the check did not run to completion. It is compiled
    // apart from the module's classes and only added to the sniffer's input.
    // The sniffer reads its input sorted by absolute path, and an error aborts
    // the rest, so the directory sorts after build/classes: an error on any
    // module class also loses the canary.
    val canary = tasks.register<JavaCompile>("compileAnimalSnifferCanary") {
        source(rootProject.layout.projectDirectory.dir("config/animalsniffer/canary"))
        classpath = files()
        destinationDirectory.set(layout.buildDirectory.dir("zz-animalsniffer-canary"))
        options.release.set(8)
        options.compilerArgs.add("-Xlint:-options")
    }
    tasks.withType<ru.vyarus.gradle.plugin.animalsniffer.AnimalSniffer>().configureEach {
        animalsnifferSignatures = files(signature.map { it.outputFiles })
        // The plugin writes the report only when it finds something and never
        // deletes it, so a fixed module would keep failing on a stale one.
        doFirst {
            (this as ru.vyarus.gradle.plugin.animalsniffer.AnimalSniffer).reports.text.outputLocation
                .get().asFile.delete()
        }
    }
    // After the plugin's registration action, which sets `source`; the task
    // exists once the module's build script has declared the jvm target.
    afterEvaluate {
        tasks.named<ru.vyarus.gradle.plugin.animalsniffer.AnimalSniffer>("animalsnifferJvmMain") {
            // A file collection: the plugin keeps the raw argument, and a task
            // cannot be stored in the configuration cache.
            source(files(canary.flatMap { it.destinationDirectory }))
            // Reported as `animalsniffer.Canary:<line>`, like the module's classes.
            sourcesDirs = sourcesDirs + rootProject.files("config/animalsniffer/canary")
        }
    }
    tasks.register<CheckAndroidApi>("checkAndroidApi") {
        // Registered by the plugin once the KMP jvm target exists, so look it up here.
        val sniffer = tasks.named<ru.vyarus.gradle.plugin.animalsniffer.AnimalSniffer>("animalsnifferJvmMain")
        dependsOn(sniffer)
        this.allowlist.set(allowlist)
        // The plugin writes the report only when it finds something, which a
        // finished run always does: the canary.
        report.from(sniffer.map { it.reports.text.outputLocation.get().asFile })
        canaryClass.set("animalsniffer.Canary")
        summary.set(layout.buildDirectory.file("reports/animalsniffer/checkAndroidApi.txt"))
    }
}

/**
 * Judges an Animal Sniffer report against the allowlist (#866). Typed, with
 * declared inputs and outputs, so it is configuration-cache safe (#965).
 */
abstract class CheckAndroidApi : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val allowlist: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val report: ConfigurableFileCollection

    /** The class whose violations must end the report (#969). */
    @get:Input
    abstract val canaryClass: Property<String>

    @get:OutputFile
    abstract val summary: RegularFileProperty

    init {
        group = "verification"
        description = "Fails on Android API calls above minSdk 24 in this module's main classes (#866)."
    }

    @TaskAction
    fun check() {
        val allowlistFile = allowlist.get().asFile
        val allowed = allowlistFile.readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        val reportLines = report.files.filter { it.isFile }
            .flatMap { file -> file.readLines().filter { it.isNotBlank() } }
        // The canary is read last, so a run that stopped early lacks it (#969).
        val isCanary = { line: String -> line.startsWith(canaryClass.get() + ":") }
        if (reportLines.isEmpty() || !isCanary(reportLines.last())) {
            throw GradleException(
                "Animal Sniffer did not finish: its report ${report.files} does not end with the " +
                    "canary ${canaryClass.get()}, which always has a violation. The plugin logs the " +
                    "real error as \"Failed to check signatures\" in the animalsnifferJvmMain output (#969)."
            )
        }
        val lines = reportLines.filterNot(isCanary)
        val violations = lines.filter { "Undefined reference:" in it }
        // A report this parser cannot read must not pass as clean.
        if (violations.size != lines.size) {
            throw GradleException(
                "Unrecognised lines in ${report.files}:\n" + (lines - violations.toSet()).joinToString("\n")
            )
        }
        val unexpected = violations.filterNot { line ->
            allowed.any { entry -> allowlistMatches(entry, line) }
        }
        if (unexpected.isNotEmpty()) {
            throw GradleException(
                "Android API calls above minSdk 24 (#866). Guard them, or if D8 " +
                    "desugars them, add them to $allowlistFile:\n" +
                    unexpected.joinToString("\n") { "  $it" }
            )
        }
        val result = "checkAndroidApi: ${violations.size} allowlisted, 0 unexpected"
        summary.get().asFile.writeText(result + "\n")
        logger.lifecycle(result)
    }

    /**
     * An allowlist entry is `<reference>` or `<reference> @ <class>:<line>`, where
     * `<reference>` is the text after "Undefined reference: " in the report line.
     */
    private fun allowlistMatches(entry: String, reportLine: String): Boolean {
        val reference = entry.substringBefore(" @ ").trim()
        val site = entry.substringAfter(" @ ", "").trim()
        val (lineSite, lineReference) = reportLine.split("Undefined reference:", limit = 2).map { it.trim() }
        return lineReference == reference && (site.isEmpty() || lineSite == site)
    }
}

// Pin the default timezone of every test JVM (issue #633).
//
// Screenshot goldens render wall-clock timestamps through *display* formatters
// that follow the JVM default zone (`DisplayDateFormat`, which reads
// `ZoneId.systemDefault()` and `Locale.getDefault()` on every call). Device-local
// time is the correct product behaviour there and is deliberately preserved, but
// it makes a recorded golden host-dependent: the same tree recorded in
// `America/New_York` renders `06:40` where a UTC CI runner renders `10:40`,
// so `verifyRoborazziDebug` fails for reasons unrelated to UI correctness.
// The goldens are deterministic per host and host-dependent across hosts, which
// is why re-recording never fixed it — see #633.
//
// Pinned as a JVM system property rather than a per-suite JUnit rule on purpose.
// `-Duser.timezone` is in effect before any class loads and applies to every
// test task in the tree, so it cannot be out-ordered by class initialization and
// it cannot be forgotten by the next screenshot test either. That ordering point
// used to be load-bearing: until #635 the affected formatters were
// `SimpleDateFormat` statics that captured the default zone at *construction*,
// so a `TimeZone.setDefault` from `@Before` could run after an earlier test in
// the same JVM had already initialized them. #635 replaced them with immutable
// `DateTimeFormatter`s that resolve zone and locale per call, so the ordering
// hazard is gone — but the pin is not redundant, because the goldens still
// render device-local time and would still track the recorder's host without it.
//
// Applied to every test task in every module rather than only the screenshot
// suites: CI already runs the whole suite under UTC and it is green, so this
// adds no new failure mode — it only makes every other host reproduce CI. A
// test that genuinely needs a particular zone can still set one explicitly
// (`TimeZone.setDefault`, Robolectric `@Config`); what no test may rely on is
// the *host's* ambient zone, which is precisely the defect being closed.
subprojects {
    tasks.withType<Test>().configureEach {
        systemProperty("user.timezone", "UTC")

        // Make a failing test's MESSAGE reach the job log (issue #641).
        //
        // `testLogging.exceptionFormat` was unset repo-wide, so Gradle's
        // default `SHORT` applied and every CI failure logged
        //
        //     java.lang.AssertionError at SomeTest.kt:14
        //
        // -- the file and line, and nothing about what was actually asserted.
        // `FULL` logs the exception's message and its stack trace instead.
        //
        // Why the log rather than (only) the XML artifact #631 added: the job
        // log is the ONE record that survives every failure mode. Gradle writes
        // no XML, no HTML and no `results.bin` for a Test task killed by its own
        // `timeout.set(...)` -- the actual cause of run 33135432024's
        // undiagnosable `:app:integrationTest` failures -- and artifacts expire
        // while logs stay with the run.
        //
        // Configured HERE, on `tasks.withType<Test>` in every subproject,
        // because the test tasks are created in three different places and no
        // single one of them reaches all three: AGP's variant unit tests
        // (`testDebugUnitTest`), the Kotlin JVM plugin's `jvmTest`, and the
        // hand-registered `integrationTest` tasks in `:app` and `:core:tunnel`.
        // `android.testOptions.unitTests.all` reaches only the first -- the same
        // trap `robolectric.graphicsMode` and #633's timezone pin above both had
        // to work around by hand.
        //
        // `events(FAILED)` is Gradle's own default at the lifecycle log level
        // and is restated only so the exception format has something to attach
        // to; nothing is logged for a passing or skipped test, so a green run's
        // log volume is unchanged.
        testLogging {
            events(TestLogEvent.FAILED)
            exceptionFormat = TestExceptionFormat.FULL
            showStackTraces = true
            showCauses = true
        }
    }
}

// Kover aggregation. The root project collects coverage from every production
// module listed below; each module also applies the plugin (see their
// build.gradle.kts) so Kover can instrument their test source sets. This
// includes all current JVM / Android unit test source sets plus the
// `:core:tunnel:integrationTest` task, which exercises real relay code paths
// (e.g. `LazyMtlsKeyManager.chooseClientAlias`) that unit tests don't cover.
//
// No `koverVerify` rule — report-only for now per issue #248.
val coveredProjects = listOf(
    ":app",
    ":core:tunnel",
    ":core:mcp",
    ":core:bridge",
    ":api",
    ":notifications",
    ":work",
    ":integrations",
    // Third-party provider library (#849). `:sample-provider` is a test
    // fixture app, deliberately not covered.
    ":provider",
)

dependencies {
    coveredProjects.forEach { path ->
        kover(project(path))
    }
}

// Exclude Android `testReleaseUnitTest` tasks from Kover. CI only runs debug
// unit tests (release variant tests have never been configured to work, e.g.
// Roborazzi screenshot tests in :notifications), so Kover's default behaviour
// of triggering both debug + release unit test tasks would fail. The debug
// variant's instrumented test results are sufficient since production code is
// identical between variants for coverage purposes.
subprojects {
    plugins.withId("org.jetbrains.kotlinx.kover") {
        extensions.configure<kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension>("kover") {
            currentProject {
                instrumentation {
                    // Release-variant unit tests have never been configured to
                    // work (e.g. Roborazzi screenshot tests). Every module —
                    // including `:app`, now that distribution is a flag rather
                    // than a flavor (#467) — exposes the plain
                    // `testReleaseUnitTest` task again, so a single exclusion
                    // covers them all.
                    disabledForTestTasks.add("testReleaseUnitTest")
                }
            }
        }
    }
}

kover {
    reports {
        filters {
            excludes {
                // Generated Android build metadata
                classes("*.BuildConfig")
                classes("*.BuildConfig\$*")
                // Compose singletons + lambda classes generated by the compose compiler
                classes("*ComposableSingletons*")
                classes("*_ComposableKt*")
                classes("*.*\$ComposeLambda*")
                // kotlinx.serialization generated serializers/companions
                classes("*\$\$serializer")
                classes("*\$\$serializer\$*")
                // Hilt / Koin generated glue (future-proof; Hilt isn't wired today)
                classes("*_HiltModules*")
                classes("Hilt_*")
                classes("*_Factory")
                classes("*_Factory\$*")
                classes("*_MembersInjector")
                classes("*_MembersInjector\$*")
                classes("*ComponentManager*")
                // Room generated DAOs / databases
                classes("*_Impl")
                classes("*_Impl\$*")
                // Debug-only ContentProvider exposing adb-driven test hooks. Built
                // only in debug variants; not exercised by unit/integration tests.
                classes("com.rousecontext.app.testing.*")
                // `debug` flavor source set — debug-only receivers, Koin modules,
                // and stubs. Not present in release builds.
                classes("com.rousecontext.app.debug.*")
                // Compose screen destination glue. Testing requires an Espresso /
                // Paparazzi / Roborazzi harness, out of scope for JVM-tier coverage.
                classes("com.rousecontext.app.ui.navigation.destinations.*")
                // Trivial Firebase static-call wrappers introduced solely to make
                // callers testable by hiding FirebaseAuth / FirebaseMessaging
                // singletons behind interfaces. The wrappers themselves are the
                // Firebase boundary and can't be meaningfully tested at the JVM tier.
                classes("com.rousecontext.app.auth.Firebase*")
            }
        }
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom("$rootDir/config/detekt/detekt.yml")
    baseline = file("$rootDir/config/detekt/baseline.xml")
    source.setFrom(
        subprojects.map { "${it.projectDir}/src" }
    )
}
