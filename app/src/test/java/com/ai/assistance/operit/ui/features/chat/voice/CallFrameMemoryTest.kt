package com.ai.assistance.operit.ui.features.chat.voice

import org.junit.Test

class CallFrameMemoryTest {
    @Test fun movementAndStaticScenesUseDifferentCadence() = CallFrameMemoryChecks.sampleRate()
    @Test fun recentDistinctFramesFollowCaptureRatherThanAnalysisTime() = CallFrameMemoryChecks.speechTimeline()
    @Test fun releaseAndEvictionPreventStaleCameraInput() = CallFrameMemoryChecks.limitsAndLensChange()
}
