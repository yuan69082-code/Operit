package com.ai.assistance.operit.ui.features.chat.voice

import android.hardware.camera2.CameraMetadata.LENS_FACING_BACK
import android.hardware.camera2.CameraMetadata.LENS_FACING_FRONT
import com.ai.assistance.operit.ui.features.chat.voice.VoiceCallController.Phase

internal object VoiceCallVideoPolicy {
    fun switchTarget(facing: Int, available: Collection<Int?>): Int? {
        val target = when (facing) {
            LENS_FACING_FRONT -> LENS_FACING_BACK
            LENS_FACING_BACK -> LENS_FACING_FRONT
            else -> return null
        }
        return target.takeIf { it in available }
    }

    // A busy caller gets the picture attached to their own turn instead of losing the mic to it.
    fun canSendFrameAlone(
        phase: Phase, hasFrame: Boolean, hasText: Boolean, manualRecording: Boolean, hasSpeech: Boolean,
    ): Boolean = hasFrame && !hasText && !manualRecording &&
        (phase == Phase.MUTED || (phase == Phase.LISTENING && !hasSpeech))
}
