#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

cat <<'EOF'
Usage: scripts/update-verification-metadata.sh

Records the checksums of every artifact the CI gate downloads in
gradle/verification-metadata.xml. Run it after a dependency bump (Dependabot
bumps included), review the diff, and commit the metadata with the bump.
EOF

# The task list mirrors the "Test, lint, and build both APKs" step of
# .github/workflows/android-tv-build.yml, because --write-verification-metadata
# only records artifacts the build actually resolves. A task missing here leaves
# its dependencies unverified in CI, which shows up as "Dependency verification
# failed" on the next clean runner.
./gradlew \
  --write-verification-metadata sha256 \
  ktlintCheck detekt testTvDebugUnitTest testMobileDebugUnitTest \
  lintTvDebug lintMobileDebug lintTvRelease lintMobileRelease \
  compileTvReleaseKotlin compileMobileReleaseKotlin \
  minifyTvReleaseWithR8 minifyMobileReleaseWithR8 \
  assembleTvDebug assembleMobileDebug \
  assembleTvDebugAndroidTest assembleMobileDebugAndroidTest \
  --no-daemon

echo
git --no-pager diff --stat -- gradle/verification-metadata.xml
echo "Review the added components above before committing."
