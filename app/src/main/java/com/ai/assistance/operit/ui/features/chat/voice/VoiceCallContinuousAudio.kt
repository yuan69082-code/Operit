package com.ai.assistance.operit.ui.features.chat.voice

import android.content.Context
import com.ai.assistance.operit.api.speech.CallCadence
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

/** Capture never waits on HTTP; keep a bounded speech FIFO and one replaceable sound window. */
class VoiceCallContinuousAudio(
    private val context: Context,
    private val analyzer: VoiceCallAudioAnalysis,
    private val isMuted: () -> Boolean,
    private val inputEpoch: () -> Int,
    private val playbackText: () -> String,
    private val playbackId: () -> Long,
    private val captions: CallLiveCaptions,
    private val partialIntent: (Long) -> CallCadence.Intent,
    private val onSealed: suspend (VoiceCallAudioRecorder.Clip) -> Unit,
    private val onInterruption: suspend (Long, Int) -> Unit,
    private val referenceSnapshot: suspend () -> File?,
    private val shouldSubmit: () -> Boolean,
    private val manualMode: () -> Boolean = { false },
    private val captureAllowed: () -> Boolean = { true },
    private val onManualSubmitted: suspend () -> Unit = {},
    private val onEcho: suspend (Boolean) -> Unit,
    private val onProgress: suspend (Float, Long, Boolean) -> Unit,
    private val onSpeechState: suspend (Boolean) -> Unit,
    private val onTurnStart: suspend (Int) -> Long,
    private val onDiscarded: (Long) -> Unit,
    private val onSkipped: suspend (Int) -> Unit,
    private val onInvalidAnalysis: suspend (String) -> Unit,
    private val onDirect: ((VoiceCallAudioRecorder.Clip) -> Boolean)? = null,
    private val onAnalysis: suspend (VoiceCallAnalysisResult, VoiceCallAudioRecorder.Clip) -> Unit,
) {
    suspend fun run(): Unit = coroutineScope {
        val skipped = AtomicInteger()
        val capturingSpeech = AtomicBoolean()
        val speechPending = AtomicInteger()
        suspend fun publishSpeechState() {
            // Include in-flight speech analysis: old sound observations cannot reply first.
            // Read on the controller's owner thread, not before dispatching its callback.
            // Capture runs on IO: a queued true snapshot could otherwise arrive after
            // analysis publishes false and leave a retained recording blocked indefinitely.
            withContext(Dispatchers.Main.immediate) {
                onSpeechState(capturingSpeech.get() || speechPending.get() > 0)
            }
        }
        val clips = CallAudioBuffer<VoiceCallAudioRecorder.Clip>()
        val ready = Channel<Unit>(Channel.CONFLATED)
        val capture = launch {
            try {
                VoiceCallAudioRecorder(context).captureContinuous(
                    isMuted, inputEpoch, playbackText, playbackId, captions, partialIntent, onInterruption, shouldSubmit, onEcho, onProgress,
                    onSpeechState = { active -> capturingSpeech.set(active); publishSpeechState() },
                    onTurnStart = onTurnStart,
                    manualMode = manualMode, captureAllowed = captureAllowed, onManualSubmitted = onManualSubmitted,
                ) { clip ->
                    if (clip.speechTurn && !clip.windowEnded) onSealed(clip)
                    if (clip.speechTurn) speechPending.incrementAndGet()
                    val removed = clips.offer(clip, clip.speechTurn)
                    if (removed != null) {
                        removed.file.delete()
                        if (removed.speechTurn) {
                            speechPending.decrementAndGet()
                            onDiscarded(removed.turnId)
                            skipped.incrementAndGet()
                        }
                    }
                    ready.trySend(Unit)
                    publishSpeechState()
                }
            } finally { ready.close() }
        }
        try {
            while (isActive) {
                val clip = clips.poll()
                if (clip == null) {
                    if (ready.receiveCatching().isClosed) break
                    continue
                }
                var reference: File? = null
                var transferred = false
                try {
                    if (isMuted() || clip.inputEpoch != inputEpoch()) continue
                    val count = skipped.getAndSet(0)
                    if (count > 0) onSkipped(count)
                    if (onDirect != null) {
                        // Manual submissions count as speech. Ignore ambient-only windows.
                        if (clip.speechTurn) transferred = onDirect(clip)
                        continue
                    }
                    reference = referenceSnapshot()
                    if (isMuted() || clip.inputEpoch != inputEpoch()) continue
                    val analysis = try {
                        analyzer.analyze(clip.file, reference, clip.quietIntervals,
                            continuous = true, playbackText = clip.playbackText)
                    } catch (error: VoiceCallAudioAnalysis.AnalysisFailure) {
                        currentCoroutineContext().ensureActive()
                        if (error !is VoiceCallAudioAnalysis.InvalidAnalysisResult &&
                            error !is VoiceCallAudioAnalysis.TransientFailure) throw error
                        onDiscarded(clip.turnId)
                        AppLogger.e("VoiceCall", "Rejected incomplete audio analysis window", error)
                        // Reject only this result. Letting it escape cancels live capture and playback.
                        // Never invent missing speaker/sound fields or deliver partial text to the model.
                        if (!isMuted() && clip.inputEpoch == inputEpoch()) onInvalidAnalysis(error.message.orEmpty())
                        if (error is VoiceCallAudioAnalysis.TransientFailure) delay(1500)
                        continue
                    }
                    currentCoroutineContext().ensureActive()
                    if (!isMuted() && clip.inputEpoch == inputEpoch()) {
                        val overlap = if (CallCadence.classify(analysis.userText) == CallCadence.Intent.STOP)
                            clip.lastPlayback else clip.interruptedPlayback
                        if (overlap > 0 && CallInterruption.distinctCaller(
                            reference != null, analysis.utterances.all { it.speaker == "caller" },
                            analysis.userText, clip.playbackText)) {
                            onInterruption(overlap, clip.inputEpoch)
                        }
                        onAnalysis(analysis, clip)
                    }
                } finally {
                    reference?.delete()
                    if (!transferred) clip.file.delete()
                    if (clip.speechTurn) speechPending.decrementAndGet()
                    publishSpeechState()
                }
            }
        } finally {
            withContext(NonCancellable) {
                capture.cancelAndJoin()
                while (true) (clips.poll() ?: break).file.delete()
                ready.cancel()
                onSpeechState(false)
            }
        }
    }
}
