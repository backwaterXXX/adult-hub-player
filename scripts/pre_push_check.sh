#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

FULL_CI=false
RELEASE_TAGS=()

usage() {
    cat <<'EOF'
Usage: scripts/pre_push_check.sh [--full] [--release-tag <tag>]

Runs local CI parity checks before pushing or tagging a release:
  Default:       gradlew patch check, pinned cert check, ktlintCheck, detekt,
                 and TV/mobile debug unit tests.
  --full:        gradlew patch check, pinned cert check, and the full CI Gradle
                 validation suite (ktlint, detekt, unit tests, lint, R8, APKs).
  --release-tag: Validates release tag/versionCode against app/build.gradle.kts
                 and implies --full. May be passed multiple times.
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --full)
            FULL_CI=true
            shift
            ;;
        --release-tag)
            if [[ $# -lt 2 || -z "$2" ]]; then
                echo "Error: --release-tag requires a tag argument" >&2
                exit 2
            fi
            RELEASE_TAGS+=("$2")
            FULL_CI=true
            shift 2
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "Unknown argument: $1" >&2
            usage >&2
            exit 2
            ;;
    esac
done

echo "==> Checking gradlew patches"
grep -Fq 'export JAVA_HOME="$_candidate"' gradlew || {
    echo "gradlew missing JAVA_HOME auto-discovery patch" >&2
    exit 1
}
grep -Fq -- '-Dfile.encoding=UTF-8' gradlew || {
    echo "gradlew missing -Dfile.encoding=UTF-8" >&2
    exit 1
}
grep -Fq -- '-Dfile.encoding=UTF-8' gradlew.bat || {
    echo "gradlew.bat missing -Dfile.encoding=UTF-8" >&2
    exit 1
}

echo "==> Checking pinned signing certificate"
pinned="$(tr -d '[:space:]' < signing/release-cert.sha256)"
asset="$(tr -d '[:space:]' < app/src/main/assets/release_cert.sha256)"
if ! [[ "$pinned" =~ ^[0-9a-f]{64}$ ]] || [ "$pinned" != "$asset" ]; then
    echo "app/src/main/assets/release_cert.sha256 must match signing/release-cert.sha256" >&2
    exit 1
fi

for tag in "${RELEASE_TAGS[@]}"; do
    echo "==> Validating release tag and version for $tag"
    RELEASE_TAG="$tag" python3 - <<'PY'
import os
import re
import subprocess

def version_at(revision):
    source = subprocess.check_output(
        ["git", "show", f"{revision}:app/build.gradle.kts"], text=True
    )
    name = re.search(r'versionName = "([^"]+)"', source).group(1)
    code = int(re.search(r'versionCode = (\d+)', source).group(1))
    return name, code

tag = os.environ["RELEASE_TAG"]
name, code = version_at(tag)
expected = f"v{name}-tv"
if tag != expected:
    raise SystemExit(f"Release tag must be {expected}, found {tag}")

tags = subprocess.check_output(
    ["git", "tag", "--merged", tag, "--list", "v*-tv", "--sort=-version:refname"],
    text=True,
).splitlines()
previous = next((t for t in tags if t != tag), None)
if previous:
    previous_code = version_at(previous)[1]
    if code <= previous_code:
        raise SystemExit(
            f"versionCode {code} must exceed the previous TV release code {previous_code}"
        )
PY
done

if [[ "$FULL_CI" == true ]]; then
    echo "==> Running full CI Gradle validation suite"
    ./gradlew \
        ktlintCheck \
        detekt \
        testTvDebugUnitTest \
        testMobileDebugUnitTest \
        lintTvDebug \
        lintMobileDebug \
        lintTvRelease \
        lintMobileRelease \
        compileTvReleaseKotlin \
        compileMobileReleaseKotlin \
        minifyTvReleaseWithR8 \
        minifyMobileReleaseWithR8 \
        assembleTvDebug \
        assembleMobileDebug \
        assembleTvDebugAndroidTest \
        assembleMobileDebugAndroidTest
else
    echo "==> Running fast pre-push Gradle checks (ktlintCheck, detekt, unit tests)"
    ./gradlew \
        ktlintCheck \
        detekt \
        testTvDebugUnitTest \
        testMobileDebugUnitTest
fi
