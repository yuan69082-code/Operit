package com.ai.assistance.operit.api.voice

import org.junit.Test

class CallPlaybackClockTest {
    @Test fun excludesCurrentUnfinishedWord() = CallPlaybackClockChecks.beforeNextWord()
    @Test fun preservesInterruptedPositionUntilNextRequest() = CallPlaybackClockChecks.stopAndPrefetch()
}
