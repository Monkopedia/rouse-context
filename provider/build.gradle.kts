import com.vanniktech.maven.publish.AndroidSingleVariantLibrary
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.SourcesJar
import java.time.Duration
import org.gradle.api.publish.maven.plugins.MavenPublishPlugin
import org.gradle.api.publish.maven.tasks.GenerateMavenPom
import org.gradle.api.publish.maven.tasks.PublishToMavenLocal
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.api.publish.plugins.PublishingPlugin
import org.gradle.api.publish.tasks.GenerateModuleMetadata

// `:provider` — the library a third-party app links to expose an MCP server
// to Rouse Context (issue #849, design #843).
//
// It carries the WHOLE provider contract (the `IMcpProvider` AIDL, the intent
// action, the bind permission name, the meta-data keys and the protocol
// version) plus the base service and the socket transport. Rouse's host side
// (#850) depends on this same module for the contract, so the two halves can
// never disagree about a constant.
//
// Deliberately depends on the MCP Kotlin SDK directly and NOT on `:core:mcp`:
// this artifact is published to Maven Central (#853), and `:core:mcp` is
// Rouse-internal.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kover)
    alias(libs.plugins.vanniktech.publish)
}

// Maven coordinates. The major version tracks the provider protocol version
// (`McpProviderContract.PROTOCOL_VERSION`), per the owner's decision on #843.
// `.github/workflows/provider-publish.yml` refuses to publish unless the
// `provider-v<version>` tag it runs on equals this value (#853).
group = "com.rousecontext"
version = "1.0.0"

// Opt-in local DEBUG artifact (#936): `-PproviderDebugLocal=true` publishes the
// debug variant, which pins the debug Rouse signing key and bind permission
// (`src/debug/.../VariantPins.kt`), as `<version>-debug-local`, for other apps'
// local runs against debug Rouse. The build only lets it go to Maven Local (any
// directory `-Dmaven.repo.local` names): see the guard below the
// `mavenPublishing` block for what that does and does not stop. Unset, nothing
// here changes.
val providerDebugLocal = providers.gradleProperty("providerDebugLocal").orNull == "true"
if (providerDebugLocal) {
    version = "$version-debug-local"
}

android {
    namespace = "com.rousecontext.provider"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        aidl = true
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

dependencies {
    // `api`: a provider's `createServer()` returns an SDK `Server`, so the SDK
    // types are part of this library's public surface.
    api(libs.mcp.sdk.server)
    implementation(libs.kotlinx.coroutines.core)
    // `api`: McpProviderService extends LifecycleService.
    api(libs.androidx.lifecycle.service)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mcp.sdk.client)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)

    // On-device: this library's own test APK is a separate, non-Rouse app,
    // which makes it the "foreign caller" for the cross-app refusal test.
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}

tasks.withType<Test>().configureEach {
    // Backstop behind the per-test JUnit Timeout rules: a hung socket test must
    // fail the build, not stall CI.
    timeout.set(Duration.ofMinutes(10))
}

// Publishing (#853): the vanniktech plugin, as in the owner's other libraries
// (sdbus-kotlin, lsp-kotlin, ksrpc), uploading through the Central Portal.
//
// Only this module applies the plugin, so `:sample-provider` and every other
// module stay unpublished.
//
// Signing is off unless `RELEASE_SIGNING_ENABLED=true` is set, so
// `publishToMavenLocal` works with no secrets. The publish workflow sets it and
// hands the key over in memory: `signingInMemoryKey` and
// `signingInMemoryKeyPassword`, as `ORG_GRADLE_PROJECT_*` environment variables.
// Central credentials arrive the same way, as `mavenCentralUsername` and
// `mavenCentralPassword`. Don't call `signAllPublications()` here; the property
// already does (see ksrpc's compiler/plugin/build.gradle.kts).
mavenPublishing {
    configure(
        AndroidSingleVariantLibrary(
            javadocJar = JavadocJar.Javadoc(),
            sourcesJar = SourcesJar.Sources(),
            variant = if (providerDebugLocal) "debug" else "release"
        )
    )
    coordinates("com.rousecontext", "provider", project.version.toString())

    pom {
        name.set("Rouse Context provider")
        description.set(
            "Expose an MCP server from your Android app to Rouse Context " +
                "over a bound service and a socket."
        )
        url.set("https://github.com/Monkopedia/rouse-context")
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("monkopedia")
                name.set("Jason Monk")
                email.set("monkopedia@gmail.com")
            }
        }
        scm {
            url.set("https://github.com/Monkopedia/rouse-context")
            connection.set("scm:git:git://github.com/Monkopedia/rouse-context.git")
            developerConnection.set("scm:git:ssh://git@github.com/Monkopedia/rouse-context.git")
        }
    }

    publishToMavenCentral(automaticRelease = true)
}

