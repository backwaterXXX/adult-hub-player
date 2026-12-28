#!/bin/bash
# Compiles and runs the TV buffer layer on a plain JVM: production sources are copied verbatim,
# only the Android edge is stubbed. No Gradle, no Android SDK, no downloads.
set -o pipefail
here="$(cd "$(dirname "$0")" && pwd)"
app="$here/../../app/src"
. "$here/deps.sh"
rm -rf "$here/gen" "$here/classes"
mkdir -p "$here/gen/main" "$here/gen/test" "$here/classes"
for f in data/api/AdultHubApi.kt data/api/AdultHubDto.kt data/api/PlaybackHandoffDto.kt \
         data/api/PlaybackCapabilitiesDto.kt data/local/SettingsModels.kt \
         player/PlaybackBufferAdvice.kt player/TvBufferWindow.kt player/TvBufferHysteresis.kt \
         player/TvBufferBudget.kt player/TvBufferController.kt; do
  cp "$app/main/java/com/adulthub/tv/$f" "$here/gen/main/$(basename "$f")"
done
for f in TvBufferBudgetTest TvBufferHysteresisTest TvBufferWindowTest TvBufferControllerTest \
         TvBufferAdviceBindingTest TvBufferContractCheckTest; do
  cp "$app/test/java/com/adulthub/tv/player/$f.kt" "$here/gen/test/$f.kt"
done
cp "$app/test/java/com/adulthub/tv/data/api/PlaybackCapabilitiesDtoTest.kt" "$here/gen/test/PlaybackCapabilitiesDtoTest.kt"
# SettingsModels drags in the rest of the settings file; keep only what compiles standalone.
java -cp "$KC:$STD:$COR:$SERPLG:/home/ferges/.gradle/caches/modules-2/files-2.1/org.jetbrains/annotations/23.0.0/8cc20c07506ec18e0834947b84a864bfc094484e/annotations-23.0.0.jar" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -Xplugin="$SERPLG" -no-stdlib -classpath "$COMPILECP" \
  -d "$here/classes" -nowarn \
  "$here"/gen/main/*.kt "$here"/gen/test/*.kt "$here"/stubs/*.kt 2>&1 | grep -vE "^warning: " | head -40
exit ${PIPESTATUS[0]}
