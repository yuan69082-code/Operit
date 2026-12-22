package com.ai.assistance.operit.api.voice

import org.junit.Test

class RealtimePcmQueueTest {
    @Test fun startsBeforeDoneAndWaitsForDevice() = RealtimePcmChecks.streamAndDrain()
    @Test fun onlyCompletedResponseCanCountAsPlayed() = RealtimePcmChecks.elapsedAndTerminalStatus()
    @Test fun catchesAnswersAndMismatchedNumerals() = RealtimePcmChecks.unchangedScript()
}