// The debug-local artifact trusts the debug Rouse key, which is not a release
// secret, so with the property set the build refuses to run unless the whole
// command line is on an allow-list:
// - the tasks are exactly `publishToMavenLocal` (or
//   `:provider:publishToMavenLocal`): no other task, no task option;
// - no `-x`, no `-I`/`--init-script`, no `--include-build`, no
//   `-c`/`--settings-file`, no `-b`/`--build-file`, no `-p` other than this
//   root, and no `-g`/`--gradle-user-home` other than the default one;
// - this is the root build, not one included by another build.
// Second layer: any publishing task in the graph other than the Maven Local
// ones (`PublishToMavenRepository`, or the `publishing` group) also fails the
// build before anything runs.
//
// Limits: this catches command-line mistakes and the injection forms listed
// above. It does not stop anything that controls the JVM or its environment:
// `GRADLE_USER_HOME` set in the environment (and the `init.d` or
// `gradle.properties` in it), `org.gradle.jvmargs`/`GRADLE_OPTS`/
// `JAVA_TOOL_OPTIONS` (e.g. a `-javaagent`), `org.gradle.java.home`, or
// `--scan` (which applies the Develocity plugin). Nor does it stop code already
// in the Gradle user home's `init.d` (setup-gradle installs some on CI, so
// their presence can't be refused), edits to the build or settings files, or a
// modified Gradle distribution. And `-Dmaven.repo.local` can point Maven Local
// at any directory. An artifact made any of these ways would still say
// `-debug-local`. provider-publish.yml's refusal of a `-debug-local` version
// covers the CI publish path only.
//
// ci.yml asserts both layers ("Debug-local provider cannot be published
// remotely").
if (providerDebugLocal) {
    val start = gradle.startParameter
    val allowed = setOf(
        MavenPublishPlugin.PUBLISH_LOCAL_LIFECYCLE_TASK_NAME,
        ":provider:${MavenPublishPlugin.PUBLISH_LOCAL_LIFECYCLE_TASK_NAME}"
    )
    val defaultUserHome = System.getenv("GRADLE_USER_HOME")?.let(::File)
        ?: File(System.getProperty("user.home"), ".gradle")
    val problems = buildList {
        if (start.taskNames.isEmpty() || !allowed.containsAll(start.taskNames)) {
            add("requested ${start.taskNames}, only one of $allowed is allowed")
        }
        if (start.excludedTaskNames.isNotEmpty()) add("-x ${start.excludedTaskNames}")
        if (start.initScripts.isNotEmpty()) add("init script ${start.initScripts}")
        if (start.includedBuilds.isNotEmpty()) add("--include-build ${start.includedBuilds}")
        // Deprecated, and `-c`/`-b` go away in Gradle 9: drop these two
        // checks then. Until then a `-c` file could fake any marker the
        // settings set, so only StartParameter tells the truth.
        @Suppress("DEPRECATION")
        start.settingsFile?.let { add("--settings-file $it") }
        @Suppress("DEPRECATION")
        start.buildFile?.let { add("--build-file $it") }
        val root = projectDir.parentFile.canonicalFile
        val settingsDir = layout.settingsDirectory.asFile.canonicalFile
        if (rootDir.canonicalFile != root || settingsDir != root) {
            add("build root $rootDir, settings in $settingsDir; expected $root")
        }
        start.projectDir?.takeIf { it.canonicalFile != root }?.let { add("--project-dir $it") }
        if (start.gradleUserHomeDir.canonicalFile != defaultUserHome.canonicalFile) {
            add("--gradle-user-home ${start.gradleUserHomeDir}")
        }
        if (gradle.parent != null) add("included by another build")
    }
    if (problems.isNotEmpty()) {
        throw GradleException(debugLocalRefusal(problems.joinToString("; ")))
    }
    gradle.taskGraph.whenReady {
        val remote = allTasks.filter { task ->
            task is PublishToMavenRepository ||
                (
                    task.group == PublishingPlugin.PUBLISH_TASK_GROUP &&
                        task !is PublishToMavenLocal &&
                        task !is GenerateMavenPom &&
                        task !is GenerateModuleMetadata &&
                        task.name != MavenPublishPlugin.PUBLISH_LOCAL_LIFECYCLE_TASK_NAME
                    )
        }
        if (remote.isNotEmpty()) {
            throw GradleException(debugLocalRefusal(remote.joinToString { it.path }))
        }
    }
}

fun debugLocalRefusal(detail: String) =
    "-PproviderDebugLocal=true builds the DEBUG provider, which pins the debug Rouse key; " +
        "it may only go to Maven Local, by running publishToMavenLocal alone. Refusing: $detail"
