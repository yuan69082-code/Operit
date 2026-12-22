package com.ai.assistance.operit.api.voice

import android.media.AudioAttributes
import android.media.MediaPlayer
import com.ai.assistance.operit.util.AppLogger
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class QueuedTtsPlayback(
    private val tag: String,
    private val prepareAudioFile: suspend (Request) -> File?,
) : CallProgressSource {
    private val playbackClock = CallPlaybackClock()
    override val callProgress: CallSpeechProgress?
        get() = playbackClock.snapshot()

    data class Request(
        val text: String,
        val rate: Float?,
        val pitch: Float?,
        val extraParams: Map<String, String>,
        val generation: Long,
        val completion: CompletableDeferred<Boolean>,
        val onPlaybackStart: (suspend () -> Unit)?,
    )

    private data class PreparedRequest(
        val request: Request,
        val audioFile: File,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val speakQueue = Channel<Request>(Channel.UNLIMITED)
    private val playbackQueue = Channel<PreparedRequest>(capacity = 1)
    private val stopGeneration = AtomicLong(0)
    private val isPaused = AtomicBoolean(false)
    private val _isSpeaking = MutableStateFlow(false)
    private val pending = ConcurrentHashMap<CompletableDeferred<Boolean>, Long>()
    private val playerLock = Any()
    private var playbackEnded: CompletableDeferred<Boolean>? = null
    @Volatile private var mediaPlayer: MediaPlayer? = null

    val speakingStateFlow: Flow<Boolean> = _isSpeaking.asStateFlow()
    val isSpeaking: Boolean
        get() = _isSpeaking.value

    init {
        scope.launch {
            for (request in speakQueue) {
                try {
                    if (!isCurrent(request)) continue
                    val audioFile = prepareAudioFile(request)
                    if (audioFile == null) {
                        request.completion.complete(false)
                    } else {
                        playbackQueue.send(PreparedRequest(request, audioFile))
                    }
                } catch (e: Exception) {
                    request.completion.completeExceptionally(e)
                }
            }
        }

        scope.launch {
            for (prepared in playbackQueue) {
                try {
                    prepared.request.completion.complete(playPreparedRequest(prepared))
                } catch (e: Exception) {
                    prepared.request.completion.completeExceptionally(e)
                }
            }
        }
    }

    suspend fun speak(
        text: String,
        interrupt: Boolean,
        rate: Float?,
        pitch: Float?,
        extraParams: Map<String, String>,
    ): Boolean = withContext(Dispatchers.IO) {
        if (interrupt) {
            clearForInterrupt()
        }

        enqueue(text, rate, pitch, extraParams).await()
    }

    suspend fun enqueue(
        text: String,
        rate: Float? = null,
        pitch: Float? = null,
        extraParams: Map<String, String> = emptyMap(),
        onPlaybackStart: (suspend () -> Unit)? = null,
    ): Deferred<Boolean> {
        playbackClock.clearIfIdle()
        val completion = CompletableDeferred<Boolean>()
        val request = Request(
            text = text,
            rate = rate,
            pitch = pitch,
            extraParams = extraParams,
            generation = stopGeneration.get(),
            completion = completion,
            onPlaybackStart = onPlaybackStart,
        )
        pending[completion] = request.generation
        completion.invokeOnCompletion { pending.remove(completion) }
        if (isCurrent(request)) speakQueue.send(request) else completion.complete(false)
        return completion
    }

    suspend fun stop(): Boolean = withContext(Dispatchers.IO) {
        invalidateRequests()
        isPaused.set(false)
        clearPendingRequests()
        clearPendingPlayback()
        stopPlaybackOnly()
    }

    suspend fun pause(): Boolean = withContext(Dispatchers.IO) {
        try {
            mediaPlayer?.let {
                if (it.isPlaying) {
                    it.pause()
                    isPaused.set(true)
                    _isSpeaking.value = false
                    return@withContext true
                }
            }
            false
        } catch (e: Exception) {
            AppLogger.e(tag, "暂停TTS播放失败", e)
            false
        }
    }

    suspend fun resume(): Boolean = withContext(Dispatchers.IO) {
        try {
            mediaPlayer?.let {
                if (isPaused.get() && !it.isPlaying) {
                    it.start()
                    isPaused.set(false)
                    _isSpeaking.value = true
                    return@withContext true
                }
            }
            false
        } catch (e: Exception) {
            AppLogger.e(tag, "恢复TTS播放失败", e)
            false
        }
    }

    fun shutdown() {
        invalidateRequests()
        isPaused.set(false)
        clearPendingRequests()
        clearPendingPlayback()
        stopPlaybackOnly()
        scope.cancel()
        speakQueue.close()
        playbackQueue.close()
    }

    fun isCurrent(request: Request): Boolean {
        return request.generation == stopGeneration.get()
    }

    // Include requests that have already left a channel but are still being synthesized.
    private fun invalidateRequests() {
        val generation = synchronized(playerLock) {
            playbackClock.ended(mediaPlayer, true)
            stopGeneration.incrementAndGet().also { playbackEnded?.complete(false) }
        }
        pending.forEach { (receipt, original) -> if (original < generation) receipt.complete(false) }
    }

    private fun clearPendingRequests() {
        while (true) {
            val request = speakQueue.tryReceive().getOrNull() ?: break
            request.completion.complete(false)
        }
    }

    private fun clearPendingPlayback() {
        while (true) {
            val prepared = playbackQueue.tryReceive().getOrNull() ?: break
            prepared.request.completion.complete(false)
        }
    }

    private fun clearForInterrupt() {
        invalidateRequests()
        isPaused.set(false)
        clearPendingRequests()
        clearPendingPlayback()
        stopPlaybackOnly()
    }

    private fun stopPlaybackOnly(): Boolean = synchronized(playerLock) {
        try {
            isPaused.set(false)
            mediaPlayer?.let {
                if (it.isPlaying) {
                    it.stop()
                }
                it.reset()
                _isSpeaking.value = false
                true
            } ?: false
        } catch (e: Exception) {
            AppLogger.e(tag, "停止TTS播放失败", e)
            false
        }
    }

    private suspend fun playPreparedRequest(prepared: PreparedRequest): Boolean {
        val (request, audioFile) = prepared
        if (!isCurrent(request)) return false
        // A silent return used to complete the call sentence as successfully spoken.
        check(audioFile.isFile && audioFile.length() > 0L) { "语音服务返回的音频为空或已失效" }

        val mp = MediaPlayer()
        val ended = CompletableDeferred<Boolean>()
        try {
            // isPlaying becomes false on pause, stop *and* failure. Only the
            // platform completion callback can attest to a whole sentence.
            mp.setOnCompletionListener {
                synchronized(playerLock) {
                    val played = isCurrent(request)
                    // The call may be interrupted before the queue coroutine resumes.
                    if (ended.complete(played) && request.onPlaybackStart != null) {
                        request.completion.complete(played)
                    }
                }
            }
            mp.setOnErrorListener { _, what, extra ->
                ended.completeExceptionally(IllegalStateException("语音播放失败 ($what/$extra)"))
                true
            }
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setUsage(if (com.ai.assistance.operit.ui.features.chat.voice.VoiceCallRuntime.controller?.let { (it.audioAnalysis || it.nativeAudio) && it.isConnected && it.isRunning } == true)
                        AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                    .build()
            )
            FileInputStream(audioFile).use { mp.setDataSource(it.fd) }
            mp.prepare()
            synchronized(playerLock) {
                if (!isCurrent(request) || request.completion.isCompleted) return false
                pending.remove(request.completion)
                playbackEnded = ended
                mediaPlayer = mp
                isPaused.set(false)
                mp.start()
                playbackClock.started(mp) { mp.currentPosition.toLong() }
                _isSpeaking.value = true
            }
            if (isCurrent(request)) request.onPlaybackStart?.invoke()
            return ended.await()
        } catch (e: Exception) {
            AppLogger.e(tag, "播放TTS音频失败", e)
            throw e
        } finally {
            synchronized(playerLock) {
                _isSpeaking.value = false
                isPaused.set(false)
                playbackClock.ended(mp, false)
                mediaPlayer = null
                playbackEnded = null
                mp.release()
            }
        }
    }
}
