#!/usr/bin/env bash
# Regenerates gradle/verification-metadata.xml (Gradle dependency verification,
# #870). Run it after ANY dependency or plugin change: a version bump in
# gradle/libs.versions.toml, a new library, a new Gradle plugin, an AGP/Kotlin
# upgrade, or a Gradle wrapper bump. Every artifact is pinned by sha256, so the
# build fails on any artifact that isn't listed until you refresh.
#
# WHY CHECKSUM-ONLY (NO PGP)
# --------------------------
# The first version of this file also trusted PGP keys. Gradle's generator
# fetches keys from public keyservers, and which keys they serve changes from
# run to run. A refresh on an unchanged tree flipped ~40 keys between trusted
# and ignored, and turned hundreds of sha256 pins into group-wide key trust
# (#1003 review). Seeding from the committed keyring did not stop it, and
# neither did a disabled or dead key server: on Gradle 8.14.3 the generating
# run still fetched and trusted keys. A refresh that churns on unchanged
# versions trains people to ignore the one signal that matters, so this pins
# checksums only. That is deterministic, because a released artifact's bytes
# never change.
#
# WHY A SCRIPT
# ------------
# Gradle only records artifacts that the invoked tasks actually resolve. CI runs
# many task sets (both distributions, lint, detekt, ktlint, kover, tests, the
# release bundle, the :provider publication). An artifact that only one of them
# pulls in fails THAT job with "Dependency verification failed". So this runs a
# superset: every resolvable configuration in every project (via
# scripts/resolve-all-dependencies.gradle) plus the CI task list, once bare
# (FOSS) and once with -Pgoogle. <components> is regenerated from scratch, which
# drops versions that are no longer used. The <configuration> block is kept as
# committed. On an unchanged tree the result is identical to the committed file.
#
# Downloads go into a FRESH, empty Gradle user home, so checksums come from the
# remote repositories, not from your local ~/.gradle cache. It must be empty:
# with a warm cache Gradle reads stored descriptors and records fewer metadata
# files (e.g. a BOM's .pom but not its .module). A cold CI cache then fails on
# the unrecorded ones. That is several GB. It defaults to
# ~/.cache/rouse-verification-gradle-home (not /tmp, which can be tmpfs); set
# VERIFICATION_GRADLE_HOME to change it. Either way it is wiped before and after
# the run.
#
# If Maven Central keeps answering 429, set VERIFICATION_MAVEN_CENTRAL_MIRROR to
# a mirror of it, e.g. Google's
# https://maven-central.storage-download.googleapis.com/maven2/ . The metadata
# records checksums, not URLs, so the result is the same. Any byte difference
# shows up as a changed sha256 in the diff.
#
# REVIEWING THE RESULT
# --------------------
# Run `git diff gradle/` afterwards. Added and removed components should match
# what you bumped. A changed sha256 for a version that did NOT change is a
# supply-chain red flag: stop and investigate, and do not commit it.
#
# If the script fails partway, it restores gradle/verification-metadata.xml.
#
# USAGE
# -----
#   JAVA_HOME=/usr/lib/jvm/java-21-openjdk scripts/refresh-verification-metadata.sh
#
# Needs network access (Maven Central, Google Maven, Gradle Plugin Portal) plus
# .signing/debug.keystore and local.properties, like any local build. A Maven
# Central 429 fails the run. Wait and re-run, or use the mirror above.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$root"

metadata=gradle/verification-metadata.xml
init_script=scripts/resolve-all-dependencies.gradle

if [[ ! -f "$metadata" ]]; then
  echo "ERROR: $metadata is missing; restore it (git checkout -- gradle/) first." >&2
  exit 1
fi

gradle_home=${VERIFICATION_GRADLE_HOME:-$HOME/.cache/rouse-verification-gradle-home}
marker=.rouse-verification-gradle-home
# This directory gets rm -rf'd. Refuse a non-empty one this script didn't create
# (say, VERIFICATION_GRADLE_HOME=~/.gradle).
if [[ -d "$gradle_home" && ! -e "$gradle_home/$marker" ]]; then
  # A failed ls counts as non-empty, so the script still refuses.
  contents=$(ls -A "$gradle_home") || contents=x
else
  contents=
fi
if [[ -n "$contents" ]]; then
  echo "ERROR: $gradle_home is not empty and was not created by this script; refusing to wipe it." >&2
  exit 1
fi
rm -rf "$gradle_home"
backup=$(mktemp -d "${TMPDIR:-/tmp}/verification-backup.XXXXXX")
cp "$metadata" "$backup/"

finish() {
  local status=$?
  rm -rf "$gradle_home"
  if [[ $status -ne 0 ]]; then
    cp "$backup/verification-metadata.xml" "$metadata"
    echo "FAILED (exit $status): restored $metadata to its state before the run." >&2
  fi
  rm -rf "$backup"
}
trap finish EXIT

mkdir -p "$gradle_home"
touch "$gradle_home/$marker"
if [[ -n "${VERIFICATION_MAVEN_CENTRAL_MIRROR:-}" ]]; then
  mkdir -p "$gradle_home/init.d"
  # Read from the environment inside Gradle rather than pasted into the Groovy
  # source, so no value can break (or inject into) the init script.
  export VERIFICATION_MAVEN_CENTRAL_MIRROR
  cat > "$gradle_home/init.d/central-mirror.gradle" <<'GRADLE'
def mirror = System.getenv('VERIFICATION_MAVEN_CENTRAL_MIRROR')
settingsEvaluated { s ->
    [s.pluginManagement.repositories, s.dependencyResolutionManagement.repositories].each { repos ->
        repos.withType(MavenArtifactRepository).configureEach { r ->
            if (r.url.toString().contains('repo.maven.apache.org')) r.url = uri(mirror)
        }
    }
}
GRADLE
fi

# Seed: the committed <configuration> block, with an empty <components>.
{
  sed -n '1,/<\/configuration>/p' "$backup/verification-metadata.xml"
  echo '   <components/>'
  echo '</verification-metadata>'
} > "$metadata"

# The CI task sets (.github/workflows/*.yml). Tests are compiled, not run:
# resolve-all already resolves their runtime classpaths.
common=(
  --no-daemon --continue
  --write-verification-metadata sha256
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

echo "Regenerated $metadata. Review with: git diff gradle/"
