import java.time.Duration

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
    `maven-publish`
}

// Maven coordinates. The major version tracks the provider protocol version
// (`McpProviderContract.PROTOCOL_VERSION`), per the owner's decision on #843.
// Publishing itself (Sonatype credentials, signing, workflow) is #853; this
// only makes the module publishable — `publishToMavenLocal` works today.
group = "com.rousecontext"
version = "1.0.0"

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

    publishing {
        singleVariant("release") {
            withSourcesJar()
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

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
                groupId = "com.rousecontext"
                artifactId = "provider"
                version = project.version.toString()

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
                        }
                    }
                    scm {
                        url.set("https://github.com/Monkopedia/rouse-context")
                        connection.set("scm:git:https://github.com/Monkopedia/rouse-context.git")
                        developerConnection.set(
                            "scm:git:ssh://git@github.com/Monkopedia/rouse-context.git"
                        )
                    }
                }
            }
        }
    }
}
