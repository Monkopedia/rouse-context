#!/usr/bin/env bash
# Regression tests for scripts/check-no-manual-json.sh (#594).
#
# The gate's AuditDetailScreen.kt exemption is a PATH allowlist that was applied
# unanchored to the whole of `git grep -n`'s `file:line:content` output, so it
# also matched the content field: a violation in any file could evade the gate by
# naming the exempt file in a comment or string. A green run of the gate proves
# nothing about that, so every case below is asserted against a planted probe,
# with the red cases required to name the offending file and line.
#
# Third instance of the class behind #577/#588 (sensitive-logging gate) and
# #590/#593 (runBlocking gate); same harness shape — build a throwaway git repo
# and run the REAL script end-to-end rather than re-implementing its regex.

# The Kotlin probes below are literal source text: `$id` and `"""` must reach the
# gate unexpanded, so single quotes are deliberate throughout.
# shellcheck disable=SC2016

set -euo pipefail

repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
gate=scripts/check-no-manual-json.sh

sandbox=$(mktemp -d)
trap 'rm -rf "$sandbox"' EXIT

failures=0

# The gate greps TRACKED files, so the sandbox needs a git repo with the probes
# staged — an untracked probe is invisible to `git grep`.
#
# Since #621 the scanned trees come from scripts/production-source-dirs.sh, so
# the sandbox is shaped like the real repo as far as that script cares: every
# REQUIRED tree present, and one file matching each EXCLUDE pattern so the
# stale-exclusion preflight passes (same layout as the runBlocking harness).
setup_sandbox() {
  cd "$sandbox"
  git init -q .
  git config user.email t@example.com
  git config user.name test
  mkdir -p scripts/lib app/src/main app/src/debug integrations/src/main \
    core/mcp/src/jvmMain relay/src/tls
  # The gate resolves scripts/lib/gate-filters.sh relative to its own location
  # (#597), so the sandbox mirrors that layout. Copied, not symlinked, so the
  # test still runs the REAL library rather than reaching back into the source
  # tree by accident.
  cp "$repo_root/$gate" "$repo_root/scripts/production-source-dirs.sh" scripts/
  cp "$repo_root/scripts/lib/gate-filters.sh" scripts/lib/
  echo 'package p' > app/src/main/Main.kt
  echo 'package p' > app/src/debug/Debug.kt
  echo 'package p' > integrations/src/main/Main.kt
  echo 'package p' > core/mcp/src/jvmMain/Main.kt
  echo '// rust' > relay/src/tls/mod.rs
  git add -A
}

# expect <exit-status> <name> <probe-path> <probe-file-content> [cwd]
#
# [cwd] is a sandbox-relative directory to invoke the gate from (default: the
# sandbox root). The gate is then called by its absolute path.
expect() {
  local want=$1 name=$2 probe=$3 content=$4 cwd=${5:-.} out status
  mkdir -p "$sandbox/$(dirname "$probe")"
  printf '%s\n' "$content" > "$sandbox/$probe"
  (cd "$sandbox" && git add -A)
  set +e
  out=$(cd "$sandbox/$cwd" && bash "$sandbox/$gate" 2>&1)
  status=$?
  set -e
  rm -f "$sandbox/$probe"
  (cd "$sandbox" && git add -A)

  if [ "$status" -ne "$want" ]; then
    echo "FAIL: $name -- expected exit $want, got $status"
    printf '%s\n' "$out" | sed 's/^/    /'
    failures=$((failures + 1))
    return
  fi
  # A red run must name the offending file and line, not just exit nonzero.
  if [ "$want" -ne 0 ] && ! grep -qE "$probe:[0-9]+:" <<<"$out"; then
    echo "FAIL: $name -- exited $status but did not name $probe with a line number"
    printf '%s\n' "$out" | sed 's/^/    /'
    failures=$((failures + 1))
    return
  fi
  echo "ok: $name (exit $status)"
}

setup_sandbox

