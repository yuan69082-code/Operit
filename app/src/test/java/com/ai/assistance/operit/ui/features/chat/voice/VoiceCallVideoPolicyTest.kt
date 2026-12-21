package com.ai.assistance.operit.ui.features.chat.voice

import android.hardware.camera2.CameraMetadata.LENS_FACING_BACK
import android.hardware.camera2.CameraMetadata.LENS_FACING_EXTERNAL
import android.hardware.camera2.CameraMetadata.LENS_FACING_FRONT
import com.ai.assistance.operit.ui.features.chat.voice.VoiceCallController.Phase
import org.junit.Assert.*
import org.junit.Test

class VoiceCallVideoPolicyTest {
    @Test fun flipUsesTheOppositeLensAndIgnoresOtherCameraIds() {
        val lenses = listOf(null, LENS_FACING_EXTERNAL, LENS_FACING_FRONT, LENS_FACING_BACK, LENS_FACING_BACK)
        assertEquals(LENS_FACING_BACK, VoiceCallVideoPolicy.switchTarget(LENS_FACING_FRONT, lenses))
        assertEquals(LENS_FACING_FRONT, VoiceCallVideoPolicy.switchTarget(LENS_FACING_BACK, lenses))
        assertNull(VoiceCallVideoPolicy.switchTarget(LENS_FACING_FRONT, listOf(LENS_FACING_FRONT, LENS_FACING_EXTERNAL)))
    }

    @Test fun framesWaitForTypedOrSpokenInputAndNeverInterruptRecognition() {
        assertFalse(allowFrame(hasText = true))
        assertFalse(allowFrame(Phase.MUTED, hasText = true))
        assertFalse(allowFrame(manualRecording = true))
        assertFalse(allowFrame(hasSpeech = true))
        assertFalse(allowFrame(Phase.RECOGNIZING))
        assertFalse(allowFrame(Phase.SPEAKING))
        assertFalse(allowFrame(Phase.THINKING))
    }

    @Test fun idleVideoStillWorksAndAnOldCameraWakeCannotStartATurn() {
        assertTrue(allowFrame())
        assertTrue(allowFrame(Phase.MUTED))
        assertFalse(allowFrame(hasFrame = false))
        assertFalse(allowFrame(Phase.MUTED, hasFrame = false))
        assertFalse(allowFrame(Phase.ENDED))
    }

    private fun allowFrame(
        phase: Phase = Phase.LISTENING,
        hasFrame: Boolean = true,
        hasText: Boolean = false,
        manualRecording: Boolean = false,
        hasSpeech: Boolean = false,
    ) = VoiceCallVideoPolicy.canSendFrameAlone(phase, hasFrame, hasText, manualRecording, hasSpeech)
}
