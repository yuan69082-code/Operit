package com.ai.assistance.operit.api.voice

import android.media.AudioAttributes
import android.media.MediaPlayer
import com.ai.assistance.operit.util.AppLogger
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class QueuedTtsPlayback(
    private val tag: String,
    private val prepareAudioFile: suspend (Request) -> File?,
) {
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
    private var mediaPlayer: MediaPlayer? = null

    val speakingStateFlow: Flow<Boolean> = _isSpeaking.asStateFlow()
    val isSpeaking: Boolean
        get() = _isSpeaking.value

    init {
        scope.launch {
            for (request in speakQueue) {
                try {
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
                    val result = playPreparedRequest(prepared)
                    prepared.request.completion.complete(result)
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
        speakQueue.send(request)
        return completion
    }

    suspend fun stop(): Boolean = withContext(Dispatchers.IO) {
        stopGeneration.incrementAndGet()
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
                if (!it.isPlaying) {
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
        stopGeneration.incrementAndGet()
        isPaused.set(false)
        clearPendingRequests()
        clearPendingPlayback()
        stopPlaybackOnly()
        try {
            mediaPlayer?.release()
        } catch (e: Exception) {
            AppLogger.w(tag, "释放TTS播放器失败", e)
        }
        mediaPlayer = null
        scope.cancel()
        speakQueue.close()
        playbackQueue.close()
    }

    fun isCurrent(request: Request): Boolean {
        return request.generation == stopGeneration.get()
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
        stopGeneration.incrementAndGet()
        isPaused.set(false)
        clearPendingRequests()
        clearPendingPlayback()
        stopPlaybackOnly()
    }

    private fun stopPlaybackOnly(): Boolean {
        return try {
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
        if (!isCurrent(prepared.request)) {
            return false
        }
        playAudioFile(prepared.audioFile, prepared.request.onPlaybackStart)
        return true
    }

    private suspend fun playAudioFile(audioFile: File, onPlaybackStart: (suspend () -> Unit)?) {
        // A silent return used to complete the call sentence as successfully spoken.
        check(audioFile.isFile && audioFile.length() > 0L) { "语音服务返回的音频为空或已失效" }

        val playbackError = AtomicReference<IllegalStateException?>(null)
        try {
            withContext(Dispatchers.IO) {
                isPaused.set(false)
                FileInputStream(audioFile).use { fis ->
                    val mp = MediaPlayer()
                    // Retain ownership before prepare/start so failed decodes are released too.
                    mediaPlayer?.release()
                    mediaPlayer = mp
                    mp.apply {
                        setOnErrorListener { _, what, extra ->
                            playbackError.set(IllegalStateException("语音播放失败 ($what/$extra)"))
                            true
                        }
                        setAudioAttributes(
                            AudioAttributes.Builder()
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .setUsage(if (com.ai.assistance.operit.ui.features.chat.voice.VoiceCallRuntime.controller?.let { (it.audioAnalysis || it.nativeAudio) && it.isConnected && it.isRunning } == true)
                                    AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                                .build()
                        )
                        setDataSource(fis.fd)
                        prepare()
                        start()
                    }

                    _isSpeaking.value = true
                }
            }

            onPlaybackStart?.invoke()
            mediaPlayer?.let {
                while (it.isPlaying || isPaused.get()) {
                    playbackError.get()?.let { error -> throw error }
                    delay(100)
                }
            }
            playbackError.get()?.let { throw it }
        } catch (e: Exception) {
            AppLogger.e(tag, "播放TTS音频失败", e)
            throw e
        } finally {
            _isSpeaking.value = false
            isPaused.set(false)
            mediaPlayer?.apply {
                try {
                    if (isPlaying) {
                        stop()
                    }
                } catch (_: Exception) {
                }
                try {
                    release()
                } catch (_: Exception) {
                }
            }
            mediaPlayer = null
        }
    }
}
