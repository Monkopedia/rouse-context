#!/usr/bin/env bash
# Regenerates gradle/verification-metadata.xml and gradle/verification-keyring.keys
# (Gradle dependency verification, #870). Run it after ANY dependency or plugin
# change: a version bump in gradle/libs.versions.toml, a new library, a new
# Gradle plugin, an AGP/Kotlin upgrade, or a Gradle wrapper bump.
#
# WHY A SCRIPT
# ------------
# Gradle only records artifacts that the invoked tasks actually resolve. CI runs
# many task sets (both distributions, lint, detekt, ktlint, kover, tests, the
# release bundle, the :provider publication), and an artifact that only one of
# them pulls in fails THAT job with "Dependency verification failed". So this
# runs a superset: every resolvable configuration in every project (via
# scripts/resolve-all-dependencies.gradle) plus the CI task list, once bare
# (FOSS) and once with -Pgoogle.
#
# It regenerates from scratch (stale entries for versions no longer used are
# dropped) in a FRESH Gradle user home, so the checksums come from the remote
# repositories, not from whatever is in your local ~/.gradle cache.
#
# REVIEWING THE RESULT
# --------------------
# `git diff gradle/` after running. Every new component should be one you meant
# to add. A changed checksum or key for an UNCHANGED version is a red flag:
# stop and investigate, do not commit it.
#
# USAGE
# -----
#   JAVA_HOME=/usr/lib/jvm/java-21-openjdk scripts/refresh-verification-metadata.sh
#
# Needs network access (Maven Central, Google Maven, Gradle Plugin Portal, and
# the PGP keyservers) and .signing/debug.keystore + local.properties, like any
# local build.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$root"

metadata=gradle/verification-metadata.xml
keyring=gradle/verification-keyring.keys
init_script=scripts/resolve-all-dependencies.gradle

gradle_home=$(mktemp -d)
trap 'rm -rf "$gradle_home"' EXIT

# Seed: the hand-maintained <configuration> block, with key servers ENABLED so
# the generating run can fetch signing keys (the committed file disables them,
# so CI verifies against the committed keyring only).
cat > "$metadata" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<verification-metadata xmlns="https://schema.gradle.org/dependency-verification" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:schemaLocation="https://schema.gradle.org/dependency-verification https://schema.gradle.org/dependency-verification/dependency-verification-1.3.xsd">
   <configuration>
      <verify-metadata>true</verify-metadata>
      <verify-signatures>true</verify-signatures>
      <keyring-format>armored</keyring-format>
      <trusted-artifacts>
         <!-- IDE-only downloads (Android Studio "download sources"); never on a build classpath. -->
         <trust file=".*-javadoc[.]jar" regex="true"/>
         <trust file=".*-sources[.]jar" regex="true"/>
      </trusted-artifacts>
   </configuration>
   <components/>
</verification-metadata>
XML
rm -f "$keyring" gradle/verification-keyring.gpg

# The CI task sets (.github/workflows/*.yml). Tests are compiled, not run:
# resolve-all already resolves their runtime classpaths.
common=(
  --no-daemon --continue
  --write-verification-metadata "sha256,pgp" --export-keys
  -I "$init_script"
  -Dmaven.repo.local="$gradle_home/m2"
)
foss_tasks=(
  resolveAllDependencies
  assembleDebug :app:assembleRelease
  lintDebug -PlintNewApiOnly
  ktlintCheck detekt checkAndroidApi
  compileDebugUnitTestKotlin compileReleaseUnitTestKotlin
  :device-tests:compileTestKotlin :e2e:compileTestKotlin
  :sample-provider:assembleDebugAndroidTest :app:assembleDebugAndroidTest
  :provider:assembleDebugAndroidTest
  :provider:assembleRelease :provider:releaseSourcesJar
  :provider:publishToMavenLocal
)
google_tasks=(
  resolveAllDependencies
  :app:assembleDebug :app:assembleRelease :app:bundleRelease
  :app:lintDebug -PlintNewApiOnly
  :app:ktlintCheck :app:compileDebugUnitTestKotlin
)

export GRADLE_USER_HOME="$gradle_home"
./gradlew "${common[@]}" "${foss_tasks[@]}"
./gradlew "${common[@]}" -Pgoogle "${google_tasks[@]}"

# Gradle may also write the binary keyring; only the armored one is committed.
rm -f gradle/verification-keyring.gpg
# CI must not depend on keyserver availability: verify against the keyring.
sed -i 's#<verify-signatures>true</verify-signatures>#&\n      <key-servers enabled="false"/>#' "$metadata"

echo "Regenerated $metadata and $keyring. Review with: git diff gradle/"
