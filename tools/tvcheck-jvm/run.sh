#!/bin/bash
# Runs the TV buffer unit tests on a plain JVM (JUnit4), after build.sh compiled them.
here="$(cd "$(dirname "$0")" && pwd)"
. "$here/deps.sh"
java -Djdk.attach.allowAttachSelf=true -cp "$here/classes:$RUNCP" \
  org.junit.runner.JUnitCore \
  com.adulthub.tv.player.TvBufferBudgetTest \
  com.adulthub.tv.player.TvBufferHysteresisTest \
  com.adulthub.tv.player.TvBufferWindowTest \
  com.adulthub.tv.player.TvBufferControllerTest \
  com.adulthub.tv.player.TvBufferAdviceBindingTest \
  com.adulthub.tv.player.TvBufferContractCheckTest \
  com.adulthub.tv.data.api.PlaybackCapabilitiesDtoTest 2>&1
