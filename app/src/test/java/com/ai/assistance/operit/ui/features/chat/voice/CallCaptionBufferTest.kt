package com.ai.assistance.operit.ui.features.chat.voice

import org.junit.Test

class CallCaptionBufferTest {
    @Test fun copiesPcmAndKeepsPreroll() = CallCaptionChecks.copyAndPreroll()
    @Test fun muteOrNewTurnInvalidatesLatePreviews() = CallCaptionChecks.latePreviewCannotCrossTurns()
    @Test fun captionOverloadDoesNotSpliceSpeech() = CallCaptionChecks.boundedBacklog()
}