# The #594 case: a real violation in a non-exempt file that merely mentions the
# allowlisted filename. Unanchored, the path filter matched that mention in the
# content field and dropped the hit, so the gate exited 0 on a genuine violation.
expect 1 'violation mentioning AuditDetailScreen.kt in a comment is caught' \
  app/src/main/Probe.kt \
  'val body = """{"id": "$id"}""" // shape mirrors AuditDetailScreen.kt'

expect 1 'violation mentioning AuditDetailScreen.kt in a string is caught' \
  app/src/main/Probe.kt \
  'val body = """{"src": "AuditDetailScreen.kt", "id": "$id"}"""'

# Ordinary detection still works (control for the two above).
expect 1 'violation with no mention is caught' \
  app/src/main/Probe.kt \
  'val body = """{"id": "$id"}"""'

# What the path allowlist is actually FOR: @Preview fixtures in the real
# AuditDetailScreen.kt. A "fix" that simply deletes the filter passes the red
# cases above and fails here.
expect 0 'violation inside AuditDetailScreen.kt is still allowlisted' \
  app/src/main/java/com/rousecontext/app/ui/screens/AuditDetailScreen.kt \
  'val body = """{"days":7,"metric":"steps"}"""'

# The anchor requires the basename to be exactly AuditDetailScreen.kt, so files
# whose names merely contain it are NOT exempt. (Such files would normally live
# outside src/main; planted here because the path regex is what is under test.)
expect 1 'AuditDetailScreenTest.kt is not covered by the allowlist' \
  app/src/main/java/com/rousecontext/app/ui/screens/AuditDetailScreenTest.kt \
  'val body = """{"id": "$id"}"""'

expect 1 'MyAuditDetailScreen.kt is not covered by the allowlist' \
  app/src/main/java/com/rousecontext/app/ui/screens/MyAuditDetailScreen.kt \
  'val body = """{"id": "$id"}"""'

# The sibling content-field filter. It is safe unanchored (a path cannot contain
# `//`) and is deliberately left alone by #594 — asserted so a later sweep that
# "consistently anchors" both filters cannot break it silently.
expect 0 'allow-manual-json marker line is skipped' \
  app/src/main/Probe.kt \
  'val body = """{"id": "$id"}""" // allow-manual-json: preview fixture'

# #621: the gate hard-coded `*/src/main/*.kt` and so never read a KMP `jvmMain`
# tree or an app flavor source set; it stayed green over two live violations in
# core/tunnel/src/jvmMain. Every probe above sits in app/src/main, which is
# exactly the half the old gate did cover, so they could not see this. These
# probe the other half.
expect 1 'violation in a KMP jvmMain source set is caught' \
  core/tunnel/src/jvmMain/kotlin/p/Probe.kt \
  'val json = """{"type":"push_endpoint","value":"$value"}"""'

expect 1 'violation in the foss flavor source set is caught' \
  app/src/foss/java/p/Probe.kt \
  'val json = """{"id": "$id"}"""'

expect 1 'violation in the release build-type source set is caught' \
  app/src/release/java/p/Probe.kt \
  'val json = """{"id": "$id"}"""'

# git grep pathspecs are CWD-relative: invoked from a subdirectory, the gate must
# still scan the whole tree, not just what is beneath that directory.
expect 1 'violation outside the cwd is caught when invoked from a subdirectory' \
  core/mcp/src/jvmMain/Probe.kt \
  'val json = """{"id": "$id"}"""' \
  app/src/main

# Scope runs both ways: test source sets and the excluded debug harness are not
# production code (scripts/production-source-dirs.sh).
expect 0 'test source set is not scanned' \
  core/tunnel/src/jvmTest/kotlin/p/ProbeTest.kt \
  'val json = """{"id": "$id"}"""'

expect 0 'excluded debug source set is not scanned' \
  app/src/debug/java/p/Probe.kt \
  'val json = """{"id": "$id"}"""'

# Nothing planted at all.
expect 0 'clean source set passes' \
  app/src/main/Clean.kt \
  'val body = Json.encodeToString(payload)'

if [ "$failures" -gt 0 ]; then
  echo "$failures test(s) failed"
  exit 1
fi
echo "All check-no-manual-json.sh tests passed"
