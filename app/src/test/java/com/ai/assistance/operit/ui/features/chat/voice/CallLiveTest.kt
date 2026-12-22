package com.ai.assistance.operit.ui.features.chat.voice

import org.junit.Test

class CallLiveTest {
    @Test fun naturalPhrases() = CallLiveChecks.naturalPhrases()
    @Test fun interruptAndWait() = CallLiveChecks.interruptAndWait()
    @Test fun frameIsolation() = CallLiveChecks.frameIsolation()
    @Test fun spokenProgress() = CallLiveChecks.spokenProgress()
    @Test fun optionalCues() = CallLiveChecks.optionalCues()
    @Test fun liveCallCycle() = CallLiveChecks.liveCallCycle()
}
